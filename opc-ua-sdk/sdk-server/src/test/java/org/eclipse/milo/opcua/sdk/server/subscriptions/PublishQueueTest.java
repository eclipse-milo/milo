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

import static org.eclipse.milo.opcua.sdk.server.subscriptions.LockWaits.awaitBlockedOn;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Uninterruptibles;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
import org.junit.jupiter.api.Test;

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

  // Part 4 §5.14.5.1: when too many Publish requests are queued, the Server returns the oldest. A
  // request matched with a Subscription that was deleted or transferred before it could take the
  // request goes back to the queue. It is still older than the requests that arrived after it;
  // appended behind them, it would outlast them, and a newer request would be returned instead.
  @Test
  void requestASubscriptionCouldNotTakeGoesBackAsTheOldest() {
    Queue<Runnable> tasks = new ArrayDeque<>();
    ExecutorService executor = mock(ExecutorService.class);
    doAnswer(invocation -> tasks.add(invocation.getArgument(0))).when(executor).execute(any());

    var queue = new PublishQueue(executor, () -> 2);

    Subscription subscription = mock(Subscription.class);
    when(subscription.getId()).thenReturn(uint(1));
    when(subscription.takesRequestsFrom(queue)).thenReturn(false);
    queue.addSubscription(subscription);

    PendingPublish matched = pendingPublish(1, 0);
    queue.addRequest(matched);

    PendingPublish second = pendingPublish(2, 0);
    PendingPublish third = pendingPublish(3, 0);
    queue.addRequest(second);
    queue.addRequest(third);

    tasks.remove().run();

    verify(subscription, never()).onPublish(matched);
    assertFailedWith(StatusCodes.Bad_TooManyPublishRequests, matched);
    assertSame(second, queue.poll());
    assertSame(third, queue.poll());
  }

  // A Subscription's lock is taken before its PublishQueue's: a publishing cycle or a transfer
  // holds the Subscription's lock while it uses the queue. An executor can run a task on the
  // thread that submits it, as a saturated one with CallerRunsPolicy does. The queue submitted the
  // hand-over to a matched Subscription while it still held its own lock, so the hand-over waited
  // for the Subscription's lock with the queue's lock held, and a transfer holding the
  // Subscription's lock waited for the queue's.
  @Test
  void handOverWaitingForItsSubscriptionDoesNotHoldTheQueue() throws Exception {
    ExecutorService executor = mock(ExecutorService.class);
    doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(0).run();
              return null;
            })
        .when(executor)
        .execute(any());

    var queue = new PublishQueue(executor);

    Subscription subscription = mock(Subscription.class);
    when(subscription.getId()).thenReturn(uint(1));
    when(subscription.takesRequestsFrom(queue)).thenReturn(true);
    queue.addSubscription(subscription);

    var subscriptionLocked = new CountDownLatch(1);
    var handOverWaiting = new CountDownLatch(1);

    // Stand in for a transfer, which takes the Subscription off the queue's wait list while it
    // holds the Subscription's lock.
    Thread transfer =
        daemonThread(
            () -> {
              synchronized (subscription) {
                subscriptionLocked.countDown();
                Uninterruptibles.awaitUninterruptibly(handOverWaiting, 10, TimeUnit.SECONDS);

                queue.removeSubscription(subscription);
              }
            });
    transfer.start();
    assertTrue(subscriptionLocked.await(10, TimeUnit.SECONDS), "the transfer never started");

    PendingPublish pending = pendingPublish(1, 0);
    Thread publish = daemonThread(() -> queue.addRequest(pending));
    publish.start();
    awaitBlockedOn(publish, subscription);
    handOverWaiting.countDown();

    transfer.join(TimeUnit.SECONDS.toMillis(10));
    assertFalse(transfer.isAlive(), "the transfer is waiting for the queue's lock");

    publish.join(TimeUnit.SECONDS.toMillis(10));
    verify(subscription).onPublish(pending);
  }

  private static Thread daemonThread(Runnable runnable) {
    var thread = new Thread(runnable);
    thread.setDaemon(true);
    return thread;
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
    assertFailedWith(StatusCodes.Bad_SecureChannelIdInvalid, pending);
  }

  private static void assertFailedWith(long statusCode, PendingPublish pending) {
    CompletionException e =
        assertThrows(CompletionException.class, () -> pending.responseFuture.getNow(null));
    UaException cause = assertInstanceOf(UaException.class, e.getCause());

    assertEquals(statusCode, cause.getStatusCode().getValue());
  }
}
