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

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TaskQueueTest {

  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final ArrayList<TriggeredTestTask> heldTasks = new ArrayList<>();
  private final ConcurrentLinkedQueue<Throwable> workerFailures = new ConcurrentLinkedQueue<>();

  @AfterEach
  void terminateWorkers() throws InterruptedException {
    heldTasks.forEach(TriggeredTestTask::trigger);
    executor.shutdown();
    try {
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "workers must terminate");
    } finally {
      executor.shutdownNow();
      assertTrue(
          executor.awaitTermination(5, TimeUnit.SECONDS), "interrupted workers must terminate");
    }
    assertTrue(workerFailures.isEmpty(), () -> "background task failed: " + workerFailures);
  }

  @Test
  void serialTaskExecution() {
    var taskExecutor =
        TaskQueue.newBuilder().setExecutor(executor).setMaxConcurrentTasks(1).build();

    var heldTask = new TriggeredTestTask();
    taskExecutor.execute(heldTask);
    heldTask.awaitEntered();
    var task = new TestTask();
    var completion = taskExecutor.submit(task);
    assertNotNull(completion);
    try {
      assertThrows(
          TimeoutException.class,
          () -> completion.toCompletableFuture().get(40, TimeUnit.MILLISECONDS));
    } finally {
      heldTask.trigger();
    }
    assertDoesNotThrow(() -> completion.toCompletableFuture().get(5, TimeUnit.SECONDS));
  }

  @Test
  void concurrentTaskExecution() {
    var taskExecutor =
        TaskQueue.newBuilder().setExecutor(executor).setMaxConcurrentTasks(2).build();

    var heldTask = new TriggeredTestTask();
    var heldCompletion = taskExecutor.submit(heldTask);
    assertNotNull(heldCompletion);
    heldTask.awaitEntered();

    // these task should still execute because concurrency > 1
    var tasks = new ArrayList<TestTask>();
    for (int i = 0; i < 10; i++) {
      tasks.add(new TestTask());
    }

    tasks.forEach(taskExecutor::execute);
    tasks.forEach(TestTask::awaitExecution);
    assertFalse(heldCompletion.toCompletableFuture().isDone());
    heldTask.trigger();
    assertDoesNotThrow(() -> heldCompletion.toCompletableFuture().get(5, TimeUnit.SECONDS));
  }

  @Test
  void priorityRatio() {
    var taskExecutor =
        TaskQueue.newBuilder()
            .setExecutor(executor)
            .setMaxConcurrentTasks(1)
            .setPriorityRatio(3)
            .build();

    taskExecutor.pause();

    var regularTasks = new ArrayList<TestTask>();
    for (int i = 0; i < 2; i++) {
      var task = new TestTask();
      taskExecutor.execute(task);
      regularTasks.add(task);
    }

    var elevatedTasks = new ArrayList<TestTask>();
    for (int i = 0; i < 6; i++) {
      var task =
          new TestTask() {
            @Override
            public TaskQueue.TaskPriority getPriority() {
              return TaskQueue.TaskPriority.ELEVATED;
            }
          };
      elevatedTasks.add(task);
      taskExecutor.execute(task);
    }

    taskExecutor.resume();

    regularTasks.forEach(TestTask::awaitExecution);
    elevatedTasks.forEach(TestTask::awaitExecution);

    // ratio 3:1 elevated to regular, in order submitted
    assertEquals(0, elevatedTasks.get(0).seq);
    assertEquals(1, elevatedTasks.get(1).seq);
    assertEquals(2, elevatedTasks.get(2).seq);
    assertEquals(4, elevatedTasks.get(3).seq);
    assertEquals(5, elevatedTasks.get(4).seq);
    assertEquals(6, elevatedTasks.get(5).seq);

    assertEquals(3, regularTasks.get(0).seq);
    assertEquals(7, regularTasks.get(1).seq);
  }

  @Test
  void criticalRequests() {
    var taskExecutor =
        TaskQueue.newBuilder()
            .setExecutor(executor)
            .setMaxConcurrentTasks(1)
            .setPriorityRatio(3)
            .build();
    taskExecutor.pause();

    var regularTasks = new ArrayList<TestTask>();
    for (int i = 0; i < 10; i++) {
      var task = new TestTask();
      taskExecutor.execute(task);
      regularTasks.add(task);
    }

    var criticalTasks = new ArrayList<TestTask>();
    for (int i = 0; i < 100; i++) {
      var task =
          new TestTask() {
            @Override
            public TaskQueue.TaskPriority getPriority() {
              return TaskQueue.TaskPriority.CRITICAL;
            }
          };
      criticalTasks.add(task);
      taskExecutor.execute(task);
    }

    taskExecutor.resume();

    for (int i = 0; i < criticalTasks.size(); i++) {
      TestTask task = criticalTasks.get(i);
      task.awaitExecution();
      assertEquals(i, task.seq);
    }

    for (int i = 0; i < regularTasks.size(); i++) {
      TestTask task = regularTasks.get(i);
      task.awaitExecution();
      assertEquals(criticalTasks.size() + i, task.seq);
    }
  }

  @Test
  void queueSize() {
    var taskExecutor = TaskQueue.newBuilder().setExecutor(executor).setMaxQueueSize(3).build();

    taskExecutor.pause();

    var tasks = new ArrayList<TestTask>();
    for (int i = 0; i < 3; i++) {
      var task = new TestTask();
      tasks.add(task);
      assertTrue(taskExecutor.execute(task));
    }

    assertFalse(taskExecutor.execute(new TestTask()));

    taskExecutor.resume();
    tasks.forEach(TestTask::awaitExecution);

    assertTrue(taskExecutor.execute(new TestTask()));
  }

  @Test
  void shutdown() throws InterruptedException {
    var taskExecutor = new TaskQueue(executor);

    var triggeredTask = new TriggeredTestTask();

    taskExecutor.execute(triggeredTask);
    triggeredTask.awaitEntered();
    taskExecutor.execute(new TestTask());

    // 1 task not executed, stuck behind still-executing but un-triggered task
    assertEquals(1, taskExecutor.shutdown(false).size());

    // execute outstanding task
    triggeredTask.trigger();
    triggeredTask.awaitExecution();
    assertEquals(0, triggeredTask.seq);
  }

  @Test
  void shutdownQuiescence() throws InterruptedException {
    var taskExecutor = new TaskQueue(executor);

    var triggeredTask = new TriggeredTestTask();

    taskExecutor.execute(triggeredTask);

    triggeredTask.awaitEntered();
    var shutdownEntered = new CountDownLatch(1);
    var shutdown =
        executor.submit(() -> {
          shutdownEntered.countDown();
          return taskExecutor.shutdown(true);
        });
    await(shutdownEntered);
    try {
      assertThrows(
          TimeoutException.class,
          () -> shutdown.get(40, TimeUnit.MILLISECONDS),
          "shutdown must wait while a task is held");
    } finally {
      triggeredTask.trigger();
    }
    assertTrue(assertDoesNotThrow(() -> shutdown.get(5, TimeUnit.SECONDS)).isEmpty());
    triggeredTask.awaitExecution();
  }

  @Test
  void executionCallback() throws Exception {
    var taskExecutor = new TaskQueue(executor);

    {
      var task = new TestTask();
      CompletionStage<Unit> callback = taskExecutor.submit(task);
      assertNotNull(callback);
      task.awaitExecution();
      callback.toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertTrue(callback.toCompletableFuture().isDone());
    }

    {
      var task = new TriggeredTestTask();
      CompletionStage<Unit> callback = taskExecutor.submit(task);
      assertNotNull(callback);
      assertFalse(callback.toCompletableFuture().isDone());
      task.trigger();
      task.awaitExecution();
      callback.toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertTrue(callback.toCompletableFuture().isDone());
    }
  }

  @Test
  void callbackCompletesExceptionallyWhenTaskThrows() throws Exception {
    var taskExecutor = new TaskQueue(executor);

    var task =
        new TestTask() {
          @Override
          public void execute() {
            throw new RuntimeException("Task execution failed");
          }
        };

    CompletionStage<Unit> callback = taskExecutor.submit(task);
    assertNotNull(callback);

    // Expected: callback completes exceptionally when the task throws
    assertThrows(
        ExecutionException.class,
        () -> callback.toCompletableFuture().get(5, TimeUnit.SECONDS),
        "Callback should complete exceptionally when task throws");
  }

  @Test
  void callbackCompletesWhenSchedulingCallbackFails() throws Exception {
    // Executor that runs the first task submission normally but throws on later executions
    Executor flakyExecutor =
        new Executor() {
          final AtomicInteger calls = new AtomicInteger();

          @Override
          public void execute(@NonNull Runnable command) {
            if (calls.getAndIncrement() == 0) {
              // Schedule the TaskQueue's first task execution on the real executor
              executor.execute(command);
            } else {
              // Simulate executor failing to schedule the callback completion runnable
              throw new RejectedExecutionException("simulated execution rejection");
            }
          }
        };

    var taskExecutor = TaskQueue.newBuilder().setExecutor(flakyExecutor).build();

    var task = new TestTask();
    var callback = taskExecutor.submit(task);
    assertNotNull(callback);

    // Ensure the task itself executed successfully
    task.awaitExecution();

    // Expected: even if scheduling the callback completion throws, the callback should be
    // completed.
    assertDoesNotThrow(
        () -> callback.toCompletableFuture().get(5, TimeUnit.SECONDS),
        "Callback should complete even when scheduling the completion throws");
  }

  // TaskQueue used to report a task queued and then drop it when the executor rejected it, so a
  // PublishResponse handed to a full executor was never processed. A rejected task must still run,
  // in its turn, on one of Milo's fallback threads.
  @Test
  void rejectedTasksRunInOrderOnFallbackThread() throws Exception {
    var taskQueue =
        new TaskQueue(command -> {
          throw new RejectedExecutionException("saturated");
        });

    var completed = new CopyOnWriteArrayList<Integer>();
    for (int i = 0; i < 5; i++) {
      int n = i;
      assertTrue(taskQueue.execute(() -> completed.add(n)));
    }

    var lastThread = new CompletableFuture<String>();
    assertTrue(taskQueue.execute(() -> lastThread.complete(Thread.currentThread().getName())));

    String name = lastThread.get(5, TimeUnit.SECONDS);
    assertTrue(name.startsWith("milo-rejected-execution-fallback-"), "ran on " + name);
    assertEquals(List.of(0, 1, 2, 3, 4), completed);
  }

  // A thread pool that can't start a thread throws an OutOfMemoryError, not a rejection. TaskQueue
  // used to lose the task it was dispatching then, or to keep that task's place among the running
  // ones, and never run another. This throws a plain Error, because JUnit aborts the whole run when
  // an OutOfMemoryError reaches it.
  @ParameterizedTest
  @ValueSource(ints = {0, 1})
  void executorErrorDoesNotStopTheQueue(int failingDispatch) throws Exception {
    var dispatches = new AtomicInteger();
    var taskQueue =
        new TaskQueue(command -> {
          if (dispatches.getAndIncrement() == failingDispatch) {
            throw new Error("unable to create native thread");
          }
          executor.execute(command);
        });

    // Hold the first task, so the dispatches after it are a worker's and not a caller's.
    var heldTask = new TriggeredTestTask();
    var completed = new CopyOnWriteArrayList<Integer>();
    assertTrue(taskQueue.execute(heldTask));
    for (int i = 1; i < 6; i++) {
      int n = i;
      assertTrue(taskQueue.execute(() -> completed.add(n)));
    }
    heldTask.trigger();
    drain(taskQueue);

    assertEquals(0, heldTask.seq);
    assertEquals(List.of(1, 2, 3, 4, 5), completed);
    assertTrue(taskQueue.shutdown(true).isEmpty());
    assertEquals(0, taskQueue.getPending());
  }

  // Dispatch used to run under the queue's lock, so an executor that was slow to accept a task held
  // up every caller. The task being dispatched has left the queue: it takes no capacity, and
  // neither a later critical task nor pause() may get ahead of it.
  @Test
  void taskBeingDispatchedIsNoLongerQueued() throws Exception {
    var dispatchEntered = new CountDownLatch(1);
    var releaseDispatch = new CountDownLatch(1);
    var taskQueue =
        TaskQueue.newBuilder()
            .setExecutor(command -> {
              dispatchEntered.countDown();
              await(releaseDispatch);
              executor.execute(command);
            })
            .setMaxQueueSize(1)
            .build();

    var completed = new CopyOnWriteArrayList<String>();
    var submitter = executor.submit(() -> taskQueue.execute(() -> completed.add("dispatched")));
    try {
      await(dispatchEntered);

      var whileDispatching =
          executor.submit(() -> {
            assertEquals(1, taskQueue.getPending());
            assertEquals(0, taskQueue.getQueueSize());
            assertTrue(taskQueue.execute(critical(() -> completed.add("critical"))));
            assertFalse(taskQueue.execute(() -> completed.add("refused")));
            taskQueue.pause();
          });
      whileDispatching.get(5, TimeUnit.SECONDS);
    } finally {
      releaseDispatch.countDown();
    }
    assertTrue(submitter.get(5, TimeUnit.SECONDS));

    assertEquals(1, taskQueue.shutdown(true).size(), "the critical task is still queued");
    assertEquals(List.of("dispatched"), completed);
  }

  // A worker takes its next task and keeps its place while its next batch waits for the executor.
  // Otherwise that task would still count against the queue's size, and new workers would start
  // beyond the limit.
  @Test
  void waitingBatchKeepsItsTaskAndItsPlace() {
    var batches = new ArrayDeque<Runnable>();
    var taskQueue =
        TaskQueue.newBuilder().setExecutor(batches::add).setMaxConcurrentTasks(2).build();

    var completed = new ArrayList<Integer>();
    for (int i = 1; i <= 5; i++) {
      int number = i;
      taskQueue.execute(() -> completed.add(number));
    }
    assertEquals(2, batches.size());
    assertEquals(3, taskQueue.getQueueSize());

    batches.remove().run();
    assertEquals(List.of(1, 3), completed);
    assertEquals(2, batches.size());
    assertEquals(2, taskQueue.getPending());
    assertEquals(1, taskQueue.getQueueSize(), "task 4 waits with its batch, task 5 in the queue");

    taskQueue.pause();
    while (!batches.isEmpty()) {
      batches.remove().run();
    }
    assertEquals(List.of(1, 3, 2, 4), completed);
    assertEquals(1, taskQueue.getQueueSize());
  }

  // When a fallback thread can't start either, execute() throws and the task stays queued. It has
  // had its choice by priority, so it keeps its turn when a later call starts a worker.
  @Test
  void taskNoThreadTookKeepsItsTurn() throws Exception {
    var failing = new AtomicBoolean(true);
    var taskQueue = failingQueue(failing, Integer.MAX_VALUE);

    var completed = new CopyOnWriteArrayList<String>();
    assertThrows(Error.class, () -> taskQueue.execute(() -> completed.add("first")));
    assertEquals(1, taskQueue.getQueueSize());
    assertEquals(0, taskQueue.getPending());
    assertThrows(Error.class, () -> taskQueue.execute(() -> completed.add("second")));

    failing.set(false);
    assertTrue(taskQueue.execute(critical(() -> completed.add("critical"))));
    drain(taskQueue);

    assertEquals(List.of("first", "critical", "second"), completed);
  }

  // A failed dispatch can leave a full queue without a worker. The queue refuses every task then,
  // so a refused call has to start the worker, or none ever would.
  @Test
  void fullQueueGetsAWorkerAgainAfterAFailedDispatch() throws Exception {
    var failing = new AtomicBoolean(true);
    var taskQueue = failingQueue(failing, 1);

    var completed = new CopyOnWriteArrayList<Integer>();
    var firstRan = new CountDownLatch(1);
    assertThrows(
        Error.class,
        () ->
            taskQueue.execute(() -> {
              completed.add(1);
              firstRan.countDown();
            }));
    assertFalse(taskQueue.execute(() -> completed.add(2)), "refused, and no thread to make room");

    failing.set(false);
    assertFalse(taskQueue.execute(() -> completed.add(3)), "refused, but makes room");
    await(firstRan);
    drain(taskQueue);

    assertEquals(List.of(1), completed);
  }

  // shutdown(true) must wait for a task that is being dispatched, and has to return it if no thread
  // takes it, or nobody would learn that it never ran.
  @Test
  void shutdownReturnsTaskThatFailsToDispatch() throws Exception {
    var dispatchEntered = new CountDownLatch(1);
    var releaseDispatch = new CountDownLatch(1);
    var taskQueue =
        new TaskQueue(
            command -> {
              dispatchEntered.countDown();
              await(releaseDispatch);
              throw new Error("unable to create native thread");
            },
            1,
            Integer.MAX_VALUE,
            5,
            true,
            TaskQueueTest::failToHandOff);

    var task = new TestTask();
    var submitter = executor.submit(() -> taskQueue.execute(task));
    Future<List<TaskQueue.Task>> shutdown;
    try {
      await(dispatchEntered);
      shutdown = executor.submit(() -> taskQueue.shutdown(true));
      assertThrows(TimeoutException.class, () -> shutdown.get(40, TimeUnit.MILLISECONDS));
    } finally {
      releaseDispatch.countDown();
    }

    assertThrows(ExecutionException.class, () -> submitter.get(5, TimeUnit.SECONDS));
    assertEquals(List.of(task), shutdown.get(5, TimeUnit.SECONDS));
  }

  // When no other thread can take a completion, it has to run on the worker's own. A callback can
  // wait for a later task of the same queue, as a blocking service call in a client callback does,
  // so the worker must have given up its place first.
  @Test
  void callbackNoThreadTookCanWaitForALaterTask() throws Exception {
    var failing = new AtomicBoolean();
    var taskQueue = failingQueue(failing, Integer.MAX_VALUE);

    var heldTask = new TriggeredTestTask();
    var callback =
        taskQueue.submit(() -> {
          heldTask.execute();
          failing.set(true);
        });
    assertNotNull(callback);

    var outcome =
        callback.thenRun(() -> {
          failing.set(false);
          var laterTask = new TestTask();
          assertTrue(taskQueue.execute(laterTask));
          laterTask.awaitExecution();
        });
    heldTask.trigger();

    outcome.toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  // An executor can wait for the worker it starts, and then the worker leaves its next batch to
  // the waiting thread. A callback that no other thread took must not run on the worker's thread
  // at that point: this one waits for a task of the batch that only the waiting thread can
  // dispatch.
  @Test
  void callbackNoThreadTookCanWaitForTheNextBatch() throws Exception {
    var failing = new AtomicBoolean();
    var taskQueue =
        new TaskQueue(
            command -> {
              if (failing.get()) {
                throw new Error("unable to create native thread");
              }
              try {
                executor.submit(command).get(10, TimeUnit.SECONDS);
              } catch (Exception e) {
                throw new AssertionError(e);
              }
            },
            1,
            Integer.MAX_VALUE,
            5,
            true,
            TaskQueueTest::failToHandOff);

    taskQueue.pause();
    var callback = taskQueue.submit(() -> failing.set(true));
    assertNotNull(callback);
    var secondTask = new TestTask();
    var thirdTask = new TestTask();
    taskQueue.execute(() -> {
      secondTask.execute();
      failing.set(false);
    });
    taskQueue.execute(thirdTask);
    var outcome = callback.thenRun(thirdTask::awaitExecution).toCompletableFuture();

    taskQueue.resume();
    secondTask.awaitExecution();
    outcome.get(5, TimeUnit.SECONDS);
  }

  // On a single-thread executor the next batch can't start until the first returns. Even a copy
  // of the rejected completion retained by the executor must wait for the worker to finish.
  @Test
  void handingOffABatchDoesNotReleaseTheWorker() {
    var work = new ArrayDeque<Runnable>();
    var calls = new AtomicInteger();
    var taskQueue =
        new TaskQueue(
            command -> {
              work.add(command);
              if (calls.incrementAndGet() == 2) {
                throw new Error("queued before thread creation failed");
              }
            },
            1,
            10,
            5,
            true,
            TaskQueueTest::failToHandOff);

    var first = taskQueue.submit(new TestTask()).toCompletableFuture();
    taskQueue.execute(new TestTask());
    var third = new TestTask();
    taskQueue.execute(third);

    work.remove().run(); // First batch.
    work.remove().run(); // Copy retained by the executor.
    assertFalse(first.isDone());
    assertEquals(1, taskQueue.getPending());
    assertEquals(1, work.size());

    work.remove().run();
    assertEquals(2, third.seq);
    assertEquals(0, taskQueue.getPending());
    assertFalse(first.isDone(), "the executor recovered and took the retry");
    work.remove().run();
    assertTrue(first.isDone());
  }

  // A callback that waits for an earlier stage can block the executor's only thread. Retry
  // in execution order and offer both completions before running a refused retry inline.
  @ParameterizedTest
  @ValueSource(ints = {2, 3})
  void retryOffersAllResultsBeforeRunningAnyInline(int refusals) {
    var work = new ArrayDeque<Runnable>();
    var calls = new AtomicInteger();
    var taskQueue =
        new TaskQueue(
            command -> {
              int call = calls.getAndIncrement();
              if (call > 0 && call <= refusals) {
                throw new RejectedExecutionException();
              }
              work.add(command);
            },
            1,
            10,
            5,
            true,
            TaskQueueTest::failToHandOff);

    var completed = new ArrayList<Integer>();
    var first = taskQueue.submit(new TestTask()).toCompletableFuture();
    var second = taskQueue.submit(new TestTask()).toCompletableFuture();
    var checked =
        first.thenRun(() -> {
          assertEquals(5, calls.get(), "worker, two refusals and both retries");
          completed.add(1);
        });
    second.thenRun(() -> completed.add(2));

    while (!work.isEmpty()) {
      work.remove().run();
    }

    assertTrue(checked.isDone());
    checked.join();
    assertEquals(List.of(1, 2), completed);
  }

  // A dispatch that fails after an inline batch must release the worker and deliver its results
  // even if no one ever calls the queue again. A later submission can run first by priority.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void failedDispatchDeliversCompletedTasksWithOrWithoutShutdown(boolean duringDispatch) {
    var queue = new AtomicReference<TaskQueue>();
    var calls = new AtomicInteger();
    var taskQueue =
        new TaskQueue(
            command -> {
              int call = calls.getAndIncrement();
              if (call == 0) {
                command.run();
                return;
              }
              if (call == 3 && duringDispatch) {
                assertDoesNotThrow(() -> queue.get().shutdown(false));
              }
              throw new Error("unable to create native thread");
            },
            1,
            10,
            5,
            true,
            TaskQueueTest::failToHandOff);
    queue.set(taskQueue);

    taskQueue.pause();
    var failure = new IllegalStateException();
    var first = taskQueue.submit(new TestTask()).toCompletableFuture();
    var criticalTask =
        critical(() -> {
          throw failure;
        });
    var second = taskQueue.submit(criticalTask).toCompletableFuture();
    var third = new TestTask();
    taskQueue.execute(third);
    var outcome =
        first.thenRun(() -> {
          assertEquals(0, taskQueue.getPending());
          assertTrue(second.isDone());
          assertSame(failure, assertThrows(CompletionException.class, second::join).getCause());
        });

    assertThrows(Error.class, taskQueue::resume);
    assertEquals(duringDispatch, taskQueue.isShutdown());
    assertEquals(-1, third.seq);
    assertTrue(outcome.isDone());
    outcome.join();
  }

  // A nested worker used to complete the outer worker's future before the second task returned.
  @Test
  void nestedWorkerCannotDeliverAnotherWorkersCompletion() {
    var calls = new AtomicInteger();
    var taskQueue =
        new TaskQueue(
            command -> {
              if (calls.getAndIncrement() == 1) {
                throw new Error("no callback thread");
              }
              command.run();
            },
            2,
            10,
            5,
            true,
            TaskQueueTest::failToHandOff);

    taskQueue.pause();
    var first = taskQueue.submit(new TestTask()).toCompletableFuture();
    var second = taskQueue.submit(() -> taskQueue.execute(new TestTask())).toCompletableFuture();
    var outcome = first.thenApply(unit -> second.isDone());
    taskQueue.resume();
    assertTrue(outcome.getNow(false));
  }

  // A full or closed queue used to invoke application code just to refuse a task. A reentrant
  // submission can also take the last slot while priority is being looked up.
  @Test
  void admissionChecksCapacityBeforeAndAfterLookingUpPriority() throws Exception {
    var taskQueue = new TaskQueue(Runnable::run, 1, 1, 1);
    taskQueue.pause();
    var nested = new TestTask();
    var task =
        new TestTask() {
          @Override
          public TaskQueue.TaskPriority getPriority() {
            assertTrue(taskQueue.execute(nested));
            return TaskQueue.TaskPriority.REGULAR;
          }
        };
    assertFalse(taskQueue.execute(task));
    assertNull(taskQueue.submit(task));
    assertEquals(List.of(nested), taskQueue.shutdown(false));
    assertFalse(taskQueue.execute(task));
  }

  // The callback is a caller's only way to learn that its task has run. PublishingManager
  // releases a Publish permit in it, and would lose the permit if submit() threw and the task ran
  // later.
  @Test
  void submitReturnsTheCallbackOfATaskNoThreadTook() throws Exception {
    var failing = new AtomicBoolean(true);
    var taskQueue = failingQueue(failing, Integer.MAX_VALUE);

    var callback = taskQueue.submit(new TestTask());
    assertNotNull(callback);
    assertFalse(callback.toCompletableFuture().isDone());

    failing.set(false);
    taskQueue.resume();
    callback.toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  @Test
  void getQueueSizeAndPending() throws InterruptedException {
    var taskQueue = TaskQueue.newBuilder().setExecutor(executor).setMaxConcurrentTasks(1).build();

    // Initially both should be 0
    assertEquals(0, taskQueue.getQueueSize());
    assertEquals(0, taskQueue.getPending());

    var heldTask = new TriggeredTestTask();
    var completion = taskQueue.submit(heldTask);
    assertNotNull(completion);
    heldTask.awaitEntered();

    // Now pending should be 1, queue should be 0
    assertEquals(0, taskQueue.getQueueSize());
    assertEquals(1, taskQueue.getPending());

    // Add more tasks while the first is blocked
    taskQueue.execute(new TestTask());
    taskQueue.execute(new TestTask());

    // Queue should now have 2, pending still 1
    assertEquals(2, taskQueue.getQueueSize());
    assertEquals(1, taskQueue.getPending());

    // Release the blocking task and shutdown
    heldTask.trigger();
    assertDoesNotThrow(() -> completion.toCompletableFuture().get(5, TimeUnit.SECONDS));
    var shutdown = executor.submit(() -> taskQueue.shutdown(true));
    assertDoesNotThrow(() -> shutdown.get(5, TimeUnit.SECONDS));

    // After shutdown, both should be 0
    assertEquals(0, taskQueue.getQueueSize());
    assertEquals(0, taskQueue.getPending());
  }

  private final AtomicInteger sequence = new AtomicInteger(0);

  private class TestTask implements TaskQueue.Task {

    int seq = -1;

    final CountDownLatch executed = new CountDownLatch(1);

    @Override
    public void execute() {
      seq = sequence.getAndIncrement();

      executed.countDown();
    }

    void awaitExecution() {
      await(executed);
    }
  }

  /** A queue whose executor and fallback both fail while {@code failing} is set. */
  private TaskQueue failingQueue(AtomicBoolean failing, int maxQueueSize) {
    return new TaskQueue(
        command -> {
          if (failing.get()) {
            throw new Error("unable to create native thread");
          }
          executor.execute(command);
        },
        1,
        maxQueueSize,
        5,
        true,
        TaskQueueTest::failToHandOff);
  }

  /** A fallback that can't take a batch, as when the JVM can't create another thread. */
  private static void failToHandOff(Runnable batch, Throwable cause) {
    throw new Error("unable to create a fallback thread");
  }

  private static TaskQueue.Task critical(Runnable runnable) {
    return new TaskQueue.Task() {
      @Override
      public void execute() {
        runnable.run();
      }

      @Override
      public TaskQueue.TaskPriority getPriority() {
        return TaskQueue.TaskPriority.CRITICAL;
      }
    };
  }

  /** Wait until every task submitted to {@code taskQueue} before this call has run. */
  private static void drain(TaskQueue taskQueue) throws Exception {
    var drained = new CompletableFuture<Void>();
    assertTrue(taskQueue.execute(() -> drained.complete(null)));
    drained.get(5, TimeUnit.SECONDS);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS), "task coordination timed out");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("task coordination interrupted", e);
    }
  }

  private class TriggeredTestTask extends TestTask {

    final CountDownLatch trigger = new CountDownLatch(1);
    final CountDownLatch entered = new CountDownLatch(1);

    TriggeredTestTask() {
      heldTasks.add(this);
    }

    @Override
    public void execute() {
      entered.countDown();
      try {
        await(trigger);
        super.execute();
      } catch (Throwable failure) {
        workerFailures.add(failure);
        throw failure;
      }
    }

    void awaitEntered() {
      await(entered);
    }

    void trigger() {
      trigger.countDown();
    }
  }
}
