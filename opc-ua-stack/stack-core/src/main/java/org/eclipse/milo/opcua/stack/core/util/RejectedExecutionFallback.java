/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs Milo's work on an application's executor, and on Milo's fallback threads when that executor
 * rejects it.
 *
 * <p>Milo runs callbacks and its own follow-up work on the executor an application configures. A
 * bounded executor rejects work while it is full, and the work must still run: a request's future
 * must complete, and a queued listener notification must be delivered. Milo never runs rejected
 * work on the thread that submitted it, which is usually a Netty event loop that reads every
 * response on its channels. It hands the work to its fallback threads, {@code
 * milo-rejected-execution-fallback-N}: daemon threads made as rejected work needs them, each ended
 * after a minute without work. The first hand-off in a JVM is logged at WARN, and each later one at
 * DEBUG, or at WARN when the executor threw an {@link Error}.
 *
 * <p>A new fallback thread has no inheritable thread-locals from the thread that made it, and
 * Milo's class loader as its context class loader. Fallback threads are reused for later rejected
 * work, from any client or server in the JVM. A callback that needs its application's context sets
 * it up itself, and a callback that sets a thread-local or the context class loader restores it
 * before it returns.
 *
 * <p>The fallback threads never reject. Rejection changes only the thread that runs work; it does
 * not change whether, or in what order, that work runs, and a task runs once even when an executor
 * both takes it and reports a rejection. A queue that runs its tasks in order, such as an {@link
 * ExecutionQueue}, keeps one worker at a time on them wherever that worker runs. Each rejected task
 * has a fallback thread to itself while it runs, so a callback that blocks there holds up no other
 * work, even when it waits for another of Milo's results. The number of fallback threads grows with
 * the rejected work running at once.
 */
public final class RejectedExecutionFallback {

  private static final String THREAD_NAME_PREFIX = "milo-rejected-execution-fallback-";

  private static final Logger LOGGER = LoggerFactory.getLogger(RejectedExecutionFallback.class);

  private static final AtomicBoolean FIRST_HAND_OFF = new AtomicBoolean(true);

  private RejectedExecutionFallback() {}

  /**
   * Execute {@code task} on {@code executor}, or on a fallback thread if {@code executor} rejects
   * it.
   *
   * <p>{@code task} runs once, even when {@code executor} runs or queues it and then rejects it:
   * the first of the two to start it runs it.
   *
   * @param executor the executor that should run {@code task}.
   * @param task the task to run.
   * @throws NullPointerException if {@code task} is null.
   */
  public static void execute(Executor executor, Runnable task) {
    // An executor can take a task and still throw: a decorator that ran it first, or a
    // ThreadPoolExecutor that queued it before its thread factory failed.
    var once = new RunOnce(task);
    try {
      executor.execute(once);
    } catch (RejectedExecutionException e) {
      handOff(once, e);
    }
  }

  /**
   * Get an {@link Executor} that executes each task on {@code executor}, or on a fallback thread if
   * {@code executor} rejects it.
   *
   * <p>The returned executor never rejects a task, so work scheduled through it, including a {@link
   * java.util.concurrent.CompletableFuture} stage completed asynchronously on it, is not lost while
   * {@code executor} is full. Like any {@link Executor}, it throws {@link NullPointerException} for
   * a null task.
   *
   * @param executor the executor that should run each task.
   * @return an {@link Executor} that hands each rejected task to a fallback thread.
   */
  public static Executor wrap(Executor executor) {
    return task -> execute(executor, task);
  }

  /**
   * Run {@code task} on a fallback thread.
   *
   * @param task the task the application's executor refused.
   * @param cause what the application's executor threw when it refused it.
   */
  static void handOff(Runnable task, Throwable cause) {
    // An Error is always worth a WARN: the caller doesn't see it once the task is handed off.
    if (FIRST_HAND_OFF.compareAndSet(true, false) || cause instanceof Error) {
      LOGGER.warn(
          "An executor rejected a task. Rejected tasks run on {}N threads until it accepts them"
              + " again.",
          THREAD_NAME_PREFIX,
          cause);
    } else {
      LOGGER.debug(
          "An executor rejected a task; running it on a {}N thread: {}",
          THREAD_NAME_PREFIX,
          cause.toString());
    }

    Fallback.EXECUTOR.execute(() -> {
      try {
        task.run();
      } catch (Throwable t) {
        LOGGER.warn("Uncaught Throwable on {}.", Thread.currentThread().getName(), t);
      }
    });
  }

  /** A task that runs once, however many times it is invoked. */
  private static final class RunOnce implements Runnable {

    // Taken by whichever invocation starts first, so a copy an executor still holds, perhaps in a
    // queue it never runs, doesn't keep the task reachable.
    private final AtomicReference<Runnable> task;

    RunOnce(Runnable task) {
      this.task = new AtomicReference<>(Objects.requireNonNull(task, "task"));
    }

    @Override
    public void run() {
      Runnable claimed = task.getAndSet(null);
      if (claimed != null) {
        claimed.run();
      }
    }
  }

  /** Holds the fallback executor, so that it is created only when first needed. */
  private static final class Fallback {

    static final ThreadPoolExecutor EXECUTOR = newExecutor();

    private static ThreadPoolExecutor newExecutor() {
      var threadNumber = new AtomicLong(0L);

      return new ThreadPoolExecutor(
          0,
          Integer.MAX_VALUE,
          60L,
          TimeUnit.SECONDS,
          new SynchronousQueue<>(),
          runnable -> {
            // Shared by every application in the JVM, so it takes nothing from the thread that
            // happens to make it: no inheritable thread-locals, and Milo's own class loader.
            var thread =
                new Thread(
                    null, runnable, THREAD_NAME_PREFIX + threadNumber.getAndIncrement(), 0L, false);
            thread.setDaemon(true);
            thread.setContextClassLoader(RejectedExecutionFallback.class.getClassLoader());
            return thread;
          });
    }
  }
}
