/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.tcp;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.bootstrap.AbstractBootstrap;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.DefaultSelectStrategyFactory;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.BlockingOperationException;
import io.netty.util.concurrent.DefaultEventExecutorChooserFactory;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.RejectedExecutionHandlers;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.channels.spi.SelectorProvider;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.AcknowledgeMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.HelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.channel.messages.ReverseHelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageDecoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.SecurityTokenRequestType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerHelloHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class OpcTcpServerReverseConnectorTest {

  private static final String SERVER_URI = "urn:server";
  private static final String ENDPOINT_URL = "opc.tcp://localhost:12685/milo";

  private EventLoopGroup eventLoop;
  private OpcTcpServerReverseConnector connector;

  @AfterEach
  void tearDown() throws Exception {
    if (connector != null) {
      connector.close();
    }
    if (eventLoop != null) {
      eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  @Test
  void sendsReverseHelloAndHandsHelloToServerPath() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(1_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), null, observer));

      try (Socket socket = accept(listener)) {
        ReverseHelloMessage reverseHello = readReverseHello(socket);

        assertEquals(SERVER_URI, reverseHello.getServerUri());
        assertEquals(ENDPOINT_URL, reverseHello.getEndpointUrl());

        writeMessage(socket, TcpMessageEncoder.encode(newHelloMessage()));

        Channel channel = attempt.channelFuture().get(3, TimeUnit.SECONDS);

        assertNotNull(channel);

        AcknowledgeMessage acknowledge = readAcknowledge(socket);

        assertEquals(0L, acknowledge.getProtocolVersion());
        assertTrue(observer.states().contains(OpcTcpServerReverseConnectAttemptState.HANDOFF));
        assertFalse(
            attempt.secureChannelFuture().isDone(),
            "SecureChannel must not be marked established on Hello/Acknowledge alone");
      }

      // Closing the socket before OpenSecureChannel must fail secureChannelFuture.
      ExecutionException ex =
          assertThrows(
              ExecutionException.class,
              () -> attempt.secureChannelFuture().get(3, TimeUnit.SECONDS));
      UaException cause = assertInstanceOf(UaException.class, ex.getCause());
      assertEquals(StatusCodes.Bad_ConnectionClosed, cause.getStatusCode().value());
    }
  }

  // secureChannelFuture must complete with the handed-off channel once the initial
  // OpenSecureChannelResponse write succeeds over the reverse socket.
  @Test
  void secureChannelFutureCompletesAfterInitialOpenSecureChannel() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        writeMessage(socket, TcpMessageEncoder.encode(newHelloMessage()));

        Channel handedOffChannel = attempt.channelFuture().get(3, TimeUnit.SECONDS);
        readAcknowledge(socket);

        assertFalse(attempt.secureChannelFuture().isDone());

        writeMessage(socket, encodeOpenSecureChannelRequest());

        // Read the server's OPN response frame.
        ByteBuf responseFrame = readMessage(socket);
        try {
          assertEquals(
              MessageType.OpenSecureChannel,
              MessageType.fromMediumInt(responseFrame.getMediumLE(0)));
        } finally {
          responseFrame.release();
        }

        Channel establishedChannel = attempt.secureChannelFuture().get(3, TimeUnit.SECONDS);
        assertSame(handedOffChannel, establishedChannel);
      }
    }
  }

  // A client that sends Hello and then stalls before OpenSecureChannel must be disconnected when
  // the reverse negotiation deadline expires, failing secureChannelFuture with Bad_Timeout.
  @Test
  void stalledHandshakeAfterHelloFailsSecureChannelFutureWithTimeout() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      eventLoop = new NioEventLoopGroup(1);
      OpcTcpServerTransportConfig config =
          OpcTcpServerTransportConfig.newBuilder()
              .setEventLoop(eventLoop)
              .setHelloDeadline(uint(5_000))
              .setOpenSecureChannelDeadline(uint(50))
              .build();
      connector = new OpcTcpServerReverseConnector(config);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        writeMessage(socket, TcpMessageEncoder.encode(newHelloMessage()));

        attempt.channelFuture().get(3, TimeUnit.SECONDS);
        readAcknowledge(socket);

        ExecutionException ex =
            assertThrows(
                ExecutionException.class,
                () -> attempt.secureChannelFuture().get(3, TimeUnit.SECONDS));
        UaException cause = assertInstanceOf(UaException.class, ex.getCause());
        assertEquals(StatusCodes.Bad_Timeout, cause.getStatusCode().value());
        assertEquals(-1, socket.getInputStream().read());
      }
    }
  }

  @Test
  void clientErrorResponseFailsAttempt() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(1_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        writeMessage(
            socket,
            TcpMessageEncoder.encode(
                new ErrorMessage(StatusCodes.Bad_TcpEndpointUrlInvalid, "blocked")));

        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
        waitUntil(
            () -> observer.states().contains(OpcTcpServerReverseConnectAttemptState.CLIENT_ERROR));

        assertEquals(OpcTcpServerReverseConnectAttemptState.CLIENT_ERROR, attempt.state());
        var event = observer.last();
        assertNotNull(event.statusCode());
        assertEquals(StatusCodes.Bad_TcpEndpointUrlInvalid, event.statusCode().value());

        connector.close();

        assertEquals(OpcTcpServerReverseConnectAttemptState.CLIENT_ERROR, observer.last().state());
        assertEquals(OpcTcpServerReverseConnectAttemptState.CLIENT_ERROR, attempt.state());
      }
    }
  }

  @Test
  void connectFailureFailsAttempt() throws Exception {
    RecordingObserver observer = new RecordingObserver();
    InetSocketAddress closedAddress;

    try (ServerSocket listener = newListener()) {
      closedAddress = boundAddress(listener);
    }

    connector = newConnector(1_000);

    OpcTcpServerReverseConnectAttempt attempt =
        connector.connect(newParameters(closedAddress, SERVER_URI, observer));

    assertThrows(ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
    waitUntil(() -> observer.states().contains(OpcTcpServerReverseConnectAttemptState.FAILED));

    assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
  }

  @Test
  void peerCloseBeforeHelloFailsAttempt() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));
      }

      assertThrows(
          ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
      waitUntil(() -> observer.states().contains(OpcTcpServerReverseConnectAttemptState.FAILED));

      assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
      var event = observer.last();
      assertNotNull(event.statusCode());
      assertEquals(StatusCodes.Bad_ConnectionClosed, event.statusCode().value());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidHelloHeaders")
  void invalidHelloHeaderFailsAttemptWithoutWaitingForBody(
      String description, MessageType messageType, char chunkType, int length, long expectedStatus)
      throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        writeMessage(socket, newHeaderMessage(messageType, chunkType, length));

        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
        waitUntil(() -> observer.states().contains(OpcTcpServerReverseConnectAttemptState.FAILED));

        assertEquals(-1, socket.getInputStream().read());
        assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
        var event = observer.last();
        assertNotNull(event.statusCode());
        assertEquals(expectedStatus, event.statusCode().value());
      }
    }
  }

  private static Stream<Arguments> invalidHelloHeaders() {
    return Stream.of(
        Arguments.of(
            "oversized Hello header",
            MessageType.Hello,
            'F',
            UascServerHelloHandler.MAX_HELLO_MESSAGE_SIZE + 1,
            StatusCodes.Bad_TcpMessageTooLarge),
        Arguments.of(
            "invalid message type header",
            MessageType.SecureMessage,
            'F',
            1024,
            StatusCodes.Bad_TcpMessageTypeInvalid),
        Arguments.of(
            "non-final Hello header",
            MessageType.Hello,
            'C',
            UascServerHelloHandler.MAX_HELLO_MESSAGE_SIZE,
            StatusCodes.Bad_TcpMessageTypeInvalid));
  }

  @Test
  void throwingPipelineCustomizerFailsAttemptAndClosesChannel() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector =
          newConnector(
              5_000,
              pipeline -> {
                throw new IllegalStateException("customizer failed");
              });

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);

        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
        waitUntil(() -> observer.states().contains(OpcTcpServerReverseConnectAttemptState.FAILED));

        assertEquals(-1, socket.getInputStream().read());
        assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
        assertFalse(observer.states().contains(OpcTcpServerReverseConnectAttemptState.HANDOFF));
        var event = observer.last();
        assertNotNull(event.statusCode());
        assertEquals(StatusCodes.Bad_TcpInternalError, event.statusCode().value());
      }
    }
  }

  @Test
  void closeBeforeHelloClosesAttemptAndChannel() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        attempt.close();

        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
        assertEquals(-1, socket.getInputStream().read());
        assertEquals(OpcTcpServerReverseConnectAttemptState.CLOSED, attempt.state());
      }
    }
  }

  @Test
  void cancelBeforeHelloCancelsAttemptAndChannel() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        attempt.cancel();

        assertThrows(
            CancellationException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
        assertEquals(-1, socket.getInputStream().read());
        assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
      }
    }
  }

  // A7: Closing the peer socket inside channelFuture's completion callback during pre-handoff
  // cancel() must not let onChannelClosed() overwrite secureChannelFuture with
  // Bad_ConnectionClosed; the winning CANCELLED transition must settle both futures.
  @Test
  void peerCloseDuringCancelCallbackDoesNotOverrideCancelledSecureChannelFuture() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = attempt.channel();
        assertNotNull(channel);

        attempt
            .channelFuture()
            .whenComplete(
                (ch, ex) -> {
                  try {
                    socket.close();
                  } catch (IOException ignored) {
                  }
                  channel.closeFuture().awaitUninterruptibly(2, TimeUnit.SECONDS);
                });

        attempt.cancel();

        assertTrue(attempt.channelFuture().isCancelled());
        assertTrue(
            attempt.secureChannelFuture().isCancelled(),
            "pre-handoff cancel must cancel secureChannelFuture rather than failing it with"
                + " Bad_ConnectionClosed");
        assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
      }
    }
  }

  @Test
  void cancelFromEventLoopDoesNotReportFailed() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      CompletableFuture<Void> cancelled =
          eventLoop.next().submit(attempt::cancelAsync).get(3, TimeUnit.SECONDS);

      assertThrows(
          CancellationException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
      cancelled.get(3, TimeUnit.SECONDS);
      waitUntil(() -> observer.states().contains(OpcTcpServerReverseConnectAttemptState.CANCELLED));

      assertFalse(observer.states().contains(OpcTcpServerReverseConnectAttemptState.FAILED));
      assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
    }
  }

  @Test
  void closeFromEventLoopDoesNotReportFailed() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      CompletableFuture<Void> closed =
          eventLoop.next().submit(attempt::closeAsync).get(3, TimeUnit.SECONDS);

      assertThrows(
          ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
      closed.get(3, TimeUnit.SECONDS);
      waitUntil(() -> observer.states().contains(OpcTcpServerReverseConnectAttemptState.CLOSED));

      assertFalse(observer.states().contains(OpcTcpServerReverseConnectAttemptState.FAILED));
      assertEquals(OpcTcpServerReverseConnectAttemptState.CLOSED, attempt.state());
    }
  }

  @Test
  void terminalStateSurvivesConcurrentNonTerminalTransitions() throws Exception {
    connector = newConnector(1_000);

    int transitionThreads = 8;
    int iterations = 50;
    ExecutorService executor = Executors.newFixedThreadPool(transitionThreads);

    try {
      for (int i = 0; i < iterations; i++) {
        TerminalStickinessObserver observer = new TerminalStickinessObserver();
        OpcTcpServerReverseConnectAttempt attempt =
            new OpcTcpServerReverseConnectAttempt(
                connector,
                newParameters(new InetSocketAddress("127.0.0.1", 4840), SERVER_URI, observer));

        AtomicBoolean running = new AtomicBoolean(true);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch ready = new CountDownLatch(transitionThreads);
        List<Future<?>> transitions = new ArrayList<>();

        try {
          for (int j = 0; j < transitionThreads; j++) {
            transitions.add(
                executor.submit(
                    () -> {
                      try {
                        start.await();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                      }

                      ready.countDown();

                      while (running.get()) {
                        attempt.transition(
                            OpcTcpServerReverseConnectAttemptState.CONNECTED, "connected");
                        attempt.transition(
                            OpcTcpServerReverseConnectAttemptState.REVERSE_HELLO_SENT,
                            "ReverseHello sent");
                        attempt.transition(
                            OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED,
                            "Hello handler installed");
                      }
                    }));
          }

          start.countDown();

          assertTrue(ready.await(3, TimeUnit.SECONDS));

          LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));

          assertTrue(
              attempt.cancelFuture(
                  new StatusCode(StatusCodes.Bad_RequestCancelledByClient),
                  new CancellationException("cancelled"),
                  "cancelled"));
        } finally {
          running.set(false);

          for (Future<?> transition : transitions) {
            transition.get(3, TimeUnit.SECONDS);
          }
        }

        assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
        assertTrue(observer.terminalSeen());
        assertFalse(observer.nonTerminalAfterTerminalSeen());
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void reentrantObserverCancellationIsNotNestedInsideTransitionCallback() {
    connector = newConnector(1_000);

    List<OpcTcpServerReverseConnectAttemptState> states = new CopyOnWriteArrayList<>();
    AtomicBoolean insideCallback = new AtomicBoolean(false);
    AtomicBoolean nestedCallback = new AtomicBoolean(false);
    AtomicReference<OpcTcpServerReverseConnectAttempt> attemptRef = new AtomicReference<>();

    OpcTcpServerReverseConnectAttemptObserver observer =
        event -> {
          if (!insideCallback.compareAndSet(false, true)) {
            nestedCallback.set(true);
          }

          try {
            states.add(event.state());

            if (event.state() == OpcTcpServerReverseConnectAttemptState.CONNECTED) {
              assertTrue(
                  attemptRef
                      .get()
                      .cancelFuture(
                          new StatusCode(StatusCodes.Bad_RequestCancelledByClient),
                          new CancellationException("cancelled"),
                          "cancelled"));
            }
          } finally {
            insideCallback.set(false);
          }
        };

    OpcTcpServerReverseConnectAttempt attempt =
        new OpcTcpServerReverseConnectAttempt(
            connector,
            newParameters(new InetSocketAddress("127.0.0.1", 4840), SERVER_URI, observer));
    attemptRef.set(attempt);

    attempt.transition(OpcTcpServerReverseConnectAttemptState.CONNECTED, "connected");

    assertEquals(
        List.of(
            OpcTcpServerReverseConnectAttemptState.CONNECTED,
            OpcTcpServerReverseConnectAttemptState.CANCELLED),
        states);
    assertFalse(nestedCallback.get());
    assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
  }

  @Test
  void connectorCloseAfterHandoffDoesNotRegressAttemptState() throws Exception {
    RecordingObserver observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(1_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        writeMessage(socket, TcpMessageEncoder.encode(newHelloMessage()));

        attempt.channelFuture().get(3, TimeUnit.SECONDS);
        readAcknowledge(socket);

        connector.close();

        assertEquals(-1, socket.getInputStream().read());
        assertEquals(OpcTcpServerReverseConnectAttemptState.HANDOFF, observer.last().state());
        assertEquals(OpcTcpServerReverseConnectAttemptState.HANDOFF, attempt.state());
      }
    }
  }

  @Test
  void bootstrapConnectThrowingSynchronouslyDoesNotLeakAttempt() throws Exception {
    // A misbehaving reverseConnectBootstrapCustomizer can leave the Bootstrap in a state that
    // causes Bootstrap.connect() to throw synchronously (for example, by clearing the configured
    // EventLoopGroup so that validate() throws "group not set"). The connector must not retain
    // the leaked attempt in its bookkeeping set when that happens.
    Consumer<Bootstrap> brokenCustomizer =
        bootstrap -> {
          try {
            Field groupField = AbstractBootstrap.class.getDeclaredField("group");
            groupField.setAccessible(true);
            groupField.set(bootstrap, null);
          } catch (ReflectiveOperationException e) {
            throw new AssertionError("unable to corrupt bootstrap for test", e);
          }
        };

    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setHelloDeadline(uint(1_000))
            .setReverseConnectBootstrapCustomizer(brokenCustomizer)
            .setChannelPipelineCustomizer(pipeline -> pipeline.addLast(new MarkerHandler()))
            .build();

    connector = new OpcTcpServerReverseConnector(config);

    RecordingObserver observer = new RecordingObserver();
    OpcTcpServerReverseConnectParameters parameters =
        newParameters(new InetSocketAddress("127.0.0.1", 4840), SERVER_URI, observer);

    assertThrows(IllegalStateException.class, () -> connector.connect(parameters));

    Field attemptsField = OpcTcpServerReverseConnector.class.getDeclaredField("attempts");
    attemptsField.setAccessible(true);
    Set<?> attempts = (Set<?>) attemptsField.get(connector);
    assertTrue(attempts.isEmpty(), "attempts set should not retain leaked attempt");
  }

  // A8: Closing the connector right after TCP connect succeeds—before the connector's connect
  // listener registers the channel—must close the newly connected socket (peer sees EOF without
  // ReverseHello), settle both futures with Bad_Shutdown, and reject further connect() calls.
  @Test
  void connectorCloseAfterConnectSuccessBeforeRegistrationClosesPeerSocket() throws Exception {
    eventLoop = new NioEventLoopGroup(2);
    var connectorRef = new AtomicReference<OpcTcpServerReverseConnector>();
    var closeTriggered = new CountDownLatch(1);
    var gate =
        new ConnectGate(
            () -> {
              OpcTcpServerReverseConnector target = connectorRef.get();
              if (target != null) {
                target.close();
                closeTriggered.countDown();
              }
            });

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setHelloDeadline(uint(5_000))
            .setReverseConnectBootstrapCustomizer(bootstrap -> bootstrap.handler(gate))
            .build();
    connector = new OpcTcpServerReverseConnector(config);
    connectorRef.set(connector);

    var observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket peerSocket = accept(listener)) {
        gate.awaitUnderlyingConnect();
        gate.releaseConnectPromise();

        assertTrue(closeTriggered.await(3, TimeUnit.SECONDS));
        assertEquals(
            -1,
            peerSocket.getInputStream().read(),
            "socket connected across connector.close() must be closed without sending"
                + " ReverseHello");

        ExecutionException chEx =
            assertThrows(
                ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
        UaException chCause = assertInstanceOf(UaException.class, chEx.getCause());
        assertEquals(StatusCodes.Bad_Shutdown, chCause.getStatusCode().value());

        ExecutionException scEx =
            assertThrows(
                ExecutionException.class,
                () -> attempt.secureChannelFuture().get(3, TimeUnit.SECONDS));
        UaException scCause = assertInstanceOf(UaException.class, scEx.getCause());
        assertEquals(StatusCodes.Bad_Shutdown, scCause.getStatusCode().value());

        assertEquals(OpcTcpServerReverseConnectAttemptState.CLOSED, attempt.state());
        assertThrows(
            IllegalStateException.class,
            () -> connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer)));
      }
    } finally {
      gate.releaseConnectPromise();
    }
  }

  // A8: Cancelling an attempt while its TCP connect completion is still gated must close the
  // underlying socket (peer sees EOF) and cancel both channelFuture and secureChannelFuture.
  @Test
  void attemptCancelWhileConnectIsGatedClosesPeerSocketAndCancelsBothFutures() throws Exception {
    eventLoop = new NioEventLoopGroup(2);
    var gate = new ConnectGate(() -> {});

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setHelloDeadline(uint(5_000))
            .setReverseConnectBootstrapCustomizer(bootstrap -> bootstrap.handler(gate))
            .build();
    connector = new OpcTcpServerReverseConnector(config);

    var observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket peerSocket = accept(listener)) {
        gate.awaitUnderlyingConnect();

        attempt.cancel();
        gate.releaseConnectPromise();

        assertEquals(
            -1,
            peerSocket.getInputStream().read(),
            "socket connected across attempt.cancel() must be closed rather than leaked");
        assertTrue(attempt.channelFuture().isCancelled());
        assertTrue(attempt.secureChannelFuture().isCancelled());
        attempt.closeFuture().get(3, TimeUnit.SECONDS);
        assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
      }
    } finally {
      gate.releaseConnectPromise();
    }
  }

  // An attempt transitions to CLOSED before its Netty channel finishes closing. closeFuture()
  // must stay incomplete until the channel actually closes so callers tearing down targets can
  // wait for socket close completion.
  @Test
  void closeFutureStaysPendingUntilChannelCloseCompletesAfterCloseBeforeHello() throws Exception {
    var observer = new RecordingObserver();
    var allowClose = new AtomicBoolean(false);
    var releaseHeldClose = new CompletableFuture<Runnable>();
    var channelRef = new AtomicReference<Channel>();

    try (ServerSocket listener = newListener()) {
      connector =
          newConnector(
              5_000,
              pipeline -> {
                channelRef.set(pipeline.channel());
                pipeline.addFirst(
                    new ChannelOutboundHandlerAdapter() {
                      @Override
                      public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        if (allowClose.get()) {
                          ctx.close(promise);
                        } else {
                          releaseHeldClose.complete(
                              () ->
                                  ctx.executor()
                                      .execute(
                                          () -> {
                                            allowClose.set(true);
                                            if (!promise.isDone()) {
                                              ctx.close(promise);
                                            }
                                          }));
                        }
                      }
                    });
              });

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        CompletableFuture<Void> closeAsync = attempt.closeAsync();
        Runnable releaseClose = releaseHeldClose.get(3, TimeUnit.SECONDS);

        assertEquals(OpcTcpServerReverseConnectAttemptState.CLOSED, attempt.state());
        assertTrue(attempt.channelFuture().isDone());
        assertTrue(attempt.secureChannelFuture().isDone());
        assertFalse(
            attempt.closeFuture().isDone(),
            "closeFuture() must remain pending until the underlying channel closes");
        assertFalse(closeAsync.isDone());

        releaseClose.run();
        closeAsync.get(3, TimeUnit.SECONDS);
        attempt.closeFuture().get(3, TimeUnit.SECONDS);
        assertFalse(channelRef.get().isOpen());
        assertEquals(-1, socket.getInputStream().read());
      }
    } finally {
      allowClose.set(true);
      Runnable release = releaseHeldClose.getNow(null);
      if (release != null) {
        release.run();
      }
    }
  }

  // closeFuture() must complete once the channel closes across every terminal path: connect
  // failure and post-HANDOFF close alike.
  @Test
  void closeFutureCompletesOnConnectFailureAndAfterHandoff() throws Exception {
    InetSocketAddress closedAddress;
    try (ServerSocket unused = newListener()) {
      closedAddress = boundAddress(unused);
    }

    connector = newConnector(5_000);

    // 1. Connect failure path.
    OpcTcpServerReverseConnectAttempt failedAttempt =
        connector.connect(newParameters(closedAddress, SERVER_URI, new RecordingObserver()));
    assertThrows(
        ExecutionException.class, () -> failedAttempt.channelFuture().get(3, TimeUnit.SECONDS));
    failedAttempt.closeFuture().get(3, TimeUnit.SECONDS);
    assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, failedAttempt.state());

    // 2. Post-HANDOFF close path.
    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt handoffAttempt =
          connector.connect(
              newParameters(boundAddress(listener), SERVER_URI, new RecordingObserver()));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        writeMessage(socket, TcpMessageEncoder.encode(newHelloMessage()));

        Channel channel = handoffAttempt.channelFuture().get(3, TimeUnit.SECONDS);
        readAcknowledge(socket);

        assertFalse(
            handoffAttempt.closeFuture().isDone(),
            "closeFuture() must stay pending while a handed-off channel is open");

        connector.close();

        handoffAttempt.closeFuture().get(3, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());
        assertEquals(-1, socket.getInputStream().read());
      }
    }
  }

  // A3: One consumer timing out or completing its own attempt closeFuture() (or channel/secure
  // channel future) must not release another consumer waiting on the real Netty channel close.
  @Test
  void callerTimeoutOnAttemptCloseFutureDoesNotReleaseOtherConsumers() throws Exception {
    var observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);
      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = attempt.channel();
        assertNotNull(channel);
        assertTrue(channel.isOpen());

        CompletableFuture<Void> firstClose = attempt.closeFuture();
        CompletableFuture<Void> secondClose = attempt.closeFuture();
        assertNotSame(firstClose, secondClose);

        // Consumer 1 times out its own future; other consumers must keep waiting on the socket.
        firstClose.completeOnTimeout(null, 20, TimeUnit.MILLISECONDS).get(2, TimeUnit.SECONDS);
        assertTrue(firstClose.isDone());
        assertThrows(
            TimeoutException.class,
            () -> secondClose.get(150, TimeUnit.MILLISECONDS),
            "another closeFuture() consumer must stay pending while the socket is open");
        assertFalse(
            attempt.closeFuture().isDone(),
            "a fresh closeFuture() must stay pending while the socket is open");
        assertTrue(channel.isOpen());

        // Same isolation holds for channelFuture() and secureChannelFuture().
        attempt
            .channelFuture()
            .completeOnTimeout(null, 20, TimeUnit.MILLISECONDS)
            .get(2, TimeUnit.SECONDS);
        attempt
            .secureChannelFuture()
            .completeOnTimeout(null, 20, TimeUnit.MILLISECONDS)
            .get(2, TimeUnit.SECONDS);
        assertFalse(attempt.channelFuture().isDone());
        assertFalse(attempt.secureChannelFuture().isDone());

        attempt.close();
        secondClose.get(3, TimeUnit.SECONDS);
        attempt.closeFuture().get(3, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());
        assertEquals(-1, socket.getInputStream().read());
      }
    }
  }

  // Attempt close: Even when an outer connect promise is uncancellable and still held after the
  // underlying TCP connect succeeds, cancelling the attempt closes the channel and must complete
  // attempt.closeFuture() as soon as the Netty channel closes—without waiting for the held connect
  // promise.
  @Test
  void closeFutureCompletesWhenChannelClosesWhileUncancellableConnectIsHeld() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var heldConnectPromise = new CompletableFuture<ChannelPromise>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setHelloDeadline(uint(5_000))
            .setReverseConnectBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelOutboundHandlerAdapter() {
                          @Override
                          public void connect(
                              ChannelHandlerContext ctx,
                              SocketAddress remoteAddress,
                              SocketAddress localAddress,
                              ChannelPromise promise) {
                            promise.setUncancellable();
                            ctx.connect(remoteAddress, localAddress, ctx.newPromise())
                                .addListener(f -> heldConnectPromise.complete(promise));
                          }
                        }))
            .build();
    connector = new OpcTcpServerReverseConnector(config);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(
              newParameters(boundAddress(listener), SERVER_URI, new RecordingObserver()));

      try (Socket peerSocket = accept(listener)) {
        ChannelPromise connectPromise = heldConnectPromise.get(3, TimeUnit.SECONDS);

        attempt.cancel();

        // Attempt closeFuture() must settle as soon as the Netty channel closes, while the outer
        // connect promise is still held.
        attempt.closeFuture().get(3, TimeUnit.SECONDS);
        assertFalse(
            connectPromise.isDone(), "test precondition: outer connect promise must still be held");
        assertTrue(connectPromise.channel().closeFuture().isDone());
        assertEquals(-1, peerSocket.getInputStream().read());
        assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
        assertTrue(attempt.channelFuture().isCancelled());
        assertTrue(attempt.secureChannelFuture().isCancelled());

        // Releasing the held connect promise afterward must be a harmless no-op.
        connectPromise.trySuccess();
        eventLoop.next().submit(() -> {}).get(3, TimeUnit.SECONDS);
        assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
        assertFalse(connectPromise.channel().isOpen());
      }
    } finally {
      ChannelPromise held = heldConnectPromise.getNow(null);
      if (held != null && !held.isDone()) {
        held.tryFailure(new CancellationException("cleanup"));
      }
    }
  }

  // Attempt close: When connect() starts on an already-terminated EventLoopGroup, Netty
  // force-closes the unregistered channel and rejects listener notification. The connector must
  // handle the already-settled failure inline so the attempt enters FAILED and completes
  // closeFuture() without hanging.
  @Test
  void closeFutureCompletesWhenConnectStartsOnTerminatedEventLoopGroup() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setHelloDeadline(uint(5_000))
            .build();
    connector = new OpcTcpServerReverseConnector(config);

    var observer = new RecordingObserver();
    OpcTcpServerReverseConnectAttempt attempt =
        connector.connect(
            newParameters(new InetSocketAddress("127.0.0.1", 1), SERVER_URI, observer));

    attempt.closeFuture().get(3, TimeUnit.SECONDS);
    assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());

    ExecutionException channelEx =
        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
    UaException channelUa = assertInstanceOf(UaException.class, channelEx.getCause());
    assertEquals(StatusCodes.Bad_ConnectionClosed, channelUa.getStatusCode().value());
    assertInstanceOf(RejectedExecutionException.class, channelUa.getCause());

    ExecutionException scEx =
        assertThrows(
            ExecutionException.class, () -> attempt.secureChannelFuture().get(3, TimeUnit.SECONDS));
    assertInstanceOf(UaException.class, scEx.getCause());

    // Explicit close afterward remains idempotent with closeFuture() already settled.
    attempt.close();
    assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
    assertTrue(attempt.closeFuture().isDone());
  }

  // Attempt close: When an incompatible EventLoopGroup (such as DefaultEventLoopGroup for
  // NioSocketChannel) rejects registration, Netty's AbstractBootstrap.initAndRegister()
  // force-closes the never-registered channel via unsafe().closeForcibly() without completing
  // channel.closeFuture(). The attempt must still settle closeFuture() immediately.
  @Test
  void closeFutureCompletesWhenConnectFailsOnIncompatibleEventLoopGroup() throws Exception {
    eventLoop = new DefaultEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setHelloDeadline(uint(5_000))
            .build();
    var transport = new OpcTcpServerTransport(config);

    try {
      var observer = new RecordingObserver();
      OpcTcpServerReverseConnectAttempt attempt =
          transport.connectReverse(
              newParameters(new InetSocketAddress("127.0.0.1", 1), SERVER_URI, observer));

      assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());

      ExecutionException channelEx =
          assertThrows(
              ExecutionException.class, () -> attempt.channelFuture().get(1, TimeUnit.SECONDS));
      UaException channelUa = assertInstanceOf(UaException.class, channelEx.getCause());
      assertEquals(StatusCodes.Bad_ConnectionClosed, channelUa.getStatusCode().value());
      assertInstanceOf(IllegalStateException.class, channelUa.getCause());

      ExecutionException scEx =
          assertThrows(
              ExecutionException.class,
              () -> attempt.secureChannelFuture().get(1, TimeUnit.SECONDS));
      assertInstanceOf(UaException.class, scEx.getCause());

      attempt.closeFuture().get(1, TimeUnit.SECONDS);

      attempt.close();
      assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
      assertTrue(attempt.closeFuture().isDone());
    } finally {
      transport.unbind();
    }
  }

  // Attempt close: If Bootstrap.init(Channel) fails (Netty force-closes the unregistered channel
  // without completing closeFuture()) or registration fails asynchronously without registering the
  // channel, closeFuture() must still complete and no unregistered socket may remain open.
  @Test
  void closeFutureCompletesOnInitAndAsyncRegistrationFailures() throws Exception {
    // 1. Bootstrap.init(Channel) failure (invalid SO_RCVBUF) -> Netty calls
    // unsafe().closeForcibly() without setting channel.closeFuture().
    eventLoop = new NioEventLoopGroup(1);
    OpcTcpServerTransportConfig initFailConfig =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setHelloDeadline(uint(5_000))
            .setReverseConnectBootstrapCustomizer(
                bootstrap -> bootstrap.option(ChannelOption.SO_RCVBUF, -1))
            .build();
    var initFailConnector = new OpcTcpServerReverseConnector(initFailConfig);
    try {
      OpcTcpServerReverseConnectAttempt attempt =
          initFailConnector.connect(
              newParameters(
                  new InetSocketAddress("127.0.0.1", 1), SERVER_URI, new RecordingObserver()));
      assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
      attempt.closeFuture().get(1, TimeUnit.SECONDS);
    } finally {
      initFailConnector.close();
    }

    // 2. Async registration failure without registering the channel.
    var registeredChannel = new AtomicReference<Channel>();
    var asyncRegPromise = new AtomicReference<ChannelPromise>();
    EventLoopGroup failingGroup =
        new NioEventLoopGroup(1) {
          @Override
          public io.netty.channel.ChannelFuture register(Channel channel) {
            registeredChannel.set(channel);
            ChannelPromise promise =
                new DefaultChannelPromise(channel, GlobalEventExecutor.INSTANCE);
            asyncRegPromise.set(promise);
            return promise;
          }
        };
    var asyncFailConnector =
        new OpcTcpServerReverseConnector(
            OpcTcpServerTransportConfig.newBuilder()
                .setEventLoop(failingGroup)
                .setHelloDeadline(uint(5_000))
                .build());
    try {
      OpcTcpServerReverseConnectAttempt attempt =
          asyncFailConnector.connect(
              newParameters(
                  new InetSocketAddress("127.0.0.1", 1), SERVER_URI, new RecordingObserver()));

      assertFalse(attempt.closeFuture().isDone());
      asyncRegPromise.get().setFailure(new IllegalStateException("async registration rejected"));

      attempt.closeFuture().get(3, TimeUnit.SECONDS);
      assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
      assertNotNull(registeredChannel.get());
      assertFalse(registeredChannel.get().isOpen());
    } finally {
      asyncFailConnector.close();
      failingGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // After HANDOFF, closeAsync() and cancelAsync() must return already-completed futures without
  // closing the handed-off channel, while connector.close() still closes it and completes
  // closeFuture().
  @Test
  void closeAsyncAndCancelAsyncAfterHandoffDoNotCloseChannel() throws Exception {
    var observer = new RecordingObserver();

    try (ServerSocket listener = newListener()) {
      connector = newConnector(5_000);

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        writeMessage(socket, TcpMessageEncoder.encode(newHelloMessage()));
        Channel channel = attempt.channelFuture().get(3, TimeUnit.SECONDS);
        readAcknowledge(socket);

        CompletableFuture<Void> lifetimeClose = attempt.closeFuture();
        assertFalse(lifetimeClose.isDone());

        attempt.closeAsync().get(1, TimeUnit.SECONDS);
        attempt.cancelAsync().get(1, TimeUnit.SECONDS);

        assertTrue(channel.isOpen(), "post-HANDOFF closeAsync/cancelAsync must not close channel");
        assertFalse(lifetimeClose.isDone());
        assertEquals(OpcTcpServerReverseConnectAttemptState.HANDOFF, attempt.state());

        connector.close();
        lifetimeClose.get(3, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());
        assertEquals(-1, socket.getInputStream().read());
      }
    }
  }

  // C5: Once an attempt is already terminal (for example cancelled), OpcTcpServerReverseConnect-
  // ResponseHandler must drop an arriving Hello rather than forwarding it into the UASC Hello
  // handler.
  @Test
  void helloAfterCancelledAttemptIsNotForwarded() throws Exception {
    connector = newConnector(5_000);
    var observer = new RecordingObserver();
    var attempt =
        new OpcTcpServerReverseConnectAttempt(
            connector, newParameters(new InetSocketAddress("127.0.0.1", 1), SERVER_URI, observer));

    assertTrue(
        attempt.cancelFuture(
            new StatusCode(StatusCodes.Bad_RequestCancelledByClient),
            new CancellationException("cancelled"),
            "cancelled"));

    var forwarded = new AtomicBoolean(false);
    var channel =
        new EmbeddedChannel(
            new OpcTcpServerReverseConnectResponseHandler(connector, attempt),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                forwarded.set(true);
                if (msg instanceof ByteBuf buf) {
                  buf.release();
                }
              }
            });

    try {
      ByteBuf helloBuffer =
          TcpMessageEncoder.encode(new HelloMessage(0, 65536, 65536, 0, 0, ENDPOINT_URL));

      assertFalse(channel.writeInbound(helloBuffer));
      assertFalse(forwarded.get(), "Hello on a terminal attempt must not be forwarded");
      assertEquals(OpcTcpServerReverseConnectAttemptState.CANCELLED, attempt.state());
      assertEquals(0, helloBuffer.refCnt());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Forced close #1 (handler refusing every close): when a pipeline handler refuses every close(),
  // Milo asks the pipeline once, forces the socket closed past the pipeline with one warning, and
  // completes closeAsync() and closeFuture() normally once the socket is closed.
  @Test
  void refusingCloseHandlerForcesAttemptSocketClosed() throws Exception {
    var observer = new RecordingObserver();
    var closeCalls = new AtomicInteger(0);
    var channelRef = new AtomicReference<Channel>();

    try (ServerSocket listener = newListener()) {
      connector =
          newConnector(
              5_000,
              pipeline -> {
                pipeline.addFirst(
                    new ChannelOutboundHandlerAdapter() {
                      @Override
                      public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        closeCalls.incrementAndGet();
                        promise.setFailure(new IOException("refused close"));
                      }
                    });
                channelRef.set(pipeline.channel());
              });

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        CompletableFuture<Void> lifetimeClose = attempt.closeFuture();
        CompletableFuture<Void> closeResult = attempt.closeAsync();
        assertNotSame(lifetimeClose, closeResult);

        closeResult.get(3, TimeUnit.SECONDS);
        lifetimeClose.get(3, TimeUnit.SECONDS);

        assertEquals(1, closeCalls.get(), "pipeline must be asked once before forcing close");
        assertEquals(OpcTcpServerReverseConnectAttemptState.CLOSED, attempt.state());
        assertFalse(channelRef.get().isOpen());
        assertEquals(-1, socket.getInputStream().read());
      }
    }
  }

  // Forced close #2 (handler holding the close): when a pipeline handler holds close() without
  // forwarding or settling it, Milo forces the socket closed past the pipeline once the bound
  // expires and completes closeAsync() and closeFuture() normally.
  @Test
  void heldCloseHandlerForcesAttemptSocketClosedAfterBound() throws Exception {
    var observer = new RecordingObserver();
    var closeCalls = new AtomicInteger(0);
    var closeEntered = new CountDownLatch(1);
    var channelRef = new AtomicReference<Channel>();

    long previousTimeout = ServerChannelClose.forceCloseTimeoutMillis;
    ServerChannelClose.forceCloseTimeoutMillis = 100L;

    try (ServerSocket listener = newListener()) {
      connector =
          newConnector(
              5_000,
              pipeline -> {
                pipeline.addFirst(
                    new ChannelOutboundHandlerAdapter() {
                      @Override
                      public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        closeCalls.incrementAndGet();
                        closeEntered.countDown();
                        // Intentionally hold promise forever without forwarding ctx.close().
                      }
                    });
                channelRef.set(pipeline.channel());
              });

      OpcTcpServerReverseConnectAttempt attempt =
          connector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        CompletableFuture<Void> lifetimeClose = attempt.closeFuture();
        CompletableFuture<Void> closeResult = attempt.closeAsync();

        assertTrue(closeEntered.await(3, TimeUnit.SECONDS));

        closeResult.get(3, TimeUnit.SECONDS);
        lifetimeClose.get(3, TimeUnit.SECONDS);

        assertEquals(1, closeCalls.get(), "pipeline must be asked once before forcing close");
        assertEquals(OpcTcpServerReverseConnectAttemptState.CLOSED, attempt.state());
        assertFalse(channelRef.get().isOpen());
        assertEquals(-1, socket.getInputStream().read());
      }
    } finally {
      ServerChannelClose.forceCloseTimeoutMillis = previousTimeout;
    }
  }

  // Forced close #3 (deregistered channel on an ended loop): a channel deregistered before its
  // EventLoopGroup shuts down is missed by NioEventLoop.closeAll(); closeOrForce() / closeAsync()
  // forces it closed via unsafe().closeForcibly() off-loop and completes normally.
  @Test
  void deregisteredChannelOnEndedLoopForcesSocketClosed() throws Exception {
    var dedicatedLoop = new NioEventLoopGroup(1);
    var observer = new RecordingObserver();
    var channelRef = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(dedicatedLoop)
            .setHelloDeadline(uint(5_000))
            .setChannelPipelineCustomizer(pipeline -> channelRef.set(pipeline.channel()))
            .build();
    var dedicatedConnector = new OpcTcpServerReverseConnector(config);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          dedicatedConnector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = channelRef.get();
        assertNotNull(channel);

        // Deregister the channel while still open, then terminate its EventLoopGroup.
        channel.deregister().sync();
        dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

        assertFalse(channel.isRegistered());
        assertTrue(channel.isOpen(), "deregistered channel stays open across loop shutdown");
        assertTrue(channel.eventLoop().isShutdown());

        CompletableFuture<Void> lifetimeClose = attempt.closeFuture();
        assertFalse(lifetimeClose.isDone());

        attempt.closeAsync().get(3, TimeUnit.SECONDS);
        lifetimeClose.get(3, TimeUnit.SECONDS);

        assertFalse(channel.isOpen());
        assertEquals(-1, socket.getInputStream().read());

        // Calling OpcTcpServerTransport.closeOrForce() directly on an already-closed channel
        // also returns a completed future without failing.
        OpcTcpServerTransport.closeOrForce(channel).get(1, TimeUnit.SECONDS);
      }
    } finally {
      dedicatedConnector.close();
      dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B3: When the channel's EventLoopGroup shuts down with SO_LINGER configured so Netty's
  // doClose0() finishes on GlobalEventExecutor after the event loop has terminated (dropping
  // closeFuture() listener notifications), the reverse attempt must still observe socket closure
  // and complete its lifetime, channel, and secureChannel futures.
  @Test
  void loopInitiatedShutdownWithSoLingerCompletesAttemptFutures() throws Exception {
    var dedicatedLoop = new NioEventLoopGroup(1);
    var observer = new RecordingObserver();
    var channelRef = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(dedicatedLoop)
            .setHelloDeadline(uint(5_000))
            .setReverseConnectBootstrapCustomizer(b -> b.option(ChannelOption.SO_LINGER, 1))
            .setChannelPipelineCustomizer(pipeline -> channelRef.set(pipeline.channel()))
            .build();
    var dedicatedConnector = new OpcTcpServerReverseConnector(config);

    var gateEntered = new CountDownLatch(1);
    var releaseGlobalExecutor = new CountDownLatch(1);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          dedicatedConnector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = channelRef.get();
        assertNotNull(channel);

        // Hold Netty's GlobalEventExecutor briefly so NioEventLoop terminates before SO_LINGER's
        // doClose0() finishes and triggers Netty's dropped closeFuture listener path.
        GlobalEventExecutor.INSTANCE.execute(
            () -> {
              gateEntered.countDown();
              try {
                releaseGlobalExecutor.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(gateEntered.await(3, TimeUnit.SECONDS));

        dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        releaseGlobalExecutor.countDown();

        attempt.closeFuture().get(3, TimeUnit.SECONDS);
        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(3, TimeUnit.SECONDS));
        assertThrows(
            ExecutionException.class, () -> attempt.secureChannelFuture().get(3, TimeUnit.SECONDS));
        assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
        assertFalse(channel.isOpen());
      }
    } finally {
      releaseGlobalExecutor.countDown();
      dedicatedConnector.close();
      dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // Finding 2(a): When a reverse-connect channel with SO_LINGER is migrated to a second loop and
  // that second loop terminates during the linger close while the original loop stays alive,
  // Netty drops the closeFuture() listener notification; the attempt must still observe physical
  // closure and complete its lifetime, channel, and secureChannel futures.
  @Test
  void migratedLoopTerminationDuringSoLingerCloseCompletesAttemptFutures() throws Exception {
    var loop1 = new NioEventLoopGroup(1);
    var loop2 = new NioEventLoopGroup(1);
    var observer = new RecordingObserver();
    var channelRef = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(loop1)
            .setHelloDeadline(uint(5_000))
            .setReverseConnectBootstrapCustomizer(b -> b.option(ChannelOption.SO_LINGER, 1))
            .setChannelPipelineCustomizer(pipeline -> channelRef.set(pipeline.channel()))
            .build();
    var dedicatedConnector = new OpcTcpServerReverseConnector(config);

    var gateEntered = new CountDownLatch(1);
    var releaseGlobalExecutor = new CountDownLatch(1);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          dedicatedConnector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = channelRef.get();
        assertNotNull(channel);

        // Migrate the channel to loop2 while loop1 remains alive.
        channel.deregister().sync();
        loop2.register(channel).sync();

        GlobalEventExecutor.INSTANCE.execute(
            () -> {
              gateEntered.countDown();
              try {
                releaseGlobalExecutor.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(gateEntered.await(3, TimeUnit.SECONDS));

        loop2.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        releaseGlobalExecutor.countDown();

        attempt.closeFuture().get(2, TimeUnit.SECONDS);
        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(2, TimeUnit.SECONDS));
        assertThrows(
            ExecutionException.class, () -> attempt.secureChannelFuture().get(2, TimeUnit.SECONDS));
        assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
        assertFalse(channel.isOpen());
        assertFalse(loop1.isShutdown());
      }
    } finally {
      releaseGlobalExecutor.countDown();
      dedicatedConnector.close();
      loop1.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
      loop2.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // Finding 2(b): When a SO_LINGER close completes while the channel's live loop has a full
  // bounded queue, Netty drops the closeFuture() listener notification; after the loop recovers,
  // the attempt must still observe physical closure and settle all futures.
  @Test
  void droppedCloseNotificationOnFullLoopQueueCompletesAttemptFutures() throws Exception {
    EventLoopGroup boundedLoopGroup =
        new NioEventLoopGroup(
            1,
            (Executor) null,
            DefaultEventExecutorChooserFactory.INSTANCE,
            SelectorProvider.provider(),
            DefaultSelectStrategyFactory.INSTANCE,
            RejectedExecutionHandlers.reject(),
            maxCapacity -> new ArrayBlockingQueue<>(16));
    var observer = new RecordingObserver();
    var channelRef = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(boundedLoopGroup)
            .setHelloDeadline(uint(5_000))
            .setReverseConnectBootstrapCustomizer(b -> b.option(ChannelOption.SO_LINGER, 1))
            .setChannelPipelineCustomizer(pipeline -> channelRef.set(pipeline.channel()))
            .build();
    var dedicatedConnector = new OpcTcpServerReverseConnector(config);

    var gateEntered = new CountDownLatch(1);
    var releaseGlobalExecutor = new CountDownLatch(1);
    var loopBlocked = new CountDownLatch(1);
    var holdLoop = new CountDownLatch(1);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          dedicatedConnector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = channelRef.get();
        assertNotNull(channel);

        GlobalEventExecutor.INSTANCE.execute(
            () -> {
              gateEntered.countDown();
              try {
                releaseGlobalExecutor.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(gateEntered.await(3, TimeUnit.SECONDS));

        // Start a spontaneous SO_LINGER close on the channel's loop, then fill the loop's bounded
        // queue before releasing GlobalEventExecutor so Netty drops the closeFuture notification.
        EventLoop loop = channel.eventLoop();
        channel.close();
        loop.submit(() -> {}).get(3, TimeUnit.SECONDS);

        loop.execute(
            () -> {
              loopBlocked.countDown();
              try {
                holdLoop.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(loopBlocked.await(3, TimeUnit.SECONDS));

        boolean rejected = false;
        for (int i = 0; i < 64; i++) {
          try {
            loop.execute(() -> {});
          } catch (RejectedExecutionException e) {
            rejected = true;
            break;
          }
        }
        assertTrue(rejected, "bounded event loop queue must reject submissions while full");

        releaseGlobalExecutor.countDown();
        waitUntil(() -> channel.closeFuture().isDone() && !channel.isOpen());

        holdLoop.countDown();
        long recoveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (true) {
          try {
            loop.submit(() -> {}).get(3, TimeUnit.SECONDS);
            break;
          } catch (RejectedExecutionException e) {
            if (System.nanoTime() >= recoveryDeadline) {
              throw e;
            }
            Thread.sleep(5);
          }
        }

        attempt.closeFuture().get(2, TimeUnit.SECONDS);
        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(2, TimeUnit.SECONDS));
        assertThrows(
            ExecutionException.class, () -> attempt.secureChannelFuture().get(2, TimeUnit.SECONDS));
        assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
        assertFalse(channel.isOpen());
      }
    } finally {
      releaseGlobalExecutor.countDown();
      holdLoop.countDown();
      dedicatedConnector.close();
      boundedLoopGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // Finding 2(c): When a reverse-connect channel is deregistered, its loop terminates, and an
  // external caller then closes the socket via public OpcTcpServerTransport.closeOrForce(channel),
  // the attempt must observe closure and settle its lifetime, channel, and secureChannel futures.
  @Test
  void publicCloseOrForceOnDeregisteredEndedLoopSocketCompletesAttemptFutures() throws Exception {
    var dedicatedLoop = new NioEventLoopGroup(1);
    var observer = new RecordingObserver();
    var channelRef = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(dedicatedLoop)
            .setHelloDeadline(uint(5_000))
            .setChannelPipelineCustomizer(pipeline -> channelRef.set(pipeline.channel()))
            .build();
    var dedicatedConnector = new OpcTcpServerReverseConnector(config);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          dedicatedConnector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = channelRef.get();
        assertNotNull(channel);

        channel.deregister().sync();
        dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

        // Allow any post-termination poll cycle to run while the socket is still open.
        Thread.sleep(100);
        assertTrue(channel.isOpen());
        assertFalse(attempt.closeFuture().isDone());

        OpcTcpServerTransport.closeOrForce(channel).get(2, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());

        attempt.closeFuture().get(2, TimeUnit.SECONDS);
        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(2, TimeUnit.SECONDS));
        assertThrows(
            ExecutionException.class, () -> attempt.secureChannelFuture().get(2, TimeUnit.SECONDS));
        assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
        assertEquals(-1, socket.getInputStream().read());
      }
    } finally {
      dedicatedConnector.close();
      dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B11 (attempt continuation held): A held continuation on a reverse attempt's lifetime future
  // must not delay either an earlier public closeOrForce(channel) future or an independent late
  // closeOrForce(channel) call once the socket has closed, on both live and ended loops.
  @Test
  void heldAttemptContinuationDoesNotBlockPublicCloseOrForce() throws Exception {
    verifyHeldAttemptContinuationDoesNotBlockPublicClose(false);
    verifyHeldAttemptContinuationDoesNotBlockPublicClose(true);
  }

  private void verifyHeldAttemptContinuationDoesNotBlockPublicClose(boolean endLoopFirst)
      throws Exception {
    var dedicatedLoop = new NioEventLoopGroup(1);
    var observer = new RecordingObserver();
    var channelRef = new AtomicReference<Channel>();
    var continuationEntered = new CountDownLatch(1);
    var releaseContinuation = new CountDownLatch(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(dedicatedLoop)
            .setHelloDeadline(uint(5_000))
            .setChannelPipelineCustomizer(pipeline -> channelRef.set(pipeline.channel()))
            .build();
    var dedicatedConnector = new OpcTcpServerReverseConnector(config);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          dedicatedConnector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = channelRef.get();
        assertNotNull(channel);

        attempt
            .closeFuture()
            .thenRun(
                () -> {
                  continuationEntered.countDown();
                  try {
                    releaseContinuation.await(5, TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                });

        if (endLoopFirst) {
          channel.deregister().sync();
          dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        }

        CompletableFuture<Void> earlyPublicClose = OpcTcpServerTransport.closeOrForce(channel);

        assertTrue(
            continuationEntered.await(3, TimeUnit.SECONDS),
            "attempt lifetime continuation must run on physical close");
        assertEquals(-1, socket.getInputStream().read());
        assertFalse(channel.isOpen());

        // While the attempt continuation is still blocked, both the earlier public close future and
        // an independent late public close call must complete without waiting on application code.
        earlyPublicClose.get(1, TimeUnit.SECONDS);
        CompletableFuture<Void> latePublicClose = OpcTcpServerTransport.closeOrForce(channel);
        assertTrue(
            latePublicClose.isDone(),
            "late closeOrForce() on an already-closed socket must return immediately completed"
                + " (endLoopFirst="
                + endLoopFirst
                + ")");

        releaseContinuation.countDown();
        assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
      }
    } finally {
      releaseContinuation.countDown();
      dedicatedConnector.close();
      dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B11 (reverse direction — public close continuation held): A held continuation on a public
  // closeOrForce(channel) future must not delay attempt teardown and lifetime completion, on both
  // live and ended loops.
  @Test
  void heldPublicCloseContinuationDoesNotBlockAttemptRetirement() throws Exception {
    verifyHeldPublicCloseContinuationDoesNotBlockAttemptRetirement(false);
    verifyHeldPublicCloseContinuationDoesNotBlockAttemptRetirement(true);
  }

  private void verifyHeldPublicCloseContinuationDoesNotBlockAttemptRetirement(boolean endLoopFirst)
      throws Exception {
    var dedicatedLoop = new NioEventLoopGroup(1);
    var observer = new RecordingObserver();
    var channelRef = new AtomicReference<Channel>();
    var publicContinuationEntered = new CountDownLatch(1);
    var releasePublicContinuation = new CountDownLatch(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(dedicatedLoop)
            .setHelloDeadline(uint(5_000))
            .setChannelPipelineCustomizer(pipeline -> channelRef.set(pipeline.channel()))
            .build();
    var dedicatedConnector = new OpcTcpServerReverseConnector(config);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          dedicatedConnector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = channelRef.get();
        assertNotNull(channel);

        if (endLoopFirst) {
          channel.deregister().sync();
          dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        }

        CompletableFuture<Void> publicClose = OpcTcpServerTransport.closeOrForce(channel);
        publicClose.thenRun(
            () -> {
              publicContinuationEntered.countDown();
              try {
                releasePublicContinuation.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });

        assertTrue(
            publicContinuationEntered.await(3, TimeUnit.SECONDS),
            "public close continuation must run on physical close");

        // While the public close continuation is still blocked, attempt teardown must still finish
        // and settle the attempt's own futures in order.
        attempt.closeFuture().get(1, TimeUnit.SECONDS);
        assertThrows(
            ExecutionException.class, () -> attempt.channelFuture().get(1, TimeUnit.SECONDS));
        assertThrows(
            ExecutionException.class, () -> attempt.secureChannelFuture().get(1, TimeUnit.SECONDS));
        assertEquals(OpcTcpServerReverseConnectAttemptState.FAILED, attempt.state());
        assertFalse(channel.isOpen());
        assertEquals(-1, socket.getInputStream().read());

        releasePublicContinuation.countDown();
      }
    } finally {
      releasePublicContinuation.countDown();
      dedicatedConnector.close();
      dedicatedLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B6: Under Kevin's blocking contract, attempt.close() and attempt.cancel() wait for the socket
  // to close before returning to an independent caller, and refuse immediately with
  // BlockingOperationException (without closing/cancelling) only on the transport's own event
  // loops.
  @Test
  void blockingAttemptCloseAndCancelWaitForSocketAndRefuseOnTransportEventLoop() throws Exception {
    verifyBlockingAttemptShutdown(true);
    verifyBlockingAttemptShutdown(false);
  }

  private void verifyBlockingAttemptShutdown(boolean useCancel) throws Exception {
    var localLoop = new NioEventLoopGroup(2);
    var unrelatedExecutor = new DefaultEventExecutorGroup(1);
    var observer = new RecordingObserver();
    var releaseHeldClose = new CompletableFuture<Runnable>();
    var channelRef = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(localLoop)
            .setHelloDeadline(uint(5_000))
            .setChannelPipelineCustomizer(
                pipeline -> {
                  channelRef.set(pipeline.channel());
                  pipeline.addFirst(
                      new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                          releaseHeldClose.complete(
                              () -> ctx.executor().execute(() -> ctx.close(promise)));
                        }
                      });
                })
            .build();
    var localConnector = new OpcTcpServerReverseConnector(config);

    try (ServerSocket listener = newListener()) {
      OpcTcpServerReverseConnectAttempt attempt =
          localConnector.connect(newParameters(boundAddress(listener), SERVER_URI, observer));

      try (Socket socket = accept(listener)) {
        readReverseHello(socket);
        waitUntil(
            () ->
                observer
                    .states()
                    .contains(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED));

        Channel channel = channelRef.get();
        assertNotNull(channel);

        // Both the channel's own loop and sibling loops in config.getEventLoop() must refuse
        // immediately without closing or cancelling the attempt.
        for (io.netty.util.concurrent.EventExecutor executor : localLoop) {
          ExecutionException onLoopEx =
              assertThrows(
                  ExecutionException.class,
                  () ->
                      executor
                          .submit(
                              () -> {
                                if (useCancel) {
                                  attempt.cancel();
                                } else {
                                  attempt.close();
                                }
                                return null;
                              })
                          .get(3, TimeUnit.SECONDS));
          assertInstanceOf(BlockingOperationException.class, onLoopEx.getCause());
          assertTrue(
              channel.isOpen(), "refused on-loop blocking call must leave the reverse socket open");
          assertEquals(
              OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED, attempt.state());
        }

        // An independent caller on an unrelated executor waits until the held close finishes.
        var callerDone =
            unrelatedExecutor.submit(
                () -> {
                  if (useCancel) {
                    attempt.cancel();
                  } else {
                    attempt.close();
                  }
                  return null;
                });

        Runnable releaseClose = releaseHeldClose.get(3, TimeUnit.SECONDS);
        assertThrows(
            TimeoutException.class,
            () -> callerDone.get(150, TimeUnit.MILLISECONDS),
            "blocking attempt."
                + (useCancel ? "cancel()" : "close()")
                + " must wait until the socket closes");
        assertTrue(channel.isOpen());
        assertFalse(attempt.closeFuture().isDone());

        releaseClose.run();
        callerDone.get(3, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());
        assertTrue(attempt.closeFuture().isDone());
        assertEquals(
            useCancel
                ? OpcTcpServerReverseConnectAttemptState.CANCELLED
                : OpcTcpServerReverseConnectAttemptState.CLOSED,
            attempt.state());
        assertEquals(-1, socket.getInputStream().read());
      }
    } finally {
      Runnable release = releaseHeldClose.getNow(null);
      if (release != null) {
        release.run();
      }
      localConnector.close();
      unrelatedExecutor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
      localLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  /**
   * Completes the underlying TCP connect before holding the outer connect promise until the test
   * releases it, and optionally runs a hook on connect success before the connector's own listener.
   */
  private static final class ConnectGate extends ChannelOutboundHandlerAdapter {

    private final Runnable beforeConnectorSuccessListener;
    private final CompletableFuture<Void> underlyingConnected = new CompletableFuture<>();
    private final AtomicReference<Runnable> releaseOuterPromise = new AtomicReference<>();

    private ConnectGate(Runnable beforeConnectorSuccessListener) {
      this.beforeConnectorSuccessListener = beforeConnectorSuccessListener;
    }

    @Override
    public void connect(
        ChannelHandlerContext ctx,
        SocketAddress remoteAddress,
        SocketAddress localAddress,
        ChannelPromise promise) {
      promise.addListener(
          (ChannelFutureListener)
              future -> {
                if (future.isSuccess()) {
                  beforeConnectorSuccessListener.run();
                }
              });

      ChannelPromise inner = ctx.newPromise();
      inner.addListener(
          (ChannelFutureListener)
              future -> {
                if (future.isSuccess()) {
                  releaseOuterPromise.set(() -> ctx.executor().execute(promise::trySuccess));
                } else {
                  releaseOuterPromise.set(
                      () -> ctx.executor().execute(() -> promise.tryFailure(future.cause())));
                }
                underlyingConnected.complete(null);
              });
      ctx.connect(remoteAddress, localAddress, inner);
    }

    void awaitUnderlyingConnect() throws Exception {
      underlyingConnected.get(3, TimeUnit.SECONDS);
    }

    void releaseConnectPromise() {
      Runnable release = releaseOuterPromise.getAndSet(null);
      if (release != null) {
        release.run();
      }
    }
  }

  private OpcTcpServerReverseConnector newConnector(int helloDeadlineMs) {
    return newConnector(helloDeadlineMs, pipeline -> pipeline.addLast(new MarkerHandler()));
  }

  private OpcTcpServerReverseConnector newConnector(
      int helloDeadlineMs, Consumer<ChannelPipeline> channelPipelineCustomizer) {

    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setHelloDeadline(uint(helloDeadlineMs))
            .setChannelPipelineCustomizer(channelPipelineCustomizer)
            .build();

    return new OpcTcpServerReverseConnector(config);
  }

  private static OpcTcpServerReverseConnectParameters newParameters(
      InetSocketAddress clientListenerAddress,
      String endpointUrl,
      String serverUri,
      OpcTcpServerReverseConnectAttemptObserver observer) {

    return OpcTcpServerReverseConnectParameters.fromAddress(
        newServerApplicationContext(),
        clientListenerAddress,
        endpointUrl,
        serverUri,
        1_000,
        observer);
  }

  private static OpcTcpServerReverseConnectParameters newParameters(
      InetSocketAddress clientListenerAddress,
      String serverUri,
      OpcTcpServerReverseConnectAttemptObserver observer) {

    return newParameters(clientListenerAddress, ENDPOINT_URL, serverUri, observer);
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

  private static InetSocketAddress boundAddress(ServerSocket listener) {
    return new InetSocketAddress("127.0.0.1", listener.getLocalPort());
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

  private static ByteBuf newHeaderMessage(MessageType messageType, char chunkType, int length) {
    return Unpooled.buffer(8)
        .writeMediumLE(MessageType.toMediumInt(messageType))
        .writeByte(chunkType)
        .writeIntLE(length);
  }

  private static HelloMessage newHelloMessage() {
    return new HelloMessage(0L, 8192L, 8192L, 8192L, 8L, ENDPOINT_URL);
  }

  private static ByteBuf encodeOpenSecureChannelRequest() throws Exception {
    var parameters = new ChannelParameters(8192, 8192, 8192, 8, 8192, 8192, 8192, 8);
    var clientChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
    var request =
        new OpenSecureChannelRequest(
            new RequestHeader(
                NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(10_000), null),
            uint(0),
            SecurityTokenRequestType.Issue,
            MessageSecurityMode.None,
            ByteString.NULL_VALUE,
            uint(60_000));

    ByteBuf body = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE)
          .setBuffer(body)
          .encodeMessage(null, request);
      return new ChunkEncoder(parameters)
          .encodeAsymmetric(clientChannel, 1L, body, MessageType.OpenSecureChannel)
          .getMessageChunks()
          .get(0);
    } finally {
      body.release();
    }
  }

  private static ServerApplicationContext newServerApplicationContext() {
    return new ServerApplicationContext() {

      @Override
      public List<EndpointDescription> getEndpointDescriptions() {
        return List.of(newEndpointDescription());
      }

      @Override
      public CertificateManager getCertificateManager() {
        return EmptyCertificateManager.INSTANCE;
      }

      @Override
      public EncodingContext getEncodingContext() {
        return DefaultEncodingContext.INSTANCE;
      }

      @Override
      public Long getNextSecureChannelId() {
        return 1L;
      }

      @Override
      public Long getNextSecureChannelTokenId() {
        return 1L;
      }

      @Override
      public CompletableFuture<UaResponseMessageType> handleServiceRequest(
          ServiceRequestContext context, UaRequestMessageType requestMessage) {

        return CompletableFuture.failedFuture(new UnsupportedOperationException());
      }
    };
  }

  private static EndpointDescription newEndpointDescription() {
    return new EndpointDescription(
        ENDPOINT_URL,
        new ApplicationDescription(
            SERVER_URI,
            "productUri",
            LocalizedText.NULL_VALUE,
            ApplicationType.Server,
            null,
            null,
            new String[] {ENDPOINT_URL}),
        ByteString.NULL_VALUE,
        MessageSecurityMode.None,
        SecurityPolicy.None.getUri(),
        new UserTokenPolicy[0],
        TransportProfile.TCP_UASC_UABINARY.getUri(),
        ubyte(0));
  }

  private static void waitUntil(BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);

    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
    }

    assertTrue(condition.getAsBoolean());
  }

  private static final class MarkerHandler extends ChannelInboundHandlerAdapter {}

  private static final class RecordingObserver
      implements OpcTcpServerReverseConnectAttemptObserver {

    private final List<OpcTcpServerReverseConnectAttemptEvent> events =
        new CopyOnWriteArrayList<>();

    @Override
    public void onStateTransition(OpcTcpServerReverseConnectAttemptEvent event) {
      events.add(event);
    }

    List<OpcTcpServerReverseConnectAttemptState> states() {
      return events.stream().map(OpcTcpServerReverseConnectAttemptEvent::state).toList();
    }

    OpcTcpServerReverseConnectAttemptEvent last() {
      assertFalse(events.isEmpty());
      return events.get(events.size() - 1);
    }
  }

  private static final class TerminalStickinessObserver
      implements OpcTcpServerReverseConnectAttemptObserver {

    private final AtomicBoolean terminalSeen = new AtomicBoolean(false);
    private final AtomicBoolean nonTerminalAfterTerminalSeen = new AtomicBoolean(false);

    @Override
    public void onStateTransition(OpcTcpServerReverseConnectAttemptEvent event) {
      if (isTerminalState(event.state())) {
        terminalSeen.set(true);
      } else if (terminalSeen.get()) {
        nonTerminalAfterTerminalSeen.set(true);
      }
    }

    boolean terminalSeen() {
      return terminalSeen.get();
    }

    boolean nonTerminalAfterTerminalSeen() {
      return nonTerminalAfterTerminalSeen.get();
    }

    private static boolean isTerminalState(OpcTcpServerReverseConnectAttemptState state) {
      return switch (state) {
        case HANDOFF, CLIENT_ERROR, FAILED, CANCELLED, CLOSED -> true;
        case CONNECTING, CONNECTED, REVERSE_HELLO_SENT, HELLO_HANDLER_INSTALLED -> false;
      };
    }
  }

  private enum EmptyCertificateManager implements CertificateManager {
    INSTANCE;

    @Override
    public Optional<KeyPair> getKeyPair(ByteString thumbprint) {
      return Optional.empty();
    }

    @Override
    public Optional<X509Certificate> getCertificate(ByteString thumbprint) {
      return Optional.empty();
    }

    @Override
    public Optional<X509Certificate[]> getCertificateChain(ByteString thumbprint) {
      return Optional.empty();
    }

    @Override
    public Optional<CertificateGroup> getCertificateGroup(ByteString thumbprint) {
      return Optional.empty();
    }

    @Override
    public Optional<CertificateGroup> getCertificateGroup(NodeId certificateGroupId) {
      return Optional.empty();
    }

    @Override
    public List<CertificateGroup> getCertificateGroups() {
      return List.of();
    }

    @Override
    public Optional<NodeId> getCertificateGroupId(CertificateGroup certificateGroup) {
      return Optional.empty();
    }
  }
}
