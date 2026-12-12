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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.eventbus.EventBus;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SessionManager;
import org.eclipse.milo.opcua.sdk.server.diagnostics.SessionDiagnostics;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.SecureChannel;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.StatusChangeNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsResponse;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Part 4 §5.14.7.1: once TransferSubscriptions moves a Subscription to another Session, the former
 * Session hears only Good_SubscriptionTransferred from it (#2436).
 */
class SubscriptionTransferPublishTest {

  private static final UInteger SUBSCRIPTION_ID = uint(1);

  private final Queue<Runnable> handOvers = new ConcurrentLinkedQueue<>();
  private final Map<UInteger, Subscription> serverSubscriptions = new ConcurrentHashMap<>();

  private final OpcUaServer server = newServer();
  private final ServiceRequestContext context = requestContext();

  private final Session formerSession = newSession();
  private final Session newSession = newSession();

  private final SubscriptionManager formerManager = new SubscriptionManager(formerSession, server);
  private final SubscriptionManager newManager = new SubscriptionManager(newSession, server);

  @BeforeEach
  void setUp() throws Exception {
    when(formerSession.getSubscriptionManager()).thenReturn(formerManager);
    when(newSession.getSubscriptionManager()).thenReturn(newManager);

    SessionManager sessionManager = mock(SessionManager.class);
    when(sessionManager.getSession(eq(context), any())).thenReturn(newSession);
    when(server.getSessionManager()).thenReturn(sessionManager);
  }

  // A Late Subscription waits on its Session's PublishQueue for the next Publish request. The
  // transfer left it waiting on the former Session's queue, which matched the former Session's
  // next Publish request with it, and the Subscription answered that request on the Session it no
  // longer belongs to.
  @Test
  void formerSessionGetsNoNotificationFromALateSubscriptionTransferredAway() throws Exception {
    Subscription subscription = lateSubscription();

    transfer(subscription);

    CompletableFuture<PublishResponse> statusChange = publish(formerManager, 1);
    CompletableFuture<PublishResponse> next = publish(formerManager, 2);
    runHandOvers();

    assertTransferStatusChange(statusChange);
    assertFailedWith(StatusCodes.Bad_NoSubscription, next);

    // The Subscription now waits for the new Session's requests.
    CompletableFuture<PublishResponse> newSessionRequest = publish(newManager, 3);
    subscription.onPublishingTimer();
    runHandOvers();

    assertEquals(SUBSCRIPTION_ID, newSessionRequest.get(0, TimeUnit.SECONDS).getSubscriptionId());
  }

  // The former Session's Publish request can be matched with the waiting Subscription just before
  // the transfer takes the Subscription's lock, and handed to it only after the transfer is done.
  // The transfer found no queued request for the Good_SubscriptionTransferred status change, so
  // that request is the one to carry it, not a NotificationMessage from the Subscription. Answered
  // with Bad_NoSubscription instead, it could leave the status change unsent: while its
  // Subscriptions are unchanged, a Milo client does not replace a request answered that way.
  @Test
  void publishMatchedBeforeTheTransferCarriesTheTransferStatusChange() throws Exception {
    Subscription subscription = lateSubscription();

    CompletableFuture<PublishResponse> matched = publish(formerManager, 1);
    assertEquals(1, handOvers.size(), "the request was matched with the waiting Subscription");

    transfer(subscription);
    runHandOvers();

    assertTransferStatusChange(matched);
  }

  // SubscriptionManager.publish decided to queue a request while the Session's last Subscription
  // was still there, and queued it after a transfer had removed that Subscription. The transfer
  // found no queued request for the Good_SubscriptionTransferred status change and left it for the
  // next one, so the queued request had nothing left to answer it. Holding the queue's lock stops
  // the request at its first use of the queue, and the transfer runs while it waits.
  @Test
  void publishRacingTheTransferOfTheLastSubscriptionCarriesTheTransferStatusChange()
      throws Exception {

    Subscription subscription = lateSubscription();
    PublishQueue queue = formerManager.getPublishQueue();

    var raced = new CompletableFuture<CompletableFuture<PublishResponse>>();
    var publish = new Thread(() -> raced.complete(publish(formerManager, 1)));
    publish.setDaemon(true);

    synchronized (queue) {
      publish.start();
      awaitBlocked(publish);

      transfer(subscription);
    }

    CompletableFuture<PublishResponse> request = raced.get(10, TimeUnit.SECONDS);
    runHandOvers();

    assertTransferStatusChange(request);
  }

  /** A Subscription on the former Session that has gone Late: it waits for a Publish request. */
  private Subscription lateSubscription() {
    var subscription =
        new Subscription(formerManager, SUBSCRIPTION_ID, 1_000.0, 10, 30, 0, true, 0);

    formerManager.addSubscription(subscription);
    serverSubscriptions.put(SUBSCRIPTION_ID, subscription);

    // No Publish request is queued and no message was sent yet (Part 4 §5.14.1.2, Table 79 row 8).
    subscription.onPublishingTimer();

    assertFalse(formerManager.getPublishQueue().isWaitListEmpty(), "the Subscription waits");
    return subscription;
  }

  private void transfer(Subscription subscription) throws Exception {
    var header =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
    var request = new TransferSubscriptionsRequest(header, new UInteger[] {SUBSCRIPTION_ID}, false);

    TransferSubscriptionsResponse response =
        new DefaultSubscriptionServiceSet(server).onTransferSubscriptions(context, request);

    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0].getStatusCode());
    assertEquals(newManager, subscription.getSubscriptionManager());
  }

  private CompletableFuture<PublishResponse> publish(SubscriptionManager manager, int handle) {
    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(handle), uint(0), null, uint(0), null);

    return manager.publish(context, new PublishRequest(header, null));
  }

  private void runHandOvers() {
    while (!handOvers.isEmpty()) {
      handOvers.remove().run();
    }
  }

  private static void awaitBlocked(Thread thread) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

    while (thread.getState() != Thread.State.BLOCKED) {
      assertTrue(thread.isAlive() && System.nanoTime() < deadline, "never blocked");

      Thread.onSpinWait();
    }
  }

  private static void assertTransferStatusChange(CompletableFuture<PublishResponse> future)
      throws Exception {

    PublishResponse response = future.get(0, TimeUnit.SECONDS);
    ExtensionObject[] data =
        requireNonNull(response.getNotificationMessage().getNotificationData());

    assertEquals(1, data.length);
    var statusChange = (StatusChangeNotification) data[0].decode(DefaultEncodingContext.INSTANCE);
    assertEquals(StatusCodes.Good_SubscriptionTransferred, statusChange.getStatus().value());
  }

  private static void assertFailedWith(long statusCode, CompletableFuture<PublishResponse> future) {
    ExecutionException e =
        assertThrows(ExecutionException.class, () -> future.get(0, TimeUnit.SECONDS));
    UaException cause = assertInstanceOf(UaException.class, e.getCause());

    assertEquals(statusCode, cause.getStatusCode().value());
  }

  private OpcUaServer newServer() {
    ExecutorService executor = mock(ExecutorService.class);
    doAnswer(invocation -> handOvers.add(invocation.getArgument(0))).when(executor).execute(any());

    OpcUaServerConfig config = mock(OpcUaServerConfig.class);
    when(config.getExecutor()).thenReturn(executor);
    when(config.getLimits()).thenReturn(new OpcUaServerConfigLimits() {});

    ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
    doReturn(mock(ScheduledFuture.class))
        .when(scheduledExecutor)
        .schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

    OpcUaServer server = mock(OpcUaServer.class);
    when(server.getConfig()).thenReturn(config);
    when(server.getScheduledExecutorService()).thenReturn(scheduledExecutor);
    when(server.getEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getInternalEventBus()).thenReturn(mock(EventBus.class));
    when(server.getSubscriptions()).thenReturn(serverSubscriptions);

    return server;
  }

  private Session newSession() {
    Session session = mock(Session.class);
    when(session.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
    when(session.getSessionDiagnostics())
        .thenReturn(mock(SessionDiagnostics.class, RETURNS_DEEP_STUBS));
    return session;
  }

  /** A request context on SecureChannel 0, which is also the mocked Sessions' channel. */
  private static ServiceRequestContext requestContext() {
    ServiceRequestContext context = mock(ServiceRequestContext.class);
    when(context.getSecureChannel()).thenReturn(mock(SecureChannel.class));
    return context;
  }
}
