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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.server.DataItemListener;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SubscriptionListener;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.StatusChangeNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsResponse;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PublishQueueTransferTest {

  private final Queue<Runnable> deliveries = new ArrayDeque<>();
  private final OpcUaServer server = mock(OpcUaServer.class, RETURNS_DEEP_STUBS);
  private final SubscriptionListener subscriptionListener = mock(SubscriptionListener.class);
  private final DataItemListener dataItemListener = new DataItemListener() {};
  private final ServiceRequestContext context =
      mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
  private final Session previous = mock(Session.class, RETURNS_DEEP_STUBS);
  private final Session current = mock(Session.class, RETURNS_DEEP_STUBS);

  private final DefaultEncodingContext encoding = spy(new DefaultEncodingContext());

  private Subscription subscription;

  @BeforeEach
  void setUp() throws UaException {
    when(server.getConfig().getLimits()).thenReturn(new OpcUaServerConfigLimits() {});
    when(server.getEncodingContext()).thenReturn(encoding);
    when(server.getSessionManager().getSession(any(), any())).thenReturn(current);
    doAnswer(invocation -> deliveries.add(invocation.getArgument(0)))
        .when(server.getConfig().getExecutor())
        .execute(any());

    for (Session session : List.of(previous, current)) {
      when(session.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
      var manager =
          new SubscriptionManager(session, server, subscriptionListener, dataItemListener);
      when(session.getSubscriptionManager()).thenReturn(manager);
    }

    subscription = createSubscription(1);
    when(server.getSubscriptions())
        .thenReturn(new HashMap<>(Map.of(subscription.getId(), subscription)));
  }

  // A Late Subscription used to stay on its old Session's wait list. Even after the transfer
  // status, the next Publish on that Session could take a value sampled for the new owner.
  @Test
  void formerSessionGetsOnlyTheTransferStatus() throws Exception {
    subscription.onPublishingTimer();
    transfer();

    MonitoredDataItem item = SamplingTestItems.item(server, current, "value");
    subscription.addMonitoredItems(List.of(item));
    item.setValue(new DataValue(new Variant(42)));

    assertTransferred(publish(previous, 1));
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 2));

    CompletableFuture<PublishResponse> next = publish(current, 3);
    subscription.onPublishingTimer();
    runDeliveries();

    var change = assertInstanceOf(DataChangeNotification.class, notification(next));
    assertEquals(42, requireNonNull(change.getMonitoredItems())[0].getValue().value().value());
  }

  // Once the executor has a match, removing the wait-list entry is too late. The old Session
  // can still use that request for a different Late Subscription.
  @Test
  void matchedRequestGoesToAnotherSubscriptionOfTheFormerSession() throws Exception {
    Subscription other = createSubscription(2);
    subscription.onPublishingTimer();
    CompletableFuture<PublishResponse> matched = publish(previous, 1);

    transfer();
    assertTransferred(publish(previous, 2));
    other.onPublishingTimer();
    runDeliveries();

    assertEquals(other.getId(), matched.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // Part 4 §5.14.7.1 requires a transfer status even if the only request was already matched.
  @Test
  void matchedRequestCanCarryTheTransferStatus() throws Exception {
    subscription.onPublishingTimer();
    CompletableFuture<PublishResponse> matched = publish(previous, 1);

    transfer();
    runDeliveries();

    assertTransferred(matched);
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 2));
  }

  // Part 4 §5.14.5.3 applies to requests already outstanding when the last Subscription moves.
  @Test
  void lastTransferAnswersRemainingQueuedRequests() throws Exception {
    CompletableFuture<PublishResponse> first = publish(previous, 1);
    CompletableFuture<PublishResponse> second = publish(previous, 2);

    transfer();

    assertTransferred(first);
    assertFailedWith(StatusCodes.Bad_NoSubscription, second);
  }

  // A Late Subscription can match another request at each tick while earlier deliveries still
  // wait on the executor. Restoring either at the head or at the tail would reject the wrong
  // request on overflow. Part 4 §5.14.5.1 requires returning the oldest.
  @Test
  void requestsMatchedBeforeTransferKeepTheirOrderAcrossOverflow() throws Exception {
    limitQueueToTwo();
    Subscription other = createSubscription(2);
    subscription.onPublishingTimer();
    CompletableFuture<PublishResponse> first = publish(previous, 1);
    subscription.onPublishingTimer();
    CompletableFuture<PublishResponse> second = publish(previous, 2);

    transfer();
    assertTransferred(publish(previous, 3));
    CompletableFuture<PublishResponse> newest = publish(previous, 4);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_TooManyPublishRequests, first);

    other.onPublishingTimer();
    assertEquals(other.getId(), second.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertFalse(newest.isDone());

    other.onPublishingTimer();
    assertEquals(other.getId(), newest.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // Part 4 §5.14.1.2, row 23. A client can recover a detached Subscription on its last
  // tick. It must have a full lifetime to send its first Publish on the new Session.
  @Test
  void successfulTransferRenewsADetachedSubscriptionOnItsLastTick() {
    previous.getSubscriptionManager().sessionClosed(false);
    for (long tick = 1; tick < subscription.getLifetimeCount(); tick++) {
      subscription.onPublishingTimer();
    }
    assertEquals(1, subscription.getLifetimeCounter());

    transfer();

    assertEquals(subscription.getLifetimeCount(), subscription.getLifetimeCounter());
    subscription.onPublishingTimer();
    assertEquals(
        subscription, current.getSubscriptionManager().getSubscription(subscription.getId()));
  }

  // Part 4 §5.14.7.4 and §5.14.1.2 row 22: the current owner only renews the lifetime.
  // Removing and reattaching the last Subscription used one Publish for a transfer status
  // and faulted the rest with Bad_NoSubscription.
  @Test
  void transferToTheCurrentSessionRenewsTheLifetimeAndLeavesPublishRequestsAlone()
      throws Exception {
    when(server.getSessionManager().getSession(any(), any())).thenReturn(previous);
    subscription.onPublishingTimer();
    CompletableFuture<PublishResponse> matched = publish(previous, 1);
    CompletableFuture<PublishResponse> first = publish(previous, 2);
    CompletableFuture<PublishResponse> second = publish(previous, 3);

    StatusCode result = transferResult();

    assertFalse(second.isDone(), "the last Subscription was temporarily removed");
    assertFalse(first.isDone(), "a transfer status consumed a Publish request");
    assertEquals(StatusCodes.Bad_NothingToDo, result.value());
    assertEquals(subscription.getLifetimeCount(), subscription.getLifetimeCounter());

    runDeliveries();
    assertEquals(subscription.getId(), matched.get(0, TimeUnit.SECONDS).getSubscriptionId());

    subscription.onPublishingTimer();
    assertEquals(subscription.getId(), first.get(0, TimeUnit.SECONDS).getSubscriptionId());

    subscription.onPublishingTimer();
    assertEquals(subscription.getId(), second.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // An expired Publish can trigger a transfer from its completion callback. Once the
  // publishing cycle has taken the next request it must answer before that transfer runs.
  @Test
  void expiredRequestCannotTransferTheSubscriptionDuringPoll() throws Exception {
    var expiredHeader =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(1), null);
    when(context.receivedAtNanos()).thenReturn(System.nanoTime() - TimeUnit.SECONDS.toNanos(2));
    CompletableFuture<PublishResponse> expired =
        previous.getSubscriptionManager().publish(context, new PublishRequest(expiredHeader, null));
    CompletableFuture<PublishResponse> next = publish(previous, 2);
    CompletableFuture<Boolean> callback =
        expired.handle((r, e) -> {
          boolean answered = next.isDone();
          transfer();
          return answered;
        });

    subscription.onPublishingTimer();

    assertFailedWith(StatusCodes.Bad_Timeout, expired);
    assertTrue(callback.get(0, TimeUnit.SECONDS), "transfer overtook the next response");
    assertEquals(subscription.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertTransferred(publish(previous, 3));
  }

  // A request returned after transfer lost the notification on an encoding failure.
  // The callback on the fault can issue the next Publish before the executor task returns.
  @Test
  void failedTransferStatusIsAvailableToTheFaultCallback() throws Exception {
    subscription.onPublishingTimer();
    CompletableFuture<PublishResponse> first = publish(previous, 1);
    CompletableFuture<PublishResponse> retry =
        first.handle((r, e) -> publish(previous, 2)).thenCompose(f -> f);
    transfer();

    failNextEncoding(new UaSerializationException(StatusCodes.Bad_EncodingError, "bad encoding"));
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_EncodingError, first);
    assertTransferred(retry);
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 3));
  }

  // A Publish arriving directly can also fail to encode a waiting status change. Keep
  // that change ahead of any later notification, even for errors without a UA status.
  @Test
  void failedDirectPublishPreservesStatusOrder() throws Exception {
    transfer();
    Subscription other = createSubscription(2);
    SubscriptionManager manager = previous.getSubscriptionManager();
    manager.sendStatusChangeNotification(other, new StatusCode(StatusCodes.Bad_Timeout));
    manager.removeSubscription(other.getId());

    failNextEncoding(new IllegalStateException("codec failure"));
    assertFailedWith(StatusCodes.Bad_InternalError, publish(previous, 1));

    assertTransferred(publish(previous, 2));
    var change =
        assertInstanceOf(StatusChangeNotification.class, notification(publish(previous, 3)));
    assertEquals(StatusCodes.Bad_Timeout, change.getStatus().value());
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 4));
  }

  // A Publish fault callback can transfer a Subscription as the Session closes. The
  // registry must already exclude Subscriptions selected for deletion (Part 4 §5.7.4.1).
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void closeHonorsDeletionBeforeAResponseCanTransfer(boolean delete) throws Exception {
    CompletableFuture<PublishResponse> first = publish(previous, 1);
    CompletableFuture<StatusCode> transfer = first.handle((r, e) -> transferResult());

    previous.getSubscriptionManager().sessionClosed(delete);

    assertFailedWith(StatusCodes.Bad_SessionClosed, first);
    assertEquals(
        delete ? StatusCodes.Bad_SubscriptionIdInvalid : StatusCode.GOOD.value(),
        transfer.get(0, TimeUnit.SECONDS).value());
    assertEquals(!delete, server.getSubscriptions().containsKey(subscription.getId()));
  }

  // A concurrent Publish on the former Session must leave a retry for a transfer status
  // still being encoded. Only a successful response or Session close releases that obligation.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void transferEncodingKeepsTheNextRequestForRetry(boolean close) throws Exception {
    CompletableFuture<PublishResponse> first = publish(previous, 1);
    CompletableFuture<PublishResponse> second = publish(previous, 2);
    var started = new CompletableFuture<Void>();
    var resume = new CompletableFuture<Void>();
    doAnswer(
            call -> {
              started.complete(null);
              resume.get(5, TimeUnit.SECONDS);
              throw new IllegalStateException("codec failure");
            })
        .doCallRealMethod()
        .when(encoding)
        .getDataTypeManager();

    CompletableFuture<Void> transfer = CompletableFuture.runAsync(this::transfer);
    CompletableFuture<PublishResponse> third;
    try {
      started.get(5, TimeUnit.SECONDS);
      third = publish(previous, 3);
      if (close) {
        previous.getSubscriptionManager().sessionClosed(false);
      }
    } finally {
      resume.complete(null);
    }
    transfer.get(5, TimeUnit.SECONDS);

    if (close) {
      assertFailedWith(StatusCodes.Bad_SessionClosed, first);
      assertFailedWith(StatusCodes.Bad_SessionClosed, second);
      assertFailedWith(StatusCodes.Bad_SessionClosed, third);
    } else {
      assertFailedWith(StatusCodes.Bad_InternalError, first);
      assertTransferred(second);
      assertFailedWith(StatusCodes.Bad_NoSubscription, third);
      assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 4));
    }
  }

  // Two status encodings can overlap. Retrying failures in completion order must
  // not reverse the original notification order or deliver a notification twice.
  @Test
  void overlappingEncodingFailuresPreserveStatusOrder() throws Exception {
    Subscription other = createSubscription(2);
    SubscriptionManager manager = previous.getSubscriptionManager();
    manager.sendStatusChangeNotification(
        subscription, new StatusCode(StatusCodes.Good_SubscriptionTransferred));
    manager.sendStatusChangeNotification(other, new StatusCode(StatusCodes.Bad_Timeout));
    manager.removeSubscription(subscription.getId());
    manager.removeSubscription(other.getId());
    var started = new CompletableFuture<Void>();
    var release = new CompletableFuture<Void>();
    var finished = new CompletableFuture<Void>();
    var order = new AtomicInteger();
    doAnswer(
            call -> {
              int attempt = order.incrementAndGet();
              if (attempt == 1) {
                started.complete(null);
                release.get(5, TimeUnit.SECONDS);
              } else if (attempt == 2) {
                release.complete(null);
                finished.get(5, TimeUnit.SECONDS);
              }
              if (attempt < 3) {
                throw new IllegalStateException("codec failed");
              }
              return call.callRealMethod();
            })
        .when(encoding)
        .getDataTypeManager();

    CompletableFuture<PublishResponse> first =
        CompletableFuture.supplyAsync(() -> publish(previous, 1)).thenCompose(f -> f);
    first.whenComplete((r, e) -> finished.complete(null));
    started.get(5, TimeUnit.SECONDS);
    CompletableFuture<PublishResponse> second = publish(previous, 2);
    assertFailedWith(StatusCodes.Bad_InternalError, second);
    assertFailedWith(StatusCodes.Bad_InternalError, first);

    assertTransferred(publish(previous, 3));
    var change =
        assertInstanceOf(StatusChangeNotification.class, notification(publish(previous, 4)));
    assertEquals(StatusCodes.Bad_Timeout, change.getStatus().value());
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 5));
  }

  // Both a response and an encoding fault can re-enter TransferSubscriptions. The
  // old Session's callback must already see the committed owner (Part 4 §5.14.7.4).
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aQueuedTransferStatusCannotTransferTheSubscriptionTwice(boolean failEncoding)
      throws Exception {
    CompletableFuture<PublishResponse> first = publish(previous, 1);
    CompletableFuture<PublishResponse> next = publish(previous, 2);
    CompletableFuture<Boolean> unlocked =
        next.handle((r, e) ->
            !Thread.holdsLock(subscription)
                && !Thread.holdsLock(previous.getSubscriptionManager().getPublishQueue()));
    CompletableFuture<StatusCode> repeated = first.handle((r, e) -> transferResult());
    if (failEncoding) {
      failNextEncoding(new UaSerializationException(StatusCodes.Bad_EncodingError, "bad encoding"));
    }

    transfer();

    assertEquals(StatusCodes.Bad_NothingToDo, repeated.get(0, TimeUnit.SECONDS).value());
    assertTrue(unlocked.get(0, TimeUnit.SECONDS));
    if (failEncoding) {
      assertFailedWith(StatusCodes.Bad_EncodingError, first);
      assertTransferred(next);
    } else {
      assertTransferred(first);
      assertFailedWith(StatusCodes.Bad_NoSubscription, next);
    }
    PublishResponse sent = (failEncoding ? next : first).get(0, TimeUnit.SECONDS);
    assertEquals(uint(failEncoding ? 2 : 1), sent.getResponseHeader().getRequestHandle());
    assertEquals(uint(1), sent.getNotificationMessage().getSequenceNumber());
    CompletableFuture<PublishResponse> live = publish(current, 4);
    subscription.onPublishingTimer();
    assertEquals(
        uint(2), live.get(0, TimeUnit.SECONDS).getNotificationMessage().getSequenceNumber());
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 3));
  }

  // When A's timeout callback transfers the last Subscription, a failed
  // transfer status must use the third request before it can be faulted.
  @Test
  void transferFromTimeoutCallbackRetriesBeforeFaultingSurplus() throws Exception {
    Subscription a = createSubscription(2);
    CompletableFuture<PublishResponse> first = match(a, 1);
    CompletableFuture<PublishResponse> second = match(a, 2);
    CompletableFuture<PublishResponse> third = match(a, 3);
    subscription.onPublishingTimer();
    CompletableFuture<Void> transferred =
        first.thenRun(() -> {
          failNextEncoding(new IllegalStateException("codec failure"));
          transfer();
        });

    expire(a);
    transferred.get(0, TimeUnit.SECONDS);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_InternalError, second);
    assertTransferred(third);
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 4));
  }

  // Expiry can release a request while a transfer is removing its former owner.
  // The transfer status must wait for the new owner to be installed.
  @Test
  void expiryCannotSendStatusBeforeTransferCommits() throws Exception {
    Subscription a = createSubscription(2);
    CompletableFuture<PublishResponse> first = match(a, 1);
    CompletableFuture<PublishResponse> second = match(a, 2);
    subscription.onPublishingTimer();
    var detached = new CompletableFuture<Void>();
    var releaseTransfer = new CompletableFuture<Void>();
    var premature = new CompletableFuture<Boolean>();
    second.whenComplete((r, e) -> releaseTransfer.complete(null));
    doAnswer(
            call -> {
              if (call.getArgument(0) == subscription) {
                detached.complete(null);
                releaseTransfer.get(5, TimeUnit.SECONDS);
                premature.complete(second.isDone());
              }
              return null;
            })
        .when(subscriptionListener)
        .onSubscriptionDeleted(any());

    // Waiting on first itself can run its callback on the thread that must start the transfer.
    var callbackStarted = new CompletableFuture<Void>();
    CompletableFuture<Void> callback =
        first.thenRun(() -> {
          callbackStarted.complete(null);
          detached.orTimeout(5, TimeUnit.SECONDS).join();
        });

    CompletableFuture<Void> expiry =
        CompletableFuture.runAsync(() -> expire(a))
            .whenComplete((r, e) -> releaseTransfer.complete(null));
    callbackStarted.get(5, TimeUnit.SECONDS);
    transfer();
    expiry.get(5, TimeUnit.SECONDS);
    callback.get(0, TimeUnit.SECONDS);

    assertFalse(premature.get(0, TimeUnit.SECONDS));
    assertTransferred(second);
    runDeliveries();
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 3));
  }

  // The first fault callback transfers B, then cancels A's retry. The remaining
  // requests must carry A's timeout and B's transfer status before C gets a turn.
  @Test
  void transferCannotPassAnEarlierReservedTimeout() throws Exception {
    Subscription a = createSubscription(2);
    CompletableFuture<PublishResponse> first = match(a, 1);
    CompletableFuture<PublishResponse> second = match(a, 2);
    CompletableFuture<PublishResponse> third = match(a, 3);
    CompletableFuture<PublishResponse> fourth = match(a, 4);
    subscription.onPublishingTimer();
    Subscription c = createSubscription(3);
    c.onPublishingTimer();
    failNextEncoding(new IllegalStateException("codec failure"));
    CompletableFuture<Boolean> cancelled =
        first.handle((r, e) -> {
          transfer();
          return second.cancel(false);
        });

    expire(a);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_InternalError, first);
    assertTrue(cancelled.get(0, TimeUnit.SECONDS));
    var change = assertInstanceOf(StatusChangeNotification.class, notification(third));
    assertEquals(StatusCodes.Bad_Timeout, change.getStatus().value());
    assertEquals(a.getId(), third.get(0, TimeUnit.SECONDS).getSubscriptionId());
    assertTransferred(fourth);
    assertEquals(subscription.getId(), fourth.get(0, TimeUnit.SECONDS).getSubscriptionId());

    CompletableFuture<PublishResponse> next = publish(previous, 5);
    runDeliveries();
    assertEquals(c.getId(), next.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // A fresh Publish or a replacement can arrive after detach but before commit.
  // Both must wait for the new owner even without a preselected recipient.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void publishArrivingWhileTransferCommitsIsDeferred(boolean cancelOriginal) throws Exception {
    CompletableFuture<PublishResponse> original = cancelOriginal ? publish(previous, 1) : null;
    var observed = new CompletableFuture<Boolean>();
    var result = new CompletableFuture<CompletableFuture<PublishResponse>>();
    doAnswer(
            call -> {
              if (call.getArgument(0) == subscription) {
                if (original != null) {
                  original.cancel(false);
                }
                CompletableFuture<PublishResponse> request = publish(previous, 2);
                observed.complete(request.isDone());
                result.complete(request);
              }
              return null;
            })
        .when(subscriptionListener)
        .onSubscriptionDeleted(any());

    transfer();

    assertFalse(observed.get(0, TimeUnit.SECONDS));
    assertTransferred(result.get(0, TimeUnit.SECONDS));
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 3));
  }

  // A transfer can release its status while an earlier timeout is still reserved.
  // An additional Publish must remain available if that timeout's retry fails.
  @Test
  void surplusDuringTransferCanCarryTheSecondStatus() throws Exception {
    Subscription a = createSubscription(2);
    CompletableFuture<PublishResponse> first = match(a, 1);
    CompletableFuture<PublishResponse> second = match(a, 2);
    CompletableFuture<PublishResponse> third = match(a, 3);
    subscription.onPublishingTimer();
    failNextEncoding(new IllegalStateException("first failure"));
    CompletableFuture<PublishResponse> fourth =
        first
            .handle((r, e) -> {
              failNextEncoding(new IllegalStateException("second failure"));
              transfer();
              return publish(previous, 4);
            })
            .thenCompose(f -> f);

    expire(a);
    runDeliveries();

    assertFailedWith(StatusCodes.Bad_InternalError, first);
    assertFailedWith(StatusCodes.Bad_InternalError, second);
    var change = assertInstanceOf(StatusChangeNotification.class, notification(third));
    assertEquals(StatusCodes.Bad_Timeout, change.getStatus().value());
    assertTransferred(fourth);
    assertFailedWith(StatusCodes.Bad_NoSubscription, publish(previous, 5));
  }

  private CompletableFuture<PublishResponse> match(Subscription source, int handle) {
    source.onPublishingTimer();
    return publish(previous, handle);
  }

  private static void expire(Subscription subscription) {
    long ticks = subscription.getLifetimeCounter();
    for (long i = 0; i < ticks; i++) {
      subscription.onPublishingTimer();
    }
  }

  private void failNextEncoding(RuntimeException failure) {
    doThrow(failure).doCallRealMethod().when(encoding).getDataTypeManager();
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

  private Subscription createSubscription(int id) {
    SubscriptionManager manager = previous.getSubscriptionManager();
    var created = new Subscription(manager, uint(id), 1_000.0, 1, 60, 0, true, 0);
    manager.addSubscription(created);
    return created;
  }

  private void transfer() {
    assertEquals(StatusCode.GOOD, transferResult());
  }

  private StatusCode transferResult() {
    var request =
        new TransferSubscriptionsRequest(header(10), new UInteger[] {subscription.getId()}, false);
    try {
      TransferSubscriptionsResponse response =
          new DefaultSubscriptionServiceSet(server, dataItemListener)
              .onTransferSubscriptions(context, request);
      return requireNonNull(response.getResults())[0].getStatusCode();
    } catch (UaException e) {
      throw new AssertionError(e);
    }
  }

  private CompletableFuture<PublishResponse> publish(Session session, int handle) {
    return session
        .getSubscriptionManager()
        .publish(context, new PublishRequest(header(handle), null));
  }

  private static RequestHeader header(int handle) {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(handle), uint(0), null, uint(0), null);
  }

  private void runDeliveries() {
    while (!deliveries.isEmpty()) {
      deliveries.remove().run();
    }
  }

  private static Object notification(CompletableFuture<PublishResponse> result) throws Exception {
    PublishResponse response = result.get(0, TimeUnit.SECONDS);
    ExtensionObject[] data =
        requireNonNull(response.getNotificationMessage().getNotificationData());
    assertEquals(1, data.length);

    return data[0].decode(DefaultEncodingContext.INSTANCE);
  }

  private static void assertTransferred(CompletableFuture<PublishResponse> result)
      throws Exception {
    var change = assertInstanceOf(StatusChangeNotification.class, notification(result));
    assertEquals(StatusCodes.Good_SubscriptionTransferred, change.getStatus().value());
  }

  private static void assertFailedWith(long status, CompletableFuture<PublishResponse> result) {
    var error = assertThrows(ExecutionException.class, () -> result.get(0, TimeUnit.SECONDS));
    var cause = assertInstanceOf(UaException.class, error.getCause());
    assertEquals(status, cause.getStatusCode().value());
  }
}
