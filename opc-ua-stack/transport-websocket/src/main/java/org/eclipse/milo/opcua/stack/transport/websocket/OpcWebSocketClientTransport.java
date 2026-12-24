/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.websocket;

import static java.util.Objects.requireNonNullElse;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.digitalpetri.fsm.FsmContext;
import com.digitalpetri.netty.fsm.ChannelActions;
import com.digitalpetri.netty.fsm.ChannelFsm;
import com.digitalpetri.netty.fsm.ChannelFsmConfig;
import com.digitalpetri.netty.fsm.ChannelFsmFactory;
import com.digitalpetri.netty.fsm.Event;
import com.digitalpetri.netty.fsm.State;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.Timeout;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.structured.CloseSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.AbstractUascClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.CurrentChannelProvider;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.client.uasc.InboundUascResponseHandler.DelegatingUascResponseHandler;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascClientConfig;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class OpcWebSocketClientTransport extends AbstractUascClientTransport
    implements ChannelStateObservable, CurrentChannelProvider {

  private static final FsmContext.Key<ClientApplicationContext> KEY_CLIENT_APPLICATION =
      new FsmContext.Key<>("clientApplication", ClientApplicationContext.class);

  private static final String CHANNEL_FSM_LOGGER_NAME =
      "org.eclipse.milo.opcua.stack.client.WebSocketChannelFsm";
  private static final AtomicLong INSTANCE_ID = new AtomicLong();

  private record ChannelSnapshot(ChannelState state, @Nullable Channel channel) {}

  private final ChannelFsm channelFsm;

  private final OpcWebSocketClientTransportConfig config;

  private volatile ChannelSnapshot snapshot = new ChannelSnapshot(ChannelState.DISCONNECTED, null);
  private final ThreadLocal<@Nullable List<Runnable>> deferredCompletions = new ThreadLocal<>();

  private final List<ChannelStateObservable.TransitionListener> transitionListeners =
      new CopyOnWriteArrayList<>();

  public OpcWebSocketClientTransport(OpcWebSocketClientTransportConfig config) {
    super(config);

    this.config = config;

    Executor fsmDelegate = Stack.sharedExecutor();

    // TODO use configurable executors
    ChannelFsmConfig fsmConfig =
        ChannelFsmConfig.newBuilder()
            .setLazy(false) // reconnect immediately
            .setMaxIdleSeconds(0) // keep alive handled by SessionFsm
            .setMaxReconnectDelaySeconds(16)
            .setPersistent(true)
            .setChannelActions(new ClientChannelActions(config))
            .setExecutor(newChannelFsmExecutor(fsmDelegate))
            .setScheduler(Stack.sharedScheduledExecutor())
            .setLoggerName(CHANNEL_FSM_LOGGER_NAME)
            .setLoggingContext(Map.of("instance-id", String.valueOf(INSTANCE_ID.incrementAndGet())))
            .build();

    var factory = new ChannelFsmFactory(fsmConfig);

    channelFsm = factory.newChannelFsm();

    channelFsm.addTransitionListener(
        (from, to, via) -> {
          if (to == State.Connected && via instanceof Event.ConnectSuccess connectSuccess) {
            snapshot = new ChannelSnapshot(ChannelState.CONNECTED, connectSuccess.channel);
          } else if (to == State.Connected) {
            snapshot = new ChannelSnapshot(ChannelState.CONNECTED, snapshot.channel());
          } else {
            snapshot = new ChannelSnapshot(toChannelState(to), null);
          }
          flushDeferredCompletions(fsmDelegate);

          if (via instanceof Event.ConnectFailure connectFailure) {
            notifyConnectFailure(connectFailure.failure);
          }
          if (from != State.Connected && to == State.Connected) {
            notifyTransitionListeners(true);
          } else if (from == State.Connected && to != State.Connected) {
            notifyTransitionListeners(false);
          }
        });
  }

  @Override
  public OpcWebSocketClientTransportConfig getConfig() {
    return config;
  }

  @Override
  public CompletableFuture<Unit> connect(ClientApplicationContext applicationContext) {
    channelFsm.getFsm().withContext(ctx -> ctx.set(KEY_CLIENT_APPLICATION, applicationContext));

    return channelFsm.connect().thenApply(c -> Unit.VALUE);
  }

  @Override
  public CompletableFuture<Unit> disconnect() {
    return channelFsm.disconnect().thenApply(v -> Unit.VALUE);
  }

  @Override
  protected CompletableFuture<Channel> getChannel() {
    return channelFsm.getChannel();
  }

  @Override
  public void addTransitionListener(ChannelStateObservable.TransitionListener listener) {
    transitionListeners.add(listener);
  }

  @Override
  public void removeTransitionListener(ChannelStateObservable.TransitionListener listener) {
    transitionListeners.remove(listener);
  }

  /**
   * {@inheritDoc}
   *
   * <p>The state follows this transport's {@link ChannelFsm} via a lock-free snapshot updated on
   * each transition:
   *
   * <ul>
   *   <li>{@code NotConnected} is {@link ChannelState#DISCONNECTED}: before the first connect, and
   *       after {@link #disconnect()}.
   *   <li>{@code Connecting} is {@link ChannelState#CONNECTING}.
   *   <li>{@code Connected} is {@link ChannelState#CONNECTED}.
   *   <li>{@code ReconnectWait} and {@code Reconnecting} are {@link ChannelState#RECONNECTING}: the
   *       transport reconnects on its own after a failed connect or a lost channel.
   *   <li>{@code Disconnecting} is {@link ChannelState#DISCONNECTING}.
   * </ul>
   */
  @Override
  public ChannelState getChannelState() {
    return snapshot.state();
  }

  @Override
  public @Nullable Channel getCurrentChannel() {
    return snapshot.channel();
  }

  private static ChannelState toChannelState(State state) {
    return switch (state) {
      case NotConnected -> ChannelState.DISCONNECTED;
      case Connecting -> ChannelState.CONNECTING;
      case Connected -> ChannelState.CONNECTED;
      // Idle is reached only by a lazy ChannelFsm, which reconnects on the next request.
      case Idle, ReconnectWait, Reconnecting -> ChannelState.RECONNECTING;
      case Disconnecting -> ChannelState.DISCONNECTING;
    };
  }

  private Executor newChannelFsmExecutor(Executor delegate) {
    return command -> {
      List<Runnable> deferred = deferredCompletions.get();
      if (deferred != null) {
        deferred.add(command);
        return;
      }

      delegate.execute(
          () -> {
            List<Runnable> batch = new ArrayList<>(2);
            deferredCompletions.set(batch);
            try {
              command.run();
            } finally {
              if (deferredCompletions.get() == batch) {
                deferredCompletions.remove();
                for (Runnable task : batch) {
                  delegate.execute(task);
                }
              }
            }
          });
    };
  }

  private void flushDeferredCompletions(Executor delegate) {
    List<Runnable> batch = deferredCompletions.get();
    if (batch != null) {
      deferredCompletions.remove();
      for (Runnable task : batch) {
        delegate.execute(task);
      }
    }
  }

  private void notifyConnectFailure(Throwable failure) {
    for (ChannelStateObservable.TransitionListener listener : transitionListeners) {
      try {
        listener.onConnectFailure(failure);
      } catch (Throwable t) {
        logger.warn("Channel connect failure listener failed.", t);
      }
    }
  }

  private void notifyTransitionListeners(boolean connected) {
    for (ChannelStateObservable.TransitionListener listener : transitionListeners) {
      try {
        listener.onStateTransition(connected);
      } catch (Throwable t) {
        logger.warn("Channel state transition listener failed.", t);
      }
    }
  }

  private class ClientChannelActions implements ChannelActions {

    private final Logger logger = LoggerFactory.getLogger(CHANNEL_FSM_LOGGER_NAME);

    private final UascClientConfig config;

    private ClientChannelActions(UascClientConfig config) {
      this.config = config;
    }

    @Override
    public CompletableFuture<Channel> connect(FsmContext<State, Event> ctx) {
      ClientApplicationContext application =
          (ClientApplicationContext) ctx.get(KEY_CLIENT_APPLICATION);

      var handshakeFuture = new CompletableFuture<ClientSecureChannel>();

      var bootstrap = new Bootstrap();

      bootstrap
          .channel(NioSocketChannel.class)
          .group(OpcWebSocketClientTransport.this.config.getEventLoop())
          .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
          .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)
          .option(ChannelOption.TCP_NODELAY, true)
          .handler(
              new ChannelInitializer<SocketChannel>() {
                @Override
                protected void initChannel(SocketChannel channel) throws Exception {
                  String endpointUrl =
                      requireNonNullElse(application.getEndpoint().getEndpointUrl(), "");
                  String scheme = EndpointUtil.getScheme(endpointUrl);

                  TransportProfile transportProfile =
                      TransportProfile.fromUri(
                          requireNonNullElse(
                              application.getEndpoint().getTransportProfileUri(), ""));

                  String subprotocol;
                  if (transportProfile == TransportProfile.WSS_UASC_UABINARY) {
                    subprotocol = "opcua+cp";
                  } else if (transportProfile == TransportProfile.WSS_UAJSON) {
                    subprotocol = "opcua+uajson";
                  } else {
                    throw new UaException(
                        StatusCodes.Bad_InternalError,
                        "unexpected TransportProfile: " + transportProfile);
                  }

                  if ("opc.wss".equalsIgnoreCase(scheme)) {
                    SslContext sslContext =
                        SslContextBuilder.forClient()
                            .trustManager(InsecureTrustManagerFactory.INSTANCE)
                            .build();

                    channel.pipeline().addLast(sslContext.newHandler(channel.alloc()));
                  }

                  EncodingLimits encodingLimits =
                      application.getEncodingContext().getEncodingLimits();

                  int maxMessageSize = encodingLimits.getMaxMessageSize();

                  channel.pipeline().addLast(new LoggingHandler(LogLevel.INFO));
                  channel.pipeline().addLast(new HttpClientCodec());
                  channel.pipeline().addLast(new HttpObjectAggregator(maxMessageSize));

                  channel
                      .pipeline()
                      .addLast(
                          new WebSocketClientProtocolHandler(
                              WebSocketClientHandshakerFactory.newHandshaker(
                                  new URI(endpointUrl),
                                  WebSocketVersion.V13,
                                  subprotocol,
                                  true,
                                  new DefaultHttpHeaders(),
                                  encodingLimits.getMaxChunkSize())));

                  channel
                      .pipeline()
                      .addLast(new WebSocketFrameAggregator(encodingLimits.getMaxMessageSize()));

                  var codec =
                      new OpcClientWebSocketBinaryFrameCodec(
                          config,
                          application,
                          OpcWebSocketClientTransport.this::nextRequestId,
                          handshakeFuture);
                  channel.pipeline().addLast(codec);

                  // Acknowledge inserts the UASC message handler just before the response handler,
                  // so both OpenSecureChannel and service messages pass through the frame codec.
                  channel
                      .pipeline()
                      .addLast(new DelegatingUascResponseHandler(OpcWebSocketClientTransport.this));
                }
              });

      String endpointUrl = application.getEndpoint().getEndpointUrl();

      String host = EndpointUtil.getHost(endpointUrl);
      assert host != null;

      int port = EndpointUtil.getPort(endpointUrl);

      bootstrap
          .connect(new InetSocketAddress(host, port))
          .addListener(
              (ChannelFuture f) -> {
                if (!f.isSuccess()) {
                  Throwable cause = f.cause();

                  if (cause instanceof ConnectTimeoutException) {
                    handshakeFuture.completeExceptionally(
                        new UaException(StatusCodes.Bad_Timeout, f.cause()));
                  } else if (cause instanceof ConnectException) {
                    handshakeFuture.completeExceptionally(
                        new UaException(StatusCodes.Bad_ConnectionRejected, f.cause()));
                  } else {
                    handshakeFuture.completeExceptionally(cause);
                  }
                }
              });

      return handshakeFuture.thenApply(ClientSecureChannel::getChannel);
    }

    @Override
    public CompletableFuture<Void> disconnect(FsmContext<State, Event> ctx, Channel channel) {
      var disconnectFuture = new CompletableFuture<Void>();

      // Close the channel ourselves if the server doesn't close it after CloseSecureChannel.
      Timeout timeout =
          config.getWheelTimer().newTimeout(t -> channel.close(), 5, TimeUnit.SECONDS);

      // Netty notifies a close future listener even when it's added after the channel closed, so
      // the disconnect completes without waiting for the timeout when this action runs against a
      // channel that is already closed or closing.
      channel
          .closeFuture()
          .addListener(
              f -> {
                // TODO MDC?
                logger.debug("Channel closed, disconnect complete");
                timeout.cancel();
                disconnectFuture.complete(null);
              });

      var requestHeader =
          new RequestHeader(
              NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(0), null);

      // TODO MDC?
      logger.debug("Sending CloseSecureChannelRequest...");

      channel.pipeline().fireUserEventTriggered(new CloseSecureChannelRequest(requestHeader));

      return disconnectFuture;
    }
  }
}
