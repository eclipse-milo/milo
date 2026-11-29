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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.HashedWheelTimer;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.messages.AcknowledgeMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.SecureChannelHandshakeException;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascClientAcknowledgeHandler;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ReverseTcpClientTransportTest {

  private static final String SERVER_URI = "urn:eclipse:milo:test:reverse:server";
  private static final String ENDPOINT_URL = "opc.tcp://localhost:12685/test";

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

  @Test
  void directChannelCloseReplacesCompletedChannelFutureWithTerminalFailure() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport = newTransport(channel);
    CompletableFuture<Channel> completedFuture = CompletableFuture.completedFuture(channel);
    CountDownLatch disconnected = new CountDownLatch(1);

    setField(transport, "started", true);
    setField(transport, "disconnecting", false);
    setField(transport, "directConnectionConsumed", true);
    setField(transport, "currentChannel", channel);
    setField(transport, "channelFuture", completedFuture);

    transport.addTransitionListener(
        connected -> {
          if (!connected) {
            disconnected.countDown();
          }
        });

    invokeOnChannelClosed(transport, channel);

    assertNull(transport.getCurrentChannel());
    assertTrue(disconnected.await(5, TimeUnit.SECONDS));

    CompletableFuture<Channel> terminalFuture = channelFuture(transport);
    assertNotSame(completedFuture, terminalFuture);
    assertTerminalConnectionClosed(terminalFuture);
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

  @Test
  void blankManagerClaimRearmsBeforeFailingOldFuture() throws Exception {
    ReverseConnectManager manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setExecutor(executor())
            .setScheduler(scheduledExecutor())
            .build();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(), manager, ReverseConnectSelector.any());
    CompletableFuture<Channel> originalFuture = new CompletableFuture<>();
    EmbeddedChannel channel = new EmbeddedChannel();

    try {
      setField(transport, "started", true);
      setField(transport, "disconnecting", false);
      setField(transport, "channelFuture", originalFuture);

      invokeInitializeClaimedConnection(transport, newConnection(channel, " "), originalFuture);

      ExecutionException exception =
          assertThrows(ExecutionException.class, () -> originalFuture.get(5, TimeUnit.SECONDS));
      UaException cause = assertInstanceOf(UaException.class, unwrap(exception.getCause()));

      assertEquals(StatusCodes.Bad_TcpEndpointUrlInvalid, cause.getStatusCode().value());
      assertFalse(channel.isOpen());

      CompletableFuture<Channel> nextFuture = channelFuture(transport);
      assertNotSame(originalFuture, nextFuture);
      assertFalse(nextFuture.isDone());
    } finally {
      manager.shutdown();
    }
  }

  @Test
  void transitionListenersAreNotReorderedByExecutorDispatch() throws Exception {
    QueuingExecutorService queuedExecutor = new QueuingExecutorService();
    executor = queuedExecutor;
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(transportConfig(queuedExecutor), newConnection(channel));
    CompletableFuture<Channel> activeFuture = new CompletableFuture<>();
    List<Boolean> transitions = new ArrayList<>();

    setField(transport, "started", true);
    setField(transport, "disconnecting", false);
    setField(transport, "channelFuture", activeFuture);

    transport.addTransitionListener(transitions::add);

    invokeCompleteHandshake(transport, activeFuture, channel);
    invokeOnChannelClosed(transport, channel);

    assertEquals(List.of(true, false), transitions);
    assertEquals(0, queuedExecutor.pendingTaskCount());
  }

  @Test
  void channelCloseDuringExplicitDisconnectEmitsTerminalDisconnectedTransition() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport = newTransport(channel);
    CompletableFuture<Channel> activeFuture = new CompletableFuture<>();
    List<Boolean> transitions = new ArrayList<>();

    setField(transport, "started", true);
    setField(transport, "disconnecting", false);
    setField(transport, "channelFuture", activeFuture);

    transport.addTransitionListener(transitions::add);

    invokeCompleteHandshake(transport, activeFuture, channel);

    setField(transport, "started", false);
    setField(transport, "disconnecting", true);

    invokeOnChannelClosed(transport, channel);

    assertEquals(List.of(true, false), transitions);
    assertNull(transport.getCurrentChannel());
  }

  @Test
  void channelCloseRearmsBeforeDisconnectListenersScanPendingCandidates() throws Exception {
    QueuingExecutorService queuedExecutor = new QueuingExecutorService();
    executor = queuedExecutor;
    ReverseConnectManager manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setExecutor(queuedExecutor)
            .setScheduler(scheduledExecutor())
            .build();
    EmbeddedChannel activeChannel = new EmbeddedChannel();
    EmbeddedChannel pendingChannel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(queuedExecutor),
            manager,
            candidate -> Objects.equals(ENDPOINT_URL, candidate.endpointUrl()));
    CompletableFuture<Channel> activeFuture = CompletableFuture.completedFuture(activeChannel);
    List<Integer> pendingCountsSeenByListeners = new ArrayList<>();

    try {
      setField(transport, "started", true);
      setField(transport, "disconnecting", false);
      setField(transport, "currentChannel", activeChannel);
      setField(transport, "channelFuture", activeFuture);
      addPendingCandidate(manager, pendingChannel);

      assertEquals(1, manager.snapshot().pendingCandidates().size());

      transport.addTransitionListener(
          connected -> {
            if (!connected) {
              pendingCountsSeenByListeners.add(manager.snapshot().pendingCandidates().size());
            }
          });

      invokeOnChannelClosed(transport, activeChannel);

      assertEquals(List.of(0), pendingCountsSeenByListeners);
      assertTrue(manager.snapshot().pendingCandidates().isEmpty());
      assertFalse(channelFuture(transport).isDone());
      assertEquals(1, queuedExecutor.pendingTaskCount());
    } finally {
      // shutdown() waits for the manager's last callback, which this executor never runs.
      manager.shutdownAsync();
    }
  }

  private ReverseTcpClientTransport newTransport(EmbeddedChannel channel) {
    return new ReverseTcpClientTransport(transportConfig(), newConnection(channel));
  }

  // A listener can synchronously close the channel; every observer must see the same order.
  @Test
  void reentrantCloseDoesNotOvertakeConnectedNotification() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport = newTransport(channel);
    CompletableFuture<Channel> activeFuture = new CompletableFuture<>();
    List<Boolean> transitions = new ArrayList<>();
    setField(transport, "started", true);
    setField(transport, "disconnecting", false);
    setField(transport, "channelFuture", activeFuture);
    transport.addTransitionListener(
        connected -> {
          if (connected) {
            try {
              invokeOnChannelClosed(transport, channel);
            } catch (Exception e) {
              throw new AssertionError(e);
            }
          }
        });
    transport.addTransitionListener(transitions::add);
    try {
      invokeCompleteHandshake(transport, activeFuture, channel);
      assertEquals(List.of(true, false), transitions);
      assertNull(transport.getCurrentChannel());
    } finally {
      channel.close();
    }
  }

  // User future callbacks can close a channel before the handshake callback starts notifying.
  @Test
  void futureCompletionCloseDoesNotOvertakeConnectedNotification() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport = newTransport(channel);
    CompletableFuture<Channel> activeFuture = new CompletableFuture<>();
    List<Boolean> transitions = new ArrayList<>();
    setField(transport, "started", true);
    setField(transport, "disconnecting", false);
    setField(transport, "channelFuture", activeFuture);
    transport.addTransitionListener(transitions::add);
    activeFuture.thenRun(
        () -> {
          try {
            invokeOnChannelClosed(transport, channel);
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });
    try {
      invokeCompleteHandshake(transport, activeFuture, channel);
      assertEquals(List.of(true, false), transitions);
      assertNull(transport.getCurrentChannel());
    } finally {
      channel.close();
    }
  }

  // Once a manager hands off a channel, rejection must settle connect and close the socket.
  @Test
  void rejectedClaimDispatchClosesChannelAndFailsConnect() throws Exception {
    QueuingExecutorService rejectingExecutor =
        new QueuingExecutorService() {
          @Override
          public void execute(Runnable task) {
            throw new RejectedExecutionException("saturated");
          }
        };
    executor = rejectingExecutor;
    ReverseConnectManager manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setExecutor(Runnable::run)
            .setScheduler(scheduledExecutor())
            .build();
    EmbeddedChannel channel = new EmbeddedChannel();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            transportConfig(rejectingExecutor), manager, ReverseConnectSelector.any());
    CompletableFuture<Channel> target = new CompletableFuture<>();
    try {
      addPendingCandidate(manager, channel);
      setField(transport, "started", true);
      setField(transport, "disconnecting", false);
      setField(transport, "channelFuture", target);
      setField(transport, "waitingForReverseConnection", true);
      Method register =
          ReverseTcpClientTransport.class.getDeclaredMethod(
              "registerForNextChannel", CompletableFuture.class);
      register.setAccessible(true);
      register.invoke(transport, target);
      assertTrue(
          target.isCompletedExceptionally(), "dispatch failure must settle connect immediately");
      assertFalse(channel.isOpen(), "the manager no longer owns this claimed channel");
      assertFalse(
          (boolean)
              declaredField(ReverseTcpClientTransport.class, "waitingForReverseConnection")
                  .get(transport));
    } finally {
      channel.close();
      manager.shutdown();
    }
  }

  // A completed SecureChannel handshake must reach connect callers even if executor dispatch
  // rejects.
  @Test
  @SuppressWarnings("unchecked")
  void rejectedHandshakeDispatchStillCompletesConnect() throws Exception {
    executor =
        new QueuingExecutorService() {
          @Override
          public void execute(Runnable task) {
            throw new RejectedExecutionException("saturated");
          }
        };
    EmbeddedChannel channel = new EmbeddedChannel();
    HashedWheelTimer timer = new HashedWheelTimer();
    ReverseTcpClientTransport transport =
        new ReverseTcpClientTransport(
            OpcTcpClientTransportConfig.newBuilder()
                .setExecutor(executor)
                .setScheduledExecutor(scheduledExecutor())
                .setWheelTimer(timer)
                .build(),
            newConnection(channel));
    OpcUaClient client = new OpcUaClient(clientConfig(), transport);
    CompletableFuture<Channel> target = new CompletableFuture<>();
    setField(transport, "started", true);
    setField(transport, "disconnecting", false);
    setField(transport, "channelFuture", target);
    setField(
        transport,
        "applicationContext",
        declaredField(OpcUaClient.class, "applicationContext").get(client));
    try {
      invokeInitializeClaimedConnection(transport, newConnection(channel), target);
      channel.runPendingTasks();
      UascClientAcknowledgeHandler acknowledge =
          channel.pipeline().get(UascClientAcknowledgeHandler.class);
      CompletableFuture<ClientSecureChannel> handshake =
          (CompletableFuture<ClientSecureChannel>)
              declaredField(UascClientAcknowledgeHandler.class, "handshakeFuture").get(acknowledge);
      ClientSecureChannel secureChannel =
          new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
      secureChannel.setChannel(channel);
      handshake.complete(secureChannel);
      assertTrue(target.isDone(), "executor rejection must not lose the completed handshake");
      assertSame(channel, target.get(5, TimeUnit.SECONDS));
      assertTrue(channel.isOpen(), "a successful handshake remains usable");
    } finally {
      transport.disconnect().get(5, TimeUnit.SECONDS);
      channel.finishAndReleaseAll();
      timer.stop();
    }
  }

  // A socket close must preserve the OPN phase for endpoint refresh, while earlier closes must
  // still settle connect without suggesting stale discovery data.
  @ParameterizedTest
  @EnumSource(HandshakeClosePhase.class)
  void silentCloseReportsHandshakePhase(HandshakeClosePhase phase) throws Exception {
    var channel = new EmbeddedChannel();
    var timer = new HashedWheelTimer();
    var transport =
        new ReverseTcpClientTransport(
            OpcTcpClientTransportConfig.newBuilder()
                .setExecutor(executor())
                .setScheduledExecutor(scheduledExecutor())
                .setWheelTimer(timer)
                .build(),
            newConnection(channel));
    var client = new OpcUaClient(clientConfig(), transport);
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
      CompletableFuture<?> connected =
          transport.connect(
              (ClientApplicationContext)
                  declaredField(OpcUaClient.class, "applicationContext").get(client));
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
      timer.stop();
    }
  }

  // Channel close triggered by a handshake timeout or error must not race ahead of the async
  // handshake completion callback and overwrite the specific failure with Bad_ConnectionClosed.
  @Test
  @SuppressWarnings("unchecked")
  void channelCloseDuringHandshakeFailureDispatchPreservesOriginalCause() throws Exception {
    QueuingExecutorService queuedExecutor = new QueuingExecutorService();
    executor = queuedExecutor;
    var channel = new EmbeddedChannel();
    var timer = new HashedWheelTimer();
    var transport =
        new ReverseTcpClientTransport(
            OpcTcpClientTransportConfig.newBuilder()
                .setExecutor(queuedExecutor)
                .setScheduledExecutor(scheduledExecutor())
                .setWheelTimer(timer)
                .build(),
            newConnection(channel));
    var client = new OpcUaClient(clientConfig(), transport);

    try {
      CompletableFuture<?> connected =
          transport.connect(
              (ClientApplicationContext)
                  declaredField(OpcUaClient.class, "applicationContext").get(client));
      channel.runPendingTasks();

      UascClientAcknowledgeHandler acknowledge =
          channel.pipeline().get(UascClientAcknowledgeHandler.class);
      CompletableFuture<ClientSecureChannel> handshake =
          (CompletableFuture<ClientSecureChannel>)
              declaredField(UascClientAcknowledgeHandler.class, "handshakeFuture").get(acknowledge);

      handshake.completeExceptionally(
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
      transport.disconnect().get(5, TimeUnit.SECONDS);
      channel.finishAndReleaseAll();
      timer.stop();
    }
  }

  enum HandshakeClosePhase {
    BEFORE_INITIALIZATION,
    WAITING_FOR_ACKNOWLEDGE,
    WAITING_FOR_OPEN_SECURE_CHANNEL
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
    return newConnection(channel, ENDPOINT_URL);
  }

  private static ReverseConnectConnection newConnection(Channel channel, String endpointUrl) {
    Instant now = Instant.now();

    return new ReverseConnectConnection(
        channel,
        new ReverseConnectCandidateSnapshot(
            UUID.randomUUID(),
            ReverseConnectCandidateState.CLAIMED,
            SERVER_URI,
            endpointUrl,
            null,
            null,
            now,
            now,
            now,
            null,
            null,
            null));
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

  private static void assertTerminalConnectionClosed(CompletableFuture<?> future) {
    ExecutionException exception =
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    UaException cause = assertInstanceOf(UaException.class, unwrap(exception.getCause()));

    assertEquals(StatusCodes.Bad_ConnectionClosed, cause.getStatusCode().value());
  }

  private static void invokeOnChannelClosed(ReverseTcpClientTransport transport, Channel channel)
      throws Exception {

    Method method =
        ReverseTcpClientTransport.class.getDeclaredMethod("onChannelClosed", Channel.class);
    method.setAccessible(true);
    method.invoke(transport, channel);
  }

  private static void invokeCompleteHandshake(
      ReverseTcpClientTransport transport, CompletableFuture<Channel> targetFuture, Channel channel)
      throws Exception {

    Method method =
        ReverseTcpClientTransport.class.getDeclaredMethod(
            "completeHandshake", CompletableFuture.class, Channel.class);
    method.setAccessible(true);
    method.invoke(transport, targetFuture, channel);
  }

  private static void invokeInitializeClaimedConnection(
      ReverseTcpClientTransport transport,
      ReverseConnectConnection connection,
      CompletableFuture<Channel> targetFuture)
      throws Exception {

    Method method =
        ReverseTcpClientTransport.class.getDeclaredMethod(
            "initializeClaimedConnection",
            ReverseConnectConnection.class,
            CompletableFuture.class,
            boolean.class);
    method.setAccessible(true);
    method.invoke(transport, connection, targetFuture, true);
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field field = ReverseTcpClientTransport.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  @SuppressWarnings("unchecked")
  private static void addPendingCandidate(ReverseConnectManager manager, Channel channel)
      throws Exception {

    Field listenerStatesField = declaredField(ReverseConnectManager.class, "listenerStates");
    List<Object> listenerStates = (List<Object>) listenerStatesField.get(manager);
    Object listenerState = listenerStates.get(0);

    Class<?> candidateClass =
        Class.forName("org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectManager$Candidate");
    Constructor<?> constructor =
        candidateClass.getDeclaredConstructor(listenerState.getClass(), Channel.class);
    constructor.setAccessible(true);
    Object candidate = constructor.newInstance(listenerState, channel);

    Class<?> phaseClass =
        Class.forName("org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectManager$Phase");
    setDeclaredField(candidate, "phase", enumConstant(phaseClass, "HELD"));
    setDeclaredField(candidate, "serverUri", SERVER_URI);
    setDeclaredField(candidate, "endpointUrl", ENDPOINT_URL);
    setDeclaredField(candidate, "reverseHelloReceivedAt", Instant.now());

    UUID candidateId = (UUID) declaredField(candidateClass, "id").get(candidate);
    Map<UUID, Object> candidates =
        (Map<UUID, Object>) declaredField(ReverseConnectManager.class, "candidates").get(manager);
    Map<UUID, Object> pendingCandidates =
        (Map<UUID, Object>)
            declaredField(ReverseConnectManager.class, "pendingCandidates").get(manager);

    candidates.put(candidateId, candidate);
    pendingCandidates.put(candidateId, candidate);
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static Object enumConstant(Class<?> enumClass, String name) {
    return Enum.valueOf((Class) enumClass, name);
  }

  private static void setDeclaredField(Object target, String name, Object value) throws Exception {
    Field field = declaredField(target.getClass(), name);
    field.set(target, value);
  }

  private static Field declaredField(Class<?> targetClass, String name) throws Exception {
    Field field = targetClass.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  @SuppressWarnings("unchecked")
  private static CompletableFuture<Channel> channelFuture(ReverseTcpClientTransport transport)
      throws Exception {

    Field field = ReverseTcpClientTransport.class.getDeclaredField("channelFuture");
    field.setAccessible(true);
    return (CompletableFuture<Channel>) field.get(transport);
  }

  private static Throwable unwrap(Throwable t) {
    if (t instanceof CompletionException && t.getCause() != null) {
      return unwrap(t.getCause());
    } else {
      return t;
    }
  }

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

    int pendingTaskCount() {
      return tasks.size();
    }

    void drain() {
      while (true) {
        Runnable next;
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
}
