/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.reverse;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.HashedWheelTimer;
import io.netty.util.internal.ThreadExecutorMap;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.messages.AcknowledgeMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.ReverseHelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.CloseSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable.ChannelState;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.SecureChannelHandshakeException;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascClientAcknowledgeHandler;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascRequest;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests drive the transport through its public API: a pre-claimed connection over an {@link
 * EmbeddedChannel}, or a started {@link ReverseConnectManager} that a plain socket dials with
 * {@code ReverseHello}. No test reaches into the transport's or the manager's state. The one
 * stand-in is the SecureChannel handshake, which a test completes through the acknowledge handler's
 * future instead of speaking OpenSecureChannel.
 */
class ReverseTcpClientTransportTest {

  private static final String SERVER_URI = "urn:eclipse:milo:test:reverse:server";
  private static final String ENDPOINT_URL = "opc.tcp://localhost:12685/test";
  private static final String OTHER_ENDPOINT_URL = "opc.tcp://localhost:12685/other";

  private ExecutorService executor;
  private ScheduledExecutorService scheduledExecutor;

  @AfterEach
  void tearDown() {
    if (executor != null) {
      executor.shutdownNow();
    }
    if (scheduledExecutor != null) {
      scheduledExecutor.shutdownNow();
    }
  }

  // A transport made from one pre-claimed connection cannot connect again once its channel has
  // closed, so a request sent after the close must fail at once, not be written to the dead
  // channel or wait for a channel that will never come.
  @Test
  void directChannelCloseFailsLaterRequestsAtOnce() throws Exception {
    QueuingExecutorService queuedExecutor = queuingExecutor();
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(queuedExecutor), newConnection(channel));
    List<Boolean> transitions = new CopyOnWriteArrayList<>();
    transport.addTransitionListener(transitions::add);

    CompletableFuture<?> connected = transport.connect(applicationContext());
    completeHandshake(channel);
    queuedExecutor.drain();
    assertTrue(connected.isDone() && !connected.isCompletedExceptionally());

    channel.close();
    queuedExecutor.drain();

    assertEquals(List.of(true, false), transitions);
    assertNull(transport.getCurrentChannel());
    assertEquals(ChannelState.DISCONNECTED, transport.getChannelState());

