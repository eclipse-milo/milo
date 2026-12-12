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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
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

class PublishQueueTransferTest {

  private final Queue<Runnable> deliveries = new ArrayDeque<>();
  private final OpcUaServer server = mock(OpcUaServer.class, RETURNS_DEEP_STUBS);
  private final ServiceRequestContext context =
      mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
  private final Session previous = mock(Session.class, RETURNS_DEEP_STUBS);
  private final Session current = mock(Session.class, RETURNS_DEEP_STUBS);

  private Subscription subscription;

  @BeforeEach
  void setUp() throws UaException {
    when(server.getConfig().getLimits()).thenReturn(new OpcUaServerConfigLimits() {});
    when(server.getEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getSessionManager().getSession(any(), any())).thenReturn(current);
    doAnswer(invocation -> deliveries.add(invocation.getArgument(0)))
        .when(server.getConfig().getExecutor())
        .execute(any());

    for (Session session : List.of(previous, current)) {
      when(session.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
      var manager = new SubscriptionManager(session, server);
      when(session.getSubscriptionManager()).thenReturn(manager);
    }

    subscription = createSubscription(1);
    when(server.getSubscriptions()).thenReturn(Map.of(subscription.getId(), subscription));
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

  private void transfer() throws UaException {
    assertEquals(StatusCode.GOOD, transferResult());
  }

  private StatusCode transferResult() throws UaException {
    var request =
        new TransferSubscriptionsRequest(header(10), new UInteger[] {subscription.getId()}, false);
    TransferSubscriptionsResponse response =
        new DefaultSubscriptionServiceSet(server).onTransferSubscriptions(context, request);

    return requireNonNull(response.getResults())[0].getStatusCode();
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
