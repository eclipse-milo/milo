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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.server.DataItemListener;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SubscriptionListener;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.StatusChangeNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What TransferSubscriptions verifies under the Subscription's lock before it moves anything. The
 * read access check for the new Session runs outside that lock, so the tests change the
 * Subscription from inside the check, where a concurrent request would.
 */
class SubscriptionTransferValidationTest {

  private static final UInteger ID = uint(1);

  private final OpcUaServer server = mock(OpcUaServer.class, RETURNS_DEEP_STUBS);
  private final DataItemListener dataItemListener = new DataItemListener() {};
  private final ServiceRequestContext context =
      mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
  private final Session source = mock(Session.class, RETURNS_DEEP_STUBS);
  private final Session destination = mock(Session.class, RETURNS_DEEP_STUBS);
  private final MonitoredDataItem first = SamplingTestItems.item(server, source, "first");

  private Subscription subscription;

  @BeforeEach
  void setUp() throws Exception {
    when(server.getConfig().getLimits()).thenReturn(new OpcUaServerConfigLimits() {});
    when(server.getSubscriptions()).thenReturn(new HashMap<>());
    when(server.getMonitoredItemCount()).thenReturn(new AtomicLong(1));
    when(server.getEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getSessionManager().getSession(eq(context), any())).thenReturn(destination);
    var executor = server.getConfig().getExecutor();
    doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(0).run();
              return null;
            })
        .when(executor)
        .execute(any());

    for (Session session : List.of(source, destination)) {
      when(session.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
      var manager =
          new SubscriptionManager(session, server, new SubscriptionListener() {}, dataItemListener);
      when(session.getSubscriptionManager()).thenReturn(manager);
    }

    subscription =
        new Subscription(source.getSubscriptionManager(), ID, 1_000.0, 3, 10, 0, true, 0);
    subscription.addMonitoredItems(List.of(first));
    server.getSubscriptions().put(ID, subscription);
    source.getSubscriptionManager().addSubscription(subscription);
  }

  // Issue 2437. CreateMonitoredItems can finish while the transfer checks read access. The new
  // item was checked only for the old Session, and its queued value must not reach a Session the
  // AccessController denies (Part 4 §5.13.2.1). The transfer has to check again before it moves
  // anything, and still never call the AccessController under the Subscription's lock.
  @Test
  void transferChecksAnItemAddedDuringTheReadAccessCheck() throws Exception {
    MonitoredDataItem added = SamplingTestItems.item(server, source, "added");
    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenAnswer(invocation -> {
          assertFalse(Thread.holdsLock(subscription));
          subscription.addMonitoredItems(List.of(added));
          added.setValue(new DataValue(new Variant(42)));
          return Map.of(first.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenAnswer(invocation -> {
          assertFalse(Thread.holdsLock(subscription));
          return Map.of(
              first.getReadValueId(),
              AccessResult.ALLOWED,
              added.getReadValueId(),
              AccessResult.DENIED_USER_ACCESS);
        });

    assertEquals(StatusCode.GOOD, transfer());
    assertSame(destination, added.getSession());
    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_UserAccessDenied)),
        SamplingTestItems.drain(added).stream().map(DataValue::statusCode).toList(),
        "the value queued for the old Session is replaced by the denial");
    assertEquals(StatusCodes.Good_SubscriptionTransferred, statusChange());
  }

  // An incomplete controller response must not keep the transfer retrying indefinitely or
  // carry over the old Session's grant. A fourth check would succeed if the retry limit were lost.
  @Test
  void incompleteAccessResultsLeaveTheSubscriptionWithItsOwner() throws Exception {
    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenReturn(Map.of())
        .thenReturn(Map.of())
        .thenReturn(Map.of())
        .thenReturn(Map.of(first.getReadValueId(), AccessResult.ALLOWED));

    var pending =
        source.getSubscriptionManager().publish(context, new PublishRequest(header(), null));

    assertEquals(new StatusCode(StatusCodes.Bad_InternalError), transfer());
    assertSame(subscription, source.getSubscriptionManager().getSubscription(ID));
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertSame(source, first.getSession());
    assertFalse(pending.isDone(), "the source must not receive a transfer notification");
  }

  // Issue 2443. The lifetime can run out while the transfer checks read access. Part 4 §5.14.1.2
  // rows 22 to 24 accept a transfer only in the NORMAL, LATE and KEEPALIVE states. Moving the
  // expired Subscription answered Good, left the new Session with a Subscription that never
  // publishes, and told the old Session it had been transferred.
  @Test
  void expiryDuringTheReadAccessCheckLeavesTheTimeoutForTheSource() throws Exception {
    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenAnswer(invocation -> {
          for (long i = 0; i < subscription.getLifetimeCount(); i++) {
            subscription.onPublishingTimer();
          }
          return Map.of(first.getReadValueId(), AccessResult.ALLOWED);
        });

    assertEquals(new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid), transfer());
    assertNull(server.getSubscriptions().get(ID));
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertEquals(StatusCodes.Bad_Timeout, statusChange());
  }

  // A Session that closes without deleting its Subscriptions drops them from its manager but
  // leaves them on the server, so the client can transfer them to its next Session (Part 4
  // §6.7). To refuse an expired Subscription, the transfer has to look for it on the server.
  // Requiring the old manager to hold it would refuse these too.
  @Test
  void detachedSubscriptionMayStillTransfer() throws Exception {
    when(source.isClosed()).thenReturn(true);
    source.getSubscriptionManager().sessionClosed(false);
    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenReturn(Map.of(first.getReadValueId(), AccessResult.ALLOWED));

    assertEquals(StatusCode.GOOD, transfer());
    assertSame(subscription, destination.getSubscriptionManager().getSubscription(ID));
    assertSame(destination, first.getSession());
  }

  private StatusCode transfer() throws Exception {
    var request = new TransferSubscriptionsRequest(header(), new UInteger[] {ID}, true);
    var response =
        new DefaultSubscriptionServiceSet(server, dataItemListener)
            .onTransferSubscriptions(context, request);

    return requireNonNull(response.getResults())[0].getStatusCode();
  }

  /** The status change the source Session's next Publish request is answered with. */
  private long statusChange() throws Exception {
    PublishResponse response =
        source
            .getSubscriptionManager()
            .publish(context, new PublishRequest(header(), null))
            .get(1, TimeUnit.SECONDS);
    var data = requireNonNull(response.getNotificationMessage().getNotificationData());
    var change = (StatusChangeNotification) data[0].decode(DefaultEncodingContext.INSTANCE);

    return change.getStatus().value();
  }

  private static RequestHeader header() {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
  }
}
