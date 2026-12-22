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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ExecutionQueueTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(ExecutionQueueTest.class);

  private final ExecutorService executor = Executors.newCachedThreadPool();

  @AfterEach
  void tearDown() {
    executor.shutdownNow();
  }

  // A rejected worker used to run on the submitting thread, often a Netty event loop. It must
  // move to Milo's fallback threads instead, and back to the executor once the executor accepts
  // again, without a task running out of turn.
  @Test
  void rejectedDispatchKeepsOrderAndLeavesSubmittingThread() throws Exception {
    ExecutorService accepting = Executors.newSingleThreadExecutor();
    AtomicInteger dispatches = new AtomicInteger();
    ExecutionQueue queue =
        new ExecutionQueue(task -> {
          // Reject the first dispatch, then every other one.
          if (dispatches.getAndIncrement() % 2 == 0) {
            throw new RejectedExecutionException("saturated");
          }
          accepting.execute(task);
        });

    List<Integer> completed = new CopyOnWriteArrayList<>();
    Set<String> threads = ConcurrentHashMap.newKeySet();
    AtomicInteger running = new AtomicInteger();
    AtomicBoolean overlapped = new AtomicBoolean();
    CompletableFuture<Void> drained = new CompletableFuture<>();
    try {
      for (int i = 0; i < 100; i++) {
        int n = i;
        queue.submit(() -> {
          if (running.incrementAndGet() > 1) {
            overlapped.set(true);
          }
          completed.add(n);
          threads.add(Thread.currentThread().getName());
          // Stay running briefly, so a second worker would be seen.
          LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(50));
          running.decrementAndGet();
        });
      }
      queue.submit(() -> drained.complete(null));
      drained.get(5, TimeUnit.SECONDS);
    } finally {
      accepting.shutdownNow();
    }

    assertFalse(overlapped.get(), "tasks must run one at a time");
    assertEquals(IntStream.range(0, 100).boxed().toList(), completed);
    assertFalse(threads.contains(Thread.currentThread().getName()), threads.toString());
    assertTrue(
        threads.stream().anyMatch(name -> name.startsWith("milo-rejected-execution-fallback-")),
        threads.toString());
  }

  // A batch runs where the executor starts it, even when it starts before execute() returns. The
  // worker that dispatched it used to run that batch itself, so a batch the executor accepted
  // stayed on a fallback thread, and one it rejected stayed on the application's worker.
  @Test
  void batchRunsWhereTheExecutorStartsIt() throws Exception {
    ExecutorService application =
        Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "application"));
    AtomicInteger dispatches = new AtomicInteger();
    ExecutionQueue queue =
        new ExecutionQueue(task -> {
          if (dispatches.getAndIncrement() == 0) {
            throw new RejectedExecutionException("saturated");
          }
          // Run the batch on the application's thread and wait for it, so it starts and
          // finishes before execute() returns.
          try {
            application.submit(task).get(5, TimeUnit.SECONDS);
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });

    List<String> threads = new CopyOnWriteArrayList<>();
    CompletableFuture<Void> drained = new CompletableFuture<>();
    try {
      queue.pause();
      for (int i = 0; i < 6; i++) {
        queue.submit(() -> threads.add(Thread.currentThread().getName()));
      }
      queue.submit(() -> drained.complete(null));
      queue.resume();
      drained.get(5, TimeUnit.SECONDS);
    } finally {
      application.shutdownNow();
    }

    // The first batch was rejected; every batch after it was accepted.
    assertTrue(threads.get(0).startsWith("milo-rejected-execution-fallback-"), threads.toString());
    assertTrue(threads.get(1).startsWith("milo-rejected-execution-fallback-"), threads.toString());
    assertEquals(
        List.of("application", "application", "application", "application"), threads.subList(2, 6));
  }

  // A worker must finish its backlog even if the executor rejects subsequent submissions.
  @Test
  void executorRejectionWhileDrainingDoesNotLoseQueuedTasks() throws Exception {
    AtomicReference<Runnable> worker = new AtomicReference<>();
    ExecutionQueue queue =
        new ExecutionQueue(task -> {
          if (!worker.compareAndSet(null, task)) {
            throw new RejectedExecutionException("saturated");
          }
        });
    List<Integer> completed = new CopyOnWriteArrayList<>();
    queue.submit(() -> completed.add(1));
    queue.submit(() -> completed.add(2));
    queue.submit(() -> completed.add(3));
    worker.get().run();
    queue.submit(() -> completed.add(4));
    drain(queue);
    assertEquals(List.of(1, 2, 3, 4), completed);
  }

  // A custom executor may translate rejection to another runtime exception. Its reserved worker
  // must still finish, and later submissions must still run.
  @Test
  void executorFailureDuringInitialDispatchDoesNotStrandLaterSubmissions() throws Exception {
    AtomicInteger dispatches = new AtomicInteger();
    ExecutionQueue queue =
        new ExecutionQueue(task -> {
          if (dispatches.getAndIncrement() == 0) {
            throw new IllegalStateException("executor unavailable");
          }
          task.run();
        });
    CompletableFuture<Void> first = new CompletableFuture<>();
    CompletableFuture<Void> second = new CompletableFuture<>();
    queue.submit(() -> first.complete(null));
    first.get(5, TimeUnit.SECONDS);
    queue.submit(() -> second.complete(null));
    second.get(5, TimeUnit.SECONDS);
  }

  // Failure to dispatch a continuation cannot retain the running flag or worker reservation.
  @Test
  void executorFailureDuringContinuationDoesNotStrandLaterSubmissions() throws Exception {
    AtomicReference<Runnable> worker = new AtomicReference<>();
    ExecutionQueue queue =
        new ExecutionQueue(task -> {
          if (!worker.compareAndSet(null, task)) {
            throw new IllegalStateException("executor unavailable");
          }
        });
    List<Integer> completed = new CopyOnWriteArrayList<>();
    queue.submit(() -> completed.add(1));
    queue.submit(() -> completed.add(2));
    queue.submit(() -> completed.add(3));
    worker.get().run();
    queue.submit(() -> completed.add(4));
    drain(queue);
    assertEquals(List.of(1, 2, 3, 4), completed);
  }

  // An executor decorator can throw after running a worker. Retrying that completed worker must
  // not release its reservation twice and permit a later callback to overtake a blocked callback.
  @Test
  void executorFailureAfterRunningWorkerPreservesSerialExecution() throws Exception {
    ExecutionQueue queue =
        new ExecutionQueue(task -> {
          task.run();
          throw new IllegalStateException("executor failed after execution");
        });
    AtomicInteger completed = new AtomicInteger();
    queue.submit(completed::incrementAndGet);
    assertEquals(1, completed.get());

    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    try {
      var first =
          executor.submit(() ->
              queue.submit(() -> {
                firstStarted.countDown();
                try {
                  assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
              }));
      assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
      queue.submit(completed::incrementAndGet);
      assertEquals(1, completed.get(), "the second callback must wait for the first callback");
      releaseFirst.countDown();
      first.get(5, TimeUnit.SECONDS);
      assertEquals(2, completed.get());
      queue.submit(completed::incrementAndGet);
      assertEquals(3, completed.get());
    } finally {
      releaseFirst.countDown();
    }
  }

  // A thread pool that can't start a thread throws an OutOfMemoryError, not a rejection. That used
  // to reach the submitting thread and keep the worker's reservation, and the queue never ran
  // another task. This throws a plain Error, because JUnit aborts the whole run when an
  // OutOfMemoryError reaches it.
  @Test
  void executorErrorDoesNotStopTheQueue() throws Exception {
    AtomicInteger dispatches = new AtomicInteger();
    ExecutionQueue queue =
        new ExecutionQueue(task -> {
          if (dispatches.getAndIncrement() == 0) {
            throw new Error("unable to create native thread");
          }
          executor.execute(task);
        });
    List<Integer> completed = new CopyOnWriteArrayList<>();
    for (int i = 0; i < 4; i++) {
      int n = i;
      queue.submit(() -> completed.add(n));
    }
    drain(queue);
    assertEquals(List.of(0, 1, 2, 3), completed);
  }

  // When a fallback thread can't start either, submit() throws and its task stays queued. The
  // executor here also keeps the worker it failed to start, as a ThreadPoolExecutor can. Running
  // that worker later must neither run tasks nor give the reservation back a second time, or two
  // tasks would run at once.
  @Test
  void workerNoThreadTookIsGivenUpOnce() throws Exception {
    List<Runnable> kept = new CopyOnWriteArrayList<>();
    AtomicBoolean failing = new AtomicBoolean(true);
    ExecutionQueue queue =
        new ExecutionQueue(
            task -> {
              if (failing.get()) {
                kept.add(task);
                throw new Error("unable to create native thread");
              }
              executor.execute(task);
            },
            1,
            ExecutionQueueTest::failToHandOff);

    List<Integer> completed = new CopyOnWriteArrayList<>();
    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    try {
      assertThrows(
          HandOffError.class,
          () ->
              queue.submit(() -> {
                firstStarted.countDown();
                await(releaseFirst);
                completed.add(1);
              }));

      failing.set(false);
      queue.submit(() -> completed.add(2));
      assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "the queued task must run");

      // Had the kept worker given the reservation back again, task 3 would start a second worker
      // while the first task is still running.
      failing.set(true);
      kept.get(0).run();
      queue.submit(() -> completed.add(3));
      assertEquals(1, kept.size(), "a second worker must not start");
      assertEquals(List.of(), completed);
      failing.set(false);
    } finally {
      releaseFirst.countDown();
    }

    drain(queue);
    assertEquals(List.of(1, 2, 3), completed);
  }

  // The executor and the fallback can both fail after a thread has started the worker. The worker
  // has the reservation then. If the submitting thread gave it back, a second worker would start
  // while the first is still running.
  @Test
  void workerThatStartedKeepsItsReservation() throws Exception {
    AtomicInteger dispatches = new AtomicInteger();
    CountDownLatch firstStarted = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    ExecutionQueue queue =
        new ExecutionQueue(
            task -> {
              executor.execute(task);
              if (dispatches.getAndIncrement() == 0) {
                await(firstStarted);
                throw new Error("failed after the worker started");
              }
            },
            1,
            ExecutionQueueTest::failToHandOff);

    List<Integer> completed = new CopyOnWriteArrayList<>();
    try {
      queue.submit(() -> {
        firstStarted.countDown();
        await(releaseFirst);
        completed.add(1);
      });
      queue.submit(() -> completed.add(2));
      assertEquals(1, dispatches.get(), "a second worker must not start");
    } finally {
      releaseFirst.countDown();
    }

    drain(queue);
    assertEquals(List.of(1, 2), completed);
  }

  // A worker that can't hand its next batch to any thread still has the one it is running on. If it
  // stopped there, the tasks behind it would wait for a submission that may never come. Logging the
  // failure can fail too, as on a full heap, and that must not stop the worker either.
  @Test
  void workerKeepsItsThreadWhenNoOtherTakesTheNextBatch() {
    AtomicReference<Runnable> worker = new AtomicReference<>();
    ExecutionQueue queue =
        new ExecutionQueue(
            task -> {
              if (!worker.compareAndSet(null, task)) {
                throw new Error("unable to create native thread");
              }
            },
            1,
            ExecutionQueueTest::failToHandOff);
    List<Integer> completed = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      int n = i;
      queue.submit(() -> completed.add(n));
    }

    worker.get().run();

    assertEquals(List.of(0, 1, 2, 3, 4, 5, 6), completed);
  }

  // This queue runs on TaskQueue's workers, but TaskQueue takes a task off the queue when it
  // dispatches the task's worker. Here a task has to stay queued until its worker starts, so that
  // submitToHead() still gets ahead of it, last one first, and pause() still holds it back.
  @Test
  void taskStaysQueuedUntilItsWorkerStarts() {
    Queue<Runnable> executorTasks = new ArrayDeque<>();
    ExecutionQueue queue = new ExecutionQueue(executorTasks::add);
    List<String> completed = new ArrayList<>();

    queue.submit(() -> completed.add("tail"));
    queue.submitToHead(() -> completed.add("head"));
    queue.submitToHead(() -> completed.add("new head"));
    queue.pause();
    executorTasks.remove().run();
    assertEquals(List.of(), completed);

    queue.resume();
    while (!executorTasks.isEmpty()) {
      executorTasks.remove().run();
    }
    assertEquals(List.of("new head", "head", "tail"), completed);
  }

  // Direct executors and nested submissions must not recurse once per queued task.
  @Test
  void reentrantSubmissionWithDirectExecutorDrainsWithoutRecursion() {
    ExecutionQueue queue = new ExecutionQueue(Runnable::run);
    AtomicInteger completed = new AtomicInteger();
    Runnable producer =
        new Runnable() {
          @Override
          public void run() {
            if (completed.incrementAndGet() < 25_000) {
              queue.submit(this);
            }
          }
        };
    queue.submit(producer);
    assertEquals(25_000, completed.get());
  }

  // A FIFO executor can run unrelated tasks between batches from a busy queue.
  @Test
  void fifoExecutorRunsOtherTasksBetweenBatches() {
    Queue<Runnable> executorTasks = new ArrayDeque<>();
    ExecutionQueue queue = new ExecutionQueue(executorTasks::add);
    List<String> completed = new ArrayList<>();
    queue.submit(() -> completed.add("first"));
    queue.submit(() -> completed.add("second"));
    queue.submit(() -> completed.add("third"));
    executorTasks.add(() -> completed.add("other"));
    while (!executorTasks.isEmpty()) {
      executorTasks.remove().run();
    }
    assertEquals(List.of("first", "second", "other", "third"), completed);
  }

  // Rejection fallback must not hold the queue lock across application callbacks.
  @Test
  void rejectedWorkerDoesNotBlockConcurrentSubmissionWhileCallbackRuns() throws Exception {
    ExecutionQueue queue =
        new ExecutionQueue(task -> {
          throw new RejectedExecutionException("saturated");
        });
    ExecutorService submitter = Executors.newSingleThreadExecutor();
    CountDownLatch completed = new CountDownLatch(2);
    try {
      queue.submit(() -> {
        try {
          submitter.submit(() -> queue.submit(completed::countDown)).get(5, TimeUnit.SECONDS);
          completed.countDown();
        } catch (Exception e) {
          throw new AssertionError(e);
        }
      });
      assertTrue(completed.await(5, TimeUnit.SECONDS));
    } finally {
      submitter.shutdownNow();
    }
  }

  @Test
  public void testSubmitIsLinearWhenConcurrencyIs1() throws Exception {
    ExecutionQueue queue = new ExecutionQueue(executor, 1);

    AtomicBoolean failed = new AtomicBoolean(false);
    AtomicInteger n = new AtomicInteger(0);

    for (int i = 0; i < 25_000; i++) {
      final int ii = i;

      queue.submit(() -> {
        int nn = n.getAndIncrement();
        if (ii != nn) {
          LOGGER.debug("n={} i={}", nn, ii);
          failed.set(true);
        }
      });
    }

    CompletableFuture<Void> drained = new CompletableFuture<>();
    queue.submit(() -> drained.complete(null));
    drained.get(30, TimeUnit.SECONDS);
    assertEquals(25_000, n.get());
    assertFalse(failed.get());
  }

  @Test
  public void testWithConcurrency() throws InterruptedException {
    ExecutionQueue queue = new ExecutionQueue(executor, 4);

    final CountDownLatch latch = new CountDownLatch(10_000);
    final AtomicInteger count = new AtomicInteger();

    for (int i = 0; i < 10_000; i++) {
      queue.submit(() -> {
        count.incrementAndGet();
        latch.countDown();
      });
    }

    assertTrue(latch.await(30, TimeUnit.SECONDS));
    assertEquals(10_000, count.get());
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  /** A fallback that can't take a batch, as when the JVM can't create another thread. */
  private static void failToHandOff(Runnable batch, Throwable cause) {
    throw new HandOffError();
  }

  /** What the fallback fails with. A logger that prints it fails too. */
  private static final class HandOffError extends Error {

    @Override
    public String toString() {
      throw new IllegalStateException("can't print this");
    }
  }

  /** Wait until every task submitted to {@code queue} before this call has run. */
  private static void drain(ExecutionQueue queue) throws Exception {
    CompletableFuture<Void> drained = new CompletableFuture<>();
    queue.submit(() -> drained.complete(null));
    drained.get(5, TimeUnit.SECONDS);
  }
}
