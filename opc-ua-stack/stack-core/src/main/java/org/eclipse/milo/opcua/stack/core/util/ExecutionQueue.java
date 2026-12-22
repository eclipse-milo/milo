/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Queues up submitted {@link java.lang.Runnable}s and executes on an {@link
 * java.util.concurrent.Executor}, with optional concurrency.
 *
 * <p>When {@code concurrency = 1} (the default) submitted tasks are guaranteed to run serially and
 * in the order submitted.
 *
 * <p>When {@code concurrency > 1} there are no guarantees beyond the fact that tasks are still
 * pulled from a queue to be executed.
 *
 * <p>Tasks run in small batches. Each batch is dispatched to the executor and runs on the thread
 * the executor starts it on. If the executor throws during dispatch, that batch runs on one of
 * Milo's fallback threads, described by {@link RejectedExecutionFallback}, and the next batch goes
 * to the executor again. A rejected task never runs inside the call that submitted it, and tasks
 * still run serially and in order when {@code concurrency = 1}.
 *
 * <p>A fallback thread can fail to start too, for example when the JVM can't create another thread.
 * A worker thread that was dispatching the next batch then runs that batch itself. A call to {@link
 * #submit}, {@link #submitToHead} or {@link #resume} that was dispatching one throws what the
 * fallback failed with, even if the task it submitted has already run. Tasks that haven't run stay
 * queued, including any that other threads submitted meanwhile, so a caller must not submit its
 * task again. They run when a worker that is still running reaches them, or when a later call to
 * one of those methods gets a thread.
 */
public class ExecutionQueue {

  private final Logger log = LoggerFactory.getLogger(getClass());

  private final Object queueLock = new Object();
  private final ArrayDeque<Runnable> queue = new ArrayDeque<>();

  private int pending = 0;
  private boolean paused = false;

  private final Executor executor;
  private final int concurrencyLimit;
  private final BiConsumer<Runnable, Throwable> fallback;

  public ExecutionQueue(Executor executor) {
    this(executor, 1);
  }

  public ExecutionQueue(Executor executor, int concurrencyLimit) {
    this(executor, concurrencyLimit, RejectedExecutionFallback::handOff);
  }

  /**
   * Create a queue with its own fallback, so that a test can make the fallback fail.
   *
   * @param executor the {@link Executor} that runs the queued tasks.
   * @param concurrencyLimit the number of tasks that can run at once.
   * @param fallback takes each batch {@code executor} failed to accept, and what it threw.
   */
  ExecutionQueue(
      Executor executor, int concurrencyLimit, BiConsumer<Runnable, Throwable> fallback) {
    this.executor = executor;
    this.concurrencyLimit = concurrencyLimit;
    this.fallback = fallback;
  }

  /**
   * Submit a {@link Runnable} to be executed.
   *
   * @param runnable the {@link Runnable} to be executed.
   */
  public void submit(Runnable runnable) {
    synchronized (queueLock) {
      queue.add(runnable);
    }
    maybePollAndExecute();
  }

  /**
   * Submit a {@link Runnable} to be executed at the head of the queue.
   *
   * @param runnable the {@link Runnable} to be executed.
   */
  public void submitToHead(Runnable runnable) {
    synchronized (queueLock) {
      queue.addFirst(runnable);
    }
    maybePollAndExecute();
  }

  /** Pause execution of queued {@link java.lang.Runnable}s. */
  public void pause() {
    synchronized (queueLock) {
      paused = true;
    }
  }

  /** Resume execution of queued {@link java.lang.Runnable}s. */
  public void resume() {
    synchronized (queueLock) {
      paused = false;
    }
    maybePollAndExecute();
  }

  private void maybePollAndExecute() {
    Worker worker;
    synchronized (queueLock) {
      if (pending >= concurrencyLimit || paused || queue.isEmpty()) {
        return;
      }
      worker = new Worker();
      // Reserve the worker before dispatch, including when the executor runs it inline.
      pending++;
    }

    try {
      worker.dispatch();
    } catch (Throwable t) {
      // No thread took the worker, and this one must not run it. Give the reservation back, so a
      // later call can reserve a worker for the tasks still queued.
      synchronized (queueLock) {
        pending--;
      }
      throw t;
    }
  }

  /** Log a failure that must not end the worker, even if logging it fails, as on a full heap. */
  private void warn(String message, Throwable failure) {
    try {
      log.warn(message, failure);
    } catch (Throwable ignored) {
      // The queued tasks still have to run.
    }
  }

  /**
   * One reserved worker. It runs queued tasks in small batches, each one a {@link Turn} handed to
   * the executor, or to a fallback thread when the executor fails to accept it. A batch runs on the
   * thread that starts its turn, and a worker has one turn at a time.
   *
   * <p>The reservation belongs to one thread at a time: the one dispatching a turn, then the one
   * that starts it. Whichever has it when the worker stops gives it back.
   */
  private final class Worker {

    // Guarded by queueLock. A turn can start and finish its batch before the dispatch that handed
    // it over returns: inline, when the executor runs it on the dispatching thread, or early, on
    // another thread. Such a turn leaves the next dispatch to that call instead of dispatching from
    // inside it, so a direct executor doesn't recurse once per batch. The dispatching thread runs
    // a batch only when the executor runs that turn inline; otherwise it only hands turns over.
    private boolean dispatching;
    private boolean dispatchAgain;

    /**
     * Hand the next turn to the executor, and again for each turn that finishes meanwhile.
     *
     * <p>Once this returns, the reservation belongs to a turn, or has been given back. If this
     * throws, no thread took the last turn, none can start it any more, and the reservation is
     * still the caller's.
     */
    void dispatch() {
      while (true) {
        var turn = new Turn();
        synchronized (queueLock) {
          dispatching = true;
          dispatchAgain = false;
        }

        try {
          handOver(turn);
        } catch (Throwable t) {
          // The executor can have started the turn, or kept it for later, and still have thrown. A
          // turn that started has the reservation. Claiming one that didn't keeps it from ever
          // starting, so the reservation is still this thread's. This calls no method, because a
          // call could fail here after a StackOverflowError and leave the turn unclaimed.
          synchronized (queueLock) {
            if (!turn.claimed) {
              turn.claimed = true;
              dispatching = false;
              throw t;
            }
          }
        }

        synchronized (queueLock) {
          dispatching = false;
          if (!dispatchAgain) {
            return;
          }
        }
      }
    }

    private void handOver(Turn turn) {
      try {
        executor.execute(turn);
      } catch (Throwable t) {
        // Not only a rejection: a thread pool that can't start a thread throws an Error.
        fallback.accept(turn, t);
      }
    }

    /** Run one batch, then hand the next one over if tasks remain. */
    private void runTurn() {
      while (runBatch()) {
        synchronized (queueLock) {
          if (dispatching) {
            dispatchAgain = true;
            return;
          }
        }

        try {
          dispatch();
          return;
        } catch (Throwable t) {
          // This thread was given to the worker, so unlike a submitting thread it can go on.
          warn("No other thread could take the next batch. Running it on this one.", t);
        }
      }
    }

    private boolean runBatch() {
      for (int i = 0; i < 2; i++) {
        Runnable runnable;
        synchronized (queueLock) {
          if (paused || queue.isEmpty()) {
            pending--;
            return false;
          }
          runnable = queue.remove();
        }

        try {
          runnable.run();
        } catch (Throwable throwable) {
          warn("Uncaught Throwable during execution.", throwable);
        }
      }

      synchronized (queueLock) {
        if (paused || queue.isEmpty()) {
          pending--;
          return false;
        }
      }
      return true;
    }

    /** One batch of this worker. It runs once, however many times it is invoked. */
    private final class Turn implements Runnable {

      // Guarded by queueLock. An executor can run a turn and then report that it failed to accept
      // it, and the turn goes to a fallback thread too. The first thread to start the turn claims
      // it. When none did, the dispatching thread claims it, and a copy the executor kept does
      // nothing later.
      private boolean claimed;

      @Override
      public void run() {
        synchronized (queueLock) {
          if (claimed) {
            return;
          }
          claimed = true;
        }

        try {
          runTurn();
        } catch (Throwable t) {
          // Not from a task, those are caught. An executor that runs the turn inline can leave too
          // little stack for the code between tasks. The turn still has the reservation then.
          synchronized (queueLock) {
            pending--;
          }
          throw t;
        }
      }
    }
  }
}
