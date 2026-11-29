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
import java.util.concurrent.atomic.AtomicBoolean;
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
 * the executor starts it on. If the executor throws a runtime exception during dispatch, that batch
 * runs on one of Milo's fallback threads, described by {@link RejectedExecutionFallback}, and the
 * next batch goes to the executor again. A rejected task never runs on the submitting thread, and
 * tasks still run serially and in order when {@code concurrency = 1}.
 */
public class ExecutionQueue {

  private final Logger log = LoggerFactory.getLogger(getClass());

  private final Object queueLock = new Object();
  private final ArrayDeque<Runnable> queue = new ArrayDeque<>();

  private int pending = 0;
  private boolean paused = false;

  private final Executor executor;
  private final int concurrencyLimit;

  public ExecutionQueue(Executor executor) {
    this(executor, 1);
  }

  public ExecutionQueue(Executor executor, int concurrencyLimit) {
    this.executor = executor;
    this.concurrencyLimit = concurrencyLimit;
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
    synchronized (queueLock) {
      if (pending >= concurrencyLimit || paused || queue.isEmpty()) {
        return;
      }
      // Reserve the worker before dispatch, including when the executor runs it inline.
      pending++;
    }

    new Worker().dispatch();
  }

  /**
   * One reserved worker. It runs queued tasks in small batches, each one a {@link Turn} handed to
   * the executor, or to a fallback thread when the executor fails to accept it. A batch runs on the
   * thread that starts its turn, and a worker has one turn at a time.
   */
  private final class Worker {

    // Guarded by queueLock. A turn can start and finish its batch before the dispatch that handed
    // it over returns: inline, when the executor runs it on the dispatching thread, or early, on
    // another thread. Such a turn leaves the next dispatch to that call instead of dispatching from
    // inside it, so a direct executor doesn't recurse once per batch. The dispatching thread runs
    // a batch only when the executor runs that turn inline; otherwise it only hands turns over.
    private boolean dispatching;
    private boolean dispatchAgain;

    /** Hand the next turn to the executor, and again for each turn that finishes meanwhile. */
    void dispatch() {
      while (true) {
        synchronized (queueLock) {
          dispatching = true;
          dispatchAgain = false;
        }

        var turn = new Turn();
        try {
          executor.execute(turn);
        } catch (RuntimeException e) {
          RejectedExecutionFallback.handOff(turn, e);
        }

        synchronized (queueLock) {
          dispatching = false;
          if (!dispatchAgain) {
            return;
          }
        }
      }
    }

    /** Run one batch, then hand the next one over if tasks remain. */
    private void runTurn() {
      if (!runBatch()) {
        return;
      }

      synchronized (queueLock) {
        if (dispatching) {
          dispatchAgain = true;
          return;
        }
      }

      dispatch();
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
          log.warn("Uncaught Throwable during execution.", throwable);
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

      // An executor can run a task and then report that it failed to accept it, and the task goes
      // to a fallback thread too.
      private final AtomicBoolean started = new AtomicBoolean();

      @Override
      public void run() {
        if (started.compareAndSet(false, true)) {
          runTurn();
        }
      }
    }
  }
}
