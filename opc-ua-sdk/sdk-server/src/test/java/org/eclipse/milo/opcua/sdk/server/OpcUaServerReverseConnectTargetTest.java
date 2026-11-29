/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTarget;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetHandle;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetSnapshot;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.messages.AcknowledgeMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.HelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.ReverseHelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageDecoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttempt;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptEvent;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectParameters;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OpcUaServerReverseConnectTargetTest {

  private ExecutorService listenerExecutor;
  private ScheduledExecutorService scheduler;
  private OpcUaServer server;

  @AfterEach
  void tearDown() throws Exception {
    if (server != null) {
      server.shutdown().get(5, TimeUnit.SECONDS);
    }
    if (listenerExecutor != null) {
      listenerExecutor.shutdownNow();
    }
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  @Test
  void reverseOnlyStartupSucceedsWithSchedulableTarget() throws Exception {
    EndpointConfig endpoint = endpoint();
    ReverseConnectTarget target = target(endpoint, unusedPort(), uint(1_000));

    server = newServer(endpoint, Set.of(target), true);

    assertEquals(server, server.startup().get(5, TimeUnit.SECONDS));
    assertTrue(server.getBoundEndpoints().isEmpty());
    assertEquals(1, server.getReverseConnectTargetSnapshots().size());
  }

  @Test
  void startupFailsWithoutPassiveBindOrSchedulableTarget() {
    EndpointConfig endpoint = endpoint();
    server = newServer(endpoint, Set.of(), true);

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> server.startup().get(5, TimeUnit.SECONDS));

    UaException cause = assertInstanceOf(UaException.class, ex.getCause());
    assertEquals(StatusCodes.Bad_ConfigurationError, cause.getStatusCode().value());
  }

  // Starting or stopping the server must not wait on the reverse-connect manager on the calling
  // thread. The manager's lane runs on the server executor, so a task on a single-threaded
  // executor would wait for work queued behind itself.
  @Test
  void startupAndShutdownFromTheServerExecutorDoNotWaitOnIt() throws Exception {
    server = newServer(endpoint(), Set.of(), false);

    CompletableFuture<OpcUaServer> started =
        listenerExecutor.submit(server::startup).get(5, TimeUnit.SECONDS);
    assertEquals(server, started.get(5, TimeUnit.SECONDS));

    CompletableFuture<OpcUaServer> stopped =
        listenerExecutor.submit(server::shutdown).get(5, TimeUnit.SECONDS);
    assertEquals(server, stopped.get(5, TimeUnit.SECONDS));
  }

  @Test
  void pauseDuringHandoffDoesNotCloseHandedOffChannel() throws Exception {
    EndpointConfig endpoint = endpoint();
    BlockingHandoffTcpServerTransport transport =
        new BlockingHandoffTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build());

    server = newServer(endpoint, Set.of(), transport);
    server.startup().get(5, TimeUnit.SECONDS);

    try (ServerSocket listener = newListener()) {
      ReverseConnectTarget target = target(endpoint, listener.getLocalPort(), uint(5_000));
      ReverseConnectTargetHandle handle = server.addReverseConnectTarget(target);

      try (Socket socket = accept(listener)) {
        ReverseHelloMessage reverseHello = readReverseHello(socket);
        assertEquals(endpoint.getEndpointUrl(), reverseHello.getEndpointUrl());

        writeMessage(socket, TcpMessageEncoder.encode(newHelloMessage(endpoint)));

        assertTrue(transport.handoffObserved.await(3, TimeUnit.SECONDS));

        ReverseConnectTargetSnapshot paused = handle.pause().get(5, TimeUnit.SECONDS);
        assertTrue(paused.paused());

        transport.releaseHandoff.countDown();

        AcknowledgeMessage acknowledge = readAcknowledge(socket);
        assertEquals(0L, acknowledge.getProtocolVersion());

        waitUntil(
            () ->
                handle
                    .snapshot()
                    .map(snapshot -> snapshot.activeChannelCount() == 1)
                    .orElse(false));
      }
    }
  }

  private OpcUaServer newServer(
      EndpointConfig endpoint, Set<ReverseConnectTarget> targets, boolean failBind) {

    return newServer(
        endpoint,
        targets,
        new TestTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build(), failBind));
  }

  private OpcUaServer newServer(
      EndpointConfig endpoint, Set<ReverseConnectTarget> targets, OpcTcpServerTransport transport) {

    listenerExecutor = Executors.newSingleThreadExecutor();
    scheduler = Executors.newSingleThreadScheduledExecutor();

    OpcUaServerConfig config =
        OpcUaServerConfig.builder()
            .setApplicationUri("urn:eclipse:milo:test:server:reverse-targets")
            .setProductUri("urn:eclipse:milo:test:server")
            .setApplicationName(LocalizedText.english("Reverse Target Test Server"))
            .setCertificateManager(new DefaultCertificateManager())
            .setIdentityValidator(AnonymousIdentityValidator.INSTANCE)
            .setEndpoints(Set.of(endpoint))
            .setReverseConnectTargets(targets)
            .setExecutor(listenerExecutor)
            .setScheduledExecutor(scheduler)
            .build();

    return new OpcUaServer(
        config,
        transportProfile -> {
          if (transportProfile == TransportProfile.TCP_UASC_UABINARY) {
            return transport;
          } else {
            throw new IllegalArgumentException("unexpected transport profile: " + transportProfile);
          }
        });
  }

  private static EndpointConfig endpoint() {
    return EndpointConfig.newBuilder()
        .setBindAddress("localhost")
        .setHostname("localhost")
        .setBindPort(0)
        .setPath("/reverse-target-test")
        .build();
  }

  private static ReverseConnectTarget target(
      EndpointConfig endpoint, int listenerPort, UInteger registrationPeriod) {

    return ReverseConnectTarget.builder()
        .setClientListenerUrl("opc.tcp://localhost:" + listenerPort)
        .setEndpointUrl(endpoint.getEndpointUrl())
        .setRegistrationPeriod(registrationPeriod)
        .setConnectTimeout(uint(100))
        .build();
  }

  private static int unusedPort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static ServerSocket newListener() throws IOException {
    ServerSocket listener = new ServerSocket();
    listener.bind(new InetSocketAddress("127.0.0.1", 0));
    listener.setSoTimeout(3_000);
    return listener;
  }

  private static Socket accept(ServerSocket listener) throws IOException {
    Socket socket = listener.accept();
    socket.setSoTimeout(3_000);
    return socket;
  }

  private static ReverseHelloMessage readReverseHello(Socket socket) throws Exception {
    ByteBuf buffer = readMessage(socket);
    try {
      return TcpMessageDecoder.decodeReverseHello(buffer);
    } finally {
      buffer.release();
    }
  }

  private static AcknowledgeMessage readAcknowledge(Socket socket) throws Exception {
    ByteBuf buffer = readMessage(socket);
    try {
      return TcpMessageDecoder.decodeAcknowledge(buffer);
    } finally {
      buffer.release();
    }
  }

  private static ByteBuf readMessage(Socket socket) throws IOException {
    InputStream inputStream = socket.getInputStream();
    byte[] header = inputStream.readNBytes(8);

    assertEquals(8, header.length);

    int messageLength =
        (header[4] & 0xFF)
            | ((header[5] & 0xFF) << 8)
            | ((header[6] & 0xFF) << 16)
            | ((header[7] & 0xFF) << 24);

    byte[] body = inputStream.readNBytes(messageLength - 8);
    assertEquals(messageLength - 8, body.length);

    return Unpooled.wrappedBuffer(header, body);
  }

  private static void writeMessage(Socket socket, ByteBuf buffer) throws Exception {
    try {
      byte[] bytes = new byte[buffer.readableBytes()];
      buffer.readBytes(bytes);

      OutputStream outputStream = socket.getOutputStream();
      outputStream.write(bytes);
      outputStream.flush();
    } finally {
      buffer.release();
    }
  }

  private static HelloMessage newHelloMessage(EndpointConfig endpoint) {
    return new HelloMessage(0L, 8192L, 8192L, 8192L, 8L, endpoint.getEndpointUrl());
  }

  private static void waitUntil(BooleanSupplier condition) {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
    while (Instant.now().isBefore(deadline)) {
      if (condition.getAsBoolean()) {
        return;
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }

    throw new AssertionError("timed out waiting for condition");
  }

  private static final class TestTcpServerTransport extends OpcTcpServerTransport {

    private final boolean failBind;

    private TestTcpServerTransport(OpcTcpServerTransportConfig config, boolean failBind) {
      super(config);
      this.failBind = failBind;
    }

    @Override
    public synchronized void bind(
        ServerApplicationContext applicationContext, InetSocketAddress bindAddress)
        throws Exception {

      if (failBind) {
        throw new IOException("passive bind disabled for test");
      }

      super.bind(applicationContext, bindAddress);
    }
  }

  private static final class BlockingHandoffTcpServerTransport extends OpcTcpServerTransport {

    private final CountDownLatch handoffObserved = new CountDownLatch(1);
    private final CountDownLatch releaseHandoff = new CountDownLatch(1);

    private BlockingHandoffTcpServerTransport(OpcTcpServerTransportConfig config) {
      super(config);
    }

    @Override
    public OpcTcpServerReverseConnectAttempt connectReverse(
        OpcTcpServerReverseConnectParameters parameters) {

      var wrappedParameters =
          new OpcTcpServerReverseConnectParameters(
              parameters.applicationContext(),
              parameters.clientListenerUrl(),
              parameters.clientListenerAddress(),
              parameters.endpointUrl(),
              parameters.serverUri(),
              parameters.connectTimeoutMillis(),
              event -> onStateTransition(parameters, event));

      return super.connectReverse(wrappedParameters);
    }

    private void onStateTransition(
        OpcTcpServerReverseConnectParameters parameters,
        OpcTcpServerReverseConnectAttemptEvent event) {

      parameters.observer().onStateTransition(event);

      if (event.state() == OpcTcpServerReverseConnectAttemptState.HANDOFF) {
        handoffObserved.countDown();
        try {
          assertTrue(releaseHandoff.await(3, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
      }
    }
  }
}
