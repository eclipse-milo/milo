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

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue.PendingPublish;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.StatusChangeNotification;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PublishQueueLifecycleTest {

  private final DefaultEncodingContext encoding = spy(new DefaultEncodingContext());
  private final Queue<Runnable> deliveries = new ArrayDeque<>();
  private final OpcUaServer server = mock(OpcUaServer.class, RETURNS_DEEP_STUBS);
  private final ServiceRequestContext context =
      mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);

  private SubscriptionManager manager;
  private Subscription subscription;
  private Runnable onClosing = () -> {};

  @BeforeEach
  void setUp() {
    when(server.getConfig().getLimits()).thenReturn(new OpcUaServerConfigLimits() {});
    when(server.getEncodingContext()).thenReturn(encoding);
    when(server.getSubscriptions()).thenReturn(new HashMap<>());
    doAnswer(invocation -> deliveries.add(invocation.getArgument(0)))
        .when(server.getConfig().getExecutor())
        .execute(any());

    manager = new SubscriptionManager(mock(Session.class), server);
    subscription = addSubscription(1, 0, () -> onClosing.run());
  }

  private Subscription addSubscription(int id, int priority, Runnable beforeRemoval) {
    var created =
        new Subscription(manager, uint(id), 1_000.0, 1, 10, 0, true, priority) {
          @Override
          public void setStateListener(StateListener listener) {
            if (listener == null) {
              super.setStateListener(null);
              return;
            }
            super.setStateListener(
                (s, previous, current) -> {
                  if (current == State.Closing) {
                    beforeRemoval.run();
                  }
                  listener.onStateChange(s, previous, current);
                });
          }
        };
    manager.addSubscription(created);
    server.getSubscriptions().put(created.getId(), created);
    return created;
  }

  // Part 4 §5.7.4.1 requires a fault for every outstanding request before CloseSession
  // returns, even when the client keeps the Subscription for a later transfer.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void closeAnswersMatchedAndQueuedRequestsBeforeTheExecutorRuns(boolean deleteSubscriptions) {
    CompletableFuture<PublishResponse> matched = match(1);
    CompletableFuture<PublishResponse> queued = publish(2);
    CompletableFuture<PublishResponse> racing =
        queued.handle((r, e) -> publish(3)).thenCompose(f -> f);
    assertFalse(deliveries.isEmpty());

    manager.sessionClosed(deleteSubscriptions);

    assertAll(
        () -> assertFailedWith(StatusCodes.Bad_SessionClosed, matched),
        () -> assertFailedWith(StatusCodes.Bad_SessionClosed, queued),
        () -> assertFailedWith(StatusCodes.Bad_SessionClosed, racing));
    runDeliveries();
  }

  // The Closing Subscription could match more requests while an earlier delivery was delayed.
  // Only one can carry Bad_Timeout. The rest used to wait forever (Part 4 §5.14.1.1, §5.14.5.3).
  @Test
  void expiryOfLastSubscriptionAnswersEveryRequest() throws Exception {
    var requests = new ArrayList<CompletableFuture<PublishResponse>>();

    // Submit after the last tick has decided to expire, before the manager removes the
    // Subscription. The first request matches the Late Subscription and waits on the executor.
    onClosing =
        () -> {
          for (int i = 1; i <= 4; i++) {
            requests.add(publish(i));
          }
        };

    expire(subscription);
    runDeliveries();

    assertTimeoutNotification(requests.get(0));
    for (int i = 1; i < 4; i++) {
      assertFailedWith(StatusCodes.Bad_NoSubscription, requests.get(i));
    }
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(5));
  }

  // Faulting the first request can resume a cycle that already took the second one. Without
  // reserving both faults before the first callback, the cycle could still send a keep-alive.
  @Test
  void runningCycleCannotAnswerWhileCloseIsCompletingEarlierRequests() {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = publish(2);
    PendingPublish taken = requireNonNull(manager.getPublishQueue().poll());
    first.whenComplete((r, e) -> subscription.onPublish(taken));

    manager.sessionClosed(false);

    assertFailedWith(StatusCodes.Bad_SessionClosed, second);
  }

  // Both deliveries are still on the executor when A expires. The second must be available
  // to B before B expires, even if neither of A's original deliveries has run.
  @Test
  void consecutiveExpiriesReclaimAllDelayedDeliveries() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = match(2);
    Subscription other = addWaiter(2, 0);

    expire(subscription);
    expire(other);

    assertTimeoutNotification(first);
    assertTimeoutNotification(second);
    assertEquals(other.getId(), second.get(0, TimeUnit.SECONDS).getSubscriptionId());
    runDeliveries();
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(3));
  }

  // A cancellation callback can submit a replacement before the queue sees the cancellation.
  // At capacity, counting the cancelled request would reject the oldest valid Publish.
  @Test
  void cancellingAndReplacingARequestDoesNotCauseOverflow() throws Exception {
    limitQueueToTwo();
    CompletableFuture<PublishResponse> first = publish(1);
    CompletableFuture<PublishResponse> cancelled = publish(2);
    CompletableFuture<PublishResponse> replacement =
        cancelled.handle((r, e) -> publish(3)).thenCompose(f -> f);

    cancelled.cancel(false);
    subscription.onPublishingTimer();

    assertEquals(subscription.getId(), first.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertFalse(replacement.isDone());
  }

  // A new Publish submitted by a successful timeout callback must not take the place
  // of an earlier delayed delivery already available for a waiting Subscription.
  @Test
  void timeoutCallbackCannotOvertakeAnEarlierRequest() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = match(2);
    Subscription other = addWaiter(2, 0);
    // An inline callback can start a delivery for another Subscription and deadlock
    // if the expiring Subscription still holds its publishing lock.
    CompletableFuture<Boolean> locked =
        first.thenApply(
            r -> Thread.holdsLock(subscription) || Thread.holdsLock(manager.getPublishQueue()));
    CompletableFuture<PublishResponse> next = first.thenCompose(r -> publish(3));

    expire(subscription);
    runDeliveries();

    assertTimeoutNotification(first);
    assertFalse(locked.get(0, TimeUnit.SECONDS));
    assertEquals(other.getId(), second.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertFalse(next.isDone());
  }

  // A keep-alive can win its own request, then close the Session from its callback.
  // Only the remaining Publish gets Bad_SessionClosed.
  @Test
  void closeFromAResponseKeepsTheCompletedPublish() throws Exception {
    CompletableFuture<PublishResponse> first = publish(1);
    CompletableFuture<PublishResponse> second = publish(2);
    first.thenRun(() -> manager.sessionClosed(false));

    subscription.onPublishingTimer();

    assertEquals(subscription.getId(), first.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertFailedWith(StatusCodes.Bad_SessionClosed, second);
  }

  // The waiting Subscription can expire from the first fault's callback. By then the
  // earlier timeout must have claimed its retry or the notifications arrive in reverse order.
  @Test
  void aFaultCallbackCannotTakeTheRetryForAnotherExpiry() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = match(2);
    Subscription other = addWaiter(2, 0);
    first.whenComplete((r, e) -> expire(other));
    failNextEncoding();

    expire(subscription);

    assertFailedWith(StatusCodes.Bad_InternalError, first);
    assertTimeoutNotification(second);
    assertEquals(subscription.getId(), second.get(0, TimeUnit.SECONDS).getSubscriptionId());
    CompletableFuture<PublishResponse> next = publish(3);
    assertTimeoutNotification(next);
    assertEquals(other.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A cancellation callback may run before the queue sees the cancelled recipient.
  // Even if it was already a retry, a new Publish must still be able to take the status.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void cancellationCallbackCanImmediatelyClaimTheTimeout(boolean retry) throws Exception {
    CompletableFuture<PublishResponse> first = retry ? match(1) : matchExpired();
    CompletableFuture<PublishResponse> cancelled = match(2);
    CompletableFuture<PublishResponse> replacement =
        cancelled.handle((r, e) -> publish(3)).thenCompose(f -> f);
    first.whenComplete((r, e) -> cancelled.cancel(false));
    if (retry) {
      failNextEncoding();
    }

    expire(subscription);

    assertFailedWith(retry ? StatusCodes.Bad_InternalError : StatusCodes.Bad_Timeout, first);
    assertTimeoutNotification(replacement);
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(4));
  }

  // A cancelled later request cannot reserve a failed notification. The replacement
  // from the fault callback must get it even before the cancelled action runs.
  @Test
  void failedStatusSkipsCancelledRecipientBeforeTheFaultCallback() throws Exception {
    CompletableFuture<PublishResponse> expired = matchExpired();
    CompletableFuture<PublishResponse> first = match(2);
    CompletableFuture<PublishResponse> cancelled = match(3);
    expired.whenComplete((r, e) -> cancelled.cancel(false));
    CompletableFuture<PublishResponse> replacement =
        first.handle((r, e) -> publish(4)).thenCompose(f -> f);
    failNextEncoding();

    expire(subscription);

    assertFailedWith(StatusCodes.Bad_InternalError, first);
    assertTimeoutNotification(replacement);
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(5));
  }

  // After two encoding failures and a cancelled retry, the fourth request must
  // still carry the timeout, even with two Subscriptions waiting for a Publish.
  @Test
  void timeoutRetriesBeforeEitherWaiterGetsARequest() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = match(2);
    CompletableFuture<PublishResponse> third = match(3);
    CompletableFuture<PublishResponse> fourth = match(4);
    Subscription b = addWaiter(2, 2);
    addWaiter(3, 1);
    first.whenComplete(
        (r, e) -> {
          second.cancel(false);
          failNextEncoding();
        });
    failNextEncoding();

    expire(subscription);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_InternalError, first);
    assertTrue(second.isCancelled());
    assertFailedWith(StatusCodes.Bad_InternalError, third);
    assertTimeoutNotification(fourth);
    CompletableFuture<PublishResponse> next = publish(5);
    runDeliveries();
    assertEquals(b.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A Normal Subscription that reached MaxNotificationsPerPublish is also waiting.
  // It needs the next Publish even though it has not entered the Late state.
  @Test
  void normalSubscriptionWithMoreNotificationsResumesAfterRetry() throws Exception {
    CompletableFuture<PublishResponse> failed = match(1);
    CompletableFuture<PublishResponse> retry = match(2);
    var other = new Subscription(manager, uint(2), 1_000.0, 1, 10, 1, true, 0);
    manager.addSubscription(other);
    var items =
        List.of(
            SamplingTestItems.item(server, manager.getSession(), "one"),
            SamplingTestItems.item(server, manager.getSession(), "two"));
    other.addMonitoredItems(List.copyOf(items));
    items.forEach(item -> item.setValue(new DataValue(new Variant(42))));
    CompletableFuture<PublishResponse> partial = publish(3);
    other.onPublishingTimer();
    assertTrue(partial.get(0, TimeUnit.SECONDS).getMoreNotifications());
    failNextEncoding();

    expire(subscription);

    assertFailedWith(StatusCodes.Bad_InternalError, failed);
    assertTimeoutNotification(retry);
    CompletableFuture<PublishResponse> remaining = publish(4);
    runDeliveries();
    assertEquals(other.getId(), remaining.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertFalse(remaining.get(0, TimeUnit.SECONDS).getMoreNotifications());
  }

  // When B expires inside A's timeout callback, the next request must carry
  // B's timeout. C can only use the request after that.
  @Test
  void nestedExpiryUsesTheOldestRemainingRequest() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = match(2);
    CompletableFuture<PublishResponse> third = match(3);
    var b = new ExpiringWaiter();
    Subscription c = addWaiter(3, 1);
    first.thenRun(b::finish);

    expire(subscription);
    runDeliveries();

    assertTimeoutNotification(first);
    assertTimeoutNotification(second);
    assertEquals(b.waiter.getId(), second.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertEquals(c.getId(), third.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertFalse(publish(4).isDone());
  }

  // A cancellation before dispatch leaves the waiting Subscription free to take
  // the replacement without another publishing tick.
  @Test
  void cancellingDuringTimeoutLeavesTheWaiterForTheNextRequest() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = match(2);
    Subscription other = addWaiter(2, 1);
    CompletableFuture<PublishResponse> replacement =
        first.thenCompose(
            r -> {
              second.cancel(false);
              return publish(3);
            });

    expire(subscription);
    runDeliveries();

    assertTimeoutNotification(first);
    assertEquals(other.getId(), replacement.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A request can expire during a callback. After rejecting it, the queue
  // must still give B the earliest usable request ahead of C.
  @Test
  void nestedExpiryRechecksOrderAfterRejectingAnExpiredRequest() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    subscription.onPublishingTimer();
    var timed = mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
    when(timed.receivedAtNanos()).thenReturn(System.nanoTime());
    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(2), uint(0), null, uint(60_000), null);
    CompletableFuture<PublishResponse> second =
        manager.publish(timed, new PublishRequest(header, null));
    CompletableFuture<PublishResponse> third = match(3);
    CompletableFuture<PublishResponse> fourth = match(4);
    var b = new ExpiringWaiter();
    Subscription c = addWaiter(3, 1);
    CompletableFuture<Void> nested =
        first.thenRun(
            () -> {
              when(timed.receivedAtNanos())
                  .thenReturn(System.nanoTime() - TimeUnit.HOURS.toNanos(1));
              b.finish();
            });

    expire(subscription);
    nested.get(0, TimeUnit.SECONDS);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_Timeout, second);
    assertTimeoutNotification(third);
    assertEquals(b.waiter.getId(), third.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertEquals(c.getId(), fourth.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A replacement submitted by a fault callback must respect the waiters'
  // priority and their original arrival order when priorities are equal.
  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void nestedRetryPreservesWaitingOrder(int priority) throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = match(2);
    CompletableFuture<PublishResponse> third = match(3);
    Subscription b = addWaiter(2, priority);
    Subscription c = addWaiter(3, 1);
    addWaiter(4, 1);
    failNextEncoding();
    CompletableFuture<PublishResponse> fourth =
        first
            .handle(
                (r, e) -> {
                  second.cancel(false);
                  return publish(4);
                })
            .thenCompose(f -> f);

    expire(subscription);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_InternalError, first);
    assertTrue(second.isCancelled());
    assertTimeoutNotification(third);
    assertEquals(b.getId(), fourth.get(0, TimeUnit.SECONDS).getSubscriptionId());
    CompletableFuture<PublishResponse> next = publish(5);
    runDeliveries();
    assertEquals(c.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A callback replaces a cancelled timeout recipient and submits one more Publish.
  // The second arrival must remain available if the replacement fails to encode,
  // even when a Late Subscription could otherwise use that request immediately.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void surplusWaitsForAReplacementTimeout(boolean waiting) throws Exception {
    CompletableFuture<PublishResponse> expired = matchExpired();
    CompletableFuture<PublishResponse> cancelled = match(2);
    Subscription other = waiting ? addWaiter(2, 1) : null;
    var arrivals = new ArrayList<CompletableFuture<PublishResponse>>();
    expired.whenComplete(
        (r, e) -> {
          cancelled.cancel(false);
          failNextEncoding();
          arrivals.add(publish(3));
          arrivals.add(publish(4));
        });

    expire(subscription);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_Timeout, expired);
    assertTrue(cancelled.isCancelled());
    assertFailedWith(StatusCodes.Bad_InternalError, arrivals.get(0));
    assertTimeoutNotification(arrivals.get(1));
    CompletableFuture<PublishResponse> next = publish(5);
    runDeliveries();
    if (other == null) {
      assertFailedWith(StatusCodes.Bad_NoSubscription, next);
    } else {
      assertEquals(other.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
    }
  }

  // A restored request has to survive a pending retry just as a new arrival does.
  @Test
  void returnDuringAReservedRetryCanCarryTheTimeout() throws Exception {
    CompletableFuture<PublishResponse> expired = matchExpired();
    CompletableFuture<PublishResponse> cancelled = match(2);
    CompletableFuture<PublishResponse> returned = publish(3);
    PublishQueue queue = manager.getPublishQueue();
    PendingPublish taken = requireNonNull(queue.poll());
    CompletableFuture<PublishResponse> failed =
        expired
            .handle(
                (r, e) -> {
                  cancelled.cancel(false);
                  failNextEncoding();
                  CompletableFuture<PublishResponse> request = publish(4);
                  queue.restoreRequest(taken);
                  return request;
                })
            .thenCompose(f -> f);

    expire(subscription);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_InternalError, failed);
    assertTimeoutNotification(returned);
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(5));
  }

  // Part 4 §5.14.1.2, row 27. The timeout has claimed the second Publish when the first
  // faults. A third Publish held for a possible retry is still queued and renews the waiter.
  @Test
  void onlyTheQueuedSurplusRenewsAWaitingSubscription() throws Exception {
    CompletableFuture<PublishResponse> expired = matchExpired();
    CompletableFuture<PublishResponse> reserved = match(2);
    Subscription other = addWaiter(2, 1);
    long before = other.getLifetimeCounter();
    var lifetimes = new ArrayList<Long>();

    CompletableFuture<PublishResponse> surplus =
        expired
            .handle(
                (r, e) -> {
                  other.onPublishingTimer();
                  lifetimes.add(other.getLifetimeCounter());

                  var next = publish(3);
                  other.onPublishingTimer();
                  lifetimes.add(other.getLifetimeCounter());
                  return next;
                })
            .thenCompose(f -> f);

    expire(subscription);
    runDeliveries();

    assertEquals(List.of(before - 1, other.getLifetimeCount()), lifetimes);
    assertTimeoutNotification(reserved);
    assertEquals(other.getId(), surplus.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // Extra requests held for retry must not bypass the configured queue limit.
  // At capacity the oldest one is rejected (Part 4 §5.14.5.1).
  @Test
  void surplusStillCountsAgainstCapacity() throws Exception {
    limitQueueToTwo();
    CompletableFuture<PublishResponse> expired = matchExpired();
    CompletableFuture<PublishResponse> cancelled = match(2);
    var arrivals = new ArrayList<CompletableFuture<PublishResponse>>();
    expired.whenComplete(
        (r, e) -> {
          cancelled.cancel(false);
          failNextEncoding();
          for (int i = 3; i <= 6; i++) {
            arrivals.add(publish(i));
          }
        });
    expire(subscription);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_InternalError, arrivals.get(0));
    assertFailedWith(StatusCodes.Bad_TooManyPublishRequests, arrivals.get(1));
    assertTimeoutNotification(arrivals.get(2));
    assertFailedWith(StatusCodes.Bad_NoSubscription, arrivals.get(3));
  }

  // An expiry inside a fault callback must not send a keep-alive ahead of
  // either timeout. The earlier reservation can still be cancelled.
  @Test
  void nestedExpiryCannotGiveSurplusAwayBeforeCancellation() throws Exception {
    CompletableFuture<PublishResponse> expired = matchExpired();
    CompletableFuture<PublishResponse> cancelled = match(2);
    var b = new ExpiringWaiter();
    Subscription c = addWaiter(3, 1);
    var surplus = new ArrayList<CompletableFuture<PublishResponse>>();
    expired.whenComplete(
        (r, e) -> {
          surplus.add(publish(3));
          surplus.add(publish(4));
          b.finish();
          cancelled.cancel(false);
        });

    expire(subscription);
    runDeliveries();

    assertTimeoutNotification(surplus.get(0));
    assertTimeoutNotification(surplus.get(1));
    assertEquals(subscription.getId(), surplus.get(0).get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertEquals(b.waiter.getId(), surplus.get(1).get(0, TimeUnit.SECONDS).getSubscriptionId());
    CompletableFuture<PublishResponse> next = publish(5);
    runDeliveries();
    assertEquals(c.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // Reclaimed deliveries enter the same reservation order as new requests.
  // A Normal Subscription ticking during a fault must not take a possible retry.
  @Test
  void normalTickCannotTakeReclaimedRequestAheadOfTimeout() throws Exception {
    CompletableFuture<PublishResponse> expired = matchExpired();
    CompletableFuture<PublishResponse> cancelled = match(2);
    CompletableFuture<PublishResponse> surplus = match(3);
    var other = new Subscription(manager, uint(2), 1_000.0, 1, 10, 0, true, 0);
    manager.addSubscription(other);
    expired.whenComplete(
        (r, e) -> {
          other.onPublishingTimer();
          cancelled.cancel(false);
        });

    expire(subscription);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_Timeout, expired);
    assertTrue(cancelled.isCancelled());
    assertTimeoutNotification(surplus);
    CompletableFuture<PublishResponse> next = publish(4);
    runDeliveries();
    assertEquals(other.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A successful timeout callback runs before its sender returns. A cancelled
  // surplus request must not keep later requests queued behind a completed status.
  @Test
  void completedTimeoutDoesNotHoldNewRequestsAtCapacity() throws Exception {
    limitQueueToTwo();
    CompletableFuture<PublishResponse> expired = matchExpired();
    CompletableFuture<PublishResponse> second = match(2);
    expired.whenComplete((r, e) -> publish(3).cancel(false));
    var arrivals = new ArrayList<CompletableFuture<PublishResponse>>();
    second.thenRun(
        () -> {
          arrivals.add(publish(4));
          arrivals.add(publish(5));
          arrivals.add(publish(6));
        });

    expire(subscription);
    runDeliveries();

    assertTimeoutNotification(second);
    assertEquals(3, arrivals.size());
    for (var arrival : arrivals) {
      assertFailedWith(StatusCodes.Bad_NoSubscription, arrival);
    }
  }

  // A repeated tick during a status retry must preserve the Subscription's
  // original place among waiters of the same priority.
  @Test
  void tickingWhileWaitingForRetryKeepsOriginalPriority() throws Exception {
    CompletableFuture<PublishResponse> failed = match(1);
    CompletableFuture<PublishResponse> retry = match(2);
    Subscription b = addWaiter(2, 1);
    Subscription c = addWaiter(3, 1);
    failNextEncoding();
    CompletableFuture<PublishResponse> surplus =
        failed
            .handle(
                (r, e) -> {
                  CompletableFuture<PublishResponse> next = publish(3);
                  b.onPublishingTimer();
                  return next;
                })
            .thenCompose(f -> f);

    expire(subscription);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_InternalError, failed);
    assertTimeoutNotification(retry);
    assertEquals(b.getId(), surplus.get(0, TimeUnit.SECONDS).getSubscriptionId());
    CompletableFuture<PublishResponse> next = publish(4);
    runDeliveries();
    assertEquals(c.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A successful timeout callback can tick a lower-priority Subscription while
  // both the earlier request and its higher-priority waiter are still queued.
  @Test
  void normalTickCannotOvertakeAnEarlierWaiter() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> second = match(2);
    Subscription b = addWaiter(2, 2);
    var c = new Subscription(manager, uint(3), 1_000.0, 1, 10, 0, true, 1);
    manager.addSubscription(c);
    CompletableFuture<Void> tick = first.thenRun(c::onPublishingTimer);

    expire(subscription);
    tick.get(0, TimeUnit.SECONDS);
    runDeliveries();

    assertTimeoutNotification(first);
    assertEquals(b.getId(), second.get(0, TimeUnit.SECONDS).getSubscriptionId());
    CompletableFuture<PublishResponse> third = publish(3);
    runDeliveries();
    assertEquals(c.getId(), third.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // An earlier request's fault can cancel the next delivery. The first waiter must
  // still receive the remaining Publish before any lower-priority Subscription.
  @Test
  void faultCancellingTheNextMatchPreservesWaiterPriority() throws Exception {
    CompletableFuture<PublishResponse> first = match(1);
    CompletableFuture<PublishResponse> expired = matchExpired(2);
    CompletableFuture<PublishResponse> cancelled = match(3);
    CompletableFuture<PublishResponse> last = match(4);
    Subscription b = addWaiter(2, 2);
    Subscription c = addWaiter(3, 1);
    CompletableFuture<Boolean> callback = expired.handle((r, e) -> cancelled.cancel(false));

    expire(subscription);
    runDeliveries();

    assertTimeoutNotification(first);
    assertFailedWith(StatusCodes.Bad_Timeout, expired);
    assertTrue(callback.get(0, TimeUnit.SECONDS));
    assertTrue(last.isDone(), "the first waiter lost its turn");
    assertEquals(b.getId(), last.get(0, TimeUnit.SECONDS).getSubscriptionId());
    CompletableFuture<PublishResponse> next = publish(5);
    runDeliveries();
    assertEquals(c.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // Even after dispatch, cancelling the matched request must not cost a Late
  // Subscription its turn while its delivery is waiting on the executor.
  @Test
  void cancelledExecutorDeliveryKeepsItsWaiter() throws Exception {
    Subscription b = addWaiter(2, 2);
    CompletableFuture<PublishResponse> cancelled = publish(1);
    CompletableFuture<PublishResponse> queued = publish(2);

    cancelled.cancel(false);
    subscription.onPublishingTimer();
    runDeliveries();

    assertTrue(queued.isDone(), "queued Publish never reached the waiter");
    assertEquals(b.getId(), queued.get(0, TimeUnit.SECONDS).getSubscriptionId());
    CompletableFuture<PublishResponse> next = publish(3);
    runDeliveries();
    assertEquals(subscription.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A second delivery can be cancelled just before its Subscription sends an earlier
  // keep-alive. The next waiter must get the queued Publish without another timer tick.
  @Test
  void earlierDeliveryReleasesTheCancelledWaitersTurn() throws Exception {
    Subscription b = addWaiter(2, 2);
    CompletableFuture<PublishResponse> first = publish(1);
    b.onPublishingTimer();
    CompletableFuture<PublishResponse> cancelled = publish(2);
    cancelled.cancel(false);
    Subscription c = addWaiter(3, 1);
    CompletableFuture<PublishResponse> queued = publish(3);

    runDeliveries();

    assertEquals(b.getId(), first.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertTrue(queued.isDone(), "second waiter was blocked by an obsolete match");
    assertEquals(c.getId(), queued.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // Removing the last Subscription must detach every queued Publish before a fault
  // callback can create another Subscription, even if one request has expired.
  @Test
  void lastDeletionDrainsPastExpiredRequestsBeforeCallbacks() throws Exception {
    var first = publish(1);
    var expired = publishExpired(2);
    var last = publish(3);
    var created = first.handle((r, e) -> addSubscription(2, 0, () -> {}));

    var header =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(4), uint(0), null, uint(0), null);
    manager
        .deleteSubscriptions(
            new DeleteSubscriptionsRequest(header, new UInteger[] {subscription.getId()}))
        .get(0, TimeUnit.SECONDS);
    created.get(0, TimeUnit.SECONDS).onPublishingTimer();

    assertFailedWith(StatusCodes.Bad_NoSubscription, first);
    assertFailedWith(StatusCodes.Bad_Timeout, expired);
    assertFailedWith(StatusCodes.Bad_NoSubscription, last);
  }

  // A stale handoff cannot consume the place a later tick has already secured
  // ahead of another Subscription at the same priority.
  @Test
  void staleHandoffPreservesTheNextWaitingTurn() throws Exception {
    var stale = match(1);
    subscription.onPublishingTimer();
    Subscription other = addWaiter(2, 0);
    when(manager.getSession().getSecureChannelId()).thenReturn(2L);
    manager.getPublishQueue().discardStaleRequests();
    runDeliveries();
    assertFailedWith(StatusCodes.Bad_SecureChannelIdInvalid, stale);

    when(context.getSecureChannel().getChannelId()).thenReturn(2L);
    var first = publish(2);
    var second = publish(3);
    runDeliveries();

    assertEquals(subscription.getId(), first.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertEquals(other.getId(), second.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  private void limitQueueToTwo() {
    when(server.getConfig().getLimits())
        .thenReturn(
            new OpcUaServerConfigLimits() {
              @Override
              public UInteger getMaxPublishRequestsPerSession() {
                return uint(2);
              }
            });
  }

  // B's timer must already have decided to expire before A returns usable requests.
  // Let A's callback release B at the point where its manager removes it from the queue.
  private final class ExpiringWaiter {
    final Subscription waiter;
    private final CompletableFuture<Void> resume = new CompletableFuture<>();
    private final CompletableFuture<Void> finished;

    ExpiringWaiter() {
      var closing = new CompletableFuture<Void>();
      waiter =
          addSubscription(
              2,
              2,
              () -> {
                closing.complete(null);
                resume.orTimeout(5, TimeUnit.SECONDS).join();
              });
      finished = CompletableFuture.runAsync(() -> expire(waiter));
      closing.orTimeout(5, TimeUnit.SECONDS).join();
    }

    void finish() {
      resume.complete(null);
      finished.orTimeout(5, TimeUnit.SECONDS).join();
    }
  }

  private Subscription addWaiter(int id, int priority) {
    var other = new Subscription(manager, uint(id), 1_000.0, 1, 10, 0, true, priority);
    manager.addSubscription(other);
    other.onPublishingTimer();
    return other;
  }

  private CompletableFuture<PublishResponse> matchExpired() {
    return matchExpired(1);
  }

  private CompletableFuture<PublishResponse> matchExpired(int handle) {
    subscription.onPublishingTimer();
    return publishExpired(handle);
  }

  private CompletableFuture<PublishResponse> publishExpired(int handle) {
    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(handle), uint(0), null, uint(1), null);
    when(context.receivedAtNanos()).thenReturn(System.nanoTime() - TimeUnit.SECONDS.toNanos(2));
    return manager.publish(context, new PublishRequest(header, null));
  }

  private void failNextEncoding() {
    doThrow(new IllegalStateException("codec failure"))
        .doCallRealMethod()
        .when(encoding)
        .getDataTypeManager();
  }

  private static void expire(Subscription subscription) {
    long ticks = subscription.getLifetimeCounter();
    for (long i = 0; i < ticks; i++) {
      subscription.onPublishingTimer();
    }
  }

  // Match a Late Subscription but leave the delivery on the controlled executor.
  private CompletableFuture<PublishResponse> match(int handle) {
    subscription.onPublishingTimer();
    return publish(handle);
  }

  private CompletableFuture<PublishResponse> publish(int handle) {
    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(handle), uint(0), null, uint(0), null);
    return manager.publish(context, new PublishRequest(header, null));
  }

  private void runDeliveries() {
    while (!deliveries.isEmpty()) {
      deliveries.remove().run();
    }
  }

  private static void assertTimeoutNotification(CompletableFuture<PublishResponse> result)
      throws Exception {
    PublishResponse response = result.get(0, TimeUnit.SECONDS);
    ExtensionObject[] data =
        requireNonNull(response.getNotificationMessage().getNotificationData());
    assertEquals(1, data.length);
    StatusChangeNotification change =
        assertInstanceOf(
            StatusChangeNotification.class, data[0].decode(DefaultEncodingContext.INSTANCE));
    assertEquals(StatusCodes.Bad_Timeout, change.getStatus().value());
  }

  private static void assertFailedWith(long status, CompletableFuture<PublishResponse> result) {
    var error = assertThrows(ExecutionException.class, () -> result.get(0, TimeUnit.SECONDS));
    var cause = assertInstanceOf(UaException.class, error.getCause());
    assertEquals(status, cause.getStatusCode().value());
  }
}