    CompletableFuture<?> request = transport.sendRequestMessage(readRequest());
    queuedExecutor.drain();
    assertTerminalConnectionClosed(request);
  }

  @Test
  void directDisconnectThenClientReconnectFailsInsteadOfWaitingForChannel() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseConnectConnection connection = newConnection(channel);
    OpcUaClient client =
        OpcUaClient.createReverseConnect(
            clientConfig(),
            connection,
            builder -> builder.setExecutor(executor()).setScheduledExecutor(scheduledExecutor()));

    client.disconnectAsync().get(5, TimeUnit.SECONDS);

    CompletableFuture<OpcUaClient> reconnect = client.connectAsync();

    ExecutionException exception =
        assertThrows(ExecutionException.class, () -> reconnect.get(5, TimeUnit.SECONDS));
    UaException cause = assertInstanceOf(UaException.class, unwrap(exception.getCause()));

    assertEquals(StatusCodes.Bad_ConnectionClosed, cause.getStatusCode().value());
  }

  // OpcUaClient opens a Session even when the transport's connect fails, and the Session's
  // requests wait for the transport's next channel. So a claim that fails must already have the
  // transport waiting again by the time its connect future fails.
  @Test
  void blankEndpointClaimWaitsAgainBeforeFailingConnect() throws Exception {
    ReverseConnectManager manager = startedManager();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(), manager, ReverseConnectSelector.any());
    CompletableFuture<ChannelState> stateWhenFailed = new CompletableFuture<>();

    try {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      connected.whenComplete((u, ex) -> stateWhenFailed.complete(transport.getChannelState()));

      try (Socket blank = sendReverseHello(manager, " ")) {
        ExecutionException exception =
            assertThrows(ExecutionException.class, () -> connected.get(5, TimeUnit.SECONDS));
        UaException cause = assertInstanceOf(UaException.class, unwrap(exception.getCause()));

        assertEquals(StatusCodes.Bad_TcpEndpointUrlInvalid, cause.getStatusCode().value());
        assertEquals(ChannelState.CONNECTING, stateWhenFailed.get(5, TimeUnit.SECONDS));
        assertEquals("end of stream", readMessageType(blank), "the claimed channel is closed");
      }
    } finally {
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  // A disconnect that begins while a channel is open must report that channel's loss exactly once,
  // although the channel closes afterward.
  @Test
  void channelCloseDuringExplicitDisconnectEmitsOneDisconnectedTransition() throws Exception {
    QueuingExecutorService queuedExecutor = queuingExecutor();
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(queuedExecutor), newConnection(channel));
    List<Boolean> transitions = new CopyOnWriteArrayList<>();
    transport.addTransitionListener(transitions::add);

    transport.connect(applicationContext());
    completeHandshake(channel);
    queuedExecutor.drain();

    CompletableFuture<?> disconnected = transport.disconnect();
    channel.close();

    // The stack can report the close from a close thread of its own, so the disconnect's
    // completion may reach the executor a moment after the close.
    waitUntil(
        () -> {
          queuedExecutor.drain();
          return disconnected.isDone();
        });

    assertEquals(List.of(true, false), transitions);
    assertNull(transport.getCurrentChannel());
  }

  // ReverseConnectAcceptor releases a server's key when its client disconnects, and then looks for
  // pending candidates from that server. The transport must claim the server's next socket before
  // it reports the lost channel, or the acceptor claims it too and builds a second client.
  @Test
  void channelCloseRearmsBeforeDisconnectListenersScanPendingCandidates() throws Exception {
    LostChannel lost = loseConnectedChannelWithPendingReplacement();

    assertEquals(List.of(0), lost.pendingSeenByListener());
  }

  // Waiting again after a lost channel registers the selector, which the manager runs against the
  // pending candidates on the registering thread. That must not be a Netty event loop, where a slow
  // or blocking selector would stall every channel on the loop.
  @Test
  void channelCloseRunsSelectorOffTheEventLoop() throws Exception {
    LostChannel lost = loseConnectedChannelWithPendingReplacement();

    assertFalse(lost.replacementMatchedOnEventLoop(), "the selector ran on a Netty event loop");
  }

  // A connect() still registering its selector when the transport is disconnected and connected
  // again must retire its registration without making the transport forget the one that replaced
  // it. Otherwise a later connect() registers a second selector, and the one left behind claims the
  // next matching dial-in only for the transport to close it.
  @Test
  void lateRegistrationFromReplacedConnectDoesNotDuplicateSelector() throws Exception {
    ReverseConnectManager manager = startedManager();
    CountDownLatch matchingBlocked = new CountDownLatch(1);
    CountDownLatch releaseMatching = new CountDownLatch(1);
    AtomicBoolean blockedOnce = new AtomicBoolean(false);
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(),
            manager,
            candidate -> {
              if (OTHER_ENDPOINT_URL.equals(candidate.endpointUrl())) {
                if (blockedOnce.compareAndSet(false, true)) {
                  matchingBlocked.countDown();
                  awaitGate(releaseMatching);
                }
                return false;
              }
              return ENDPOINT_URL.equals(candidate.endpointUrl());
            });
    ClientApplicationContext application = applicationContext();

    try (Socket unmatched = sendReverseHello(manager, OTHER_ENDPOINT_URL)) {
      waitUntil(() -> manager.snapshot().pendingCandidates().size() == 1);

      // The first connect() registers a selector that blocks while matching the pending candidate.
      Thread firstConnect = new Thread(() -> transport.connect(application));
      firstConnect.start();
      awaitGate(matchingBlocked);

      transport.disconnect();
      transport.connect(application);

      releaseMatching.countDown();
      firstConnect.join(5_000);

      transport.connect(application);

      try (Socket matching = sendReverseHello(manager, ENDPOINT_URL)) {
        assertEquals(
            "HEL",
            readMessageType(matching),
            "the transport claims the dial-in and opens it with Hello, rather than closing it");
      }
    } finally {
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  // A listener can disconnect the transport from its connected callback; every observer must still
  // hear connected before disconnected.
  @Test
  void reentrantDisconnectDoesNotOvertakeConnectedNotification() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(new InlineExecutorService()), newConnection(channel));
    List<Boolean> transitions = new CopyOnWriteArrayList<>();
    transport.addTransitionListener(
        connected -> {
          if (connected) {
            transport.disconnect();
          }
        });
    transport.addTransitionListener(transitions::add);

    transport.connect(applicationContext());
    completeHandshake(channel);

    try {
      assertEquals(List.of(true, false), transitions);
      assertNull(transport.getCurrentChannel());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // A continuation of the connect future can disconnect the transport before the connected notice
  // is delivered; listeners must still hear connected before disconnected.
  @Test
  void futureCompletionDisconnectDoesNotOvertakeConnectedNotification() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(new InlineExecutorService()), newConnection(channel));
    List<Boolean> transitions = new CopyOnWriteArrayList<>();
    transport.addTransitionListener(transitions::add);

    transport.connect(applicationContext()).thenRun(transport::disconnect);
    completeHandshake(channel);

    try {
      assertEquals(List.of(true, false), transitions);
      assertNull(transport.getCurrentChannel());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // A completed SecureChannel handshake must reach connect callers even if the executor rejects
  // the task that reports it.
  @Test
  void rejectedHandshakeDispatchStillCompletesConnect() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(new RejectingExecutorService()), newConnection(channel));

    try {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      completeHandshake(channel);

      assertTrue(connected.isDone(), "executor rejection must not lose the completed handshake");
      connected.get(5, TimeUnit.SECONDS);
      assertTrue(channel.isOpen(), "a successful handshake remains usable");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // A socket close must preserve the OPN phase for endpoint refresh, while earlier closes must
  // still settle connect without suggesting stale discovery data.
  @ParameterizedTest
  @EnumSource(HandshakeClosePhase.class)
  void silentCloseReportsHandshakePhase(HandshakeClosePhase phase) throws Exception {
    var channel = new EmbeddedChannel();
    var transport = new ReverseTcpClientTransport(transportConfig(), newConnection(channel));
    var reportedFailure = new CompletableFuture<Throwable>();
    transport.addTransitionListener(
        new ChannelStateObservable.TransitionListener() {
          @Override
          public void onStateTransition(boolean connected) {}

          @Override
          public void onConnectFailure(Throwable failure) {
            reportedFailure.complete(failure);
          }
        });

    try {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      if (phase != HandshakeClosePhase.BEFORE_INITIALIZATION) {
        channel.runPendingTasks();
      }
      if (phase == HandshakeClosePhase.WAITING_FOR_OPEN_SECURE_CHANNEL) {
        channel.writeInbound(
            TcpMessageEncoder.encode(new AcknowledgeMessage(0, 65535, 65535, 0, 0)));
        channel.runPendingTasks();
      }

      // EmbeddedChannel.close() drains pending tasks first, which would initialize the pipeline
      // before the BEFORE_INITIALIZATION case can close the socket.
      channel.pipeline().close();
      channel.runPendingTasks();

      Throwable failure = reportedFailure.get(5, TimeUnit.SECONDS);
      assertEquals(
          phase == HandshakeClosePhase.WAITING_FOR_OPEN_SECURE_CHANNEL,
          failure instanceof SecureChannelHandshakeException);
      assertEquals(
          StatusCodes.Bad_ConnectionClosed,
          UaException.extractStatusCode(failure).orElseThrow().value());
      assertTerminalConnectionClosed(connected);
    } finally {
      transport.disconnect().get(5, TimeUnit.SECONDS);
      channel.finishAndReleaseAll();
    }
  }

  // Channel close triggered by a handshake timeout or error must not race ahead of the async
  // handshake completion callback and overwrite the specific failure with Bad_ConnectionClosed.
  @Test
  void channelCloseDuringHandshakeFailureDispatchPreservesOriginalCause() throws Exception {
    QueuingExecutorService queuedExecutor = queuingExecutor();
    var channel = new EmbeddedChannel();
    var transport =
        new ReverseTcpClientTransport(transportConfig(queuedExecutor), newConnection(channel));

    try {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      channel.runPendingTasks();

      handshakeFuture(channel)
          .completeExceptionally(
              new UaException(StatusCodes.Bad_Timeout, "timed out waiting for acknowledge"));
      channel.pipeline().close();
      channel.runPendingTasks();

      assertFalse(
          connected.isDone(),
          "channel close must not complete connect before handshake failure dispatch");

      queuedExecutor.drain();

      ExecutionException exception =
          assertThrows(ExecutionException.class, () -> connected.get(5, TimeUnit.SECONDS));
      UaException cause = assertInstanceOf(UaException.class, unwrap(exception.getCause()));
      assertEquals(StatusCodes.Bad_Timeout, cause.getStatusCode().value());
    } finally {
      transport.disconnect();
      queuedExecutor.drain();
      channel.finishAndReleaseAll();
    }
  }

  enum HandshakeClosePhase {
    BEFORE_INITIALIZATION,
    WAITING_FOR_ACKNOWLEDGE,
    WAITING_FOR_OPEN_SECURE_CHANNEL
  }

  // A connect() that joins the wait a lost channel started must not let the disconnected notice
  // out while the transport's selector is still matching the pending candidates. A listener such
  // as ReverseConnectAcceptor would otherwise find the replacement pending and give it to a second
  // client.
  @Test
  void joiningConnectDoesNotReportLossBeforeRearmFinishesMatching() throws Exception {
    ReverseConnectManager manager = startedManager();
    CountDownLatch rearmMatching = new CountDownLatch(1);
    CountDownLatch releaseMatching = new CountDownLatch(1);
    AtomicBoolean firstMatch = new AtomicBoolean(true);
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(),
            manager,
            candidate -> {
              if (!firstMatch.getAndSet(false)) {
                rearmMatching.countDown();
                awaitGate(releaseMatching);
              }
              return true;
            });
    CompletableFuture<Integer> pendingSeen = new CompletableFuture<>();
    transport.addTransitionListener(
        connected -> {
          if (!connected) {
            pendingSeen.complete(manager.snapshot().pendingCandidates().size());
          }
        });

    try (Socket first = sendReverseHello(manager, ENDPOINT_URL)) {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      waitUntil(() -> transport.getCurrentChannel() != null);
      completeHandshake(requireCurrentChannel(transport));
      connected.get(5, TimeUnit.SECONDS);

      try (Socket replacement = sendReverseHello(manager, ENDPOINT_URL)) {
        waitUntil(() -> manager.snapshot().pendingCandidates().size() == 1);

        first.close();
        awaitGate(rearmMatching);
        transport.connect(applicationContext());
        releaseMatching.countDown();

        assertEquals(
            0,
            pendingSeen.get(5, TimeUnit.SECONDS),
            "pending candidates at the disconnected notice");
      }
    } finally {
      releaseMatching.countDown();
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  // A connect-failure listener may disconnect the transport. The failed attempt's next wait has
  // then ended before it registered, and it must not claim, and so close, a pending dial-in that
  // another client could use.
  @Test
  void disconnectFromConnectFailureLeavesPendingDialInAlone() throws Exception {
    ReverseConnectManager manager = startedManager();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(), manager, ReverseConnectSelector.any());
    CompletableFuture<Void> disconnected = new CompletableFuture<>();
    transport.addTransitionListener(
        new ChannelStateObservable.TransitionListener() {
          @Override
          public void onStateTransition(boolean connected) {}

          @Override
          public void onConnectFailure(Throwable failure) {
            transport.disconnect();
            disconnected.complete(null);
          }
        });

    try (Socket first = sendReverseHello(manager, ENDPOINT_URL)) {
      transport.connect(applicationContext());
      waitUntil(() -> transport.getCurrentChannel() != null);
      Channel channel = requireCurrentChannel(transport);
      waitUntil(() -> channel.pipeline().get(UascClientAcknowledgeHandler.class) != null);

      try (Socket pending = sendReverseHello(manager, ENDPOINT_URL)) {
        waitUntil(() -> manager.snapshot().pendingCandidates().size() == 1);

        handshakeFuture(channel).completeExceptionally(new UaException(StatusCodes.Bad_Timeout));
        disconnected.get(5, TimeUnit.SECONDS);
        executor().submit(() -> {}).get(5, TimeUnit.SECONDS);

        assertEquals(1, manager.snapshot().pendingCandidates().size(), "pending candidates");
      }
    } finally {
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  // Enhanced policies bind a request's signatures to the channel it is built for. A request made
  // after the connected channel has closed must wait for the next channel, not be built against the
  // dead one, which can spend a single-use key on a request that cannot be sent.
  @Test
  void channelBoundRequestAfterCloseWaitsForTheNextChannel() throws Exception {
    ReverseConnectManager manager = startedManager();
    QueuingExecutorService queuedExecutor = new QueuingExecutorService();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(queuedExecutor), manager, ReverseConnectSelector.any());
    AtomicBoolean built = new AtomicBoolean(false);

    try (Socket first = sendReverseHello(manager, ENDPOINT_URL)) {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      waitUntil(() -> transport.getCurrentChannel() != null);
      Channel channel = requireCurrentChannel(transport);
      completeHandshake(channel);
      queuedExecutor.drain();
      connected.get(5, TimeUnit.SECONDS);

      channel.close().sync();
      transport.sendRequestMessage(
          () -> {
            built.set(true);
            return readRequest();
          },
          1_000);

      assertFalse(built.get(), "the request was built for the closed channel");
    } finally {
      queuedExecutor.drain();
      transport.disconnect();
      queuedExecutor.drain();
      manager.shutdown();
    }
  }

  // A channel-bound request reads the transport's current SecureChannel while it is built. If the
  // channel it was built for stops being the transport's meanwhile, the request must fail rather
  // than go out bound to a channel that is no longer in use.
  @Test
  void channelBoundRequestFailsIfItsChannelIsLostWhileBuilding() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(new InlineExecutorService()), newConnection(channel));

    try {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      completeHandshake(channel);
      connected.get(5, TimeUnit.SECONDS);
      channel.releaseOutbound();

      CompletableFuture<?> response =
          transport.sendRequestMessage(
              () -> {
                transport.disconnect();
                return readRequest();
              },
              0);

      ExecutionException exception =
          assertThrows(ExecutionException.class, () -> response.get(5, TimeUnit.SECONDS));
      UaException cause = assertInstanceOf(UaException.class, unwrap(exception.getCause()));
      assertEquals(StatusCodes.Bad_SecureChannelClosed, cause.getStatusCode().value());
      assertNull(channel.readOutbound(), "nothing was written to the channel");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Part 6 §7.1.4: a Client closes an open SecureChannel with CloseSecureChannel. OpenSecureChannel
  // completes on the channel's event loop before the transport acts on it, so a disconnect in
  // between must still send CloseSecureChannel once the channel is open, and close a channel whose
  // handshake has not finished without it.
  @ParameterizedTest(name = "secureChannelOpen={0}")
  @ValueSource(booleans = {true, false})
  void disconnectDuringHandshakeSendsCloseSecureChannelOnlyIfItOpened(boolean secureChannelOpen)
      throws Exception {

    QueuingExecutorService queuedExecutor = queuingExecutor();
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(queuedExecutor), newConnection(channel));
    AtomicInteger closeRequests = new AtomicInteger();

    try {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      if (secureChannelOpen) {
        completeHandshake(channel);
        assertFalse(connected.isDone(), "the transport has yet to act on the open SecureChannel");
      } else {
        channel.runPendingTasks();
      }
      channel
          .pipeline()
          .addFirst(
              new ChannelInboundHandlerAdapter() {
                @Override
                public void userEventTriggered(ChannelHandlerContext ctx, Object event)
                    throws Exception {
                  if (event instanceof CloseSecureChannelRequest) {
                    closeRequests.incrementAndGet();
                  }
                  super.userEventTriggered(ctx, event);
                }
              });

      channel.pipeline().addLast(new ClosesAfterCloseSecureChannel());

      transport.disconnect();
      channel.runPendingTasks();
      queuedExecutor.drain();
      channel.runPendingTasks();

      assertEquals(secureChannelOpen ? 1 : 0, closeRequests.get(), "CloseSecureChannel requests");
      assertFalse(channel.isOpen(), "the socket is closed after it");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // A selector still deciding when disconnect() ends its wait must not claim afterwards. The
  // manager would hand the transport a socket it no longer wants, and the transport would close a
  // dial-in that another client could use.
  @Test
  void selectorReturningAfterDisconnectLeavesCandidatePending() throws Exception {
    ReverseConnectManager manager = startedManager();
    CountDownLatch matching = new CountDownLatch(1);
    CountDownLatch releaseMatching = new CountDownLatch(1);
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(),
            manager,
            candidate -> {
              matching.countDown();
              awaitGate(releaseMatching);
              return true;
            });

    try (Socket pending = sendReverseHello(manager, ENDPOINT_URL)) {
      waitUntil(() -> manager.snapshot().pendingCandidates().size() == 1);

      CompletableFuture<?> connecting =
          CompletableFuture.supplyAsync(() -> transport.connect(applicationContext()));
      awaitGate(matching);
      transport.disconnect().get(5, TimeUnit.SECONDS);
      releaseMatching.countDown();
      connecting.get(5, TimeUnit.SECONDS);

      assertEquals(1, manager.snapshot().pendingCandidates().size(), "pending candidates");
    } finally {
      releaseMatching.countDown();
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  // Once disconnect() has returned, the attempt it ended must not claim, even when the manager is
  // already committing the claim its selector just chose. The transport must hold the attempt's
  // registration from before matching starts, so the close it makes and the claim contend under
  // the manager's lock. The test holds that lock to stop the matching thread at the commit, the
  // only
  // place this window can be held open.
  @Test
  void disconnectBeforeTheManagerCommitsAClaimLeavesCandidatePending() throws Exception {
    ReverseConnectManager manager = startedManager();
    CountDownLatch matching = new CountDownLatch(1);
    CountDownLatch releaseMatching = new CountDownLatch(1);
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(),
            manager,
            candidate -> {
              matching.countDown();
              awaitGate(releaseMatching);
              return true;
            });
    Field lockField = ReverseConnectManager.class.getDeclaredField("lock");
    lockField.setAccessible(true);
    ReentrantLock managerLock = (ReentrantLock) lockField.get(manager);

    try (Socket pending = sendReverseHello(manager, ENDPOINT_URL)) {
      waitUntil(() -> manager.snapshot().pendingCandidates().size() == 1);

      Thread connecting = new Thread(() -> transport.connect(applicationContext()));
      connecting.start();
      awaitGate(matching);

      managerLock.lock();
      try {
        releaseMatching.countDown();
        waitUntil(() -> managerLock.hasQueuedThread(connecting));

        transport.disconnect();
      } finally {
        managerLock.unlock();
      }
      connecting.join(5_000);

      assertEquals(1, manager.snapshot().pendingCandidates().size(), "pending candidates");
    } finally {
      releaseMatching.countDown();
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  // connect() must return the outcome of the attempt it started or joined. A claim that fails at
  // once, inside registration, starts the next attempt; the caller must still see its own fail.
  @Test
  void connectReturnsItsOwnAttemptWhenTheClaimFailsAtOnce() throws Exception {
    ReverseConnectManager manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setExecutor(Runnable::run)
            .setScheduler(scheduledExecutor())
            .build();
    manager.startup();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(), manager, ReverseConnectSelector.any());

    try (Socket blank = sendReverseHello(manager, " ")) {
      waitUntil(() -> manager.snapshot().pendingCandidates().size() == 1);

      CompletableFuture<?> connected = transport.connect(applicationContext());

      ExecutionException exception =
          assertThrows(ExecutionException.class, () -> connected.get(5, TimeUnit.SECONDS));
      UaException cause = assertInstanceOf(UaException.class, unwrap(exception.getCause()));
      assertEquals(StatusCodes.Bad_TcpEndpointUrlInvalid, cause.getStatusCode().value());
    } finally {
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  // A connect() still registering when disconnect() and a second connect() overtake it must return
  // its own attempt, which disconnect() ended, not the second connect()'s, which may never end.
  @Test
  void overtakenConnectReturnsItsOwnAttempt() throws Exception {
    ReverseConnectManager manager = startedManager();
    CountDownLatch matching = new CountDownLatch(1);
    CountDownLatch releaseMatching = new CountDownLatch(1);
    AtomicBoolean blockedOnce = new AtomicBoolean(false);
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(),
            manager,
            candidate -> {
              if (blockedOnce.compareAndSet(false, true)) {
                matching.countDown();
                awaitGate(releaseMatching);
              }
              return false;
            });

    try (Socket unmatched = sendReverseHello(manager, OTHER_ENDPOINT_URL)) {
      waitUntil(() -> manager.snapshot().pendingCandidates().size() == 1);

      CompletableFuture<CompletableFuture<?>> first =
          CompletableFuture.supplyAsync(() -> transport.connect(applicationContext()));
      awaitGate(matching);
      transport.disconnect().get(5, TimeUnit.SECONDS);
      CompletableFuture<?> second = transport.connect(applicationContext());
      releaseMatching.countDown();

      CompletableFuture<?> original = first.get(5, TimeUnit.SECONDS);
      assertThrows(ExecutionException.class, () -> original.get(5, TimeUnit.SECONDS));
      assertFalse(second.isDone(), "the second connect() is still waiting");
    } finally {
      releaseMatching.countDown();
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  // A channel-bound request that waits for the first handshake can be built only once that
  // handshake has been acted on. If the socket closed in between, building the request would spend
  // a single-use key on a channel that is already dead; it must wait for the next one instead.
  @Test
  void channelBoundRequestWaitingForHandshakeIsNotBuiltOnAClosedChannel() throws Exception {
    ReverseConnectManager manager = startedManager();
    QueuingExecutorService queuedExecutor = new QueuingExecutorService();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(queuedExecutor), manager, ReverseConnectSelector.any());
    AtomicBoolean built = new AtomicBoolean(false);

    try (Socket first = sendReverseHello(manager, ENDPOINT_URL)) {
      transport.connect(applicationContext());
      waitUntil(() -> transport.getCurrentChannel() != null);
      Channel channel = requireCurrentChannel(transport);

      transport.sendRequestMessage(
          () -> {
            built.set(true);
            return readRequest();
          },
          0);
      completeHandshake(channel);
      channel.close().sync();
      queuedExecutor.drain();

      assertFalse(built.get(), "the request was built for the closed channel");
    } finally {
      transport.disconnect();
      queuedExecutor.drain();
      manager.shutdown();
    }
  }

  // A connected channel whose socket finishes closing after its event loop has ended must still be
  // reported lost, and the requests written to it failed. Netty can no longer notify listeners on
  // that loop, nor tell the pipeline the channel went inactive, so the transport has to learn of
  // the close off the loop, or it keeps reporting a channel that is gone and leaves its requests
  // waiting for a response that cannot come.
  @Test
  void physicalLossAfterTheLoopEndsStillNotifiesTheTransport() throws Exception {
    CountDownLatch inClose = new CountDownLatch(1);
    CountDownLatch permitClose = new CountDownLatch(1);
    NioEventLoopGroup group = new NioEventLoopGroup(1);

    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      // With SO_LINGER set, Netty closes the socket off the loop, so the loop can end meanwhile.
      Channel channel =
          new Bootstrap()
              .group(group)
              .option(ChannelOption.SO_LINGER, 1)
              .channelFactory(
                  () ->
                      new NioSocketChannel() {
                        @Override
                        protected void doClose() throws Exception {
                          inClose.countDown();
                          awaitGate(permitClose);
                          super.doClose();
                        }
                      })
              .handler(new ChannelInboundHandlerAdapter())
              .connect(server.getLocalSocketAddress())
              .sync()
              .channel();

      try (Socket peer = server.accept()) {
        ReverseTcpClientTransport transport =
            new ReverseTcpClientTransport(transportConfig(), newConnection(channel));
        List<Boolean> transitions = new CopyOnWriteArrayList<>();
        transport.addTransitionListener(transitions::add);

        CompletableFuture<?> connected = transport.connect(applicationContext());
        completeHandshake(channel);
        connected.get(5, TimeUnit.SECONDS);
        executor().submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(true), transitions);

        // A request written to the channel, which nothing will answer. One byte stands in for
        // its encoding, which the handshake this test skips would have set up.
        CompletableFuture<Void> written = new CompletableFuture<>();
        channel
            .pipeline()
            .addLast(
                new ChannelOutboundHandlerAdapter() {
                  @Override
                  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    if (msg instanceof UascRequest) {
                      promise.addListener(future -> written.complete(null));
                      ctx.write(ctx.alloc().buffer(1).writeByte(42), promise);
                    } else {
                      ctx.write(msg, promise);
                    }
                  }
                });
        CompletableFuture<?> request = transport.sendRequestMessage(readRequest());
        written.get(5, TimeUnit.SECONDS);

        channel.close();
        awaitGate(inClose);
        group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        waitUntil(() -> channel.eventLoop().isTerminated());

        permitClose.countDown();
        waitUntil(() -> !channel.isOpen() && channel.closeFuture().isDone());
        waitUntil(() -> transitions.size() == 2);

        assertEquals(List.of(true, false), transitions);
        assertEquals(ChannelState.DISCONNECTED, transport.getChannelState());
        assertTerminalConnectionClosed(request);
      }
    } finally {
      permitClose.countDown();
      group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
    }
  }

  // disconnect() bounds its wait for CloseSecureChannel with the transport's timer. A timer that
  // refuses the bound, because it is full or stopped, must not keep the socket open, nor leave the
  // next disconnect() waiting for a teardown that never ends.
  @Test
  void disconnectClosesTheSocketWhenTheTimerRefusesItsBound() throws Exception {
    // A wheel that takes one timeout, which is taken.
    var timer =
        new HashedWheelTimer(
            Executors.defaultThreadFactory(), 10, TimeUnit.MILLISECONDS, 64, false, 1);
    timer.newTimeout(timeout -> {}, 1, TimeUnit.DAYS);
    NioEventLoopGroup group = new NioEventLoopGroup(1);

    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Channel channel =
          new Bootstrap()
              .group(group)
              .channel(NioSocketChannel.class)
              .handler(new ChannelInboundHandlerAdapter())
              .connect(server.getLocalSocketAddress())
              .sync()
              .channel();

      try (Socket peer = server.accept()) {
        OpcTcpClientTransportConfig config =
            OpcTcpClientTransportConfig.newBuilder()
                .setWheelTimer(timer)
                .setExecutor(executor())
                .setScheduledExecutor(scheduledExecutor())
                .build();
        ReverseTcpClientTransport transport =
            new ReverseTcpClientTransport(config, newConnection(channel));

        transport.disconnect().get(5, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());

        transport.disconnect().get(5, TimeUnit.SECONDS);
      }
    } finally {
      group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
      timer.stop();
    }
  }

  // A channel-bound request that waits through channels that close before it can use them must
  // hold one release for its wait, not one for every channel it skipped: each would keep its
  // attempt, and with it that closed channel, for as long as the request waits.
  @Test
  void requestWaitingThroughClosedChannelsHoldsOneRelease() throws Exception {
    ReverseConnectManager manager = startedManager();
    QueuingExecutorService queuedExecutor = new QueuingExecutorService();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(queuedExecutor), manager, ReverseConnectSelector.any());

    try {
      transport.connect(applicationContext());
      transport.sendRequestMessage(ReverseTcpClientTransportTest::readRequest, 0);

      CompletableFuture<?> wait = channelWaitOf(transport);
      int baseline = wait.getNumberOfDependents();

      for (int i = 0; i < 3; i++) {
        try (Socket peer = sendReverseHello(manager, ENDPOINT_URL)) {
          waitUntil(() -> transport.getCurrentChannel() != null);
          Channel channel = requireCurrentChannel(transport);

          // The channel closes before the transport acts on its open SecureChannel.
          completeHandshake(channel);
          channel.close().sync();
          queuedExecutor.drain();

          assertEquals(ChannelState.CONNECTING, transport.getChannelState());
        }
      }

      assertFalse(wait.isDone());
      assertEquals(baseline, wait.getNumberOfDependents(), "releases held after 3 closed channels");
    } finally {
      transport.disconnect();
      queuedExecutor.drain();
      manager.shutdown();
    }
  }

  // A claim whose ReverseHello names no endpoint fails before its handshake starts. The failure is
  // reported from the transport's executor, as every handshake's outcome is, and not from the
  // manager's, whose lane delivers the claims of every client it serves.
  @Test
  void blankEndpointFailureIsReportedFromTheTransportsExecutor() throws Exception {
    ReverseConnectManager manager = startedManager();
    ExecutorService transportExecutor = Executors.newSingleThreadExecutor();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(transportExecutor), manager, ReverseConnectSelector.any());

    CompletableFuture<Thread> reported = new CompletableFuture<>();
    transport.addTransitionListener(
        new ChannelStateObservable.TransitionListener() {
          @Override
          public void onStateTransition(boolean connected) {}

          @Override
          public void onConnectFailure(Throwable failure) {
            reported.complete(Thread.currentThread());
          }
        });

    try {
      Thread transportThread =
          transportExecutor.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
      CompletableFuture<?> connected = transport.connect(applicationContext());

      try (Socket blank = sendReverseHello(manager, " ")) {
        assertThrows(ExecutionException.class, () -> connected.get(5, TimeUnit.SECONDS));
        assertSame(transportThread, reported.get(5, TimeUnit.SECONDS));
      }
    } finally {
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
      transportExecutor.shutdownNow();
    }
  }

  // Every disconnect() caller must see the transport's teardown done: a second call made while the
  // first is still closing the socket must not succeed before the socket has closed.
  @Test
  void overlappingDisconnectWaitsForTheSocket() throws Exception {
    ReverseConnectManager manager = startedManager();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(), manager, ReverseConnectSelector.any());

    try (Socket peer = sendReverseHello(manager, ENDPOINT_URL)) {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      waitUntil(() -> transport.getCurrentChannel() != null);
      Channel channel = requireCurrentChannel(transport);
      completeHandshake(channel);
      connected.get(5, TimeUnit.SECONDS);

      CountDownLatch closing = new CountDownLatch(1);
      List<Runnable> heldCloses = new CopyOnWriteArrayList<>();
      channel
          .pipeline()
          .addFirst(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                  heldCloses.add(() -> ctx.close(promise));
                  closing.countDown();
                }
              });
      channel.pipeline().addLast(new ClosesAfterCloseSecureChannel());

      CompletableFuture<?> first = transport.disconnect();
      awaitGate(closing);
      assertTrue(channel.isOpen());
      assertFalse(first.isDone());

      CompletableFuture<?> second = transport.disconnect();
      assertFalse(second.isDone(), "the second disconnect() succeeded with the socket still open");

      channel.eventLoop().execute(() -> heldCloses.forEach(Runnable::run));
      first.get(5, TimeUnit.SECONDS);
      second.get(5, TimeUnit.SECONDS);
      assertFalse(channel.isOpen());
    } finally {
      transport.disconnect();
      manager.shutdown();
    }
  }

  // A second disconnect() that returns while the first is still running a callback must find the
  // first one's registration already removed, so the ended attempt cannot claim a new dial-in.
  @Test
  void secondDisconnectCannotLeaveAnOldSelectorArmed() throws Exception {
    ReverseConnectManager manager = startedManager();
    AtomicBoolean matched = new AtomicBoolean(false);
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(),
            manager,
            candidate -> {
              matched.set(true);
              return true;
            });
    CountDownLatch insideCallback = new CountDownLatch(1);
    CountDownLatch releaseCallback = new CountDownLatch(1);

    try {
      transport
          .connect(applicationContext())
          .whenComplete(
              (u, ex) -> {
                insideCallback.countDown();
                awaitGate(releaseCallback);
              });
      CompletableFuture<?> first = CompletableFuture.supplyAsync(transport::disconnect);
      awaitGate(insideCallback);

      transport.disconnect().get(5, TimeUnit.SECONDS);

      try (Socket peer = sendReverseHello(manager, ENDPOINT_URL)) {
        waitUntil(() -> matched.get() || !manager.snapshot().pendingCandidates().isEmpty());
        assertFalse(matched.get(), "the ended attempt's selector matched a new dial-in");
      } finally {
        releaseCallback.countDown();
        first.get(5, TimeUnit.SECONDS);
      }
    } finally {
      releaseCallback.countDown();
      manager.shutdown();
    }
  }

  // Part 6 §7.1.4: CloseSecureChannel goes before the socket closes. A disconnect() on the
  // channel's
  // own event loop, just after OpenSecureChannel succeeded there, must not close the socket before
  // the pipeline has written CloseSecureChannel.
  @Test
  void disconnectOnTheEventLoopSendsCloseSecureChannelBeforeTheSocketCloses() throws Exception {
    ReverseConnectManager manager = startedManager();
    QueuingExecutorService queuedExecutor = queuingExecutor();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(queuedExecutor), manager, ReverseConnectSelector.any());

    try (Socket peer = sendReverseHello(manager, ENDPOINT_URL)) {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      waitUntil(() -> transport.getCurrentChannel() != null);
      Channel channel = requireCurrentChannel(transport);
      waitUntil(() -> channel.pipeline().get(UascClientAcknowledgeHandler.class) != null);

      ClosesAfterCloseSecureChannel pipelineClose = new ClosesAfterCloseSecureChannel();
      channel.pipeline().addLast(pipelineClose);

      channel
          .eventLoop()
          .submit(
              () -> {
                completeHandshake(channel);
                assertFalse(connected.isDone());
                transport.disconnect();
                return null;
              })
          .sync();
      channel.eventLoop().submit(() -> {}).sync();
      queuedExecutor.drain();

      assertEquals(List.of(true), pipelineClose.activeAtCloseSecureChannel);
      assertFalse(channel.isOpen());
    } finally {
      transport.disconnect();
      queuedExecutor.drain();
      manager.shutdown();
    }
  }

  // A request that times out waiting for a channel, channel-bound or plain, must let go of the
  // attempt it waited on, so an outage that lasts while requests keep timing out does not retain
  // each of them.
  @Test
  void expiredChannelWaitersDetachDuringAnExtendedOutage() throws Exception {
    ReverseConnectManager manager = startedManager();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(), manager, ReverseConnectSelector.any());

    try {
      transport.connect(applicationContext());
      CompletableFuture<Channel> ready = transport.getChannel();
      int baseline = ready.getNumberOfDependents();

      List<CompletableFuture<?>> requests = new ArrayList<>();
      for (int i = 0; i < 1000; i++) {
        requests.add(transport.sendRequestMessage(ReverseTcpClientTransportTest::readRequest, 25));
        requests.add(transport.sendRequestMessage(readRequest(25)));
      }
      for (CompletableFuture<?> request : requests) {
        ExecutionException error =
            assertThrows(ExecutionException.class, () -> request.get(5, TimeUnit.SECONDS));
        assertEquals(
            StatusCodes.Bad_Timeout, UaException.extractStatusCode(error).orElseThrow().value());
      }

      assertEquals(baseline, ready.getNumberOfDependents(), "dependents left after the timeouts");
    } finally {
      transport.disconnect();
      manager.shutdown();
    }
  }

  // Netty notifies close listeners on the channel's event loop, and cannot once that loop has
  // terminated. A disconnect after that must still settle from the socket's own close.
  @Test
  void disconnectSettlesWhenTheChannelsEventLoopHasTerminated() throws Exception {
    QueuingExecutorService queuedExecutor = queuingExecutor();
    NioEventLoopGroup group = new NioEventLoopGroup(1);

    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Channel channel =
          new Bootstrap()
              .group(group)
              .channel(NioSocketChannel.class)
              .handler(new ChannelInboundHandlerAdapter())
              .connect(server.getLocalSocketAddress())
              .sync()
              .channel();

      try (Socket peer = server.accept()) {
        ReverseTcpClientTransport transport =
            new ReverseTcpClientTransport(transportConfig(queuedExecutor), newConnection(channel));
        transport.connect(applicationContext());
        waitUntil(() -> channel.pipeline().get(UascClientAcknowledgeHandler.class) != null);

        group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        assertTrue(channel.closeFuture().isSuccess(), "the socket closed with its loop");

        CompletableFuture<?> disconnected = transport.disconnect();
        queuedExecutor.drain();

        assertTrue(disconnected.isDone(), "disconnect() settled");
      }
    } finally {
      group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
    }
  }

  /**
   * Connect a manager-bound transport over a real socket, park a second matching socket as a
   * pending candidate, then close the first from the Server's side and record what the transport's
   * disconnected listener and its selector observed.
   */
  private LostChannel loseConnectedChannelWithPendingReplacement() throws Exception {
    ReverseConnectManager manager = startedManager();
    AtomicBoolean replacementMatchedOnEventLoop = new AtomicBoolean(false);
    AtomicBoolean firstMatched = new AtomicBoolean(false);
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(),
            manager,
            candidate -> {
              if (!ENDPOINT_URL.equals(candidate.endpointUrl())) {
                return false;
              }
              if (!firstMatched.compareAndSet(false, true)) {
                replacementMatchedOnEventLoop.set(ThreadExecutorMap.currentExecutor() != null);
              }
              return true;
            });
    List<Integer> pendingSeenByListener = new CopyOnWriteArrayList<>();

    try (Socket first = sendReverseHello(manager, ENDPOINT_URL)) {
      CompletableFuture<?> connected = transport.connect(applicationContext());
      waitUntil(() -> transport.getCurrentChannel() != null);
      completeHandshake(requireCurrentChannel(transport));
      connected.get(5, TimeUnit.SECONDS);

      try (Socket replacement = sendReverseHello(manager, ENDPOINT_URL)) {
        waitUntil(() -> manager.snapshot().pendingCandidates().size() == 1);

        transport.addTransitionListener(
            isConnected -> {
              if (!isConnected) {
                pendingSeenByListener.add(manager.snapshot().pendingCandidates().size());
              }
            });

        first.close();
        waitUntil(() -> !pendingSeenByListener.isEmpty());

        return new LostChannel(
            List.copyOf(pendingSeenByListener), replacementMatchedOnEventLoop.get());
      }
    } finally {
      transport.disconnect().get(5, TimeUnit.SECONDS);
      manager.shutdown();
    }
  }

  private record LostChannel(
      List<Integer> pendingSeenByListener, boolean replacementMatchedOnEventLoop) {}

  private ReverseConnectManager startedManager() throws Exception {
    ReverseConnectManager manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setExecutor(executor())
            .setScheduler(scheduledExecutor())
            .build();
    manager.startup();
    return manager;
  }

  private static Socket sendReverseHello(ReverseConnectManager manager, String endpointUrl)
      throws Exception {

    SocketAddress listener = manager.snapshot().listeners().get(0).boundAddress();
    ByteBuf message = TcpMessageEncoder.encode(new ReverseHelloMessage(SERVER_URI, endpointUrl));

    Socket socket = new Socket();
    try {
      socket.setSoTimeout(5_000);
      socket.connect(listener);

      byte[] bytes = new byte[message.readableBytes()];
      message.readBytes(bytes);
      socket.getOutputStream().write(bytes);
      socket.getOutputStream().flush();
    } finally {
      message.release();
    }

    return socket;
  }

  private static String readMessageType(Socket socket) throws Exception {
    byte[] messageType = socket.getInputStream().readNBytes(3);

    return messageType.length == 3
        ? new String(messageType, StandardCharsets.US_ASCII)
        : "end of stream";
  }

  private static Channel requireCurrentChannel(ReverseTcpClientTransport transport) {
    Channel channel = transport.getCurrentChannel();
    assertTrue(channel != null, "the transport has claimed a channel");
    return channel;
  }

  /**
   * Complete the SecureChannel handshake on {@code channel} as if OpenSecureChannel had succeeded,
   * once the transport has installed the client pipeline.
   */
  private static void completeHandshake(Channel channel) throws Exception {
    if (channel instanceof EmbeddedChannel embedded) {
      embedded.runPendingTasks();
    } else {
      waitUntil(() -> channel.pipeline().get(UascClientAcknowledgeHandler.class) != null);
    }

    var secureChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
    secureChannel.setChannel(channel);

    handshakeFuture(channel).complete(secureChannel);
  }

  @SuppressWarnings("unchecked")
  private static CompletableFuture<ClientSecureChannel> handshakeFuture(Channel channel)
      throws Exception {

    UascClientAcknowledgeHandler acknowledge =
        channel.pipeline().get(UascClientAcknowledgeHandler.class);
    assertTrue(acknowledge != null, "the transport has installed the client pipeline");

    Field field = UascClientAcknowledgeHandler.class.getDeclaredField("handshakeFuture");
    field.setAccessible(true);

    return (CompletableFuture<ClientSecureChannel>) field.get(acknowledge);
  }

  /**
   * The future a waiting channel-bound request completes once it has a channel: the one request
   * waiting on the transport's current attempt.
   */
  private static CompletableFuture<?> channelWaitOf(ReverseTcpClientTransport transport)
      throws Exception {

    Field stateField = ReverseTcpClientTransport.class.getDeclaredField("state");
    stateField.setAccessible(true);
    Object state = stateField.get(transport);

    Method attemptAccessor = state.getClass().getDeclaredMethod("attempt");
    attemptAccessor.setAccessible(true);
    Object attempt = attemptAccessor.invoke(state);

    Field waitersField = attempt.getClass().getDeclaredField("waiters");
    waitersField.setAccessible(true);
    Set<?> waiters = (Set<?>) waitersField.get(attempt);
    assertEquals(1, waiters.size(), "one request waits");

    Object waiter = waiters.iterator().next();
    Field targetField =
        Arrays.stream(waiter.getClass().getDeclaredFields())
            .filter(field -> field.getType() == CompletableFuture.class)
            .findFirst()
            .orElseThrow();
    targetField.setAccessible(true);

    return (CompletableFuture<?>) targetField.get(waiter);
  }

  private QueuingExecutorService queuingExecutor() {
    QueuingExecutorService queued = new QueuingExecutorService();
    executor = queued;
    return queued;
  }

  private OpcTcpClientTransportConfig transportConfig() {
    return transportConfig(executor());
  }

  private OpcTcpClientTransportConfig transportConfig(ExecutorService executor) {
    return OpcTcpClientTransportConfig.newBuilder()
        .setExecutor(executor)
        .setScheduledExecutor(scheduledExecutor())
        .build();
  }

  private ExecutorService executor() {
    if (executor == null) {
      executor = Executors.newSingleThreadExecutor();
    }
    return executor;
  }

  private ScheduledExecutorService scheduledExecutor() {
    if (scheduledExecutor == null) {
      scheduledExecutor = Executors.newSingleThreadScheduledExecutor();
    }
    return scheduledExecutor;
  }

  private static ReverseConnectConnection newConnection(Channel channel) {
    Instant now = Instant.now();

    return new ReverseConnectConnection(
        channel,
        new ReverseConnectCandidateSnapshot(
            UUID.randomUUID(),
            ReverseConnectCandidateState.CLAIMED,
            SERVER_URI,
            ENDPOINT_URL,
            null,
            null,
            now,
            now,
            now,
            null,
            null,
            null));
  }

  private static ClientApplicationContext applicationContext() {
    return new ClientApplicationContext() {
      @Override
      public EndpointDescription getEndpoint() {
        return endpoint();
      }

      @Override
      public Optional<CertificateIdentity> getCertificateIdentity(
          SecurityPolicyProfile securityPolicyProfile) {
        return Optional.empty();
      }

      @Override
      public CertificateValidator getCertificateValidator() {
        return new CertificateValidator.InsecureCertificateValidator();
      }

      @Override
      public EncodingContext getEncodingContext() {
        return DefaultEncodingContext.INSTANCE;
      }

      @Override
      public UInteger getRequestTimeout() {
        return uint(5_000);
      }
    };
  }

  private static OpcUaClientConfig clientConfig() {
    return OpcUaClientConfig.builder()
        .setEndpoint(endpoint())
        .setDiscoveryEndpoints(List.of())
        .build();
  }

  private static EndpointDescription endpoint() {
    var server =
        new ApplicationDescription(
            SERVER_URI,
            "urn:eclipse:milo:test:product",
            LocalizedText.english("test server"),
            ApplicationType.Server,
            null,
            null,
            null);

    var anonymousPolicy =
        new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null);

    return new EndpointDescription(
        ENDPOINT_URL,
        server,
        ByteString.NULL_VALUE,
        MessageSecurityMode.None,
        SecurityPolicy.None.getUri(),
        new UserTokenPolicy[] {anonymousPolicy},
        Stack.TCP_UASC_UABINARY_TRANSPORT_URI,
        ubyte(0));
  }

  private static ReadRequest readRequest() {
    return readRequest(0);
  }

  private static ReadRequest readRequest(long timeoutHintMillis) {
    var header =
        new RequestHeader(
            NodeId.NULL_VALUE,
            DateTime.now(),
            uint(1),
            uint(0),
            null,
            uint(timeoutHintMillis),
            null);

    return new ReadRequest(header, 0.0, TimestampsToReturn.Neither, null);
  }

  private static void assertTerminalConnectionClosed(CompletableFuture<?> future) {
    ExecutionException exception =
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    UaException cause = assertInstanceOf(UaException.class, unwrap(exception.getCause()));

    assertEquals(StatusCodes.Bad_ConnectionClosed, cause.getStatusCode().value());
  }

  private static void awaitGate(CountDownLatch gate) {
    try {
      if (!gate.await(30, TimeUnit.SECONDS)) {
        throw new AssertionError("the test never released its gate");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void waitUntil(BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
    }

    assertTrue(condition.getAsBoolean());
  }

  private static Throwable unwrap(Throwable t) {
    if (t instanceof CompletionException && t.getCause() != null) {
      return unwrap(t.getCause());
    } else {
      return t;
    }
  }

  /**
   * Stands in for the UASC message handler, which the tests' handshake skips: on CloseSecureChannel
   * it closes the channel, as that handler does once the request is written, and records whether
   * the channel was still active when it arrived.
   */
  private static final class ClosesAfterCloseSecureChannel extends ChannelInboundHandlerAdapter {

    final List<Boolean> activeAtCloseSecureChannel = new CopyOnWriteArrayList<>();

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
      if (event instanceof CloseSecureChannelRequest) {
        activeAtCloseSecureChannel.add(ctx.channel().isActive());
        ctx.close();
      } else {
        super.userEventTriggered(ctx, event);
      }
    }
  }

  /** An executor that holds its tasks until the test drains them. */
  private static class QueuingExecutorService extends AbstractExecutorService {

    private final List<Runnable> tasks = Collections.synchronizedList(new ArrayList<>());

    private volatile boolean shutdown;

    @Override
    public void shutdown() {
      shutdown = true;
    }

    @Override
    public @NonNull List<Runnable> shutdownNow() {
      shutdown = true;

      synchronized (tasks) {
        List<Runnable> queued = new ArrayList<>(tasks);
        tasks.clear();
        return queued;
      }
    }

    @Override
    public boolean isShutdown() {
      return shutdown;
    }

    @Override
    public boolean isTerminated() {
      return shutdown;
    }

    @Override
    public boolean awaitTermination(long timeout, @NonNull TimeUnit unit) {
      return shutdown;
    }

    @Override
    public void execute(@NonNull Runnable command) {
      tasks.add(command);
    }

    void drain() {
      while (true) {
        @Nullable Runnable next;
        synchronized (tasks) {
          if (tasks.isEmpty()) {
            return;
          }
          next = tasks.remove(0);
        }
        next.run();
      }
    }
  }

  /** An executor that runs each task on the submitting thread. */
  private static class InlineExecutorService extends QueuingExecutorService {

    @Override
    public void execute(@NonNull Runnable command) {
      command.run();
    }
  }

  /** An executor that refuses every task, as a saturated or stopped one does. */
  private static class RejectingExecutorService extends QueuingExecutorService {

    @Override
    public void execute(@NonNull Runnable command) {
      throw new RejectedExecutionException("saturated");
    }
  }
}
