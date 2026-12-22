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

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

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
 * <p>Tasks run on the workers of a {@link TaskQueue}, which describes what happens when the
 * executor fails to accept one. Unlike there, a task stays queued until a worker starts it, so
 * {@link #pause} holds back a task whose worker hasn't started, and {@link #submitToHead} gets
 * ahead of it.
 *
 * @deprecated use {@link TaskQueue}, with {@link TaskQueue#execute} in place of {@link #submit}. A
 *     task with {@link TaskQueue.TaskPriority#CRITICAL} gets ahead of others as with {@link
 *     #submitToHead}, but critical tasks run in the order submitted. See {@code
 *     docs/releases/1.3.0.md}.
 */
@Deprecated(since = "1.3.0")
public class ExecutionQueue {

  private final TaskQueue taskQueue;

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

    taskQueue = new TaskQueue(executor, concurrencyLimit, Integer.MAX_VALUE, 1, false, fallback);
  }

  /**
   * Submit a {@link Runnable} to be executed.
   *
   * @param runnable the {@link Runnable} to be executed.
   */
  public void submit(Runnable runnable) {
    Objects.requireNonNull(runnable, "runnable");

    taskQueue.execute(runnable::run);
  }

  /**
   * Submit a {@link Runnable} to be executed at the head of the queue.
   *
   * @param runnable the {@link Runnable} to be executed.
   */
  public void submitToHead(Runnable runnable) {
    Objects.requireNonNull(runnable, "runnable");

    taskQueue.executeFirst(runnable::run);
  }

  /** Pause execution of queued {@link java.lang.Runnable}s. */
  public void pause() {
    taskQueue.pause();
  }

  /** Resume execution of queued {@link java.lang.Runnable}s. */
  public void resume() {
    taskQueue.resume();
  }
}
