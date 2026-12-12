/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.websocket;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.MessageToMessageCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.util.HashedWheelTimer;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.GetEndpointsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.GetEndpointsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable.ChannelState;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable.TransitionListener;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerHelloHandler;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class OpcWebSocketClientTransportTest {

  // OpenSecureChannel bypassed WebSocket framing and no handler delivered service responses
  // (#2430).
  @Test
  void getEndpointsOverWebSocket() throws Exception {
    getEndpoints("opc.ws", null);
  }

  // The same misplaced handler also bypassed TLS on a secure WebSocket (#2430).
  @Test
  void getEndpointsOverSecureWebSocket() throws Exception {
    KeyPair keyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    X509Certificate certificate =
        new SelfSignedCertificateBuilder(keyPair).setCommonName("localhost").build();
    SslContext tls = SslContextBuilder.forServer(keyPair.getPrivate(), certificate).build();

    getEndpoints("opc.wss", tls);
  }

  private static void getEndpoints(String scheme, @Nullable SslContext tls) throws Exception {
    var transport = new OpcWebSocketClientTransport(new TestTransportConfig());
    var lastMessage = new CompletableFuture<MessageType>();
    Channel server = startServer(scheme, tls, lastMessage);

    try {
      EndpointDescription endpoint = endpoint(scheme, (InetSocketAddress) server.localAddress());
      transport.connect(new TestApplicationContext(endpoint)).get(10, SECONDS);

      var header =
          new RequestHeader(
              NodeId.NULL_VALUE, DateTime.now(), uint(42), uint(0), null, uint(5_000), null);
      var request = new GetEndpointsRequest(header, endpoint.getEndpointUrl(), null, null);

      GetEndpointsResponse response =
          assertInstanceOf(
              GetEndpointsResponse.class, transport.sendRequestMessage(request).get(10, SECONDS));

      assertEquals(header.getRequestHandle(), response.getResponseHeader().getRequestHandle());
    } finally {
      try {
        transport.disconnect().get(10, SECONDS);
      } finally {
        server.close().sync();
      }
    }

    // Disconnect must send CloseSecureChannel through the same pipeline before closing the socket.
    assertEquals(MessageType.CloseSecureChannel, lastMessage.get(10, SECONDS));
  }

  // The client abandons a Session over a DISCONNECTED transport instead of reactivating it, and
  // reports no failed attempt over it. A transport that keeps reconnecting on its own after a
  // failed connect may still come back, so it must not read as DISCONNECTED until the application
  // disconnects it.
  @Test
  void channelStateIsReconnectingAfterARefusedConnectUntilTheApplicationDisconnects()
      throws Exception {

    var transport = new OpcWebSocketClientTransport(new TestTransportConfig());

    assertEquals(
        ChannelState.DISCONNECTED,
        transport.getChannelState(),
        "a transport not yet connected is disconnected");

    CompletableFuture<Unit> connected =
        transport.connect(new TestApplicationContext(endpointNothingListensAt()));

    try {
      assertThrows(
          ExecutionException.class,
          () -> connected.get(10, SECONDS),
          "the connect must have failed, with nothing listening at the endpoint");

      assertEquals(
          ChannelState.RECONNECTING,
          transport.getChannelState(),
          "a transport whose connect was refused reconnects on its own");
    } finally {
      transport.disconnect().get(10, SECONDS);
    }

    assertEquals(
        ChannelState.DISCONNECTED,
        transport.getChannelState(),
        "a transport the application disconnected is disconnected");
  }

  // The client refreshes its endpoint when a transport reports a failed connect, so a transport
  // that is a ChannelStateObservable must report each one, with its cause.
  @Test
  void refusedConnectIsReportedToTransitionListenersWithItsCause() throws Exception {
    var transport = new OpcWebSocketClientTransport(new TestTransportConfig());

    var reported = new CompletableFuture<Throwable>();
    transport.addTransitionListener(
        new TransitionListener() {
          @Override
          public void onStateTransition(boolean connected) {}

          @Override
          public void onConnectFailure(Throwable failure) {
            reported.complete(failure);
          }
        });

    transport.connect(new TestApplicationContext(endpointNothingListensAt()));

    try {
      Throwable failure = reported.get(10, SECONDS);

      assertEquals(
          Optional.of(StatusCodes.Bad_ConnectionRejected),
          UaException.extractStatusCode(failure).map(StatusCode::value));
    } finally {
      transport.disconnect().get(10, SECONDS);
    }
  }

  // Regression test for #2296 (A1): SessionFsm guards read getChannelState() while holding the
  // SessionFsm write lock, while ChannelFsm transition listeners (such as onConnectFailure) run
  // under ChannelFsm's write lock. getChannelState() must read a lock-free snapshot so a listener
  // inspecting session state cannot deadlock with a SessionFsm guard reading channel state.
  @Test
  void getChannelStateDoesNotBlockWhileTransitionListenerRuns() throws Exception {
    var transport = new OpcWebSocketClientTransport(new TestTransportConfig());
    ExecutorService reader =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "ws-a1-reader");
              t.setDaemon(true);
              return t;
            });

    var stateObservedFromOtherThread = new CompletableFuture<ChannelState>();
    transport.addTransitionListener(
        new TransitionListener() {
          @Override
          public void onStateTransition(boolean connected) {}

          @Override
          public void onConnectFailure(Throwable failure) {
            if (stateObservedFromOtherThread.isDone()) {
              return;
            }
            try {
              ChannelState state =
                  CompletableFuture.supplyAsync(transport::getChannelState, reader).get(2, SECONDS);
              stateObservedFromOtherThread.complete(state);
            } catch (Throwable t) {
              stateObservedFromOtherThread.completeExceptionally(t);
            }
          }
        });

    transport.connect(new TestApplicationContext(endpointNothingListensAt()));

    try {
      assertEquals(ChannelState.RECONNECTING, stateObservedFromOtherThread.get(10, SECONDS));
    } finally {
      reader.shutdownNow();
      transport.disconnect().get(10, SECONDS);
    }
  }

  // Regression test for #2296: WebSocket shares AbstractUascClientTransport's deferred supplier
  // dispatch so Session requests are not built eagerly while waiting for a channel and time out
  // without invoking the supplier.
  @Test
  void sendRequestMessageDefersSupplierUntilChannelReady() throws Exception {
    var transport = new OpcWebSocketClientTransport(new TestTransportConfig());
    CompletableFuture<Unit> initialConnect =
        transport.connect(new TestApplicationContext(endpointNothingListensAt()));

    var supplierCalls = new AtomicInteger();
    var readRequest =
        new ReadRequest(
            new RequestHeader(
                NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(5_000), null),
            0.0,
            TimestampsToReturn.Both,
            null);

    try {
      // Wait for the initial refused attempt to settle into ReconnectWait so subsequent
      // getChannel() calls park waiting for reconnect rather than failing with the initial refusal.
      assertThrows(ExecutionException.class, () -> initialConnect.get(10, SECONDS));
      assertEquals(ChannelState.RECONNECTING, transport.getChannelState());

      CompletableFuture<UaResponseMessageType> timedOut =
          transport.sendRequestMessage(
              () -> {
                supplierCalls.incrementAndGet();
                return readRequest;
              },
              50);

      assertEquals(0, supplierCalls.get(), "supplier must not run while channel is unavailable");

      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> timedOut.get(5, SECONDS));
      assertEquals(
          Optional.of(StatusCodes.Bad_Timeout),
          UaException.extractStatusCode(failure).map(StatusCode::value));
      assertEquals(0, supplierCalls.get(), "timed-out wait must never invoke supplier");
    } finally {
      transport.disconnect().get(10, SECONDS);
    }
  }

  // region helpers

  /** An endpoint at a local port that was free a moment ago, so a connection to it is refused. */
  private static EndpointDescription endpointNothingListensAt() throws Exception {
    InetAddress loopback = InetAddress.getLoopbackAddress();
    try (var socket = new ServerSocket(0, 1, loopback)) {
      return endpoint("opc.ws", (InetSocketAddress) socket.getLocalSocketAddress());
    }
  }

  private static EndpointDescription endpoint(String scheme, InetSocketAddress address) {
    String host = address.getAddress().getHostAddress();
    if (address.getAddress() instanceof Inet6Address) {
      host = "[" + host + "]";
    }

    return new EndpointDescription(
        "%s://%s:%d/".formatted(scheme, host, address.getPort()),
        null,
        ByteString.NULL_VALUE,
        MessageSecurityMode.None,
        SecurityPolicy.None.getUri(),
        null,
        TransportProfile.WSS_UASC_UABINARY.getUri(),
        ubyte(0));
  }

  // Milo has no WebSocket server transport. Use Netty for the upgrade and binary frames, then
  // hand the payloads to the same server handlers that negotiate and serve a UASC connection.
  private static Channel startServer(
      String scheme, @Nullable SslContext tls, CompletableFuture<MessageType> lastMessage)
      throws InterruptedException {
    return new ServerBootstrap()
        .group(Stack.sharedEventLoop())
        .channel(NioServerSocketChannel.class)
        .childHandler(
            new ChannelInitializer<SocketChannel>() {
              @Override
              protected void initChannel(SocketChannel channel) {
                ChannelPipeline pipeline = channel.pipeline();
                if (tls != null) {
                  pipeline.addLast(tls.newHandler(channel.alloc()));
                }

                pipeline.addLast(new HttpServerCodec(), new HttpObjectAggregator(8192));
                pipeline.addLast(new WebSocketServerProtocolHandler("/", "opcua+cp", false));
                pipeline.addLast(new ServerFrameCodec(lastMessage));
                pipeline.addLast(
                    new UascServerHelloHandler(
                        OpcTcpServerTransportConfig.newBuilder().build(),
                        new TestServerContext(endpoint(scheme, channel.localAddress())),
                        TransportProfile.WSS_UASC_UABINARY));
              }
            })
        .bind(InetAddress.getLoopbackAddress(), 0)
        .sync()
        .channel();
  }

  private static final class ServerFrameCodec
      extends MessageToMessageCodec<BinaryWebSocketFrame, ByteBuf> {

    private final CompletableFuture<MessageType> lastMessage;
    private MessageType lastType;

    ServerFrameCodec(CompletableFuture<MessageType> lastMessage) {
      this.lastMessage = lastMessage;
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf message, List<Object> out) {
      out.add(new BinaryWebSocketFrame(message.retain()));
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, BinaryWebSocketFrame frame, List<Object> out)
        throws UaException {
      ByteBuf message = frame.content();
      lastType = MessageType.fromMediumInt(message.getMediumLE(message.readerIndex()));
      out.add(message.retain());
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      lastMessage.complete(lastType);
      super.channelInactive(ctx);
    }
  }

  private record TestServerContext(EndpointDescription endpoint)
      implements ServerApplicationContext {

    @Override
    public List<EndpointDescription> getEndpointDescriptions() {
      return List.of(endpoint);
    }

    @Override
    public CertificateManager getCertificateManager() {
      return new DefaultCertificateManager();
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
        ServiceRequestContext context, UaRequestMessageType request) {

      if (!(request instanceof GetEndpointsRequest)) {
        return CompletableFuture.failedFuture(new UaException(StatusCodes.Bad_ServiceUnsupported));
      }

      var header =
          new ResponseHeader(
              DateTime.now(),
              request.getRequestHeader().getRequestHandle(),
              StatusCode.GOOD,
              null,
              null,
              null);
      return CompletableFuture.completedFuture(
          new GetEndpointsResponse(header, new EndpointDescription[0]));
    }
  }

  private static final class TestTransportConfig implements OpcWebSocketClientTransportConfig {

    @Override
    public UInteger getAcknowledgeTimeout() {
      return uint(5_000);
    }

    @Override
    public UInteger getChannelLifetime() {
      return uint(60_000);
    }

    @Override
    public ExecutorService getExecutor() {
      return Stack.sharedExecutor();
    }

    @Override
    public ScheduledExecutorService getScheduledExecutor() {
      return Stack.sharedScheduledExecutor();
    }

    @Override
    public EventLoopGroup getEventLoop() {
      return Stack.sharedEventLoop();
    }

    @Override
    public HashedWheelTimer getWheelTimer() {
      return Stack.sharedWheelTimer();
    }

    @Override
    public Consumer<Bootstrap> getBootstrapCustomizer() {
      return bootstrap -> bootstrap.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1_000);
    }

    @Override
    public Consumer<ChannelPipeline> getChannelPipelineCustomizer() {
      return pipeline -> {};
    }
  }

  private static final class TestApplicationContext implements ClientApplicationContext {

    private final EndpointDescription endpoint;

    TestApplicationContext(EndpointDescription endpoint) {
      this.endpoint = endpoint;
    }

    @Override
    public EndpointDescription getEndpoint() {
      return endpoint;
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
      return new DefaultEncodingContext();
    }

    @Override
    public UInteger getRequestTimeout() {
      return uint(5_000);
    }
  }

  // endregion
}
