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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue.PendingPublish;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.SecureChannel;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PublishQueueTest {

  // PublishQueue hands a queued Publish request to a waiting Subscription on the server's
  // executor. A hand-off the executor rejected was lost: the request was already off the queue,
  // so it was never answered.
  @Test
  void rejectedHandOffStillReachesTheSubscription() throws Exception {
    ExecutorService executor = mock(ExecutorService.class);
    doThrow(new RejectedExecutionException("saturated")).when(executor).execute(any());

    var queue = new PublishQueue(executor);

    var requestHeader =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
    var pending =
        new PendingPublish(
            mock(ServiceRequestContext.class),
            new PublishRequest(requestHeader, null),
            new StatusCode[0]);
    queue.addRequest(pending);

    var thread = new CompletableFuture<String>();
    Subscription subscription = mock(Subscription.class);
    when(subscription.getId()).thenReturn(uint(1));
    when(subscription.takesRequestsFrom(queue)).thenReturn(true);
    doAnswer(invocation -> thread.complete(Thread.currentThread().getName()))
        .when(subscription)
        .onPublish(pending);

    queue.addSubscription(subscription);

    String name = thread.get(5, TimeUnit.SECONDS);
    assertTrue(name.startsWith("milo-rejected-execution-fallback"), "ran on " + name);
  }

  // ActivateSession moves the Session to its new SecureChannel before it discards the previous
  // channel's requests, and a client may send Publish on the new channel without waiting for the
  // ActivateSession response. Discarding every queued request would fault that live request, and
  // a Milo client takes Bad_SecureChannelIdInvalid as a sign its Session is no longer usable.
  @Test
  void discardingStaleRequestsKeepsThoseFromTheCurrentChannel() {
    var channelId = new AtomicLong(1);
    var queue = new PublishQueue(mock(ExecutorService.class), () -> 10, channelId::get);

    PendingPublish previous = pendingPublish(1, 1);
    queue.addRequest(previous);

    channelId.set(2);

    PendingPublish current = pendingPublish(2, 2);
    queue.addRequest(current);

    queue.discardStaleRequests();

    assertRejectedAsStale(previous);
    assertFalse(current.responseFuture.isDone());
    assertSame(current, queue.poll());
  }

  // A request matched with a waiting Subscription is handed to it on the executor, where the
  // hand-over can wait for a running publishing cycle to release the Subscription's lock. The
  // Session can move to another SecureChannel during that wait, and the request is out of the
  // queue by then, so the channel must be checked under the lock. The Subscription then goes on
  // to the next request: a Closing Subscription has no publishing timer that would put it back on
  // the wait list.
  @Test
  void subscriptionHandedAStaleRequestTakesTheNextOne() throws Exception {
    Queue<Runnable> tasks = new ArrayDeque<>();
    ExecutorService executor = mock(ExecutorService.class);
    doAnswer(invocation -> tasks.add(invocation.getArgument(0))).when(executor).execute(any());

    var channelId = new AtomicLong(1);
    var queue = new PublishQueue(executor, () -> 10, channelId::get);

    Subscription subscription = mock(Subscription.class);
    when(subscription.getId()).thenReturn(uint(1));
    when(subscription.takesRequestsFrom(queue)).thenReturn(true);
    queue.addSubscription(subscription);

    PendingPublish stale = pendingPublish(1, 1);
    queue.addRequest(stale);

    var handOver = new Thread(tasks.remove());

    // Stand in for a publishing cycle that holds the Subscription's lock.
    synchronized (subscription) {
      handOver.start();
      awaitBlockedOrDone(handOver);

      channelId.set(2);
    }

    handOver.join(TimeUnit.SECONDS.toMillis(5));

    PendingPublish current = pendingPublish(2, 2);
    queue.addRequest(current);

    while (!tasks.isEmpty()) {
      tasks.remove().run();
    }

    assertRejectedAsStale(stale);
    verify(subscription, never()).onPublish(stale);
    verify(subscription).onPublish(current);
  }

  // Part 4 §5.14.5.1 requires rejecting the oldest request, even if it was out of the queue
  // while another request arrived. Overlapping publishing cycles can return requests in any order.
  @Test
  void restoringRequestsPreservesArrivalOrderAcrossOverflow() {
    var queue = new PublishQueue(mock(ExecutorService.class), () -> 3);
    PendingPublish first = pendingPublish(1, 1);
    PendingPublish second = pendingPublish(2, 1);
    PendingPublish third = pendingPublish(3, 1);
    PendingPublish fourth = pendingPublish(4, 1);
    queue.addRequest(first);
    queue.addRequest(second);
    queue.addRequest(third);

    PendingPublish takenFirst = queue.poll();
    PendingPublish takenSecond = queue.poll();
    PendingPublish takenThird = queue.poll();
    queue.addRequest(fourth);
    queue.restoreRequest(takenSecond);
    queue.restoreRequest(takenThird);
    queue.restoreRequest(takenFirst);

    CompletionException e =
        assertThrows(CompletionException.class, () -> first.responseFuture.getNow(null));
    UaException cause = assertInstanceOf(UaException.class, e.getCause());
    assertEquals(StatusCodes.Bad_TooManyPublishRequests, cause.getStatusCode().getValue());
    assertSame(second, queue.poll());
    assertSame(third, queue.poll());
    assertSame(fourth, queue.poll());
  }

  @Nested
  class ReturnedRequests {

    private final ExecutorService executor = mock(ExecutorService.class);
    private final PublishQueue queue = new PublishQueue(executor);
    private final CompletableFuture<Boolean> lockedAtDispatch = new CompletableFuture<>();
    private Subscription first;
    private Subscription second;

    @BeforeEach
    void setUp() {
      SubscriptionManager manager = mock(SubscriptionManager.class, RETURNS_DEEP_STUBS);
      when(manager.getServer().getConfig().getLimits())
          .thenReturn(new OpcUaServerConfigLimits() {});
      when(manager.getPublishQueue()).thenReturn(queue);

      first = new Subscription(manager, uint(1), 1_000, 3, 60, 0, true, 0);
      second = new Subscription(manager, uint(2), 1_000, 3, 60, 0, true, 0);
    }

    // The first Subscription can match two requests before either delivery runs. When the
    // keep-alive's callback runs the delayed delivery, returning it inline used to take the
    // second lock under the first. Two Subscriptions doing that in opposite directions deadlock.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedDeliveryWaitsForTheOutermostCycleToUnlock(boolean reject) throws Exception {
      Queue<Runnable> deliveries = new ArrayDeque<>();
      doAnswer(call -> deliveries.add(call.getArgument(0))).when(executor).execute(any());

      PendingPublish delayed = pendingPublish(1, 1);
      PendingPublish keepAlive = pendingPublish(2, 1);
      first.onPublishingTimer();
      queue.addRequest(delayed);
      first.onPublishingTimer();
      queue.addRequest(keepAlive);
      keepAlive.responseFuture.thenRun(deliveries.remove());

      second.onPublishingTimer();
      runInlineOrReject(reject);
      deliveries.remove().run();

      assertHandedToSecond(delayed);
    }

    // A timer can take a request, then gather nothing. Another Subscription can start
    // waiting while the request is out of the queue.
    @Test
    void timerReturnsAnUnusedRequestAfterUnlocking() throws Exception {
      queue.addRequest(pendingPublish(1, 1));
      first.onPublishingTimer();

      BaseMonitoredItem<?> item = mock(BaseMonitoredItem.class);
      when(item.getId()).thenReturn(uint(1));
      when(item.hasNotifications()).thenReturn(true);
      when(item.getNotifications(anyList(), anyInt()))
          .thenAnswer(
              call -> {
                second.onPublishingTimer();
                return true;
              });
      first.addMonitoredItems(List.of(item));

      PendingPublish unused = pendingPublish(2, 1);
      queue.addRequest(unused);
      runInlineOrReject(false);
      first.onPublishingTimer();

      assertHandedToSecond(unused);
    }

    private void runInlineOrReject(boolean reject) {
      doAnswer(
              call -> {
                lockedAtDispatch.complete(Thread.holdsLock(first));
                if (reject) {
                  throw new RejectedExecutionException("saturated");
                }
                call.getArgument(0, Runnable.class).run();
                return null;
              })
          .when(executor)
          .execute(any());
    }

    private void assertHandedToSecond(PendingPublish pending) throws Exception {
      assertEquals(
          second.getId(), pending.responseFuture.get(5, TimeUnit.SECONDS).getSubscriptionId());
      assertFalse(lockedAtDispatch.get(5, TimeUnit.SECONDS), "first Subscription still locked");
    }
  }

  private static void awaitBlockedOrDone(Thread thread) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

    while (thread.getState() != Thread.State.BLOCKED
        && thread.isAlive()
        && System.nanoTime() < deadline) {

      Thread.onSpinWait();
    }
  }

  private static PendingPublish pendingPublish(long requestHandle, long secureChannelId) {
    SecureChannel secureChannel = mock(SecureChannel.class);
    when(secureChannel.getChannelId()).thenReturn(secureChannelId);

    ServiceRequestContext context = mock(ServiceRequestContext.class);
    when(context.getSecureChannel()).thenReturn(secureChannel);

    var requestHeader =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(requestHandle), uint(0), null, uint(0), null);

    return new PendingPublish(context, new PublishRequest(requestHeader, null), new StatusCode[0]);
  }

  private static void assertRejectedAsStale(PendingPublish pending) {
    CompletionException e =
        assertThrows(CompletionException.class, () -> pending.responseFuture.getNow(null));
    UaException cause = assertInstanceOf(UaException.class, e.getCause());

    assertEquals(StatusCodes.Bad_SecureChannelIdInvalid, cause.getStatusCode().getValue());
  }
}
