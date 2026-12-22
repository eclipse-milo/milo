/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Queues {@link Task}s and runs them on an {@link Executor}, one at a time by default.
 *
 * <p>Tasks leave the queue by {@link TaskPriority}, and in the order they were submitted within a
 * priority. When {@code maxConcurrentTasks = 1} (the default) each task finishes before the next
 * one starts. With a higher limit tasks can overlap.
 *
 * <p>Tasks run in small batches, so that a busy queue shares its executor. The first task of a
 * batch leaves the queue when the batch is dispatched. From then on it counts in {@link
 * #getPending()} and no longer in {@link #getQueueSize()}, and it runs even if the queue is paused
 * or shut down, or gets a task of a higher priority, before the executor starts it.
 *
 * <p>A slow executor doesn't hold up other callers, because a batch is dispatched without the
 * queue's lock.
 *
 * <p>A direct executor can run a task before the submitting call returns. Tasks submitted from
 * inside a task still obey the concurrency limit. A task must never wait for work that needs its
 * own place in the queue.
 *
 * <p>If dispatch throws, the queue offers the batch to {@link RejectedExecutionFallback}. Only one
 * thread can start it, even if the executor both took the batch and threw. If neither takes it, a
 * worker dispatching its next batch can continue on its own thread. The queue never runs a batch on
 * a submitting thread as a fallback.
 *
 * <p>If a caller can't dispatch a batch, the queue retains its tasks for another worker or a later
 * call to {@link #execute}, {@link #submit} or {@link #resume}. Returning the first task to a queue
 * that filled during dispatch can temporarily put it over its size limit. Don't resubmit an
 * accepted task, even if dispatch threw. See {@link #shutdown} for tasks left at shutdown.
 */
public final class TaskQueue {

  /** Default concurrency limit, 1. Submitted tasks will be executed serially. */
  private static final int DEFAULT_MAX_CONCURRENT_TASKS = 1;

  /**
   * Default priority ratio, 5. Elevated priority tasks will be executed 5:1 against regular
   * priority tasks when the queues are saturated.
   */
  private static final int DEFAULT_PRIORITY_RATIO = 5;

  /** Default max queue size, effectively unlimited. */
  private static final int DEFAULT_MAX_QUEUE_SIZE = Integer.MAX_VALUE;

  private static final Logger LOGGER = LoggerFactory.getLogger(TaskQueue.class);

  private final Object queueLock = new Object();

  // Guarded by queueLock.
  private final PrioritizedTaskQueue taskQueue;
  private int pending = 0;
  private boolean paused = false;
  private boolean shutdown = false;
  private long submissionOrder;

  private final Executor executor;
  private final int maxConcurrentTasks;
  private final int maxQueueSize;
  private final BiConsumer<Runnable, Throwable> fallback;

  // Whether a worker takes its next task from the queue when it is dispatched, or only when it
  // starts. ExecutionQueue does the latter, so pause() and submitToHead() still count until then.
  private final boolean choosesOnDispatch;

  /**
   * Create a {@link TaskQueue} that executes {@link Task}s on the provided {@link Executor}.
   *
   * <p>All other parameters are default values.
   *
   * @param executor the {@link Executor} that {@link Task}s will use to execute.
   * @see #DEFAULT_MAX_CONCURRENT_TASKS
   * @see #DEFAULT_MAX_QUEUE_SIZE
   * @see #DEFAULT_PRIORITY_RATIO
   */
  public TaskQueue(Executor executor) {
    this(executor, DEFAULT_MAX_CONCURRENT_TASKS, DEFAULT_MAX_QUEUE_SIZE, DEFAULT_PRIORITY_RATIO);
  }

  /**
   * Create a {@link TaskQueue} that executes {@link Task}s on the provided {@link Executor}.
   *
   * @param executor the {@link Executor} that {@link Task}s will use to execute.
   * @param maxConcurrentTasks the number of concurrently executing tasks allowed. When 1, the
   *     default value, submitted Tasks are guaranteed to execute serially.
   * @param maxQueueSize the maximum number of Tasks that can be queued before backpressure is
   *     applied and {@link #execute(Task)} starts returning false.
   * @param priorityRatio ratio of {@link TaskPriority#ELEVATED} tasks to {@link
   *     TaskPriority#REGULAR} tasks that will be executed when elevated tasks are continually being
   *     dequeued.
   */
  public TaskQueue(Executor executor, int maxConcurrentTasks, int maxQueueSize, int priorityRatio) {
    this(
        executor,
        maxConcurrentTasks,
        maxQueueSize,
        priorityRatio,
        true,
        RejectedExecutionFallback::handOff);
  }

  /**
   * Create a queue for {@link ExecutionQueue}, or one whose fallback a test can make fail.
   *
   * @param choosesOnDispatch whether a worker takes its next task from the queue when it is
   *     dispatched, or only when it starts.
   * @param fallback takes each batch and each completion {@code executor} failed to accept, and
   *     what it threw.
   */
  TaskQueue(
      Executor executor,
      int maxConcurrentTasks,
      int maxQueueSize,
      int priorityRatio,
      boolean choosesOnDispatch,
      BiConsumer<Runnable, Throwable> fallback) {

    this.executor = executor;
    this.maxConcurrentTasks = maxConcurrentTasks;
    this.maxQueueSize = maxQueueSize;
    this.choosesOnDispatch = choosesOnDispatch;
    this.fallback = fallback;

    taskQueue = new PrioritizedTaskQueue(priorityRatio);
  }

  /**
   * Queue a {@link Task} to be executed.
   *
   * <p>After accepting the task, this call propagates a dispatch failure if neither the executor
   * nor the fallback can take a batch. That may be a later batch, after {@code task} already ran.
   * Don't submit it again. A refused call can also restart earlier work and still returns false.
   *
   * @param task the {@link Task} to be executed.
   * @return {@code true} if {@code task} was queued for execution, or {@code false} if it was not
   *     queued, either because this {@link TaskQueue} is shut down, or because backpressure is
   *     being applied because the configured max queue size would be exceeded.
   */
  public boolean execute(Task task) {
    return offer(Objects.requireNonNull(task), null, false);
  }

  /**
   * Queue a {@link Task} ahead of all others of its priority, so the one queued last runs first.
   *
   * @param task the {@link Task} to be executed.
   * @return {@code true} if {@code task} was queued, as for {@link #execute(Task)}.
   */
  boolean executeFirst(Task task) {
    return offer(task, null, true);
  }

  /**
   * Queue a {@link Task} to be executed, returning a {@link CompletionStage} that will complete
   * when the task has been executed.
   *
   * <p>The stage completes normally on success and exceptionally with the task's failure otherwise.
   * A dispatch failure after acceptance does not prevent this call from returning the stage.
   *
   * <p>The worker dispatches completion separately to the configured executor. If both the executor
   * and the fallback refuse it, the worker keeps the result across batches and retries dispatch
   * after giving up its place in the queue. A continuously busy worker can delay this retry
   * indefinitely. A later stage can complete before a retained one. The worker offers all its
   * retained results in execution order before completing any refused retries outside the queue
   * lock on the releasing thread. A synchronous dependent action can then block that thread and
   * delay other completions.
   *
   * <p>Avoid blocking dependencies within this queue. In particular, an executor that runs or waits
   * for a callback before returning from {@link Executor#execute} can hold up the worker itself. A
   * task that waits for an earlier stage can also prevent the worker from reaching its retry.
   *
   * @param task the {@link Task} to be executed.
   * @return a {@link CompletionStage} that will complete when {@code task} has been executed, or
   *     null if the task was not queued, either because this {@link TaskQueue} is shut down, or
   *     because backpressure is being applied because the configured max queue size would be
   *     exceeded.
   */
  public @Nullable CompletionStage<Unit> submit(Task task) {
    var callback = new CompletableFuture<Unit>();

    return offer(Objects.requireNonNull(task), new Completion(callback), false) ? callback : null;
  }

  /** Pause execution of queued {@link Task}s. */
  public void pause() {
    synchronized (queueLock) {
      paused = true;
    }
  }

  /**
   * Resume execution of queued {@link Task}s.
   *
   * <p>If no thread can take the next batch, this throws and the tasks stay queued, as described by
   * {@link TaskQueue}.
   */
  public void resume() {
    synchronized (queueLock) {
      paused = false;
    }
    offer(null, null, false);
  }

  /**
   * Shut down this executor, optionally awaiting completion of any currently-executing tasks.
   *
   * <p>A task must not await quiescence of the queue it runs on, because it would wait for itself.
   *
   * <p>Quiescence covers workers, including batches being dispatched. It does not wait for
   * completion of their stages. Use {@code shutdown(true)} to collect a task whose dispatch may
   * still fail. If dispatch fails after {@code shutdown(false)} returns, the task stays queued and
   * cannot run. Stages of tasks that never run remain incomplete.
   *
   * @param awaitQuiescence {@code true} if this method should block awaiting completion of any
   *     currently-executing tasks.
   * @return a List of {@link Task}s that were queued and will not be executed.
   * @throws InterruptedException if the current Thread is interrupted while waiting.
   */
  public List<Task> shutdown(boolean awaitQuiescence) throws InterruptedException {
    synchronized (queueLock) {
      if (shutdown) {
        return List.of();
      }

      shutdown = true;

      while (awaitQuiescence && pending > 0) {
        queueLock.wait();
      }

      return taskQueue.drain();
    }
  }

  public boolean isShutdown() {
    synchronized (queueLock) {
      return shutdown;
    }
  }

  /**
   * Get the current number of tasks waiting in the queue.
   *
   * <p>This count does not include tasks that are currently executing.
   *
   * @return the current number of tasks waiting in the queue.
   */
  public int getQueueSize() {
    synchronized (queueLock) {
      return taskQueue.size();
    }
  }

  /**
   * Get the current number of tasks that are pending execution.
   *
   * <p>Pending tasks have been dequeued and submitted to the executor but have not yet completed.
   *
   * @return the current number of tasks pending execution.
   */
  public int getPending() {
    synchronized (queueLock) {
      return pending;
    }
  }

  /**
   * Queue {@code task} if there is room for it, and dispatch a worker if one is free.
   *
   * @param task the task to queue, or null to only dispatch a worker for the tasks already queued.
   * @param completion the result to deliver for a submitted task.
   * @param first whether {@code task} goes ahead of the others of its priority.
   * @return {@code true} if {@code task} was queued.
   */
  private boolean offer(@Nullable Task task, @Nullable Completion completion, boolean first) {
    // getPriority() is application code. Skip it when refusing a task, call it outside the lock,
    // and check again in case the call itself filled or shut down the queue.
    boolean eligible;
    synchronized (queueLock) {
      eligible = task != null && !shutdown && taskQueue.size() < maxQueueSize;
    }
    QueuedTask candidate = eligible ? new QueuedTask(task, completion) : null;

    boolean queued;
    Worker worker;
    synchronized (queueLock) {
      queued = candidate != null && !shutdown && taskQueue.size() < maxQueueSize;
      if (queued) {
        if (completion != null) {
          completion.order = submissionOrder++;
        }
        taskQueue.add(candidate, first);
      }

      // Go on even if the queue refused the task. A failed dispatch can leave a full queue without
      // a worker, and then no call would ever queue a task and start one.
      if (pending >= maxConcurrentTasks || paused || shutdown || taskQueue.isEmpty()) {
        return queued;
      }

      worker = new Worker();
      worker.next = choosesOnDispatch ? taskQueue.poll() : null;
      // Reserve the worker before dispatch, including when the executor runs it inline.
      pending++;
    }

    boolean released;
    try {
      released = worker.dispatch();
    } catch (Throwable t) {
      // No thread took the worker, and this one must not run it. Give the reservation back, so a
      // later call can reserve a worker for the tasks still queued. Returning the task calls no
      // method either, for the reason given in dispatch().
      synchronized (queueLock) {
        if (worker.next != null) {
          worker.next.following = taskQueue.returned;
          taskQueue.returned = worker.next;
          worker.next = null;
        }
        pending--;
        if (shutdown) {
          queueLock.notifyAll();
        }
      }

      worker.deliverRemaining();

      if (task == null || (queued && completion == null)) {
        throw t;
      }

      // The caller needs what this returns: that its task was refused, or the callback that tells
      // it when the task has run.
      warn("No thread could take the next batch. Its tasks stay queued.", t);
      return queued;
    }

    if (released) {
      worker.deliverRemaining();
    }

    return queued;
  }

  /**
   * Hand {@code work} to the executor, or to the fallback if the executor fails to accept it. Both
   * can start it, and either can start it and still throw, so {@code work} has to run only once.
   */
  private void handOver(Runnable work) {
    try {
      executor.execute(work);
    } catch (Throwable t) {
      // Not only a rejection: a thread pool that can't start a thread throws an Error.
      fallback.accept(work, t);
    }
  }

  /** Log a failure that must not end the worker, even if logging it fails, as on a full heap. */
  private static void warn(String message, Throwable failure) {
    try {
      LOGGER.warn(message, failure);
    } catch (Throwable ignored) {
      // The queued tasks still have to run.
    }
  }

  /**
   * @return a new {@link Builder} instance.
   */
  public static Builder newBuilder() {
    return new Builder();
  }

  /**
   * One reserved worker. It runs queued tasks in small batches, each one a {@link Turn} handed to
   * the executor, or to a fallback thread when the executor fails to accept it. A batch runs on the
   * thread that starts its turn, and a worker has one turn at a time.
   *
   * <p>The reservation is what {@link #pending} counts. It belongs to one thread at a time: the one
   * dispatching a turn, then the one that starts it. Whichever has it when the worker stops gives
   * it back.
   */
  private final class Worker {

    // Guarded by queueLock. A turn can start and finish its batch before the dispatch that handed
    // it over returns: inline, when the executor runs it on the dispatching thread, or early, on
    // another thread. Such a turn leaves the next dispatch to that call instead of dispatching from
    // inside it, so a direct executor doesn't recurse once per batch. The dispatching thread runs
    // a batch only when the executor runs that turn inline; otherwise it only hands turns over.
    private @Nullable Thread dispatcher;
    private boolean dispatchAgain;

    // Guarded by queueLock. The task the next batch starts with, which has already left the queue,
    // or null if that batch chooses its first task when it starts.
    private @Nullable QueuedTask next;

    // Owned by the reservation across every handoff. Only the thread that sees this worker
    // release its reservation may retry these completions.
    private @Nullable Completion firstUndelivered;
    private @Nullable Completion lastUndelivered;

    /**
     * Hand the next turn to the executor, and again for each turn that finishes meanwhile.
     *
     * <p>Once this returns, the reservation belongs to a turn, or has been given back. If this
     * throws, no thread took the last turn, none can start it any more, and the reservation is
     * still the caller's.
     *
     * @return true if the worker released its reservation during dispatch and left its completions
     *     to this thread.
     */
    boolean dispatch() {
      while (true) {
        var turn = new Turn();
        synchronized (queueLock) {
          dispatcher = Thread.currentThread();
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
              dispatcher = null;
              throw t;
            }
          }
        }

        synchronized (queueLock) {
          dispatcher = null;
          if (!dispatchAgain) {
            return turn.deliverOnReturn;
          }
        }
      }
    }

    /** Retry after release. Only the completion of a task that already ran can run inline here. */
    void deliverRemaining() {
      Completion inline = null;

      // A single-thread executor can recover and accept every retry. Give it the same order
      // it would have seen if dispatch had succeeded the first time.
      while (firstUndelivered != null) {
        Completion completion = firstUndelivered;
        firstUndelivered = completion.following;
        completion.following = null;
        try {
          handOver(completion::complete);
        } catch (Throwable t) {
          // Inline callbacks can block this thread. Offer the rest before running any of them.
          // A callback may need a later submission that ran first by priority.
          Completion previous = null;
          Completion current = inline;
          while (current != null && current.order > completion.order) {
            previous = current;
            current = current.following;
          }
          completion.following = current;
          if (previous == null) {
            inline = completion;
          } else {
            previous.following = completion;
          }
        }
      }
      lastUndelivered = null;

      while (inline != null) {
        Completion completion = inline;
        inline = completion.following;
        completion.following = null;
        completion.complete();
      }
    }

    /** One batch of this worker. It runs once, however many times it is invoked. */
    private final class Turn implements Runnable {

      // Guarded by queueLock. An executor can run a turn and then report that it failed to accept
      // it, and the turn goes to a fallback thread too. The first thread to start the turn claims
      // it. When none did, the dispatching thread claims it, and a copy the executor kept does
      // nothing later.
      private boolean claimed;

      // Only the dispatching thread uses this. Let an inline dispatch unwind before retrying
      // completions, even if the executor left too little stack to finish the turn normally.
      private boolean deliverOnReturn;

      @Override
      public void run() {
        boolean inline;
        synchronized (queueLock) {
          if (claimed) {
            return;
          }
          inline = dispatcher == Thread.currentThread();
          claimed = true;
        }

        boolean finished = false;
        try {
          finished = runBatches();
        } catch (Throwable t) {
          // Not from a task, those are caught. An executor that runs the turn inline can leave too
          // little stack for the code between tasks. The turn still has the reservation then, and
          // gives it back as offer() does.
          synchronized (queueLock) {
            if (next != null) {
              next.following = taskQueue.returned;
              taskQueue.returned = next;
              next = null;
            }
            pending--;
            if (shutdown) {
              queueLock.notifyAll();
            }
          }
          finished = true;
          throw t;
        } finally {
          if (finished) {
            if (inline) {
              deliverOnReturn = true;
            } else {
              deliverRemaining();
            }
          }
        }
      }

      /** Return true only on release. A handoff leaves the reservation with the next turn. */
      private boolean runBatches() {
        while (runBatch()) {
          synchronized (queueLock) {
            if (dispatcher != null) {
              dispatchAgain = true;
              return false;
            }
          }

          try {
            return dispatch();
          } catch (Throwable t) {
            // This thread was given to the worker, so unlike a submitting thread it can go on.
            warn("No other thread could take the next batch. Running it on this one.", t);
          }
        }
        return true;
      }

      /** Run up to two tasks, returning whether the worker still has its reservation. */
      private boolean runBatch() {
        for (int i = 0; i < 2; i++) {
          QueuedTask queued;
          synchronized (queueLock) {
            if (next != null) {
              queued = next;
              next = null;
            } else if (releaseIfIdle()) {
              return false;
            } else {
              queued = taskQueue.poll();
            }
          }

          Throwable failure = null;
          try {
            queued.task.execute();
          } catch (Throwable t) {
            failure = t;
          }

          Completion completion = queued.completion;
          if (completion != null) {
            completion.failure = failure;
            try {
              handOver(completion);
            } catch (Throwable t) {
              // An executor may keep a copy even after throwing. Disarm that copy before the
              // next task runs. Even a method call here can fail after a stack overflow.
              completion.deferred = true;

              if (lastUndelivered == null) {
                firstUndelivered = completion;
              } else {
                lastUndelivered.following = completion;
              }
              lastUndelivered = completion;
            }
          }

          if (failure != null) {
            warn("Uncaught Throwable during Task execution.", failure);
          }
        }

        synchronized (queueLock) {
          if (releaseIfIdle()) {
            return false;
          }
          next = choosesOnDispatch ? taskQueue.poll() : null;
        }
        return true;
      }

      /** Give the reservation back if there is no task to go on with, returning whether it did. */
      private boolean releaseIfIdle() {
        if (!paused && !shutdown && !taskQueue.isEmpty()) {
          return false;
        }

        // Notify first. If that fails, the reservation is still this turn's to give back.
        if (shutdown) {
          queueLock.notifyAll();
        }
        pending--;
        return true;
      }
    }
  }

  private static final class QueuedTask {

    private final Task task;
    private final TaskPriority priority;
    private final @Nullable Completion completion;

    // Links the tasks in PrioritizedTaskQueue.returned.
    private @Nullable QueuedTask following;

    private QueuedTask(Task task, @Nullable Completion completion) {
      this.task = task;
      this.priority = task.getPriority();
      this.completion = completion;
    }
  }

  /** Completes the callback of a submitted task. Running it again has no effect. */
  private static final class Completion implements Runnable {

    private final CompletableFuture<Unit> callback;

    // What the task failed with. Set before this is handed to another thread.
    private @Nullable Throwable failure;

    // A failed dispatch invalidates copies the executor might still run.
    private volatile boolean deferred;

    // The worker links retained results in execution order. Only refused retries need
    // submission order, since the releasing thread runs those callbacks itself.
    private long order;
    private @Nullable Completion following;

    private Completion(CompletableFuture<Unit> callback) {
      this.callback = callback;
    }

    @Override
    public void run() {
      if (!deferred) {
        complete();
      }
    }

    private void complete() {
      if (failure == null) {
        callback.complete(Unit.VALUE);
      } else {
        callback.completeExceptionally(failure);
      }
    }
  }

  public interface Task {

    /** Execute this {@link Task}. */
    void execute();

    /**
     * Get the {@link TaskPriority} assigned to this {@link Task}.
     *
     * @return the {@link TaskPriority} assigned to this {@link Task}.
     */
    default TaskPriority getPriority() {
      return TaskPriority.REGULAR;
    }
  }

  public enum TaskPriority {

    /** The default priority for a task. No special treatment. */
    REGULAR,

    /**
     * Elevated priority for a task. When present in the queue, elevated requests are favored for
     * execution over regular priority tasks, using the configured priority ratio to prevent
     * "starving" the regular priority tasks.
     */
    ELEVATED,

    /**
     * Critical priority for a task. When present in the queue, always executed ahead of elevated or
     * regular priority tasks. No limit or ratio to prevent "starving" lower priority tasks.
     */
    CRITICAL
  }

  public static final class Builder {

    private Executor executor;
    private int maxConcurrentTasks = DEFAULT_MAX_CONCURRENT_TASKS;
    private int maxQueueSize = DEFAULT_MAX_QUEUE_SIZE;
    private int priorityRatio = DEFAULT_PRIORITY_RATIO;

    public Builder setExecutor(Executor executor) {
      this.executor = executor;
      return this;
    }

    public Builder setMaxConcurrentTasks(int maxConcurrentTasks) {
      this.maxConcurrentTasks = maxConcurrentTasks;
      return this;
    }

    public Builder setMaxQueueSize(int maxQueueSize) {
      this.maxQueueSize = maxQueueSize;
      return this;
    }

    public Builder setPriorityRatio(int priorityRatio) {
      this.priorityRatio = priorityRatio;
      return this;
    }

    /**
     * Build a {@link TaskQueue} using the parameters configured on this {@link Builder}.
     *
     * <p>At a minimum, the {@code executor} parameter must be set. See {@link
     * #setExecutor(Executor)}.
     *
     * @return a new {@link TaskQueue} built using the parameters configured on this {@link
     *     Builder}.
     */
    public TaskQueue build() {
      if (executor == null) {
        throw new NullPointerException("executor must be non-null");
      }
      maxConcurrentTasks = Math.max(1, maxConcurrentTasks);
      maxQueueSize = Math.max(1, maxQueueSize);
      priorityRatio = Math.max(1, priorityRatio);

      return new TaskQueue(executor, maxConcurrentTasks, maxQueueSize, priorityRatio);
    }
  }

  private static final class PrioritizedTaskQueue {

    private final ArrayDeque<QueuedTask> regular = new ArrayDeque<>();
    private final ArrayDeque<QueuedTask> elevated = new ArrayDeque<>();
    private final ArrayDeque<QueuedTask> critical = new ArrayDeque<>();

    // The tasks that were polled for a worker no thread took, newest first. They have had their
    // choice by priority, so they leave the queue first. A linked list, because returning a task
    // must neither call a method nor allocate: it follows a StackOverflowError or an
    // OutOfMemoryError.
    private @Nullable QueuedTask returned;

    private int consecutiveElevatedExecutions = 0;
    private final int priorityRatio;

    private PrioritizedTaskQueue(int priorityRatio) {
      this.priorityRatio = priorityRatio;
    }

    void add(QueuedTask task, boolean first) {
      ArrayDeque<QueuedTask> queue =
          switch (task.priority) {
            case REGULAR -> regular;
            case ELEVATED -> elevated;
            case CRITICAL -> critical;
          };

      if (first) {
        queue.addFirst(task);
      } else {
        queue.addLast(task);
      }
    }

    boolean isEmpty() {
      return returned == null && regular.isEmpty() && elevated.isEmpty() && critical.isEmpty();
    }

    QueuedTask poll() {
      if (returned != null) {
        QueuedTask task = returned;
        returned = task.following;
        return task;
      } else if (!critical.isEmpty()) {
        return critical.poll();
      } else if (consecutiveElevatedExecutions >= priorityRatio) {
        if (!regular.isEmpty()) {
          consecutiveElevatedExecutions = 0;
          return regular.poll();
        } else if (!elevated.isEmpty()) {
          consecutiveElevatedExecutions++;
          return elevated.poll();
        } else {
          return null;
        }
      } else {
        if (!elevated.isEmpty()) {
          consecutiveElevatedExecutions++;
          return elevated.poll();
        } else if (!regular.isEmpty()) {
          consecutiveElevatedExecutions = 0;
          return regular.poll();
        } else {
          return null;
        }
      }
    }

    /** Remove every task, in the order returned, critical, elevated, regular. */
    List<Task> drain() {
      var tasks = new ArrayList<Task>();
      for (QueuedTask t = returned; t != null; t = t.following) {
        tasks.add(t.task);
      }
      returned = null;

      for (var queue : List.of(critical, elevated, regular)) {
        queue.forEach(t -> tasks.add(t.task));
        queue.clear();
      }
      return tasks;
    }

    int size() {
      int size = critical.size() + elevated.size() + regular.size();
      for (QueuedTask t = returned; t != null; t = t.following) {
        size++;
      }
      return size;
    }
  }
}
