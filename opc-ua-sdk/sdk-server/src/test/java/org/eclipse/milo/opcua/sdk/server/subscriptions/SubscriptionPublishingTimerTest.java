/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.subscriptions;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.junit.jupiter.api.Test;

class SubscriptionPublishingTimerTest {

  // The publishing timer hands each tick to the server's executor, and each tick schedules the
  // next. A tick the executor rejected was lost, and every tick after it: the Subscription stopped
  // publishing, and its lifetime never ran out, though the executor accepted work again.
  @Test
  void timerKeepsTickingAfterTheExecutorRejectsOneTick() throws Exception {
    var rejectedOne = new AtomicBoolean();
    var dispatches = new CountDownLatch(3);

    var executor =
        new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
          @Override
          public void execute(Runnable task) {
            dispatches.countDown();
            if (rejectedOne.compareAndSet(false, true)) {
              throw new RejectedExecutionException("temporarily full");
            }
            super.execute(task);
          }
        };
    var scheduler = new ScheduledThreadPoolExecutor(1);

    try {
      Subscription subscription = newSubscription(executor, scheduler, 10.0);
      subscription.startPublishingTimer();

      // The rejected tick, then two more.
      assertTrue(
          dispatches.await(5, TimeUnit.SECONDS),
          "the publishing timer stopped after one rejection");
    } finally {
      executor.shutdownNow();
      scheduler.shutdownNow();
    }
  }

  // A ThreadPoolExecutor with no idle worker queues a task before it makes a thread for it, and
  // throws RejectedExecutionException when its thread factory fails. The tick then ran on a
  // fallback thread and again on the recovered executor: one scheduler firing started two timers,
  // and each counted the Subscription's lifetime down.
  @Test
  void oneFiringStartsOneTimerWhenTheExecutorQueuesTheTickItRejects() throws Exception {
    var factoryFailedOnce = new AtomicBoolean();
    var executor =
        new ThreadPoolExecutor(
            0,
            1,
            10L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            task -> {
              if (factoryFailedOnce.compareAndSet(false, true)) {
                throw new RejectedExecutionException("no thread for now");
              }
              return new Thread(task);
            });

    var ticks = new LinkedBlockingQueue<Runnable>();
    ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
        .thenAnswer(
            invocation -> {
              ticks.add(invocation.getArgument(0, Runnable.class));
              return mock(ScheduledFuture.class);
            });

    try {
      Subscription subscription = newSubscription(executor, scheduler, 1000.0);
      subscription.startPublishingTimer();
      long lifetime = subscription.getLifetimeCounter();

      ticks.remove().run();
      assertNotNull(
          ticks.poll(5, TimeUnit.SECONDS), "the tick on a fallback thread had no successor");

      // The recovered executor runs the copy it queued, then this task.
      executor.submit(() -> {}).get(5, TimeUnit.SECONDS);

      assertEquals(lifetime - 1, subscription.getLifetimeCounter(), "one firing, one tick");
      assertTrue(ticks.isEmpty(), "one firing started a second timer");
    } finally {
      executor.shutdownNow();
    }
  }

  private static Subscription newSubscription(
      ExecutorService executor, ScheduledExecutorService scheduler, double publishingInterval) {

    OpcUaServerConfig config = mock(OpcUaServerConfig.class);
    when(config.getLimits()).thenReturn(new OpcUaServerConfigLimits() {});

    OpcUaServer server = mock(OpcUaServer.class);
    when(server.getConfig()).thenReturn(config);
    when(server.getExecutorService()).thenReturn(executor);
    when(server.getScheduledExecutorService()).thenReturn(scheduler);

    SubscriptionManager manager = mock(SubscriptionManager.class);
    when(manager.getServer()).thenReturn(server);
    when(manager.getPublishQueue()).thenReturn(new PublishQueue(executor));

    return new Subscription(manager, uint(1), publishingInterval, 1, 60, 0, true, 0);
  }
}
