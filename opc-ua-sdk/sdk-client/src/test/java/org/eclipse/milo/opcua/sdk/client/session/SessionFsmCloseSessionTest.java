/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.session;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.OpcUaSession;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.UaSession;
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.identity.SignedIdentityToken;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.CloseSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CloseSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.core.types.structured.SignatureData;
import org.eclipse.milo.opcua.stack.core.types.structured.SignedSoftwareCertificate;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.AbstractUascClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable.ChannelState;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.CurrentChannelProvider;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascRequest;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class SessionFsmCloseSessionTest {

  // Regression test for #2239: when the transport is not CONNECTED in ReactivatingWait, a
  // CloseSession request would wait for a new SecureChannel that the Server will reject because
  // the Session is bound to the lost channel (Part 4 §5.7.2.1, §7.35). SessionFsm must skip
  // CloseSession, fail waiting getSession() callers with Bad_SessionClosed, and settle Inactive.
  @ParameterizedTest
  @EnumSource(
      value = ChannelState.class,
      names = {"RECONNECTING", "DISCONNECTED"})
  void disconnectInReactivatingWaitSkipsCloseSessionWhenChannelNotConnected(
      ChannelState nonConnectedState) throws Exception {

    var transport = new StubSessionTransport();
    OpcUaClient client = newClient(transport);

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      transport.loseChannel(nonConnectedState);
      awaitState(
          client, State.ReactivatingWait, "channel loss should move FSM to ReactivatingWait");

      CompletableFuture<OpcUaSession> waitingSession = client.getSessionAsync();

      client.disconnectAsync().get(5, TimeUnit.SECONDS);

      assertEquals(
          0,
          transport.closeSessionCalls.get(),
          "CloseSession must not be sent when channel state is " + nonConnectedState);
      assertEquals(1, transport.disconnectCalls.get(), "transport.disconnect() must run");
      assertEquals(State.Inactive, client.getSessionFsm().getState());
      assertFailedWithStatus(waitingSession, StatusCodes.Bad_SessionClosed);
    } finally {
      transport.cleanup();
    }
  }

  // Part 4 §5.7.2.1, §7.35: even if the transport has already opened a replacement SecureChannel
  // while SessionFsm is still in ReactivatingWait after ConnectionLost, the Session is still bound
  // to the old channel and has not been activated on the replacement, so CloseSession must be
  // skipped rather than sent over the wrong SecureChannel.
  @Test
  void disconnectInReactivatingWaitAfterConnectionLostSkipsCloseSessionOnReplacementChannel()
      throws Exception {

    var transport = new StubSessionTransport();
    OpcUaClient client = newClient(transport);

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      transport.loseChannel(ChannelState.RECONNECTING);
      awaitState(
          client, State.ReactivatingWait, "channel loss should move FSM to ReactivatingWait");

      // Simulate the transport reconnecting a brand new SecureChannel before ReactivatingWait
      // expires or disconnectAsync() is called.
      transport.reconnectNewChannel();
      assertEquals(ChannelState.CONNECTED, transport.getChannelState());

      client.disconnectAsync().get(5, TimeUnit.SECONDS);

      assertEquals(
          0,
          transport.closeSessionCalls.get(),
          "CloseSession must not be sent over a replacement channel before reactivation");
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      transport.cleanup();
    }
  }

  // Preserves #1414: if SessionFsm entered ReactivatingWait while the Session's original channel
  // is still CONNECTED (e.g., after a ServiceFault), CloseSession can still close the Session on
  // the Server and must be sent.
  @Test
  void disconnectInReactivatingWaitSendsCloseSessionWhenSameChannelRemainsConnected()
      throws Exception {

    var transport = new StubSessionTransport();
    OpcUaClient client = newClient(transport);

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      // Trigger Active -> ReactivatingWait via ServiceFault without dropping the channel.
      var fault =
          new ServiceFault(
              new ResponseHeader(
                  DateTime.now(),
                  uint(1),
                  new StatusCode(StatusCodes.Bad_SessionNotActivated),
                  DiagnosticInfo.NULL_VALUE,
                  null,
                  null));
      transport.failNextReadWith(new UaServiceFaultException(fault));
      client
          .readValuesAsync(0.0, null, List.of())
          .handle((values, ex) -> Unit.VALUE)
          .get(5, TimeUnit.SECONDS);

      awaitState(
          client,
          State.ReactivatingWait,
          "session ServiceFault should move FSM to ReactivatingWait");
      assertEquals(ChannelState.CONNECTED, transport.getChannelState());

      client.disconnectAsync().get(5, TimeUnit.SECONDS);

      assertEquals(
          1,
          transport.closeSessionCalls.get(),
          "CloseSession must still be sent when the Session's original channel is CONNECTED");
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      transport.cleanup();
    }
  }

  // If disconnectAsync() races ahead of ConnectionLost while SessionFsm is still in Active after
  // the channel has already left CONNECTED, SessionFsm must skip CloseSession, fire
  // onSessionInactive with the Session, and transition directly to Inactive.
  @Test
  void disconnectInActiveSkipsCloseSessionWhenChannelAlreadyNotConnected() throws Exception {
    var transport = new StubSessionTransport();
    OpcUaClient client = newClient(transport);

    var inactiveSession = new AtomicReference<UaSession>();
    var inactiveCalled = new CountDownLatch(1);
    client.addSessionActivityListener(
        new SessionActivityListener() {
          @Override
          public void onSessionInactive(UaSession session) {
            inactiveSession.set(session);
            inactiveCalled.countDown();
          }
        });

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      // Move channel out of CONNECTED without notifying SessionFsm yet, simulating CloseSession
      // winning the queue race against ConnectionLost.
      transport.dropChannelWithoutNotification(ChannelState.RECONNECTING);

      client.disconnectAsync().get(5, TimeUnit.SECONDS);

      assertEquals(
          0,
          transport.closeSessionCalls.get(),
          "CloseSession must be skipped in Active when the channel is already not CONNECTED");
      assertEquals(State.Inactive, client.getSessionFsm().getState());
      assertTrue(
          inactiveCalled.await(5, TimeUnit.SECONDS),
          "onSessionInactive must still fire when leaving Active directly to Inactive");
      assertNotNull(
          inactiveSession.get(), "onSessionInactive must receive the departing OpcUaSession");
    } finally {
      transport.cleanup();
    }
  }

  // Control: when the channel is CONNECTED in Active, disconnectAsync() must still send
  // CloseSession and transition to Inactive.
  @Test
  void disconnectInActiveSendsCloseSessionWhenChannelConnected() throws Exception {
    var transport = new StubSessionTransport();
    OpcUaClient client = newClient(transport);

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      client.disconnectAsync().get(5, TimeUnit.SECONDS);

      assertEquals(
          1,
          transport.closeSessionCalls.get(),
          "CloseSession must be sent when disconnecting with a CONNECTED channel");
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      transport.cleanup();
    }
  }

  // Regression test for channel drop racing with Active entry: if the channel drops right before
  // addTransitionListener() registers, the post-registration channel liveness check must still
  // detect the loss, move SessionFsm to ReactivatingWait, and skip CloseSession on disconnect.
  @Test
  void channelDropBeforeTransitionListenerRegistrationTriggersRecoveryAndSkipsCloseSession()
      throws Exception {

    var transport = new StubSessionTransport();
    transport.setOnBeforeAddTransitionListener(
        () -> transport.loseChannel(ChannelState.RECONNECTING));
    OpcUaClient client = newClient(transport);

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);

      awaitState(
          client,
          State.ReactivatingWait,
          "channel drop before addTransitionListener must still trigger ConnectionLost");

      client.disconnectAsync().get(5, TimeUnit.SECONDS);

      assertEquals(
          0,
          transport.closeSessionCalls.get(),
          "CloseSession must be skipped when channel dropped during Active entry");
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      transport.cleanup();
    }
  }

  // Regression test for #2239 debug-logging edge case: closeSession() must propagate a Server
  // rejection or transport failure on its returned future so SessionFsm logs "CloseSession failed"
  // rather than "Session closed", while disconnectAsync() still swallows the error and settles in
  // State.Inactive.
  @Test
  void closeSessionPropagatesServerRejectionWhileDisconnectStillSettlesInactive() throws Exception {
    var transport = new StubSessionTransport();
    OpcUaClient client = newClient(transport);

    var rejectedFault =
        new ServiceFault(
            new ResponseHeader(
                DateTime.now(),
                uint(1),
                new StatusCode(StatusCodes.Bad_SessionIdInvalid),
                DiagnosticInfo.NULL_VALUE,
                null,
                null));

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);

      // Direct check on SessionFsmFactory.closeSession(): server rejection fails the future.
      transport.failNextCloseWith(new UaServiceFaultException(rejectedFault));
      CompletableFuture<Unit> closeHelperFuture =
          SessionFsmFactory.closeSession(
              "test-instance",
              client,
              new NodeId(1, "session-1"),
              new NodeId(1, "auth-1"),
              true,
              null);
      assertFailedWithStatus(closeHelperFuture, StatusCodes.Bad_SessionIdInvalid);

      // Control: a successful CloseSessionResponse completes closeSession() normally.
      assertEquals(
          Unit.VALUE,
          SessionFsmFactory.closeSession(
                  "test-instance",
                  client,
                  new NodeId(1, "session-1"),
                  new NodeId(1, "auth-1"),
                  true,
                  null)
              .get(5, TimeUnit.SECONDS));

      // Caller contract: through disconnectAsync(), a rejected CloseSession is swallowed and the
      // FSM still settles cleanly in State.Inactive.
      transport.failNextCloseWith(new UaServiceFaultException(rejectedFault));
      client.disconnectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      transport.cleanup();
    }
  }

  // Regression test for #2296: when Creating is waiting for a channel while the transport is not
  // CONNECTED, disconnectAsync() must transition directly to Inactive instead of shelving
  // CloseSession, fail the abandoned connectAsync() with Bad_SessionClosed, and ignore any late
  // completion from that attempt so a subsequent connectAsync() is never disrupted.
  @ParameterizedTest
  @EnumSource(
      value = ChannelState.class,
      names = {"RECONNECTING", "DISCONNECTED", "CONNECTING"})
  void disconnectInCreatingSkipsShelvingWhenChannelNotConnected(ChannelState nonConnectedState)
      throws Exception {

    var transport = new StubSessionTransport();
    var attemptFailedCalls = new AtomicInteger();
    var activeCalls = new AtomicInteger();
    OpcUaClient client = newClient(transport);
    client.addSessionActivityListener(
        new SessionActivityListener() {
          @Override
          public void onSessionActive(UaSession session) {
            activeCalls.incrementAndGet();
          }

          @Override
          public void onSessionAttemptFailed(AttemptStep step, Throwable failure) {
            attemptFailedCalls.incrementAndGet();
          }
        });

    try {
      // Simulate initial transport.connect() failing and leaving the transport in a non-CONNECTED
      // state while CreateSession waits on a channel future that has not arrived yet.
      transport.failNextConnect(
          nonConnectedState, new UaException(StatusCodes.Bad_ConnectionRejected));
      var channelReady = new CompletableFuture<Unit>();
      transport.deferNextChannelReady(channelReady);

      CompletableFuture<OpcUaClient> firstConnect = client.connectAsync();
      awaitState(client, State.Creating, "failed connect should still move FSM to Creating");
      assertEquals(0, transport.createSessionCalls.get(), "request must wait for channel");

      long startNanos = System.nanoTime();
      client.disconnectAsync().get(5, TimeUnit.SECONDS);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

      assertTrue(
          elapsedMs < 1_000L,
          "disconnectAsync() in Creating must not wait for 5 s timeout; took " + elapsedMs + " ms");
      assertFailedWithStatus(firstConnect, StatusCodes.Bad_SessionClosed);
      assertEquals(State.Inactive, client.getSessionFsm().getState());
      assertEquals(0, transport.closeSessionCalls.get());
      assertEquals(1, transport.disconnectCalls.get());

      // Even if the deferred channel future completed late (racing transport.disconnect()), the
      // cancelled attempt's request supplier must abort without sending CreateSessionRequest.
      channelReady.complete(Unit.VALUE);
      drainSessionActivityListeners(client);
      assertEquals(
          0,
          transport.createSessionCalls.get(),
          "cancelled Creating attempt must not send CreateSessionRequest after disconnect");
      assertEquals(State.Inactive, client.getSessionFsm().getState());
      assertEquals(0, activeCalls.get(), "cancelled Creating attempt must never activate");
      assertEquals(
          0, attemptFailedCalls.get(), "cancelled Creating attempt must not report failure");

      // Control: a fresh connectAsync() succeeds cleanly afterwards.
      client.connectAsync().get(5, TimeUnit.SECONDS);
      drainSessionActivityListeners(client);
      assertEquals(State.Active, client.getSessionFsm().getState());
      assertEquals(1, transport.createSessionCalls.get());
      assertEquals(0, attemptFailedCalls.get());
    } finally {
      transport.cleanup();
    }
  }

  // Regression test for #2296 stale-event isolation in Creating: if attempt #1's CreateSession
  // response or failure passed its callback check while attempt #1 was still active, and arrived
  // in the FSM event queue behind CloseSession + a new OpenSession, the Creating event predicates
  // must reject the deactivated attempt instead of hijacking or failing attempt #2.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void staleQueuedCreateSessionOutcomeDoesNotAffectSubsequentConnect(boolean succeed)
      throws Exception {

    var transport = new StubSessionTransport(true);
    var activeCalls = new AtomicInteger();
    var attemptFailedCalls = new AtomicInteger();
    OpcUaClient client = newClient(transport);
    client.addSessionActivityListener(
        new SessionActivityListener() {
          @Override
          public void onSessionActive(UaSession session) {
            activeCalls.incrementAndGet();
          }

          @Override
          public void onSessionAttemptFailed(AttemptStep step, Throwable failure) {
            attemptFailedCalls.incrementAndGet();
          }
        });

    try {
      var firstCreateResponse = new CompletableFuture<UaResponseMessageType>();
      transport.holdNextCreateSession(firstCreateResponse);
      transport.failNextConnect(
          ChannelState.RECONNECTING, new UaException(StatusCodes.Bad_ConnectionRejected));

      CompletableFuture<OpcUaClient> firstConnect = client.connectAsync();
      awaitState(client, State.Creating, "first connect should enter Creating");
      awaitCondition(
          () -> transport.createSessionCalls.get() == 1,
          "first CreateSession request should have been issued");
      transport.awaitExecutorIdle();

      // Hold the SessionFsm actor so CloseSession and OpenSession queue before attempt #1 is
      // deactivated, letting attempt #1's completion pass the callback check and queue behind them.
      transport.pauseExecutor();
      CompletableFuture<Unit> close = client.getSessionFsm().closeSession();

      var secondCreateResponse = new CompletableFuture<UaResponseMessageType>();
      transport.holdNextCreateSession(secondCreateResponse);
      CompletableFuture<OpcUaSession> secondOpen = client.getSessionFsm().openSession();

      if (succeed) {
        firstCreateResponse.complete(StubSessionTransport.createSessionResponse("session-1"));
      } else {
        firstCreateResponse.completeExceptionally(
            new UaException(StatusCodes.Bad_ConnectionClosed, "stale failure from attempt #1"));
      }

      transport.resumeExecutor();

      close.get(5, TimeUnit.SECONDS);
      assertFailedWithStatus(firstConnect, StatusCodes.Bad_SessionClosed);
      awaitCondition(
          () -> transport.createSessionCalls.get() == 2,
          "second CreateSession request should have been issued");
      transport.awaitExecutorIdle();
      drainSessionActivityListeners(client);

      assertEquals(
          State.Creating,
          client.getSessionFsm().getState(),
          "stale CreateSession outcome from attempt #1 must not transition attempt #2");
      assertFalse(
          secondOpen.isDone(),
          "stale CreateSession outcome from attempt #1 must not settle attempt #2");
      assertEquals(0, activeCalls.get(), "stale outcome must not fire onSessionActive");
      assertEquals(
          0, attemptFailedCalls.get(), "stale outcome must not fire onSessionAttemptFailed");

      // Reconnect the stub transport so Active entry observes a connected channel for attempt #2.
      transport.reconnectNewChannel();
      secondCreateResponse.complete(StubSessionTransport.createSessionResponse("session-2"));
      OpcUaSession session = secondOpen.get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());
      assertEquals(new NodeId(1, "session-2"), session.getSessionId());
    } finally {
      transport.cleanup();
    }
  }

  // Regression test for #2296 stale-event isolation in Reactivating: if an abandoned reactivation
  // attempt's success or failure was already queued before CloseSession deactivated that attempt,
  // and is evaluated once a later Session has entered Reactivating, the Reactivating event
  // predicates must ignore the deactivated attempt rather than hijacking or failing the new one.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void staleReactivateSessionOutcomeDoesNotAffectSubsequentReactivation(boolean succeed)
      throws Exception {

    var transport = new StubSessionTransport();
    var activeCalls = new AtomicInteger();
    var inactiveCalls = new AtomicInteger();
    var attemptFailedCalls = new AtomicInteger();
    OpcUaClient client = newClient(transport);
    client.addSessionActivityListener(
        new SessionActivityListener() {
          @Override
          public void onSessionActive(UaSession session) {
            activeCalls.incrementAndGet();
          }

          @Override
          public void onSessionInactive(UaSession session) {
            inactiveCalls.incrementAndGet();
          }

          @Override
          public void onSessionAttemptFailed(AttemptStep step, Throwable failure) {
            attemptFailedCalls.incrementAndGet();
          }
        });

    try {
      transport.holdNextCreateSession(
          CompletableFuture.completedFuture(
              StubSessionTransport.createSessionResponse("session-1")));
      client.connectAsync().get(5, TimeUnit.SECONDS);

      var firstReactivation = new CompletableFuture<UaResponseMessageType>();
      transport.holdNextActivateSession(firstReactivation);
      transport.loseChannel(ChannelState.RECONNECTING);
      awaitState(client, State.Reactivating, "session-1 should enter Reactivating");

      SessionFsm.SessionAttempt staleAttempt =
          client.getSessionFsm().getFsm().getFromContext(SessionFsm.KEY_SESSION_ATTEMPT::get);
      OpcUaSession staleSession =
          client.getSessionFsm().getFsm().getFromContext(SessionFsm.KEY_SESSION::get);
      assertNotNull(staleAttempt);
      assertNotNull(staleSession);
      assertTrue(staleAttempt.isActive(), "attempt #1 should be live while in Reactivating");

      client.disconnectAsync().get(5, TimeUnit.SECONDS);
      assertFalse(staleAttempt.isActive(), "disconnect should deactivate attempt #1");

      // Establish session-2 and park attempt #2 in State.Reactivating.
      transport.holdNextCreateSession(
          CompletableFuture.completedFuture(
              StubSessionTransport.createSessionResponse("session-2")));
      client.connectAsync().get(5, TimeUnit.SECONDS);

      var secondReactivation = new CompletableFuture<UaResponseMessageType>();
      transport.holdNextActivateSession(secondReactivation);
      transport.loseChannel(ChannelState.RECONNECTING);
      awaitState(client, State.Reactivating, "session-2 should enter Reactivating");
      drainSessionActivityListeners(client);

      int activeBeforeStaleEvent = activeCalls.get();

      Event staleEvent =
          succeed
              ? new Event.ReactivateSessionSuccess(staleAttempt, staleSession)
              : new Event.ReactivateSessionFailure(
                  staleAttempt, new UaException(StatusCodes.Bad_ConnectionClosed, "stale failure"));

      State stateAfterStaleEvent = client.getSessionFsm().getFsm().fireEventBlocking(staleEvent);
      drainSessionActivityListeners(client);

      assertEquals(
          State.Reactivating,
          stateAfterStaleEvent,
          "stale ReactivateSession outcome must not transition attempt #2 out of Reactivating");
      assertEquals(
          activeBeforeStaleEvent,
          activeCalls.get(),
          "stale ReactivateSession outcome must not fire onSessionActive");
      assertEquals(
          0,
          attemptFailedCalls.get(),
          "stale ReactivateSession outcome must not fire onSessionAttemptFailed");

      // Control: attempt #2 completes cleanly once a channel is back and its own response arrives.
      transport.reconnectNewChannel();
      secondReactivation.complete(StubSessionTransport.activateSessionResponse());
      awaitState(client, State.Active, "attempt #2 should reactivate cleanly");
      assertEquals(
          new NodeId(1, "session-2"),
          client.getSessionAsync().get(5, TimeUnit.SECONDS).getSessionId());
    } finally {
      transport.cleanup();
    }
  }

  // Regression test for #2296: in Reactivating after channel loss (whether the transport is still
  // non-CONNECTED or has already opened a replacement channel), disconnectAsync() must transition
  // directly to Inactive instead of shelving CloseSession, fail waiting getSession() callers with
  // Bad_SessionClosed, and ignore any late reactivation completion.
  @ParameterizedTest
  @EnumSource(
      value = ChannelState.class,
      names = {"RECONNECTING", "DISCONNECTED", "CONNECTED"})
  void disconnectInReactivatingAfterChannelLossSkipsShelvingAndIgnoresLateResponse(
      ChannelState stateAtDisconnect) throws Exception {

    var transport = new StubSessionTransport();
    var attemptFailedCalls = new AtomicInteger();
    var activeCalls = new AtomicInteger();
    var initialInactive = new CountDownLatch(1);
    OpcUaClient client = newClient(transport);
    client.addSessionActivityListener(
        new SessionActivityListener() {
          @Override
          public void onSessionActive(UaSession session) {
            activeCalls.incrementAndGet();
          }

          @Override
          public void onSessionInactive(UaSession session) {
            initialInactive.countDown();
          }

          @Override
          public void onSessionAttemptFailed(AttemptStep step, Throwable failure) {
            attemptFailedCalls.incrementAndGet();
          }
        });

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      var heldReactivation = new CompletableFuture<UaResponseMessageType>();
      transport.holdNextActivateSession(heldReactivation);
      transport.loseChannel(ChannelState.RECONNECTING);

      awaitState(client, State.Reactivating, "ReactivatingWait should advance to Reactivating");
      assertTrue(
          initialInactive.await(5, TimeUnit.SECONDS),
          "initial onSessionInactive should run before disconnect");

      if (stateAtDisconnect == ChannelState.CONNECTED) {
        transport.reconnectNewChannel();
      } else if (stateAtDisconnect == ChannelState.DISCONNECTED) {
        transport.dropChannelWithoutNotification(ChannelState.DISCONNECTED);
      }

      CompletableFuture<OpcUaSession> waitingSession = client.getSessionAsync();

      long startNanos = System.nanoTime();
      client.disconnectAsync().get(5, TimeUnit.SECONDS);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

      assertTrue(
          elapsedMs < 1_000L,
          "disconnectAsync() in Reactivating must not wait for 5 s timeout; took "
              + elapsedMs
              + " ms");
      assertEquals(0, transport.closeSessionCalls.get(), "CloseSession must not be sent");
      assertEquals(1, transport.disconnectCalls.get());
      assertEquals(State.Inactive, client.getSessionFsm().getState());
      assertFailedWithStatus(waitingSession, StatusCodes.Bad_SessionClosed);

      // #2328: a UASC transport would still write an ActivateSession it had already built, and the
      // Server would reactivate the Session the client just abandoned.
      assertTrue(
          transport.lastHeldActivateSession.get().isCancelled(),
          "disconnectAsync() must cancel the abandoned reactivation's request");

      // A late ActivateSessionResponse from the abandoned reactivation must be ignored.
      heldReactivation.complete(StubSessionTransport.activateSessionResponse());
      drainSessionActivityListeners(client);
      assertEquals(State.Inactive, client.getSessionFsm().getState());
      assertEquals(1, activeCalls.get(), "abandoned reactivation must not fire onSessionActive");
      assertEquals(
          0, attemptFailedCalls.get(), "abandoned reactivation must not report attempt failure");
    } finally {
      transport.cleanup();
    }
  }

  // Control preserving #1414: if SessionFsm entered Reactivating after a ServiceFault while the
  // Session's original SecureChannel remained CONNECTED, CloseSession is still shelved until the
  // in-flight reactivation completes and then closes the Session on that channel.
  @Test
  void disconnectInReactivatingSendsCloseSessionWhenSameChannelRemainsConnected() throws Exception {
    var transport = new StubSessionTransport();
    OpcUaClient client = newClient(transport);

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      var heldReactivation = new CompletableFuture<UaResponseMessageType>();
      transport.holdNextActivateSession(heldReactivation);

      var fault =
          new ServiceFault(
              new ResponseHeader(
                  DateTime.now(),
                  uint(1),
                  new StatusCode(StatusCodes.Bad_SessionNotActivated),
                  DiagnosticInfo.NULL_VALUE,
                  null,
                  null));
      transport.failNextReadWith(new UaServiceFaultException(fault));
      client
          .readValuesAsync(0.0, null, List.of())
          .handle((values, ex) -> Unit.VALUE)
          .get(5, TimeUnit.SECONDS);

      awaitState(client, State.Reactivating, "ServiceFault should advance to Reactivating");
      assertEquals(ChannelState.CONNECTED, transport.getChannelState());

      CompletableFuture<OpcUaClient> disconnectFuture = client.disconnectAsync();
      assertEquals(
          State.Reactivating,
          client.getSessionFsm().getState(),
          "CloseSession should remain shelved while original channel is still CONNECTED");

      heldReactivation.complete(StubSessionTransport.activateSessionResponse());
      disconnectFuture.get(5, TimeUnit.SECONDS);

      assertEquals(
          1,
          transport.closeSessionCalls.get(),
          "CloseSession must still be sent on the unchanged CONNECTED channel");
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      transport.cleanup();
    }
  }

  // Regression test for #2296 lock-order hazard (A1): SessionFsm guards evaluate transport channel
  // state and current channel while StrictMachine holds the SessionFsm write lock. A ChannelFsm
  // transition listener runs under the ChannelFsm write lock and may trigger disconnectAsync() and
  // inspect SessionFsm state. Both getChannelState() and getCurrentChannel() must read a lock-free
  // snapshot so the two FSMs cannot deadlock.
  @Test
  void disconnectInCreatingDoesNotDeadlockWithChannelTransitionListener() throws Exception {
    int refusedPort;
    try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      refusedPort = socket.getLocalPort();
    }

    ExecutorService executor =
        Executors.newFixedThreadPool(
            4,
            r -> {
              Thread t = new Thread(r, "a1-lock-order-test");
              t.setDaemon(true);
              return t;
            });
    ScheduledExecutorService scheduler =
        Executors.newScheduledThreadPool(
            2,
            r -> {
              Thread t = new Thread(r, "a1-lock-order-sched");
              t.setDaemon(true);
              return t;
            });

    var listenerStarted = new CountDownLatch(1);
    var guardEntered = new CountDownLatch(1);
    var listenerCompleted = new CountDownLatch(1);
    var disconnectFuture = new AtomicReference<CompletableFuture<OpcUaClient>>();
    var listenerFailure = new AtomicReference<Throwable>();

    var transport =
        new OpcTcpClientTransport(
            OpcTcpClientTransportConfig.newBuilder()
                .setExecutor(executor)
                .setScheduledExecutor(scheduler)
                .build()) {
          @Override
          public ChannelState getChannelState() {
            if (listenerStarted.getCount() == 0) {
              guardEntered.countDown();
            }
            return super.getChannelState();
          }
        };

    OpcUaClientConfig config =
        OpcUaClientConfig.builder()
            .setEndpoint(endpoint("opc.tcp://127.0.0.1:" + refusedPort + "/test"))
            .setDiscoveryEndpoints(List.of())
            .setSessionEndpointValidationEnabled(false)
            .setKeepAliveInterval(uint(60_000))
            .build();
    var client = new OpcUaClient(config, transport);

    try {
      CompletableFuture<OpcUaClient> connectFuture = client.connectAsync();
      awaitState(client, State.Creating, "refused TCP connect should enter Creating");

      transport
          .getChannelFsm()
          .addTransitionListener(
              (from, to, event) -> {
                if (from == com.digitalpetri.netty.fsm.State.ReconnectWait
                    && to == com.digitalpetri.netty.fsm.State.Reconnecting
                    && listenerStarted.getCount() > 0) {
                  listenerStarted.countDown();
                  try {
                    disconnectFuture.set(client.disconnectAsync());
                    if (!guardEntered.await(3, TimeUnit.SECONDS)) {
                      listenerFailure.set(
                          new AssertionError("SessionFsm Creating guard did not run"));
                      return;
                    }
                    // Acquires SessionFsm readLock while this thread holds ChannelFsm writeLock.
                    client.getSessionFsm().getState();
                    // Also verify getCurrentChannel() never blocks on ChannelFsm writeLock.
                    CompletableFuture.supplyAsync(transport::getCurrentChannel, executor)
                        .get(2, TimeUnit.SECONDS);
                  } catch (Throwable t) {
                    listenerFailure.set(t);
                  } finally {
                    listenerCompleted.countDown();
                  }
                }
              });

      assertTrue(
          listenerCompleted.await(5, TimeUnit.SECONDS),
          "ChannelFsm transition listener deadlocked with SessionFsm Creating guard");
      if (listenerFailure.get() != null) {
        throw new AssertionError("listener failed", listenerFailure.get());
      }

      CompletableFuture<OpcUaClient> disconnect = disconnectFuture.get();
      assertNotNull(disconnect);
      disconnect.get(5, TimeUnit.SECONDS);
      assertFailedWithStatus(connectFuture, StatusCodes.Bad_SessionClosed);
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      executor.shutdownNow();
      scheduler.shutdownNow();
    }
  }

  // Regression test for #2296 abandoned attempts on UASC transports: TCP and WebSocket
  // share AbstractUascClientTransport's deferred supplier path. If a Creating or Reactivating
  // attempt is parked awaiting a channel, abandoned by disconnectAsync(), and a replacement channel
  // arrives after SessionFsm reached Inactive but before transport.disconnect() finishes closing,
  // no CreateSessionRequest or ActivateSessionRequest may be built or written to it.
  @ParameterizedTest
  @EnumSource(
      value = State.class,
      names = {"Creating", "Reactivating"})
  void cancelledAttemptOnUascTransportWritesNothingToReplacementChannel(State parkedState)
      throws Exception {

    var transport = new UascEmbeddedStubTransport();
    OpcUaClient client = newClient(transport);

    try {
      CompletableFuture<OpcUaClient> initialConnect = null;
      if (parkedState == State.Creating) {
        transport.failNextConnectAndWaitForChannel(
            ChannelState.CONNECTING, new UaException(StatusCodes.Bad_ConnectionRejected));
        initialConnect = client.connectAsync();
        awaitState(client, State.Creating, "failed connect should park in Creating");
      } else {
        client.connectAsync().get(5, TimeUnit.SECONDS);
        assertEquals(State.Active, client.getSessionFsm().getState());
        transport.dropChannelAndWaitForeverForNext(ChannelState.CONNECTING, true);
        awaitState(client, State.Reactivating, "channel loss should advance to Reactivating");
      }

      CompletableFuture<Channel> parkedChannelFuture = transport.currentChannelFuture();
      awaitCondition(
          () -> transport.getChannelCalls.get() > 0 && transport.inFlightExecutorTasks.get() == 0,
          "attempt should be parked waiting for a channel");

      var reachedDisconnect = new CountDownLatch(1);
      var releaseDisconnect = new CompletableFuture<Unit>();
      transport.holdNextDisconnect(reachedDisconnect, releaseDisconnect);

      CompletableFuture<OpcUaClient> disconnectFuture = client.disconnectAsync();
      assertTrue(
          reachedDisconnect.await(5, TimeUnit.SECONDS),
          "disconnectAsync() should reach transport.disconnect() after cancelling " + parkedState);
      assertEquals(
          State.Inactive,
          client.getSessionFsm().getState(),
          "SessionFsm must already be Inactive when transport.disconnect() starts");

      // Deliver a live replacement channel before transport.disconnect() tears anything down.
      EmbeddedChannel replacement = transport.newActiveReplacementChannel();
      parkedChannelFuture.complete(replacement);
      transport.awaitExecutorIdle();

      assertFalse(
          transport.createSessionChannels.contains(replacement),
          "cancelled Creating attempt must not write CreateSessionRequest to replacement channel");
      assertFalse(
          transport.activateSessionChannels.contains(replacement),
          "cancelled Reactivating attempt must not write ActivateSessionRequest to replacement");

      releaseDisconnect.complete(Unit.VALUE);
      disconnectFuture.get(5, TimeUnit.SECONDS);
      if (initialConnect != null) {
        assertFailedWithStatus(initialConnect, StatusCodes.Bad_SessionClosed);
      }
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      transport.cleanup();
    }
  }

  // #2328: an identity change made after the Session's channel dropped, but before the state
  // machine heard of it, waited for the transport's next channel and went out there, where the
  // Server could apply a change the caller was told had failed. It goes out on the Session's own
  // channel only. With that channel gone it is not sent, and the Session is kept, to be reactivated
  // once the loss is reported.
  @Test
  void identityChangeAfterTheSessionChannelIsLostIsNotSentAndKeepsTheSession() throws Exception {
    var transport = new UascEmbeddedStubTransport();
    OpcUaClient client = newClient(transport);

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      transport.dropChannelAndWaitForeverForNext(ChannelState.RECONNECTING, false);
      CompletableFuture<Channel> nextChannelReady = transport.currentChannelFuture();

      // The stub's endpoint offers only anonymous tokens; which identity is asked for doesn't
      // matter here, only where its ActivateSession goes.
      CompletableFuture<OpcUaSession> change =
          client.changeIdentityAsync(AnonymousProvider.INSTANCE);

      // The next channel arrives before the loss is reported, as a quick reconnect can.
      EmbeddedChannel nextChannel = transport.newActiveReplacementChannel();
      nextChannelReady.complete(nextChannel);

      assertFailedWithStatus(change, StatusCodes.Bad_ServerNotConnected);
      transport.awaitExecutorIdle();
      assertFalse(
          transport.activateSessionChannels.contains(nextChannel),
          "the identity change must not go out on the transport's next channel");
      awaitState(client, State.Active, "an identity change that was never sent keeps the Session");

      // Reporting the loss reactivates the same Session on a new channel.
      EmbeddedChannel reconnected = transport.replaceChannel();
      awaitCondition(
          () -> transport.activateSessionChannels.contains(reconnected),
          "the lost connection should reactivate the Session");
      awaitState(client, State.Active, "the Session should be active again after reactivation");
      assertEquals(1, transport.createSessionChannels.size(), "the Session must not be replaced");
    } finally {
      transport.cleanup();
    }
  }

  // Regression test for #2296 mid-build abort: even on a transport that defers supplier invocation
  // until a channel is ready, disconnectAsync() can abandon the attempt while the supplier is
  // already building/signing the request. The supplier's post-build attempt check must prevent
  // returning the built ActivateSessionRequest to the transport.
  @Test
  void cancellationDuringRequestBuildWritesNothingToChannel() throws Exception {
    var transport = new UascEmbeddedStubTransport();
    var tokenCalls = new AtomicInteger();
    var insideSupplier = new CountDownLatch(1);
    var releaseSupplier = new CountDownLatch(1);
    var supplierError = new AtomicReference<Throwable>();
    var delegateProvider = new AnonymousProvider();

    IdentityProvider blockingProvider =
        (endpoint, serverNonce) -> {
          if (tokenCalls.incrementAndGet() == 2) {
            insideSupplier.countDown();
            if (!releaseSupplier.await(5, TimeUnit.SECONDS)) {
              AssertionError err = new AssertionError("supplier release timed out");
              supplierError.set(err);
              throw err;
            }
          }
          SignedIdentityToken token = delegateProvider.getIdentityToken(endpoint, serverNonce);
          return token;
        };

    OpcUaClientConfig config =
        OpcUaClientConfig.builder()
            .setEndpoint(endpoint())
            .setDiscoveryEndpoints(List.of())
            .setSessionEndpointValidationEnabled(false)
            .setKeepAliveInterval(uint(60_000))
            .setIdentityProvider(blockingProvider)
            .build();
    var client = new OpcUaClient(config, transport);

    try {
      client.connectAsync().get(5, TimeUnit.SECONDS);
      assertEquals(State.Active, client.getSessionFsm().getState());

      transport.dropChannelAndWaitForeverForNext(ChannelState.CONNECTING, true);
      awaitState(client, State.Reactivating, "channel loss should advance to Reactivating");
      CompletableFuture<Channel> parkedChannelFuture = transport.currentChannelFuture();
      assertEquals(
          1,
          insideSupplier.getCount(),
          "reactivation supplier must not run before a channel is ready");

      // Deliver a live replacement channel so the reactivation supplier begins building.
      EmbeddedChannel replacement = transport.newActiveReplacementChannel();
      parkedChannelFuture.complete(replacement);
      assertTrue(
          insideSupplier.await(5, TimeUnit.SECONDS),
          "reactivation supplier should be mid-build on replacement channel");

      // Hold transport.disconnect() so replacement stays active while the supplier finishes.
      var reachedDisconnect = new CountDownLatch(1);
      var releaseDisconnect = new CompletableFuture<Unit>();
      transport.holdNextDisconnect(reachedDisconnect, releaseDisconnect);

      CompletableFuture<OpcUaClient> disconnectFuture = client.disconnectAsync();
      assertTrue(
          reachedDisconnect.await(5, TimeUnit.SECONDS),
          "disconnectAsync() must cancel Reactivating and enter transport.disconnect()");
      assertEquals(State.Inactive, client.getSessionFsm().getState());

      // Let the supplier finish building; cancellation must prevent writing to replacement.
      releaseSupplier.countDown();
      transport.awaitExecutorIdle();

      if (supplierError.get() != null) {
        throw new AssertionError("supplier failed unexpectedly", supplierError.get());
      }
      assertFalse(
          transport.activateSessionChannels.contains(replacement),
          "request cancelled while supplier was building must not be written to channel");

      releaseDisconnect.complete(Unit.VALUE);
      disconnectFuture.get(5, TimeUnit.SECONDS);
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      releaseSupplier.countDown();
      transport.cleanup();
    }
  }

  /** How the Session's SecureChannel, A, changes before the client closes the Session. */
  enum ChannelChange {

    /** A session initializer runs after activation on A, and the transport replaces A with B. */
    REPLACED_DURING_INITIALIZER,

    /** CreateSession goes out on A, and B replaces A as the first ActivateSession fails. */
    REPLACED_BEFORE_REFUSED_SESSION_IS_CLOSED,

    /** A ServiceFault moves the Session to ReactivatingWait while A stays connected (#1414). */
    UNCHANGED_AFTER_SERVICE_FAULT
  }

  // Regression test for #2318: a Session is bound to the SecureChannel that carried its
  // CreateSession, and then to the one that carried its last successful ActivateSession (Part 4
  // §5.7.2.1, §5.7.3.1), and the Server rejects CloseSession on any other channel (§5.7.4.1). So
  // CloseSession goes out on the Session's own channel or not at all. The channel has to come from
  // the requests that carried it: when the Session becomes active, or a refused Session is closed,
  // the transport's current channel can already be a replacement. While the Session's own channel
  // stays connected, CloseSession still goes out on it.
  @ParameterizedTest
  @EnumSource(ChannelChange.class)
  void closeSessionGoesOutOnlyOnTheSessionsOwnChannel(ChannelChange change) throws Exception {
    var transport = new UascEmbeddedStubTransport();
    OpcUaClient client = newClient(transport);

    try {
      Channel sessionChannel;

      switch (change) {
        case REPLACED_DURING_INITIALIZER -> {
          var replaced = new AtomicBoolean(false);
          client.addSessionInitializer(
              (c, session) -> {
                if (replaced.compareAndSet(false, true)) {
                  transport.replaceChannel();
                }
                return CompletableFuture.completedFuture(Unit.VALUE);
              });

          client.connectAsync().get(5, TimeUnit.SECONDS);

          sessionChannel = transport.activateSessionChannels.get(0);
        }
        case REPLACED_BEFORE_REFUSED_SESSION_IS_CLOSED -> {
          transport.replaceChannelOnNextActivate();

          CompletableFuture<OpcUaClient> connect = client.connectAsync();
          assertThrows(ExecutionException.class, () -> connect.get(5, TimeUnit.SECONDS));

          sessionChannel = transport.createSessionChannels.get(0);
        }
        case UNCHANGED_AFTER_SERVICE_FAULT -> {
          client.connectAsync().get(5, TimeUnit.SECONDS);

          var fault =
              new ServiceFault(
                  new ResponseHeader(
                      DateTime.now(),
                      uint(1),
                      new StatusCode(StatusCodes.Bad_SessionNotActivated),
                      DiagnosticInfo.NULL_VALUE,
                      null,
                      null));
          transport.failNextReadWith(new UaServiceFaultException(fault));
          client
              .readValuesAsync(0.0, null, List.of())
              .handle((values, ex) -> Unit.VALUE)
              .get(5, TimeUnit.SECONDS);

          awaitState(
              client,
              State.ReactivatingWait,
              "session ServiceFault should move FSM to ReactivatingWait");

          sessionChannel = transport.currentChannel();
        }
        default -> throw new IllegalArgumentException(change.name());
      }

      client.disconnectAsync().get(5, TimeUnit.SECONDS);

      List<Channel> otherChannels =
          transport.closeSessionChannels.stream()
              .filter(channel -> channel != sessionChannel)
              .toList();
      assertEquals(
          List.of(),
          otherChannels,
          "CloseSession must never go out on a channel other than the Session's");

      if (change == ChannelChange.UNCHANGED_AFTER_SERVICE_FAULT) {
        assertEquals(
            1,
            transport.closeSessionChannels.size(),
            "CloseSession must still go out while the Session's own channel is connected");
      }
      assertEquals(State.Inactive, client.getSessionFsm().getState());
    } finally {
      transport.cleanup();
    }
  }

  private static OpcUaClient newClient(OpcClientTransport transport) {
    OpcUaClientConfig config =
        OpcUaClientConfig.builder()
            .setEndpoint(endpoint())
            .setDiscoveryEndpoints(List.of())
            .setSessionEndpointValidationEnabled(false)
            .setKeepAliveInterval(uint(60_000))
            .build();
    return new OpcUaClient(config, transport);
  }

  private static void awaitState(OpcUaClient client, State expectedState, String message) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      if (client.getSessionFsm().getState() == expectedState) {
        return;
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
    assertEquals(expectedState, client.getSessionFsm().getState(), message);
  }

  private static void awaitCondition(BooleanSupplier condition, String message) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
    assertTrue(condition.getAsBoolean(), message);
  }

  private static void drainSessionActivityListeners(OpcUaClient client) throws Exception {
    var drained = new CountDownLatch(1);
    SessionFsm.SessionActivityListeners listeners =
        client
            .getSessionFsm()
            .getFsm()
            .getFromContext(SessionFsm.KEY_SESSION_ACTIVITY_LISTENERS::get);
    listeners.executor.execute(drained::countDown);
    assertTrue(drained.await(5, TimeUnit.SECONDS), "activity listener executor should drain");
  }

  private static void assertFailedWithStatus(CompletableFuture<?> future, long expectedStatusCode) {
    ExecutionException ex =
        assertThrows(
            ExecutionException.class,
            () -> future.get(5, TimeUnit.SECONDS),
            "future should fail with status 0x" + Long.toHexString(expectedStatusCode));

    UaException uaException = assertInstanceOf(UaException.class, ex.getCause());
    assertEquals(expectedStatusCode, uaException.getStatusCode().value());
  }

  private static EndpointDescription endpoint() {
    return endpoint("opc.tcp://localhost:12685/test");
  }

  private static EndpointDescription endpoint(String endpointUrl) {
    var server =
        new ApplicationDescription(
            "urn:eclipse:milo:test:server",
            "urn:eclipse:milo:test:product",
            LocalizedText.english("test server"),
            ApplicationType.Server,
            null,
            null,
            null);

    var anonymousPolicy =
        new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null);

    return new EndpointDescription(
        endpointUrl,
        server,
        ByteString.NULL_VALUE,
        MessageSecurityMode.None,
        SecurityPolicy.None.getUri(),
        new UserTokenPolicy[] {anonymousPolicy},
        Stack.TCP_UASC_UABINARY_TRANSPORT_URI,
        ubyte(0));
  }

  private static ResponseHeader goodHeader() {
    return new ResponseHeader(
        DateTime.now(), uint(1), StatusCode.GOOD, DiagnosticInfo.NULL_VALUE, null, null);
  }

  /**
   * Minimal in-memory transport implementing {@link ChannelStateObservable} and {@link
   * CurrentChannelProvider} so SessionFsm transitions can be driven deterministically without
   * sockets or timers.
   */
  private static final class StubSessionTransport
      implements OpcClientTransport, ChannelStateObservable, CurrentChannelProvider {

    private final @Nullable PausableExecutor pausableExecutor;
    private final OpcClientTransportConfig config;
    private final List<TransitionListener> listeners = new CopyOnWriteArrayList<>();
    private final List<EmbeddedChannel> createdChannels = new CopyOnWriteArrayList<>();

    final AtomicInteger createSessionCalls = new AtomicInteger();
    final AtomicInteger closeSessionCalls = new AtomicInteger();
    final AtomicInteger disconnectCalls = new AtomicInteger();

    StubSessionTransport() {
      this(false);
    }

    StubSessionTransport(boolean pausable) {
      if (pausable) {
        this.pausableExecutor = new PausableExecutor();
        this.config =
            OpcTcpClientTransportConfig.newBuilder().setExecutor(pausableExecutor).build();
      } else {
        this.pausableExecutor = null;
        this.config = OpcTcpClientTransportConfig.newBuilder().build();
      }
    }

    void pauseExecutor() {
      assertNotNull(pausableExecutor);
      pausableExecutor.pause();
    }

    void resumeExecutor() {
      assertNotNull(pausableExecutor);
      pausableExecutor.resume();
    }

    void awaitExecutorIdle() {
      assertNotNull(pausableExecutor);
      awaitCondition(pausableExecutor::isIdle, "pausable executor should drain all queued tasks");
    }

    private volatile ChannelState channelState = ChannelState.DISCONNECTED;
    private volatile @Nullable EmbeddedChannel currentChannel;
    private final AtomicReference<Throwable> nextReadFailure = new AtomicReference<>();
    private final AtomicReference<Throwable> nextCloseFailure = new AtomicReference<>();
    private final AtomicReference<@Nullable Runnable> onBeforeAddTransitionListener =
        new AtomicReference<>();
    private final AtomicReference<@Nullable ChannelState> nextFailedConnectState =
        new AtomicReference<>();
    private final AtomicReference<@Nullable Throwable> nextConnectFailure = new AtomicReference<>();
    private final AtomicReference<@Nullable CompletableFuture<Unit>> nextChannelReady =
        new AtomicReference<>();
    private final AtomicReference<@Nullable CompletableFuture<UaResponseMessageType>>
        nextHeldCreateSession = new AtomicReference<>();
    private final AtomicReference<@Nullable CompletableFuture<UaResponseMessageType>>
        nextHeldActivateSession = new AtomicReference<>();

    // The response future returned for the last held ActivateSession, as the state machine sees it.
    final AtomicReference<CompletableFuture<UaResponseMessageType>> lastHeldActivateSession =
        new AtomicReference<>();

    @Override
    public OpcClientTransportConfig getConfig() {
      return config;
    }

    @Override
    public CompletableFuture<Unit> connect(ClientApplicationContext applicationContext) {
      Throwable failure = nextConnectFailure.getAndSet(null);
      ChannelState failedState = nextFailedConnectState.getAndSet(null);
      if (failure != null) {
        currentChannel = null;
        channelState = failedState != null ? failedState : ChannelState.RECONNECTING;
        return CompletableFuture.failedFuture(failure);
      }

      EmbeddedChannel channel = new EmbeddedChannel();
      createdChannels.add(channel);
      currentChannel = channel;
      channelState = ChannelState.CONNECTED;
      return CompletableFuture.completedFuture(Unit.VALUE);
    }

    @Override
    public CompletableFuture<Unit> disconnect() {
      disconnectCalls.incrementAndGet();
      EmbeddedChannel channel = currentChannel;
      currentChannel = null;
      channelState = ChannelState.DISCONNECTED;
      if (channel != null && channel.isOpen()) {
        channel.close();
      }
      return CompletableFuture.completedFuture(Unit.VALUE);
    }

    @Override
    public CompletableFuture<UaResponseMessageType> sendRequestMessage(
        Callable<UaRequestMessageType> requestSupplier, long channelTimeoutMillis) {

      CompletableFuture<Unit> channelReady = nextChannelReady.getAndSet(null);
      if (channelReady != null) {
        return channelReady.thenCompose(
            ignored -> {
              try {
                return sendRequestMessage(requestSupplier.call());
              } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
              }
            });
      }
      return OpcClientTransport.super.sendRequestMessage(requestSupplier, channelTimeoutMillis);
    }

    @Override
    public CompletableFuture<UaResponseMessageType> sendRequestMessage(
        UaRequestMessageType requestMessage) {

      if (requestMessage instanceof CreateSessionRequest) {
        createSessionCalls.incrementAndGet();
        CompletableFuture<UaResponseMessageType> held = nextHeldCreateSession.getAndSet(null);
        if (held != null) {
          return held.copy();
        }
        return CompletableFuture.completedFuture(createSessionResponse("session-1"));
      }

      if (requestMessage instanceof ActivateSessionRequest) {
        CompletableFuture<UaResponseMessageType> held = nextHeldActivateSession.getAndSet(null);
        if (held != null) {
          CompletableFuture<UaResponseMessageType> response = held.copy();
          lastHeldActivateSession.set(response);
          return response;
        }
        return CompletableFuture.completedFuture(activateSessionResponse());
      }

      if (requestMessage instanceof CloseSessionRequest) {
        closeSessionCalls.incrementAndGet();
        Throwable failure = nextCloseFailure.getAndSet(null);
        if (failure != null) {
          return CompletableFuture.failedFuture(failure);
        }
        if (channelState != ChannelState.CONNECTED) {
          // Simulate a transport that parks requests until the next channel arrives (so tests
          // fail loudly if CloseSession is mistakenly sent while disconnected/reconnecting).
          return new CompletableFuture<>();
        }
        return CompletableFuture.completedFuture(new CloseSessionResponse(goodHeader()));
      }

      if (requestMessage instanceof ReadRequest) {
        Throwable failure = nextReadFailure.getAndSet(null);
        if (failure != null) {
          return CompletableFuture.failedFuture(failure);
        }
        return CompletableFuture.failedFuture(
            new UaException(StatusCodes.Bad_NotImplemented, "stub read"));
      }

      return CompletableFuture.failedFuture(
          new UaException(StatusCodes.Bad_NotImplemented, "unexpected request: " + requestMessage));
    }

    static CreateSessionResponse createSessionResponse(String sessionId) {
      return new CreateSessionResponse(
          goodHeader(),
          new NodeId(1, sessionId),
          new NodeId(1, "auth-" + sessionId),
          60_000.0,
          ByteString.NULL_VALUE,
          ByteString.NULL_VALUE,
          new EndpointDescription[0],
          new SignedSoftwareCertificate[0],
          new SignatureData(null, null),
          uint(0));
    }

    static ActivateSessionResponse activateSessionResponse() {
      return new ActivateSessionResponse(
          goodHeader(), ByteString.NULL_VALUE, new StatusCode[0], new DiagnosticInfo[0]);
    }

    void failNextConnect(ChannelState resultingState, Throwable failure) {
      nextFailedConnectState.set(resultingState);
      nextConnectFailure.set(failure);
    }

    void deferNextChannelReady(CompletableFuture<Unit> channelReady) {
      nextChannelReady.set(channelReady);
    }

    void holdNextCreateSession(CompletableFuture<UaResponseMessageType> responseFuture) {
      nextHeldCreateSession.set(responseFuture);
    }

    void holdNextActivateSession(CompletableFuture<UaResponseMessageType> responseFuture) {
      nextHeldActivateSession.set(responseFuture);
    }

    @Override
    public void addTransitionListener(TransitionListener listener) {
      Runnable hook = onBeforeAddTransitionListener.getAndSet(null);
      if (hook != null) {
        hook.run();
      }
      listeners.add(listener);
    }

    @Override
    public void removeTransitionListener(TransitionListener listener) {
      listeners.remove(listener);
    }

    @Override
    public ChannelState getChannelState() {
      return channelState;
    }

    @Override
    public @Nullable Channel getCurrentChannel() {
      return currentChannel;
    }

    void failNextReadWith(Throwable failure) {
      nextReadFailure.set(failure);
    }

    void failNextCloseWith(Throwable failure) {
      nextCloseFailure.set(failure);
    }

    void setOnBeforeAddTransitionListener(Runnable hook) {
      onBeforeAddTransitionListener.set(hook);
    }

    void dropChannelWithoutNotification(ChannelState nextState) {
      EmbeddedChannel channel = currentChannel;
      currentChannel = null;
      channelState = nextState;
      if (channel != null && channel.isOpen()) {
        channel.close();
      }
    }

    void loseChannel(ChannelState nextState) {
      dropChannelWithoutNotification(nextState);
      for (TransitionListener listener : listeners) {
        listener.onStateTransition(false);
      }
    }

    void reconnectNewChannel() {
      EmbeddedChannel channel = new EmbeddedChannel();
      createdChannels.add(channel);
      currentChannel = channel;
      channelState = ChannelState.CONNECTED;
      for (TransitionListener listener : listeners) {
        listener.onStateTransition(true);
      }
    }

    void cleanup() {
      if (pausableExecutor != null) {
        pausableExecutor.shutdownNow();
      }
      for (EmbeddedChannel channel : createdChannels) {
        channel.finishAndReleaseAll();
      }
      createdChannels.clear();
    }
  }

  private static final class PausableExecutor extends AbstractExecutorService {

    private final ExecutorService delegate =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "session-fsm-pausable-test");
              t.setDaemon(true);
              return t;
            });
    private final Deque<Runnable> pausedQueue = new ArrayDeque<>();
    private final AtomicInteger pendingTasks = new AtomicInteger();
    private boolean paused = false;
    private volatile boolean shutdown = false;

    synchronized void pause() {
      paused = true;
    }

    void resume() {
      List<Runnable> toRun;
      synchronized (this) {
        paused = false;
        toRun = List.copyOf(pausedQueue);
        pausedQueue.clear();
      }
      for (Runnable task : toRun) {
        delegate.execute(task);
      }
    }

    boolean isIdle() {
      return pendingTasks.get() == 0;
    }

    @Override
    public void execute(@NonNull Runnable command) {
      pendingTasks.incrementAndGet();
      Runnable tracked =
          () -> {
            try {
              command.run();
            } finally {
              pendingTasks.decrementAndGet();
            }
          };
      synchronized (this) {
        if (paused) {
          pausedQueue.add(tracked);
          return;
        }
      }
      delegate.execute(tracked);
    }

    @Override
    public void shutdown() {
      shutdown = true;
      resume();
      delegate.shutdown();
    }

    @Override
    public @NonNull List<Runnable> shutdownNow() {
      shutdown = true;
      synchronized (this) {
        paused = false;
        pausedQueue.clear();
      }
      return delegate.shutdownNow();
    }

    @Override
    public boolean isShutdown() {
      return shutdown;
    }

    @Override
    public boolean isTerminated() {
      return delegate.isTerminated();
    }

    @Override
    public boolean awaitTermination(long timeout, @NonNull TimeUnit unit)
        throws InterruptedException {
      return delegate.awaitTermination(timeout, unit);
    }
  }

  /**
   * Minimal {@link AbstractUascClientTransport} backed by Netty {@link EmbeddedChannel}s that
   * inherits {@link AbstractUascClientTransport#sendRequestMessage(Callable, long)} directly,
   * matching TCP and WebSocket.
   */
  private static final class UascEmbeddedStubTransport extends AbstractUascClientTransport
      implements ChannelStateObservable, CurrentChannelProvider {

    private final TrackingExecutor executor;
    private final List<TransitionListener> listeners = new CopyOnWriteArrayList<>();
    private final List<EmbeddedChannel> createdChannels = new CopyOnWriteArrayList<>();
    final List<Channel> createSessionChannels = new CopyOnWriteArrayList<>();
    final List<Channel> activateSessionChannels = new CopyOnWriteArrayList<>();
    final List<Channel> closeSessionChannels = new CopyOnWriteArrayList<>();
    final AtomicInteger getChannelCalls = new AtomicInteger();
    final AtomicInteger inFlightExecutorTasks;

    private volatile ChannelState channelState = ChannelState.DISCONNECTED;
    private volatile @Nullable EmbeddedChannel currentChannel;
    private volatile CompletableFuture<Channel> channelFuture =
        CompletableFuture.failedFuture(new UaException(StatusCodes.Bad_ConnectionClosed));
    private final AtomicReference<@Nullable ChannelState> nextFailedConnectState =
        new AtomicReference<>();
    private final AtomicReference<@Nullable Throwable> nextConnectFailure = new AtomicReference<>();
    private final AtomicReference<@Nullable CountDownLatch> nextDisconnectReached =
        new AtomicReference<>();
    private final AtomicReference<@Nullable CompletableFuture<Unit>> nextDisconnectRelease =
        new AtomicReference<>();
    private final AtomicReference<@Nullable UaException> nextReadFailure = new AtomicReference<>();
    private volatile boolean replaceChannelOnNextActivate = false;

    UascEmbeddedStubTransport() {
      this(new TrackingExecutor());
    }

    private UascEmbeddedStubTransport(TrackingExecutor executor) {
      super(OpcTcpClientTransportConfig.newBuilder().setExecutor(executor).build());
      this.executor = executor;
      this.inFlightExecutorTasks = executor.inFlight;
    }

    @Override
    public OpcClientTransportConfig getConfig() {
      return config;
    }

    @Override
    public CompletableFuture<Unit> connect(ClientApplicationContext applicationContext) {
      Throwable failure = nextConnectFailure.getAndSet(null);
      ChannelState failedState = nextFailedConnectState.getAndSet(null);
      if (failure != null) {
        currentChannel = null;
        channelState = failedState != null ? failedState : ChannelState.CONNECTING;
        channelFuture = new CompletableFuture<>();
        return CompletableFuture.failedFuture(failure);
      }

      EmbeddedChannel channel = newEmbeddedChannel();
      currentChannel = channel;
      channelState = ChannelState.CONNECTED;
      channelFuture = CompletableFuture.completedFuture(channel);
      return CompletableFuture.completedFuture(Unit.VALUE);
    }

    @Override
    public CompletableFuture<Unit> disconnect() {
      CountDownLatch reached = nextDisconnectReached.getAndSet(null);
      CompletableFuture<Unit> release = nextDisconnectRelease.getAndSet(null);
      if (reached != null && release != null) {
        reached.countDown();
        return release.thenApply(
            ignored -> {
              finishDisconnect();
              return Unit.VALUE;
            });
      }
      finishDisconnect();
      return CompletableFuture.completedFuture(Unit.VALUE);
    }

    private void finishDisconnect() {
      EmbeddedChannel channel = currentChannel;
      currentChannel = null;
      channelState = ChannelState.DISCONNECTED;
      CompletableFuture<Channel> pending = channelFuture;
      channelFuture =
          CompletableFuture.failedFuture(new UaException(StatusCodes.Bad_ConnectionClosed));
      if (!pending.isDone()) {
        pending.completeExceptionally(new UaException(StatusCodes.Bad_ConnectionClosed));
      }
      if (channel != null && channel.isOpen()) {
        channel.close();
      }
    }

    @Override
    protected CompletableFuture<Channel> getChannel() {
      getChannelCalls.incrementAndGet();
      return channelFuture;
    }

    @Override
    protected @Nullable Channel getChannelOrNull() {
      EmbeddedChannel channel = currentChannel;
      return (channel != null && channel.isActive()) ? channel : null;
    }

    @Override
    public void addTransitionListener(TransitionListener listener) {
      listeners.add(listener);
    }

    @Override
    public void removeTransitionListener(TransitionListener listener) {
      listeners.remove(listener);
    }

    @Override
    public ChannelState getChannelState() {
      return channelState;
    }

    @Override
    public @Nullable Channel getCurrentChannel() {
      return currentChannel;
    }

    CompletableFuture<Channel> currentChannelFuture() {
      return channelFuture;
    }

    void failNextConnectAndWaitForChannel(ChannelState resultingState, Throwable failure) {
      nextFailedConnectState.set(resultingState);
      nextConnectFailure.set(failure);
    }

    void holdNextDisconnect(CountDownLatch reached, CompletableFuture<Unit> release) {
      nextDisconnectReached.set(reached);
      nextDisconnectRelease.set(release);
    }

    void dropChannelAndWaitForeverForNext(ChannelState nextState, boolean notifyListeners) {
      EmbeddedChannel channel = currentChannel;
      currentChannel = null;
      channelState = nextState;
      channelFuture = new CompletableFuture<>();
      if (channel != null && channel.isOpen()) {
        channel.close();
        handleChannelInactive(channel);
      }
      if (notifyListeners) {
        for (TransitionListener listener : listeners) {
          listener.onStateTransition(false);
        }
      }
    }

    EmbeddedChannel newActiveReplacementChannel() {
      EmbeddedChannel newChannel = newEmbeddedChannel();
      currentChannel = newChannel;
      channelState = ChannelState.CONNECTED;
      return newChannel;
    }

    /** Close the current channel and connect a new one, as a transport's reconnect does. */
    EmbeddedChannel replaceChannel() {
      EmbeddedChannel lost = currentChannel;
      if (lost != null && lost.isOpen()) {
        lost.close();
        handleChannelInactive(lost);
      }
      for (TransitionListener listener : listeners) {
        listener.onStateTransition(false);
      }

      EmbeddedChannel replacement = newEmbeddedChannel();
      currentChannel = replacement;
      channelState = ChannelState.CONNECTED;
      channelFuture = CompletableFuture.completedFuture(replacement);
      for (TransitionListener listener : listeners) {
        listener.onStateTransition(true);
      }
      return replacement;
    }

    /** Replace the channel when the next ActivateSession arrives, and fail that request. */
    void replaceChannelOnNextActivate() {
      replaceChannelOnNextActivate = true;
    }

    void failNextReadWith(UaException failure) {
      nextReadFailure.set(failure);
    }

    @Nullable Channel currentChannel() {
      return currentChannel;
    }

    void awaitExecutorIdle() {
      awaitCondition(() -> inFlightExecutorTasks.get() == 0, "transport executor should settle");
    }

    private EmbeddedChannel newEmbeddedChannel() {
      var channel =
          new EmbeddedChannel(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                  if (msg instanceof UascRequest req) {
                    UaRequestMessageType body = req.getRequestMessage();
                    promise.setSuccess();
                    if (body instanceof CreateSessionRequest) {
                      createSessionChannels.add(ctx.channel());
                      handleResponse(
                          req.getRequestId(),
                          StubSessionTransport.createSessionResponse("session-1"));
                    } else if (body instanceof ActivateSessionRequest) {
                      activateSessionChannels.add(ctx.channel());
                      if (replaceChannelOnNextActivate) {
                        replaceChannelOnNextActivate = false;
                        replaceChannel();
                        handleSendFailure(
                            req.getRequestId(),
                            new UaException(StatusCodes.Bad_ConnectionClosed, "channel replaced"));
                        return;
                      }
                      handleResponse(
                          req.getRequestId(), StubSessionTransport.activateSessionResponse());
                    } else if (body instanceof CloseSessionRequest) {
                      closeSessionChannels.add(ctx.channel());
                      handleResponse(req.getRequestId(), new CloseSessionResponse(goodHeader()));
                    } else {
                      UaException failure = nextReadFailure.getAndSet(null);
                      if (!(body instanceof ReadRequest) || failure == null) {
                        failure =
                            new UaException(StatusCodes.Bad_NotImplemented, "unexpected: " + body);
                      }
                      handleSendFailure(req.getRequestId(), failure);
                    }
                  } else {
                    ctx.write(msg, promise);
                  }
                }
              });
      createdChannels.add(channel);
      return channel;
    }

    void cleanup() {
      CompletableFuture<Unit> pendingRelease = nextDisconnectRelease.getAndSet(null);
      if (pendingRelease != null) {
        pendingRelease.complete(Unit.VALUE);
      }
      executor.shutdownNow();
      for (EmbeddedChannel channel : createdChannels) {
        channel.finishAndReleaseAll();
      }
      createdChannels.clear();
    }
  }

  private static final class TrackingExecutor extends AbstractExecutorService {

    private final ExecutorService delegate =
        Executors.newFixedThreadPool(
            4,
            r -> {
              Thread t = new Thread(r, "uasc-stub-test");
              t.setDaemon(true);
              return t;
            });
    final AtomicInteger inFlight = new AtomicInteger();
    private volatile boolean shutdown = false;

    @Override
    public void execute(@NonNull Runnable command) {
      inFlight.incrementAndGet();
      delegate.execute(
          () -> {
            try {
              command.run();
            } finally {
              inFlight.decrementAndGet();
            }
          });
    }

    @Override
    public void shutdown() {
      shutdown = true;
      delegate.shutdown();
    }

    @Override
    public @NonNull List<Runnable> shutdownNow() {
      shutdown = true;
      return delegate.shutdownNow();
    }

    @Override
    public boolean isShutdown() {
      return shutdown;
    }

    @Override
    public boolean isTerminated() {
      return delegate.isTerminated();
    }

    @Override
    public boolean awaitTermination(long timeout, @NonNull TimeUnit unit)
        throws InterruptedException {
      return delegate.awaitTermination(timeout, unit);
    }
  }
}
