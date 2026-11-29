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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.internal.ThreadExecutorMap;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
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
import java.util.concurrent.locks.LockSupport;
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
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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
    queuedExecutor.drain();

    assertTrue(disconnected.isDone());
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

  // A listener can close the channel from its connected callback; every observer must still hear
  // connected before disconnected.
  @Test
  void reentrantCloseDoesNotOvertakeConnectedNotification() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(new InlineExecutorService()), newConnection(channel));
    List<Boolean> transitions = new CopyOnWriteArrayList<>();
    transport.addTransitionListener(
        connected -> {
          if (connected) {
            channel.close();
          }
        });
    transport.addTransitionListener(transitions::add);

    transport.connect(applicationContext());
    completeHandshake(channel);

    assertEquals(List.of(true, false), transitions);
    assertNull(transport.getCurrentChannel());
  }

  // A continuation of the connect future can close the channel before the connected notice is
  // delivered; listeners must still hear connected before disconnected.
  @Test
  void futureCompletionCloseDoesNotOvertakeConnectedNotification() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(new InlineExecutorService()), newConnection(channel));
    List<Boolean> transitions = new CopyOnWriteArrayList<>();
    transport.addTransitionListener(transitions::add);

    transport.connect(applicationContext()).thenRun(channel::close);
    completeHandshake(channel);

    assertEquals(List.of(true, false), transitions);
    assertNull(transport.getCurrentChannel());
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
    var header =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);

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
