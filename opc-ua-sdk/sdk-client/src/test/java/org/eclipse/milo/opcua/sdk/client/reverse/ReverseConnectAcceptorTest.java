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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.channel.messages.ReverseHelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.CurrentChannelProvider;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ReverseConnectAcceptorTest {

  private static final String SERVER_URI = "urn:eclipse:milo:test:reverse-acceptor:server";
  private static final String ENDPOINT_URL = "opc.tcp://localhost:12685/milo";

  private final List<Socket> sockets = new ArrayList<>();

  private ScheduledExecutorService scheduler;

  @AfterEach
  void tearDown() throws Exception {
    for (Socket socket : sockets) {
      socket.close();
    }
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  @Test
  void preDeliveryFailureReleasesKeyAndScansDuplicatePendingCandidates() throws Exception {
    ReverseConnectManager manager = newManager();
    List<UUID> failedCandidateIds = new ArrayList<>();
    UUID firstCandidateId = addPendingCandidate(manager);
    UUID duplicateCandidateId = addPendingCandidate(manager);
    ReverseConnectAcceptor acceptor =
        ReverseConnectAcceptor.builder(manager)
            .setDiscoveryTransport(
                transport -> {
                  throw new IllegalStateException("discovery failed");
                })
            .setErrorListener((candidate, failure) -> failedCandidateIds.add(candidate.id()))
            .build();

    try {
      acceptor.start();

      waitUntil(() -> manager.snapshot().pendingCandidates().isEmpty());

      assertTrue(failedCandidateIds.contains(firstCandidateId));
      assertTrue(failedCandidateIds.contains(duplicateCandidateId));
      assertEquals(0, activeKeyCount(acceptor));
    } finally {
      acceptor.stop();
      manager.shutdown();
    }
  }

  @Test
  void alreadyDisconnectedProductionTransportReleasesActiveKey() throws Exception {
    ReverseConnectManager manager = newManager();
    ReverseConnectAcceptor acceptor = ReverseConnectAcceptor.builder(manager).build();
    String key = "production-key";
    FakeClientTransport transport = new FakeClientTransport(null);
    OpcUaClient client = new OpcUaClient(clientConfig(), transport);

    try {
      acceptor.start();
      addActiveKey(acceptor, key);

      boolean transportLive = invokeObserveProductionTransportForKeyRelease(acceptor, key, client);

      assertFalse(
          transportLive,
          "observeProductionTransportForKeyRelease should report inactive transport");
      assertEquals(1, transport.listenerCount());
      assertEquals(0, activeKeyCount(acceptor));
    } finally {
      acceptor.stop();
      manager.shutdown();
    }
  }

  // Delivered clients remain caller-owned while stopped, but disconnected keys must be reusable.
  @Test
  void disconnectWhileStoppedAllowsRediscoveryAfterRestart() throws Exception {
    ReverseConnectManager manager = newManager();
    List<UUID> discovered = new ArrayList<>();
    ReverseConnectAcceptor acceptor =
        ReverseConnectAcceptor.builder(manager)
            .setDiscoveryTransport(
                builder -> {
                  throw new IllegalStateException("discovery observed");
                })
            .setErrorListener((candidate, failure) -> discovered.add(candidate.id()))
            .build();
    EmbeddedChannel channel = new EmbeddedChannel();
    FakeClientTransport transport = new FakeClientTransport(channel);
    OpcUaClient client = new OpcUaClient(clientConfig(), transport);
    try {
      acceptor.start();
      addActiveKey(acceptor, SERVER_URI);
      assertTrue(invokeObserveProductionTransportForKeyRelease(acceptor, SERVER_URI, client));
      acceptor.stop();
      assertEquals(1, activeKeyCount(acceptor), "stopping must retain the connected client's key");
      UUID pendingId = addPendingCandidate(manager);
      channel.close();
      transport.listeners.forEach(listener -> listener.onStateTransition(false));
      assertTrue(discovered.isEmpty(), "a stopped acceptor must not start discovery");
      acceptor.start();
      assertEquals(List.of(pendingId), discovered);
      assertEquals(0, activeKeyCount(acceptor));
    } finally {
      channel.close();
      acceptor.stop();
      manager.shutdown();
    }
  }

  private ReverseConnectManager newManager() throws Exception {
    ReverseConnectManager manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setExecutor(Runnable::run)
            .setScheduler(scheduler())
            .build();
    manager.startup();
    return manager;
  }

  private ScheduledExecutorService scheduler() {
    if (scheduler == null) {
      scheduler = Executors.newSingleThreadScheduledExecutor();
    }

    return scheduler;
  }

  /** Dial the manager's listener with a {@code ReverseHello}, and wait until it is pending. */
  private UUID addPendingCandidate(ReverseConnectManager manager) throws Exception {
    Set<UUID> before = pendingCandidateIds(manager);

    SocketAddress listener = manager.snapshot().listeners().get(0).boundAddress();
    ByteBuf message = TcpMessageEncoder.encode(new ReverseHelloMessage(SERVER_URI, ENDPOINT_URL));

    Socket socket = new Socket();
    sockets.add(socket);
    try {
      socket.connect(listener);

      byte[] bytes = new byte[message.readableBytes()];
      message.readBytes(bytes);
      socket.getOutputStream().write(bytes);
      socket.getOutputStream().flush();
    } finally {
      message.release();
    }

    waitUntil(() -> pendingCandidateIds(manager).size() > before.size());

    return pendingCandidateIds(manager).stream()
        .filter(id -> !before.contains(id))
        .findFirst()
        .orElseThrow();
  }

  private static Set<UUID> pendingCandidateIds(ReverseConnectManager manager) {
    return manager.snapshot().pendingCandidates().stream()
        .map(ReverseConnectCandidateSnapshot::id)
        .collect(Collectors.toSet());
  }

  @SuppressWarnings("unchecked")
  private static int activeKeyCount(ReverseConnectAcceptor acceptor) throws Exception {
    Set<String> activeKeys =
        (Set<String>) declaredField(ReverseConnectAcceptor.class, "activeKeys").get(acceptor);

    return activeKeys.size();
  }

  @SuppressWarnings("unchecked")
  private static void addActiveKey(ReverseConnectAcceptor acceptor, String key) throws Exception {
    Set<String> activeKeys =
        (Set<String>) declaredField(ReverseConnectAcceptor.class, "activeKeys").get(acceptor);

    activeKeys.add(key);
  }

  private static boolean invokeObserveProductionTransportForKeyRelease(
      ReverseConnectAcceptor acceptor, String key, OpcUaClient client) throws Exception {

    Method method =
        ReverseConnectAcceptor.class.getDeclaredMethod(
            "observeProductionTransportForKeyRelease", String.class, OpcUaClient.class);
    method.setAccessible(true);
    return (boolean) method.invoke(acceptor, key, client);
  }

  private static OpcUaClientConfig clientConfig() {
    return OpcUaClientConfig.builder().setEndpoint(endpoint()).build();
  }

  private static EndpointDescription endpoint() {
    ApplicationDescription server =
        new ApplicationDescription(
            SERVER_URI,
            "urn:eclipse:milo:test:reverse-acceptor:product",
            LocalizedText.english("test server"),
            ApplicationType.Server,
            null,
            null,
            null);

    UserTokenPolicy anonymousPolicy =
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

  private static Field declaredField(Class<?> targetClass, String name) throws Exception {
    Field field = targetClass.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static void waitUntil(BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);

    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
    }

    assertTrue(condition.getAsBoolean());
  }

  private static final class FakeClientTransport
      implements OpcClientTransport, ChannelStateObservable, CurrentChannelProvider {

    private final OpcClientTransportConfig config =
        OpcTcpClientTransportConfig.newBuilder().build();
    private final List<TransitionListener> listeners = new ArrayList<>();
    private final @Nullable Channel currentChannel;

    private FakeClientTransport(@Nullable Channel currentChannel) {
      this.currentChannel = currentChannel;
    }

    @Override
    public OpcClientTransportConfig getConfig() {
      return config;
    }

    @Override
    public CompletableFuture<Unit> connect(ClientApplicationContext applicationContext) {
      return CompletableFuture.completedFuture(Unit.VALUE);
    }

    @Override
    public CompletableFuture<Unit> disconnect() {
      return CompletableFuture.completedFuture(Unit.VALUE);
    }

    @Override
    public CompletableFuture<UaResponseMessageType> sendRequestMessage(
        UaRequestMessageType requestMessage) {

      return CompletableFuture.failedFuture(new UnsupportedOperationException());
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
      return currentChannel != null && currentChannel.isActive()
          ? ChannelState.CONNECTED
          : ChannelState.DISCONNECTED;
    }

    @Override
    public @Nullable Channel getCurrentChannel() {
      return currentChannel;
    }

    private int listenerCount() {
      return listeners.size();
    }
  }
}
