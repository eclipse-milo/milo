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

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.EventExecutor;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.ReverseHelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.transport.server.uasc.SecureChannelOpenedEvent;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens server-initiated UA-TCP sockets for Reverse Connect and hands them back to the normal
 * server UASC pipeline.
 *
 * <p>This class owns only the pre-{@code Hello} transport step. A caller supplies one {@link
 * OpcTcpServerReverseConnectParameters} value for a selected client reverse listener and server
 * endpoint. The connector opens an outbound TCP socket, sends {@link ReverseHelloMessage}, and then
 * installs {@link OpcTcpServerReverseConnectResponseHandler} plus the normal server {@code Hello}
 * path from {@link OpcTcpServerChannelInitializer}. Once the first client {@code Hello} arrives,
 * the attempt reaches {@link OpcTcpServerReverseConnectAttemptState#HANDOFF}; subsequent {@code
 * Acknowledge}, SecureChannel, and service behavior belongs to the existing server UASC handlers.
 *
 * <p>Each call to {@link #connect(OpcTcpServerReverseConnectParameters)} creates an {@link
 * OpcTcpServerReverseConnectAttempt}. The attempt future is completed when the channel reaches the
 * handoff point, completed exceptionally for connect/protocol failures, or cancelled when callers
 * cancel the attempt. Attempt observers receive a monotonic state stream; once a terminal state is
 * observed, later asynchronous Netty callbacks are ignored rather than regressing the state.
 *
 * <p>The successful attempt state sequence is {@link
 * OpcTcpServerReverseConnectAttemptState#CONNECTING} to {@link
 * OpcTcpServerReverseConnectAttemptState#CONNECTED} to {@link
 * OpcTcpServerReverseConnectAttemptState#REVERSE_HELLO_SENT} to {@link
 * OpcTcpServerReverseConnectAttemptState#HELLO_HANDLER_INSTALLED} to terminal {@link
 * OpcTcpServerReverseConnectAttemptState#HANDOFF}. The terminal error sequence is one of {@link
 * OpcTcpServerReverseConnectAttemptState#CLIENT_ERROR}, {@link
 * OpcTcpServerReverseConnectAttemptState#FAILED}, {@link
 * OpcTcpServerReverseConnectAttemptState#CANCELLED}, or {@link
 * OpcTcpServerReverseConnectAttemptState#CLOSED}. A terminal state completes, fails, or cancels the
 * attempt future and prevents later Netty callbacks from publishing another terminal state.
 *
 * <p>The connector remains responsible for channels it opened until it is closed, even after an
 * attempt reaches handoff. Connector shutdown closes connector-owned reverse sockets without making
 * attempt handles or target lifecycle operations responsible for channels that already entered the
 * server UASC path.
 *
 * <p>Threading is deliberately narrow. Netty writes and pipeline mutations happen on the channel's
 * event loop. The connector lock protects only lifecycle bookkeeping: the closed flag, open
 * attempts, and open channels. Attempt observers are invoked synchronously on the thread that emits
 * the transition, which may be an event-loop thread, so observer implementations should avoid
 * blocking work.
 */
final class OpcTcpServerReverseConnector implements AutoCloseable {

  // Matches UascServerAsymmetricHandler.OPEN_SECURE_CHANNEL_TIMED_OUT_KEY across the tcp/uasc
  // package boundary so secureChannelFuture can report Bad_Timeout on negotiation timeout.
  private static final AttributeKey<Boolean> OPEN_SECURE_CHANNEL_TIMED_OUT_KEY =
      AttributeKey.valueOf(
          "org.eclipse.milo.opcua.stack.transport.server.open-secure-channel-timed-out");

  private final Logger logger = LoggerFactory.getLogger(getClass());

  private final Object lock = new Object();
  private final OpcTcpServerTransportConfig config;
  private final Set<OpcTcpServerReverseConnectAttempt> attempts = new HashSet<>();

  private boolean closed = false;

  OpcTcpServerReverseConnector(OpcTcpServerTransportConfig config) {
    this.config = config;
  }

  /**
   * Start one asynchronous server-initiated reverse-connect attempt.
   *
   * <p>The attempt uses the configured event loop, allocator, TCP options, reverse-connect
   * bootstrap customizer, and server channel pipeline customizer. The returned handle is the
   * caller's control point for the attempt future, cancellation, and state observation; this method
   * does not block for TCP connection, {@code ReverseHello} flush, or client {@code Hello}.
   *
   * <p>The attempt is admitted before invoking {@code bootstrap.connect(...)} so a concurrent
   * shutdown during {@link io.netty.channel.EventLoopGroup#register(Channel)} owns the socket once
   * registration returns. Per Netty's {@link Bootstrap} contract, {@code register(Channel)} must
   * report registration failure through a failed {@link ChannelFuture} rather than registering a
   * channel and then throwing synchronously; a {@code register(Channel)} implementation that
   * registers a channel and throws leaves that channel unowned in Netty itself.
   *
   * @param parameters the listener destination, advertised endpoint values, timeout, application
   *     context, and observer for this attempt.
   * @return the attempt handle.
   * @throws IllegalStateException if the connector has already been closed.
   */
  OpcTcpServerReverseConnectAttempt connect(OpcTcpServerReverseConnectParameters parameters) {
    OpcTcpServerReverseConnectAttempt[] attemptRef = new OpcTcpServerReverseConnectAttempt[1];
    var attempt =
        new OpcTcpServerReverseConnectAttempt(this, parameters, () -> removeAttempt(attemptRef[0]));
    attemptRef[0] = attempt;

    Bootstrap bootstrap =
        new Bootstrap()
            .channel(NioSocketChannel.class)
            .group(config.getEventLoop())
            .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, parameters.connectTimeoutMillis())
            .option(ChannelOption.TCP_NODELAY, true)
            .handler(
                new ChannelInitializer<SocketChannel>() {
                  @Override
                  protected void initChannel(SocketChannel channel) {}
                });

    config.getReverseConnectBootstrapCustomizer().accept(bootstrap);

    // Admit the attempt before invoking Netty so shutdown during EventLoopGroup.register(Channel)
    // owns this in-progress admission. Release lock before calling bootstrap.connect() so
    // callbacks inside register(Channel) can enter shutdown.
    synchronized (lock) {
      if (closed) {
        throw new ConnectorClosedException();
      }
      attempt.beginBootstrap();
      attempts.add(attempt);
    }

    ChannelFuture connectFuture;
    try {
      connectFuture = bootstrap.connect(parameters.clientListenerAddress());
    } catch (Throwable t) {
      attempt.completeBootstrapFailed();
      throw t;
    }

    boolean closeRequestedDuringBootstrap = attempt.completeBootstrap(connectFuture);

    attempt.transition(
        OpcTcpServerReverseConnectAttemptState.CONNECTING,
        "connecting to " + parameters.clientListenerAddress());

    Channel connectChannel = connectFuture.channel();

    // Handle an already-settled connect failure directly without relying on Netty listener
    // notification, which is rejected when the channel's event loop is already terminated.
    if (connectFuture.isDone() && !connectFuture.isSuccess()) {
      onConnectFailed(attempt, connectFuture.cause());
      closeAttemptChannel(attempt, connectChannel, connectFuture);
      return attempt;
    }

    if (connectChannel == null) {
      if (closeRequestedDuringBootstrap) {
        connectFuture.cancel(false);
      }
      connectFuture.addListener(
          (ChannelFutureListener)
              future -> {
                if (!future.isSuccess()) {
                  onConnectFailed(attempt, future.cause());
                }
                closeAttemptChannel(attempt, future.channel(), future);
              });
      return attempt;
    }

    var channelLifecycle = new AttemptChannelLifecycle();

    Runnable onObservedChannelClose =
        () -> {
          boolean wasRegistered;
          synchronized (lock) {
            if (channelLifecycle.closeNotified) {
              return;
            }
            channelLifecycle.channelClosed = true;
            channelLifecycle.closeNotified = true;
            wasRegistered = channelLifecycle.channelRegistered;
          }

          try {
            if (wasRegistered) {
              onChannelClosed(attempt, connectChannel);
            } else if (!attempt.isComplete()) {
              if (isClosed()) {
                closeAttempt(
                    attempt,
                    new StatusCode(StatusCodes.Bad_Shutdown),
                    "reverse connector closed",
                    connectChannel);
              } else if (connectFuture.isDone() && !connectFuture.isSuccess()) {
                onConnectFailed(attempt, connectFuture.cause());
              } else {
                failClosedBeforeHello(attempt);
              }
            }
          } finally {
            attempt.markClosed();
          }
        };

    // Observe physical channel closure reliably as soon as the channel exists—including across
    // loop-initiated SO_LINGER shutdowns (B3), channel re-registration (B2), and failing physical
    // closes (B4)—so spontaneous and requested closures alike retire the attempt only once the
    // socket is actually closed.
    ServerChannelClose.observeClose(connectChannel, onObservedChannelClose);

    if (closeRequestedDuringBootstrap) {
      closeAttemptChannel(attempt, connectChannel, connectFuture);
    }

    connectFuture.addListener(
        (ChannelFutureListener)
            future -> {
              if (!future.isSuccess()) {
                onConnectFailed(attempt, future.cause());
                closeAttemptChannel(attempt, connectChannel, connectFuture);
                if (ServerChannelClose.isSettledClosed(connectChannel)) {
                  onObservedChannelClose.run();
                }
                return;
              }

              boolean registered;
              boolean connectorClosed;
              synchronized (lock) {
                connectorClosed = closed;
                if (!closed
                    && !channelLifecycle.channelClosed
                    && attempt.attachChannel(connectChannel)) {
                  channelLifecycle.channelRegistered = true;
                  registered = true;
                } else {
                  registered = false;
                }
              }

              if (!registered) {
                if (connectorClosed) {
                  closeAttempt(
                      attempt,
                      new StatusCode(StatusCodes.Bad_Shutdown),
                      "reverse connector closed",
                      connectChannel);
                } else {
                  closeAttemptChannel(attempt, connectChannel, connectFuture);
                }
                if (ServerChannelClose.isSettledClosed(connectChannel)) {
                  onObservedChannelClose.run();
                }
                return;
              }

              attempt.transition(
                  OpcTcpServerReverseConnectAttemptState.CONNECTED,
                  "connected to " + parameters.clientListenerAddress());

              connectChannel.eventLoop().execute(() -> writeReverseHello(attempt, connectChannel));
            });

    // Re-check for a concurrent event-loop shutdown or force-closed unregistered channel that will
    // not deliver a Netty listener callback.
    if (connectFuture.isDone() && ServerChannelClose.isExecutorShutdown(connectChannel)) {
      if (connectFuture.isSuccess()) {
        closeAttemptChannel(attempt, connectChannel, connectFuture);
        if (!attempt.isComplete()) {
          onConnectFailed(attempt, new RejectedExecutionException("event executor terminated"));
        }
      } else {
        onConnectFailed(attempt, connectFuture.cause());
        closeAttemptChannel(attempt, connectChannel, connectFuture);
      }
    }
    if (ServerChannelClose.isSettledClosed(connectChannel)) {
      onObservedChannelClose.run();
    }

    return attempt;
  }

  /**
   * Complete an attempt when the client's first {@code Hello} has been accepted for handoff.
   *
   * <p>{@link OpcTcpServerReverseConnectResponseHandler} calls this before removing itself and
   * forwarding the retained {@code Hello} frame to the normal {@code UascServerHelloHandler}. The
   * attempt remains tracked by the connector until its socket physically closes so connector
   * shutdown can close server-owned reverse sockets.
   *
   * @return {@code true} if this call won the terminal {@code HANDOFF} transition and the frame may
   *     be forwarded.
   */
  boolean onHelloReceived(OpcTcpServerReverseConnectAttempt attempt, Channel channel) {
    return attempt.handoff(channel);
  }

  /**
   * Fail an attempt when the client listener responds with {@code ERR/F} instead of {@code HEL/F}.
   *
   * <p>A client-side reverse listener may reject a reverse connection before the normal UASC
   * handshake starts, for example because the advertised endpoint URL or server URI did not match
   * any pending client interest. That response is a terminal attempt result, not input for the
   * normal server {@code Hello} handler.
   */
  void onClientError(
      OpcTcpServerReverseConnectAttempt attempt, ChannelHandlerContext ctx, ErrorMessage error) {

    var statusCode = error.getError();
    String reason = error.getReason();
    String message =
        reason != null && !reason.isBlank()
            ? "client rejected reverse connection: " + reason
            : "client rejected reverse connection";

    var exception = new UaException(statusCode, message);

    terminateAndClose(
        attempt,
        OpcTcpServerReverseConnectAttemptState.CLIENT_ERROR,
        statusCode,
        exception,
        message,
        ctx.channel(),
        false);
  }

  /**
   * Fail an attempt when the first post-{@code ReverseHello} message is malformed or unexpected.
   *
   * <p>The reverse response handler owns only the narrow pre-{@code Hello} grammar: final-chunk
   * {@code HEL/F} for handoff or {@code ERR/F} for rejection. Any other message type, chunk type,
   * or invalid frame length is surfaced as an attempt failure and the channel is closed.
   */
  void onFirstMessageInvalid(
      OpcTcpServerReverseConnectAttempt attempt, ChannelHandlerContext ctx, Throwable cause) {

    StatusCode statusCode =
        UaException.extractStatusCode(cause)
            .orElse(new StatusCode(StatusCodes.Bad_TcpMessageTypeInvalid));
    String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();

    failAndClose(attempt, statusCode, cause, message, ctx.channel());
  }

  /**
   * Cancel a caller-owned attempt before it reaches handoff.
   *
   * <p>The attempt state is marked terminal before closing its channel so inline Netty callbacks on
   * the event loop cannot report a cancelled attempt as a generic connect failure. Before handoff,
   * the returned future is a caller-owned copy of {@link
   * OpcTcpServerReverseConnectAttempt#closeFuture()}.
   */
  CompletableFuture<Void> cancelAsync(OpcTcpServerReverseConnectAttempt attempt) {
    var statusCode = new StatusCode(StatusCodes.Bad_RequestCancelledByClient);
    var exception = new CancellationException("reverse-connect attempt cancelled");
    String message = "reverse-connect attempt cancelled";

    return terminateAndClose(
        attempt,
        OpcTcpServerReverseConnectAttemptState.CANCELLED,
        statusCode,
        exception,
        message,
        null,
        false);
  }

  /**
   * Close a caller-owned attempt before it reaches handoff.
   *
   * <p>Before handoff, this transitions the attempt to {@code CLOSED}, closes any opened channel
   * (forcing closure past the pipeline on refusal or timeout), and returns a caller-owned copy of
   * {@link OpcTcpServerReverseConnectAttempt#closeFuture()}. After handoff, it returns an
   * already-completed future without closing the handed-off channel.
   */
  CompletableFuture<Void> closeAsync(OpcTcpServerReverseConnectAttempt attempt) {
    var statusCode = new StatusCode(StatusCodes.Bad_Shutdown);
    String message = "reverse-connect attempt closed";

    return terminateAndClose(
        attempt,
        OpcTcpServerReverseConnectAttemptState.CLOSED,
        statusCode,
        new UaException(statusCode, message),
        message,
        null,
        false);
  }

  /**
   * Mark the connector closed and snapshot all attempts whose sockets have not yet closed.
   *
   * <p>Callers follow this with {@link #closeAttempts(List)} outside any transport lock.
   */
  List<OpcTcpServerReverseConnectAttempt> markClosedAndSnapshotAttempts() {
    synchronized (lock) {
      closed = true;
      return List.copyOf(attempts);
    }
  }

  /**
   * Initiate closure for every snapshotted attempt (including handed-off channels) before running
   * terminal observers, so an off-loop {@code CLOSED} observer calling {@code unbind()} or {@code
   * bind()} does not deadlock waiting for a close that has not yet been submitted to Netty.
   */
  void closeAttempts(List<OpcTcpServerReverseConnectAttempt> attemptsToClose) {
    var statusCode = new StatusCode(StatusCodes.Bad_Shutdown);
    String message = "reverse connector closed";

    List<OpcTcpServerReverseConnectAttempt> wonTerminals = new ArrayList<>();
    List<Throwable> exceptions = new ArrayList<>();

    try {
      for (OpcTcpServerReverseConnectAttempt attempt : attemptsToClose) {
        var exception = new UaException(statusCode, message);
        boolean wonTerminal =
            attempt.state() != OpcTcpServerReverseConnectAttemptState.HANDOFF
                && attempt.startTerminal(OpcTcpServerReverseConnectAttemptState.CLOSED);
        if (wonTerminal) {
          wonTerminals.add(attempt);
          exceptions.add(exception);
        }
        initiateAttemptClose(attempt, null);
      }
    } finally {
      for (int i = 0; i < wonTerminals.size(); i++) {
        wonTerminals
            .get(i)
            .publishTerminal(
                OpcTcpServerReverseConnectAttemptState.CLOSED,
                statusCode,
                exceptions.get(i),
                message);
      }
    }
  }

  /**
   * Close the connector and every reverse-connect channel it still owns.
   *
   * <p>After this method starts, no new attempts can be created. Attempts that have not reached a
   * terminal state are completed as closed, and channels that have reached handoff are still closed
   * because they were opened by this connector. The method is idempotent.
   */
  @Override
  public void close() {
    closeAttempts(markClosedAndSnapshotAttempts());
  }

  /**
   * Emit one attempt state transition to the attempt observer.
   *
   * <p>The observer is invoked synchronously and exceptions are contained so that observability
   * code cannot disrupt the transport state machine. Because transitions may be emitted from Netty
   * event loops, observers should record or enqueue work rather than perform blocking operations.
   */
  void emitStateTransition(
      OpcTcpServerReverseConnectAttempt attempt,
      OpcTcpServerReverseConnectAttemptState state,
      @Nullable StatusCode statusCode,
      @Nullable Throwable exception,
      @Nullable String message) {

    var event =
        new OpcTcpServerReverseConnectAttemptEvent(
            attempt.id(), state, Instant.now(), statusCode, exception, message);

    try {
      attempt.parameters().observer().onStateTransition(event);
    } catch (Throwable t) {
      logger.warn("Reverse-connect attempt observer failed.", t);
    }
  }

  /**
   * Write {@code ReverseHello(serverUri, endpointUrl)} after TCP connection succeeds.
   *
   * <p>This is the only message the server sends before the normal UASC server handshake begins.
   * Handler installation is intentionally delayed until the write future succeeds so that an early
   * client {@code Hello} cannot be processed before the server's {@code ReverseHello} has been
   * flushed.
   */
  private void writeReverseHello(OpcTcpServerReverseConnectAttempt attempt, Channel channel) {
    if (isClosed() || attempt.isComplete()) {
      closeAttempt(
          attempt, new StatusCode(StatusCodes.Bad_Shutdown), "reverse connector closed", channel);
      return;
    }

    ByteBuf messageBuffer;
    try {
      messageBuffer =
          TcpMessageEncoder.encode(
              new ReverseHelloMessage(
                  attempt.parameters().serverUri(), attempt.parameters().endpointUrl()));
    } catch (Throwable t) {
      failAndClose(
          attempt,
          UaException.extractStatusCode(t).orElse(new StatusCode(StatusCodes.Bad_TcpInternalError)),
          t,
          "failed to encode ReverseHello",
          channel);
      return;
    }

    channel
        .writeAndFlush(messageBuffer)
        .addListener(
            (ChannelFutureListener)
                future -> {
                  if (!future.isSuccess()) {
                    failAndClose(
                        attempt,
                        new StatusCode(StatusCodes.Bad_ConnectionClosed),
                        future.cause(),
                        "failed to write ReverseHello",
                        channel);
                    return;
                  }

                  attempt.transition(
                      OpcTcpServerReverseConnectAttemptState.REVERSE_HELLO_SENT,
                      "ReverseHello sent");

                  installServerHelloPath(attempt, channel);
                });
  }

  /**
   * Install the pre-{@code Hello} response guard and the reusable server {@code Hello} pipeline.
   *
   * <p>The response guard recognizes client {@code ERR/F} as a reverse-connect rejection and
   * forwards {@code HEL/F} into the normal server handler. {@link
   * OpcTcpServerChannelInitializer#initializeReverseChannel(Channel, OpcTcpServerTransportConfig,
   * org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext)} installs the same
   * {@code UascServerHelloHandler} path used by passive listener channels, minus passive-listener
   * rate limiting and the passive {@code Hello} deadline.
   */
  private void installServerHelloPath(OpcTcpServerReverseConnectAttempt attempt, Channel channel) {

    if (isClosed() || attempt.isComplete()) {
      closeAttempt(
          attempt, new StatusCode(StatusCodes.Bad_Shutdown), "reverse connector closed", channel);
      return;
    }

    try {
      channel.pipeline().addLast(new SecureChannelOpenedHandler(attempt));
      channel.pipeline().addLast(new OpcTcpServerReverseConnectResponseHandler(this, attempt));
      OpcTcpServerChannelInitializer.initializeReverseChannel(
          channel, config, attempt.parameters().applicationContext());
    } catch (Throwable t) {
      StatusCode statusCode =
          UaException.extractStatusCode(t).orElse(new StatusCode(StatusCodes.Bad_TcpInternalError));
      failAndClose(attempt, statusCode, t, "failed to initialize reverse server pipeline", channel);
      return;
    }

    attempt.transition(
        OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED,
        "server Hello handler installed");
  }

  /**
   * Convert an outbound TCP connect failure into a terminal attempt failure.
   *
   * <p>If the connector was closed while the connect was in flight, the failure is reported as
   * connector closure instead of a network error. This distinction keeps later scheduling and
   * observability code from retrying shutdown-induced failures as if the client listener rejected
   * the connection.
   */
  private void onConnectFailed(
      OpcTcpServerReverseConnectAttempt attempt, @Nullable Throwable cause) {

    if (attempt.isComplete()) {
      return;
    }

    if (isClosed()) {
      closeAttempt(
          attempt, new StatusCode(StatusCodes.Bad_Shutdown), "reverse connector closed", null);
      return;
    }

    StatusCode statusCode = connectFailureStatusCode(cause);
    Throwable exception =
        cause != null
            ? new UaException(statusCode.value(), "reverse-connect TCP connect failed", cause)
            : new UaException(statusCode, "reverse-connect TCP connect failed");

    attempt.fail(
        OpcTcpServerReverseConnectAttemptState.FAILED,
        exception,
        statusCode,
        exception.getMessage());
  }

  /**
   * Observe channel closure before handoff and convert it into a terminal attempt state.
   *
   * <p>After handoff or other terminal states, channel closure is ordinary channel cleanup; before
   * handoff it means the reverse listener disappeared or closed the socket without producing a
   * usable {@code Hello} or {@code ErrorMessage}.
   */
  private void onChannelClosed(OpcTcpServerReverseConnectAttempt attempt, Channel channel) {

    if (!attempt.isComplete()) {
      failClosedBeforeHello(attempt);
    } else if (attempt.state() == OpcTcpServerReverseConnectAttemptState.HANDOFF
        && !attempt.isSecureChannelDone()) {
      failPendingSecureChannel(attempt, channel);
    }
  }

  private void failPendingSecureChannel(
      OpcTcpServerReverseConnectAttempt attempt, Channel channel) {
    boolean timedOut = Boolean.TRUE.equals(channel.attr(OPEN_SECURE_CHANNEL_TIMED_OUT_KEY).get());
    StatusCode statusCode =
        timedOut
            ? new StatusCode(StatusCodes.Bad_Timeout)
            : new StatusCode(StatusCodes.Bad_ConnectionClosed);
    String message =
        timedOut
            ? "reverse-connect channel timed out waiting for OpenSecureChannel"
            : "reverse-connect channel closed before SecureChannel was established";
    attempt.failSecureChannel(new UaException(statusCode, message));
  }

  /**
   * Complete an attempt as closed and release any connect/channel resources it owns.
   *
   * <p>The attempt state is marked terminal before closing its channel so inline Netty callbacks on
   * the event loop cannot report a later non-terminal or failed state.
   */
  private void closeAttempt(
      OpcTcpServerReverseConnectAttempt attempt,
      StatusCode statusCode,
      String message,
      @Nullable Channel explicitChannel) {

    terminateAndClose(
        attempt,
        OpcTcpServerReverseConnectAttemptState.CLOSED,
        statusCode,
        new UaException(statusCode, message),
        message,
        explicitChannel,
        false);
  }

  /**
   * Complete an attempt as failed without closing the channel.
   *
   * <p>This helper is used when the channel has already closed before the attempt reached handoff.
   */
  private void failClosedBeforeHello(OpcTcpServerReverseConnectAttempt attempt) {
    var statusCode = new StatusCode(StatusCodes.Bad_ConnectionClosed);
    String message = "reverse-connect channel closed before Hello";

    var exception = new UaException(statusCode, message);

    attempt.fail(OpcTcpServerReverseConnectAttemptState.FAILED, exception, statusCode, message);
  }

  /**
   * Complete an attempt as failed and close its channel.
   *
   * <p>This helper is used for protocol, encoding, and write failures that occur after a channel
   * has already been assigned to the attempt.
   */
  private void failAndClose(
      OpcTcpServerReverseConnectAttempt attempt,
      StatusCode statusCode,
      Throwable cause,
      String message,
      Channel channel) {

    var exception = new UaException(statusCode.value(), message, cause);

    terminateAndClose(
        attempt,
        OpcTcpServerReverseConnectAttemptState.FAILED,
        statusCode,
        exception,
        message,
        channel,
        false);
  }

  private CompletableFuture<Void> terminateAndClose(
      OpcTcpServerReverseConnectAttempt attempt,
      OpcTcpServerReverseConnectAttemptState terminalState,
      StatusCode statusCode,
      Throwable exception,
      String message,
      @Nullable Channel explicitChannel,
      boolean closeAfterHandoff) {

    if (!closeAfterHandoff && attempt.state() == OpcTcpServerReverseConnectAttemptState.HANDOFF) {
      return CompletableFuture.completedFuture(null);
    }

    boolean wonTerminal =
        attempt.state() != OpcTcpServerReverseConnectAttemptState.HANDOFF
            && attempt.startTerminal(terminalState);

    if (!closeAfterHandoff && attempt.state() == OpcTcpServerReverseConnectAttemptState.HANDOFF) {
      return CompletableFuture.completedFuture(null);
    }

    try {
      initiateAttemptClose(attempt, explicitChannel);
    } finally {
      if (wonTerminal) {
        attempt.publishTerminal(terminalState, statusCode, exception, message);
      }
    }

    return attempt.closeFuture();
  }

  private void initiateAttemptClose(
      OpcTcpServerReverseConnectAttempt attempt, @Nullable Channel explicitChannel) {

    if (attempt.markCloseRequested()) {
      // bootstrap.connect() has not returned yet; connect() will close the channel once Netty
      // returns the ConnectFuture.
      return;
    }

    ChannelFuture connectFuture = attempt.connectFuture();
    Channel channelToClose = explicitChannel != null ? explicitChannel : attempt.channel();
    if (channelToClose == null && connectFuture != null) {
      channelToClose = connectFuture.channel();
    }

    closeAttemptChannel(attempt, channelToClose, connectFuture);
  }

  private void closeAttemptChannel(
      OpcTcpServerReverseConnectAttempt attempt,
      @Nullable Channel channel,
      @Nullable ChannelFuture connectFuture) {

    if (channel != null) {
      ServerChannelClose.closeOrForce(channel)
          .whenComplete(
              (ignored, error) -> {
                if (attempt.state() == OpcTcpServerReverseConnectAttemptState.HANDOFF
                    && !attempt.isSecureChannelDone()) {
                  failPendingSecureChannel(attempt, channel);
                }
                attempt.markClosed();
              });
      // Only cancel connectFuture directly when no channel was ever registered; Netty's Bootstrap
      // attaches ChannelFutureListener.CLOSE_ON_FAILURE to connectFuture in doResolveAndConnect0,
      // so cancelling connectFuture for a registered channel issues an extra channel.close().
      if (connectFuture != null && !channel.isRegistered() && !channel.isOpen()) {
        connectFuture.cancel(false);
      }
    } else if (connectFuture != null) {
      connectFuture.cancel(false);
      if (connectFuture.isDone() && connectFuture.channel() == null) {
        attempt.markClosed();
      }
    } else {
      attempt.markClosed();
    }
  }

  boolean isInEventLoop() {
    for (EventExecutor executor : config.getEventLoop()) {
      if (executor.inEventLoop()) {
        return true;
      }
    }
    return false;
  }

  private boolean isClosed() {
    synchronized (lock) {
      return closed;
    }
  }

  private void removeAttempt(OpcTcpServerReverseConnectAttempt attempt) {
    synchronized (lock) {
      attempts.remove(attempt);
    }
  }

  private static final class AttemptChannelLifecycle {
    boolean channelRegistered = false;
    boolean channelClosed = false;
    boolean closeNotified = false;
  }

  private static StatusCode connectFailureStatusCode(@Nullable Throwable cause) {
    if (cause instanceof ConnectTimeoutException) {
      return new StatusCode(StatusCodes.Bad_Timeout);
    } else if (cause instanceof ConnectException
        || cause instanceof UnknownHostException
        || cause instanceof NoRouteToHostException) {
      return new StatusCode(StatusCodes.Bad_ConnectionRejected);
    } else {
      return new StatusCode(StatusCodes.Bad_ConnectionClosed);
    }
  }

  static final class ConnectorClosedException extends IllegalStateException {
    ConnectorClosedException() {
      super("OpcTcpServerReverseConnector is closed");
    }
  }

  private static final class SecureChannelOpenedHandler extends ChannelInboundHandlerAdapter {

    private final OpcTcpServerReverseConnectAttempt attempt;

    private SecureChannelOpenedHandler(OpcTcpServerReverseConnectAttempt attempt) {
      this.attempt = attempt;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
      if (evt instanceof SecureChannelOpenedEvent) {
        ctx.pipeline().remove(this);
        attempt.markSecureChannelEstablished(ctx.channel());
      }

      super.userEventTriggered(ctx, evt);
    }
  }
}
