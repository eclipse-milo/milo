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

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import io.netty.channel.Channel;
import io.netty.util.Timeout;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.structured.CloseSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.AbstractUascClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.CurrentChannelProvider;
import org.eclipse.milo.opcua.stack.transport.client.SecureChannelHandshakeException;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientChannelInitializer;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascClientMessageHandler;
import org.jspecify.annotations.Nullable;

/**
 * UA-TCP client transport over channels that Servers open to this client with Reverse Connect.
 *
 * <p>A {@link ReverseConnectManager} owns the listener sockets, decodes {@code ReverseHello}, and
 * hands over claimed channels. This transport installs the normal client UASC pipeline on a claimed
 * channel and completes {@link #connect(ClientApplicationContext)} once the SecureChannel is open,
 * so the Session FSM uses it like any other {@link
 * org.eclipse.milo.opcua.stack.transport.client.OpcClientTransport}. Channel-state notifications
 * are exposed through {@link ChannelStateObservable}, and keep-alive failure recovery can close the
 * active channel through {@link CurrentChannelProvider}.
 *
 * <h2>Two modes</h2>
 *
 * <p>Made with a manager and a selector, the transport registers the selector when it is connected,
 * and is reusable for its lifetime. If a claimed channel fails before its SecureChannel opens, or
 * an open channel later closes while the transport is connected, it registers a fresh selector and
 * waits for the next matching channel. It reports the lost channel to its listeners only once that
 * selector has been matched against the manager's pending candidates, so a listener that then looks
 * at them no longer finds one this transport claimed.
 *
 * <p>Made from one pre-claimed {@link ReverseConnectConnection}, the transport is one-shot: its
 * first {@link #connect(ClientApplicationContext)} consumes the connection, and once that channel
 * fails or closes, the transport cannot connect again. Reconnecting needs a new claimed connection
 * and a new client.
 *
 * <h2>SecureChannel</h2>
 *
 * <p>Like the outbound {@link
 * org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport}, this transport reports
 * the thumbprint and certificates of its open SecureChannel, which enhanced security policies sign
 * over in CreateSession and ActivateSession. It builds a channel-bound request only for a channel
 * that is open at that moment, and fails it if that channel is lost while the request is built. On
 * {@link #disconnect()} it closes an open SecureChannel with CloseSecureChannel before the socket.
 *
 * <h2>Threads</h2>
 *
 * <p>No method of this transport blocks, and none waits for another thread. Netty's event loops
 * only report a handshake's outcome and a channel's close; the transport acts on them from its
 * executor.
 *
 * <ul>
 *   <li>The future from {@link #connect(ClientApplicationContext)} completes on the transport's
 *       executor when a claimed channel's SecureChannel opens or fails to. It fails on the thread
 *       calling {@link #disconnect()} when that ends the wait, and on the thread that delivers the
 *       manager's outcome when the manager cannot hand over a channel.
 *   <li>The future from {@link #disconnect()} completes on the transport's executor once the
 *       channel has closed, or at once if there was none.
 *   <li>A channel-bound request whose wait for a channel times out fails on the JDK's own delay
 *       thread.
 *   <li>Transition listeners are called from the transport's executor.
 *   <li>The selector runs on the thread that registers it, as well as on the manager's callback
 *       executor: the thread calling {@link #connect(ClientApplicationContext)}, or the transport's
 *       executor when it waits again.
 * </ul>
 *
 * <p>An executor that runs tasks on the submitting thread, or refuses them, leaves that work on the
 * thread that submitted it, which can be an event loop.
 *
 * <p>Transition listeners receive {@code true} once a claimed channel's SecureChannel is open, and
 * {@code false} when that channel later closes or the transport is disconnected. A claimed channel
 * that fails before its SecureChannel opens is reported to {@link
 * ChannelStateObservable.TransitionListener#onConnectFailure(Throwable)} instead. Listeners hear
 * transitions one at a time, in the order the transport's state changed, even when a listener, or a
 * continuation of a future this transport returned, calls back into the transport.
 */
public final class ReverseTcpClientTransport extends AbstractUascClientTransport
    implements ChannelStateObservable, CurrentChannelProvider {

  /** How long a disconnect waits for a channel to close before closing the socket itself. */
  private static final long CLOSE_TIMEOUT_SECONDS = 5;

  /*
   * Threading model:
   *
   * An attempt is one try at getting a channel, from a connect() or from the transport waiting
   * again, until it connects, fails or is ended. Its future is the one that connect() callers and
   * waiting requests join. connect() takes the attempt it starts or joins once, under the lock, and
   * returns that attempt's outcome, whatever its callbacks start meanwhile.
   *
   * state says what the transport is doing, belongs to one attempt, and holds what it owns: the
   * registration it waits on, or the channel it handshakes on or serves. Each state is immutable.
   * lock guards every change of state, and of the other fields below it; it is never held while
   * user code runs, a future completes, or the manager or Netty is called. state is volatile, so
   * the getters read it without the lock.
   *
   * Every event (a claim, a handshake's outcome, a channel's close, connect(), disconnect()) acts
   * only if the state is still the one the event is about, compared by identity. An event that
   * arrives late changes nothing. So each state is left once, by one event, and an attempt's future
   * has one outcome: the transition that ends the attempt completes it, after unlocking.
   *
   * disconnect() owns the channel of the state it leaves, and closes it. Every other transition
   * out of a handshaking or connected state is caused by that channel failing or closing.
   *
   * A waiting attempt's selector may claim only while the transport is still waiting on that
   * attempt: the right is checked before the selector runs and again after it returns, so an
   * attempt that ends, even before it registers or while its selector decides, claims nothing.
   *
   * A connected channel that has closed is lost. Its close listener records the loss from the
   * executor. A channel-bound request or a connect() that finds the channel inactive first records
   * it then and there. A channel-bound request is built only for a channel it has just found
   * serving, and fails if the channel stops serving while it is built.
   *
   * Netty notifies close listeners on the channel's event loop, and cannot once that loop has shut
   * down; a close that completed then is acted on where it is observed instead.
   *
   * Each transition queues its connected or disconnected notice under the lock. One thread at a
   * time delivers them from the executor, in the order they were queued. A lost channel's notice is
   * held, along with every notice after it, until the next attempt has registered, so listeners
   * hear of the loss only once its replacement had its chance to claim a pending candidate.
   */
  private final ReentrantLock lock = new ReentrantLock();

  private final @Nullable ReverseConnectManager manager;
  private final @Nullable ReverseConnectSelector selector;
  private final @Nullable ReverseConnectConnection directConnection;
  private final OpcTcpClientTransportConfig config;
  private final List<ChannelStateObservable.TransitionListener> transitionListeners =
      new CopyOnWriteArrayList<>();

  // Requests sent before the first connect() wait for the channel its attempt opens.
  private volatile State state = new Idle(Attempt.start());
  private volatile @Nullable ClientSecureChannel lastSecureChannel;
  private @Nullable ClientApplicationContext applicationContext;

  private final Deque<Notice> notices = new ArrayDeque<>();
  private boolean delivering = false;

  /**
   * Create a reverse TCP client transport that uses a shared manager for channel acquisition.
   *
   * <p>The constructor does not start the manager or reserve a channel. The selector is registered
   * when {@link #connect(ClientApplicationContext)} is called, keeping each connection attempt
   * one-shot and tied to the Session FSM lifecycle.
   *
   * @param config the TCP client transport configuration used after a channel is claimed.
   * @param manager the reverse-connect manager that owns listener sockets and candidate matching.
   * @param selector the selector used to claim a matching reverse connection.
   */
  public ReverseTcpClientTransport(
      OpcTcpClientTransportConfig config,
      ReverseConnectManager manager,
      ReverseConnectSelector selector) {

    super(config);

    this.config = requireNonNull(config, "config");
    this.manager = requireNonNull(manager, "manager");
    this.selector = requireNonNull(selector, "selector");
    this.directConnection = null;
  }

  /**
   * Create a reverse TCP client transport from one pre-claimed reverse-connect connection.
   *
   * <p>Direct mode is one-shot. The transport consumes the supplied connection on the first {@link
   * #connect(ClientApplicationContext)} call, does not register selectors with a manager, and does
   * not rearm after handshake failure or later channel close. Reconnect requires a new claimed
   * connection and client instance.
   *
   * @param config the TCP client transport configuration used after the channel is claimed.
   * @param connection the pre-claimed reverse-connect connection.
   */
  public ReverseTcpClientTransport(
      OpcTcpClientTransportConfig config, ReverseConnectConnection connection) {

    super(config);

    this.config = requireNonNull(config, "config");
    this.manager = null;
    this.selector = null;
    this.directConnection = requireNonNull(connection, "connection");
  }

  @Override
  public OpcTcpClientTransportConfig getConfig() {
    return config;
  }

  /**
   * Wait for a claimed reverse channel, and open a SecureChannel on it.
   *
   * <p>With a manager, this registers the selector, unless the transport is already waiting for a
   * channel, in which case it joins that wait. If a claimed channel fails before its SecureChannel
   * opens, the returned future fails, and the transport registers a fresh selector, so a Session
   * open that sends its requests anyway keeps waiting for the next matching channel. If the manager
   * cannot hand over a channel, for example because it has stopped, the future fails and the
   * transport waits for nothing until it is connected again.
   *
   * <p>Made from a pre-claimed connection, the first call consumes it. Once that channel has failed
   * or closed, or the transport has been disconnected, the returned future fails.
   *
   * @param applicationContext the client application context used for endpoint and security
   *     configuration.
   * @return a future for the outcome of the attempt this call started or joined.
   */
  @Override
  public CompletableFuture<Unit> connect(ClientApplicationContext applicationContext) {
    requireNonNull(applicationContext, "applicationContext");

    Attempt attempt;
    Loss loss = null;
    Waiting waiting = null;
    Handshaking handshaking = null;

    lock.lock();
    try {
      this.applicationContext = applicationContext;

      if (state instanceof Connected connected && !connected.channel().isActive()) {
        // The channel has closed, and the transport is yet to act on it; this connect() does.
        loss = loseLocked(connected);
      }

      if (state instanceof Idle idle) {
        ReverseConnectConnection connection = directConnection;

        if (connection != null) {
          // Only a direct transport that has not consumed its connection yet is idle.
          handshaking =
              new Handshaking(idle.attempt(), connection.channel(), new CompletableFuture<>());
          state = handshaking;
        } else {
          Attempt next = idle.attempt().isPending() ? idle.attempt() : Attempt.start();
          waiting = new Waiting(next, null);
          state = waiting;
        }
      }

      // Taken once: whatever the calls below start, this call answers for this attempt.
      attempt = state.attempt();
    } finally {
      lock.unlock();
    }

    if (loss != null) {
      afterLoss(loss);
    }
    if (waiting != null) {
      register(waiting);
    }
    if (handshaking != null) {
      startHandshake(handshaking, requireNonNull(directConnection).endpointUrl());
    }

    return attempt.ready().thenApply(channel -> Unit.VALUE);
  }

  /**
   * Stop waiting for a channel, and close the current one.
   *
   * <p>An open SecureChannel is closed with CloseSecureChannel before its socket, and a socket
   * still open 5 seconds later is closed regardless. A channel whose SecureChannel is still opening
   * is closed at once. A selector still registered is removed, and requests waiting for a channel
   * fail. After this call, requests fail at once until the transport is connected again.
   * Disconnecting does not shut down the shared {@link ReverseConnectManager}, which may serve
   * other clients.
   *
   * @return a future that completes once the current channel, if there was one, has closed.
   *     Cancelling it does not stop the channel from closing.
   */
  @Override
  public CompletableFuture<Unit> disconnect() {
    State previous;

    lock.lock();
    try {
      previous = state;

      if (directConnection == null) {
        state =
            new Idle(
                Attempt.failed(
                    new UaException(StatusCodes.Bad_ConnectionClosed, "transport disconnected")));
      } else if (!(previous instanceof Closed)) {
        state =
            new Closed(
                Attempt.failed(
                    new UaException(
                        StatusCodes.Bad_ConnectionClosed,
                        "reverse-connect direct connection has been disconnected")));
      }

      lastSecureChannel = null;

      if (previous instanceof Connected) {
        notices.add(new Notice(false, false));
      }
    } finally {
      lock.unlock();
    }

    execute(this::deliverNotices);

    previous
        .attempt()
        .ready()
        .completeExceptionally(new UaException(StatusCodes.Bad_SessionClosed));

    if (previous instanceof Waiting waiting && waiting.registration() != null) {
      waiting.registration().close();
    } else if (previous instanceof Handshaking handshaking) {
      return closeChannel(handshaking.channel(), () -> closeWhileHandshaking(handshaking));
    } else if (previous instanceof Connected connected) {
      return closeChannel(connected.channel(), () -> sendCloseSecureChannel(connected.channel()));
    } else if (previous instanceof Idle && directConnection != null) {
      Channel unused = directConnection.channel();
      return closeChannel(unused, unused::close);
    }

    return CompletableFuture.completedFuture(Unit.VALUE);
  }

  /**
   * {@inheritDoc}
   *
   * <p>This is the thumbprint of the most recently opened SecureChannel, until {@link
   * #disconnect()}.
   */
  @Override
  public ByteString getChannelThumbprint() {
    ClientSecureChannel secureChannel = lastSecureChannel;

    return secureChannel != null ? secureChannel.getChannelThumbprint() : ByteString.NULL_VALUE;
  }

  /**
   * Get the most recently opened SecureChannel, including its immutable certificate bindings.
   *
   * @return the SecureChannel, or empty before the first one opens and after {@link #disconnect()}.
   */
  public Optional<ClientSecureChannel> getSecureChannel() {
    return Optional.ofNullable(lastSecureChannel);
  }

  /**
   * {@inheritDoc}
   *
   * <p>The request is built only for a channel whose SecureChannel is open at that moment, so a
   * channel-bound signature covers that channel. A channel that closes before the request can be
   * built is skipped, and the request waits for the next one, within the same deadline. If the
   * channel is lost or replaced while the request is built, the request fails with {@code
   * Bad_SecureChannelClosed} instead of being sent.
   */
  @Override
  public CompletableFuture<UaResponseMessageType> sendRequestMessage(
      Callable<UaRequestMessageType> requestSupplier, long channelTimeoutMillis) {

    CompletableFuture<Channel> acquired = new CompletableFuture<>();
    if (channelTimeoutMillis > 0) {
      // One deadline for finding a channel, however many channels the request waits through.
      acquired.orTimeout(channelTimeoutMillis, TimeUnit.MILLISECONDS);
    }

    // Attached before the channel is acquired, so the request is built right as it is found.
    CompletableFuture<UaResponseMessageType> response =
        acquired
            .exceptionallyCompose(
                error ->
                    CompletableFuture.failedFuture(
                        error instanceof TimeoutException
                            ? new UaException(
                                StatusCodes.Bad_Timeout, "timed out waiting for channel")
                            : error))
            .thenCompose(
                channel -> {
                  UaRequestMessageType request;
                  try {
                    request = requestSupplier.call();
                  } catch (Exception e) {
                    return CompletableFuture.failedFuture(e);
                  }

                  // The supplier read the transport's current SecureChannel, which may have
                  // changed.
                  if (!isServing(channel)) {
                    return CompletableFuture.failedFuture(
                        new UaException(
                            StatusCodes.Bad_SecureChannelClosed,
                            "the channel was lost while the request was built"));
                  }

                  return sendRequestMessage(request, channel);
                });

    acquire(acquired);

    return response;
  }

  // AbstractUascClientTransport only observes this future; nothing outside the transport sees it.
  // A plain request on a channel that has just closed fails with it, as on the outbound transport,
  // instead of waiting for the next one: a CloseSession for the lost channel's Session must not
  // wait for a channel that may never come.
  @Override
  protected CompletableFuture<Channel> getChannel() {
    return state.attempt().ready();
  }

  @Override
  protected @Nullable Channel getChannelOrNull() {
    return state instanceof Connected connected && connected.channel().isActive()
        ? connected.channel()
        : null;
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
   * <p>This transport reports:
   *
   * <ul>
   *   <li>{@link ChannelState#DISCONNECTED} before the first {@link
   *       #connect(ClientApplicationContext)}, and from the moment {@link #disconnect()} is called.
   *       This transport has no {@link ChannelState#DISCONNECTING} state. It is also disconnected
   *       when it waits for no further channel: once the manager could not hand it one, until it is
   *       connected again, and, for a transport made from one pre-claimed connection, once that
   *       connection has closed or failed, since it cannot connect again.
   *   <li>{@link ChannelState#CONNECTING} while it waits for the Server to connect to it and for
   *       the SecureChannel handshake to complete. That includes waiting again, on its own, after a
   *       claimed channel closed or failed its handshake: this transport has no {@link
   *       ChannelState#RECONNECTING} state.
   *   <li>{@link ChannelState#CONNECTED} once a claimed channel completed its SecureChannel
   *       handshake.
   * </ul>
   */
  @Override
  public ChannelState getChannelState() {
    State current = state;

    if (current instanceof Waiting || current instanceof Handshaking) {
      return ChannelState.CONNECTING;
    } else if (current instanceof Connected) {
      return ChannelState.CONNECTED;
    } else {
      return ChannelState.DISCONNECTED;
    }
  }

  @Override
  public @Nullable Channel getCurrentChannel() {
    State current = state;

    if (current instanceof Handshaking handshaking) {
      return handshaking.channel();
    } else if (current instanceof Connected connected) {
      return connected.channel();
    } else {
      return null;
    }
  }

  /**
   * Complete {@code target} with a channel that is serving at the moment it completes, waiting
   * through channels that close before they can be used. A channel-bound request is built on this
   * completion, so its supplier never runs for a channel already known to be closed.
   */
  private void acquire(CompletableFuture<Channel> target) {
    State current = state;

    if (current instanceof Connected connected && !connected.channel().isActive()) {
      channelLost(connected);
      current = state;
    }

    current
        .attempt()
        .ready()
        .whenComplete(
            (channel, failure) -> {
              if (target.isDone()) {
                return;
              }

              if (failure != null) {
                target.completeExceptionally(failure);
              } else if (isServing(channel)) {
                target.complete(channel);
              } else {
                acquire(target);
              }
            });
  }

  private boolean isServing(Channel channel) {
    return state instanceof Connected connected
        && connected.channel() == channel
        && channel.isActive();
  }

  // region Waiting for a claim

  /**
   * Register the selector for {@code waiting}, outside the lock: the manager matches it against the
   * pending candidates on this thread before it returns.
   */
  private void register(Waiting waiting) {
    ReverseConnectManager manager = requireNonNull(this.manager, "manager");
    ReverseConnectSelector selector = requireNonNull(this.selector, "selector");
    Attempt attempt = waiting.attempt();

    // A callback, such as a connect-failure listener, may have ended the attempt already.
    if (!isWaitingOn(attempt)) {
      return;
    }

    ReverseConnectRegistration registration;
    try {
      // The right to claim is the attempt's. It is checked again once the selector returns, since
      // the attempt can end while the selector decides.
      registration =
          manager.registerSelector(
              candidate ->
                  isWaitingOn(attempt) && selector.matches(candidate) && isWaitingOn(attempt));
    } catch (Throwable t) {
      registrationFailed(waiting, t);
      return;
    }

    boolean current;

    lock.lock();
    try {
      // Still the same wait: no disconnect(), and no newer attempt, while the selector registered.
      current = state == waiting;

      if (current) {
        state = new Waiting(attempt, registration);
      }
    } finally {
      lock.unlock();
    }

    // Attached even to a registration the transport has left, so a channel it claimed is closed.
    registration
        .connectionFuture()
        .whenComplete((connection, failure) -> onClaim(registration, connection, failure));

    if (!current) {
      registration.close();
    }
  }

  private boolean isWaitingOn(Attempt attempt) {
    return state instanceof Waiting waiting && waiting.attempt() == attempt;
  }

  /**
   * Act on a registration's outcome: on the manager's callback executor for a claim, or on the
   * thread that closed the registration or failed it.
   */
  private void onClaim(
      ReverseConnectRegistration registration,
      @Nullable ReverseConnectConnection connection,
      @Nullable Throwable failure) {

    Waiting waiting = null;
    Handshaking handshaking = null;
    Throwable cause = unwrap(failure);

    lock.lock();
    try {
      if (state instanceof Waiting current && current.registration() == registration) {
        waiting = current;

        if (connection != null) {
          handshaking =
              new Handshaking(current.attempt(), connection.channel(), new CompletableFuture<>());
          state = handshaking;
        } else {
          state = new Idle(Attempt.failed(cause));
        }
      }
    } finally {
      lock.unlock();
    }

    if (handshaking != null) {
      startHandshake(handshaking, requireNonNull(connection).endpointUrl());
    } else if (waiting != null) {
      waiting.attempt().ready().completeExceptionally(cause);
    } else if (connection != null) {
      // Claimed for an attempt that has since ended.
      connection.close();
    }
  }

  private void registrationFailed(Waiting waiting, Throwable failure) {
    boolean current;

    lock.lock();
    try {
      current = state == waiting;

      if (current) {
        state = new Idle(Attempt.failed(failure));
      }
    } finally {
      lock.unlock();
    }

    if (current) {
      waiting.attempt().ready().completeExceptionally(failure);
    }
  }

  // endregion

  // region Handshake

  private void startHandshake(Handshaking handshaking, @Nullable String endpointUrl) {
    Channel channel = handshaking.channel();
    CompletableFuture<ClientSecureChannel> handshake = handshaking.handshake();

    if (endpointUrl == null || endpointUrl.isBlank()) {
      handshakeFailed(
          handshaking,
          new UaException(
              StatusCodes.Bad_TcpEndpointUrlInvalid, "ReverseHello endpointUrl is null or blank"));
      return;
    }

    ClientApplicationContext application;

    lock.lock();
    try {
      // connect() records it before any claim can arrive.
      application = requireNonNull(applicationContext, "applicationContext");
    } finally {
      lock.unlock();
    }

    // Fail the handshake if the channel closes before or while the initializer installs the
    // pipeline; until the acknowledge handler is added, nothing else would.
    onClosed(
        channel,
        () -> {
          if (!handshake.isDone()) {
            var failure =
                new UaException(
                    StatusCodes.Bad_ConnectionClosed,
                    "reverse-connect channel closed before handshake completed");
            // Netty completes closeFuture before firing channelInactive. If the OPN handler is
            // installed, preserve its phase marker here before it can report the closure.
            handshake.completeExceptionally(
                channel.pipeline().get(UascClientMessageHandler.class) != null
                    ? new SecureChannelHandshakeException(failure)
                    : failure);
          }
        });

    try {
      channel
          .eventLoop()
          .execute(
              () -> {
                try {
                  OpcTcpClientChannelInitializer.initializeConnectedChannel(
                      channel,
                      config,
                      application,
                      ReverseTcpClientTransport.this,
                      requestId::getAndIncrement,
                      handshake,
                      endpointUrl);

                  if (!channel.isActive() && !handshake.isDone()) {
                    handshake.completeExceptionally(
                        new UaException(
                            StatusCodes.Bad_ConnectionClosed,
                            "reverse-connect channel closed before initializer dispatch"));
                  }
                } catch (Throwable t) {
                  handshake.completeExceptionally(t);
                  channel.close();
                }
              });
    } catch (RejectedExecutionException e) {
      handshake.completeExceptionally(e);
    }

    // The handshake completes on the channel's event loop; act on it from the executor.
    handshake.whenComplete(
        (secureChannel, failure) ->
            execute(
                () -> {
                  if (secureChannel != null) {
                    handshakeCompleted(handshaking, secureChannel);
                  } else {
                    handshakeFailed(handshaking, unwrap(failure));
                  }
                }));
  }

  private void handshakeCompleted(Handshaking handshaking, ClientSecureChannel secureChannel) {
    Connected connected = new Connected(handshaking.attempt(), handshaking.channel());

    // Attached before the state is published, so no close can go unseen. It does nothing if this
    // handshake is stale.
    onClosed(connected.channel(), () -> execute(() -> channelLost(connected)));

    boolean current;

    lock.lock();
    try {
      current = state == handshaking;

      if (current) {
        state = connected;
        lastSecureChannel = secureChannel;
        notices.add(new Notice(true, false));
      }
    } finally {
      lock.unlock();
    }

    if (!current) {
      // disconnect() ended this handshake while it ran, and closes the channel.
      return;
    }

    connected.attempt().ready().complete(connected.channel());
    deliverNotices();

    // A channel that closed before its close listener could see it connected.
    if (!connected.channel().isActive()) {
      channelLost(connected);
    }
  }

  private void handshakeFailed(Handshaking handshaking, Throwable failure) {
    Waiting next = null;
    boolean current;

    lock.lock();
    try {
      current = state == handshaking;

      if (current) {
        if (directConnection == null) {
          next = new Waiting(Attempt.start(), null);
          state = next;
        } else {
          state = new Closed(Attempt.failed(failure));
        }
      }
    } finally {
      lock.unlock();
    }

    if (!current) {
      // disconnect() ended this handshake, and closes the channel.
      return;
    }

    handshaking.channel().close();
    handshaking.attempt().ready().completeExceptionally(failure);

    // Before the next attempt, so a listener can refresh the endpoint its handshake reads.
    notifyConnectFailure(failure);

    if (next != null) {
      register(next);
    }
  }

  // endregion

  // region Losing and closing a channel

  /**
   * Record that a connected channel is lost, if it is still the transport's, and then, on the
   * executor, wait again or report it.
   */
  private void channelLost(Connected connected) {
    Loss loss = null;

    lock.lock();
    try {
      if (state == connected) {
        loss = loseLocked(connected);
      }
    } finally {
      lock.unlock();
    }

    if (loss != null) {
      afterLoss(loss);
    }
  }

  /** Leave {@code connected} for the next attempt, or for the end of a direct transport. */
  private Loss loseLocked(Connected connected) {
    Waiting next = null;

    if (directConnection == null) {
      next = new Waiting(Attempt.start(), null);
      state = next;
    } else {
      state =
          new Closed(
              Attempt.failed(
                  new UaException(
                      StatusCodes.Bad_ConnectionClosed, "reverse-connect channel closed")));
    }

    // Held until the next attempt has registered; a direct transport has none.
    Notice notice = new Notice(false, next != null);
    notices.add(notice);

    return new Loss(next, notice);
  }

  private void afterLoss(Loss loss) {
    execute(
        () -> {
          try {
            if (loss.next() != null) {
              register(loss.next());
            }
          } finally {
            release(loss.notice());
          }
        });
  }

  /**
   * Close the channel {@code disconnect()} took from the state it left, by running {@code close},
   * and close the socket regardless if it is still open after 5 seconds. That deadline is cancelled
   * only by the channel's own close, never by a caller's future.
   */
  private CompletableFuture<Unit> closeChannel(Channel channel, Runnable close) {
    Timeout deadline =
        config
            .getWheelTimer()
            .newTimeout(t -> channel.close(), CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);

    var closed = new CompletableFuture<Unit>();
    onClosed(
        channel,
        () -> {
          deadline.cancel();
          execute(() -> closed.complete(Unit.VALUE));
        });

    close.run();

    return closed;
  }

  /**
   * Close a channel whose SecureChannel may have opened since the transport last looked. The choice
   * is made on the channel's event loop, where OpenSecureChannel completes: an open SecureChannel
   * gets CloseSecureChannel, and a handshake still running is ended at once.
   */
  private void closeWhileHandshaking(Handshaking handshaking) {
    Channel channel = handshaking.channel();

    try {
      channel
          .eventLoop()
          .execute(
              () -> {
                if (succeeded(handshaking.handshake())) {
                  sendCloseSecureChannel(channel);
                } else {
                  channel.close();
                }
              });
    } catch (RejectedExecutionException e) {
      channel.close();
    }
  }

  /** Ask the pipeline to send CloseSecureChannel, which closes the socket once it is written. */
  private static void sendCloseSecureChannel(Channel channel) {
    var requestHeader =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(0), null);

    channel.pipeline().fireUserEventTriggered(new CloseSecureChannelRequest(requestHeader));
  }

  /**
   * Run {@code action} once {@code channel} has closed.
   *
   * <p>Netty notifies close listeners on the channel's event loop, and drops the notice once that
   * loop has shut down. A close that has completed by then is acted on here instead, on the calling
   * thread.
   */
  private static void onClosed(Channel channel, Runnable action) {
    AtomicBoolean ran = new AtomicBoolean(false);
    Runnable once =
        () -> {
          if (ran.compareAndSet(false, true)) {
            action.run();
          }
        };

    channel.closeFuture().addListener(future -> once.run());

    if (isClosedWithoutCallback(channel)) {
      once.run();
    }
  }

  /**
   * Whether {@code channel} has closed in a way Netty will not report to a close listener: it was
   * never registered, or its event loop has shut down.
   */
  private static boolean isClosedWithoutCallback(Channel channel) {
    return (!channel.isRegistered() && !channel.isOpen())
        || (channel.closeFuture().isDone() && isEventLoopShutdown(channel));
  }

  private static boolean isEventLoopShutdown(Channel channel) {
    try {
      return channel.eventLoop().isShutdown();
    } catch (IllegalStateException e) {
      return true;
    }
  }

  private static boolean succeeded(CompletableFuture<?> future) {
    return future.isDone() && !future.isCompletedExceptionally();
  }

  // endregion

  // region Notices

  private void notifyConnectFailure(Throwable failure) {
    for (ChannelStateObservable.TransitionListener listener : transitionListeners) {
      try {
        listener.onConnectFailure(failure);
      } catch (Throwable t) {
        logger.warn("Channel connect failure listener failed.", t);
      }
    }
  }

  private void release(Notice notice) {
    lock.lock();
    try {
      notice.held = false;
    } finally {
      lock.unlock();
    }

    deliverNotices();
  }

  /**
   * Deliver the queued transition notices in the order they were queued, up to the first held one.
   * A call made while another thread, or an outer call on this one, is delivering leaves the work
   * to it.
   */
  private void deliverNotices() {
    lock.lock();
    try {
      if (delivering) {
        return;
      }
      delivering = true;
    } finally {
      lock.unlock();
    }

    while (true) {
      Notice notice;

      lock.lock();
      try {
        notice = notices.peek();

        if (notice == null || notice.held) {
          delivering = false;
          return;
        }

        notices.poll();
      } finally {
        lock.unlock();
      }

      for (ChannelStateObservable.TransitionListener listener : transitionListeners) {
        try {
          listener.onStateTransition(notice.connected);
        } catch (Throwable t) {
          logger.warn("Channel state transition listener failed.", t);
        }
      }
    }
  }

  // endregion

  /** Run {@code task} on the executor, or on this thread if the executor refuses it. */
  private void execute(Runnable task) {
    try {
      config.getExecutor().execute(task);
    } catch (RejectedExecutionException e) {
      task.run();
    }
  }

  private static Throwable unwrap(@Nullable Throwable ex) {
    if (ex instanceof CompletionException && ex.getCause() != null) {
      return ex.getCause();
    } else if (ex != null) {
      return ex;
    } else {
      return new UaException(StatusCodes.Bad_UnexpectedError);
    }
  }

  /**
   * One try at getting a channel, from a {@code connect()} or from the transport waiting again,
   * until it connects, fails or is ended. Its future is what {@code connect()} callers and waiting
   * requests join; the transition that ends the attempt completes it.
   */
  private record Attempt(CompletableFuture<Channel> ready) {

    static Attempt start() {
      return new Attempt(new CompletableFuture<>());
    }

    static Attempt failed(Throwable failure) {
      return new Attempt(CompletableFuture.failedFuture(failure));
    }

    boolean isPending() {
      return !ready.isDone();
    }
  }

  /** A connected or disconnected notice for the transition listeners. */
  private static final class Notice {

    final boolean connected;

    // Guarded by lock. A held notice, and every notice queued after it, waits to be delivered.
    boolean held;

    Notice(boolean connected, boolean held) {
      this.connected = connected;
      this.held = held;
    }
  }

  /** What losing a connected channel leaves to do: wait again, if there is a next attempt. */
  private record Loss(@Nullable Waiting next, Notice notice) {}

  /** What the transport is doing, for one attempt. */
  private sealed interface State permits Idle, Waiting, Handshaking, Connected, Closed {

    Attempt attempt();
  }

  /**
   * Neither connected nor waiting: before the first {@code connect()}, after {@code disconnect()},
   * or after the manager could not hand over a channel. Only the first idle state's attempt is
   * pending; later ones have failed.
   */
  private record Idle(Attempt attempt) implements State {}

  /** Waiting for a claim. The registration is null while the selector is being registered. */
  private record Waiting(Attempt attempt, @Nullable ReverseConnectRegistration registration)
      implements State {}

  /** Opening a SecureChannel on a claimed channel; {@code handshake} completes on its loop. */
  private record Handshaking(
      Attempt attempt, Channel channel, CompletableFuture<ClientSecureChannel> handshake)
      implements State {}

  /** Serving an open SecureChannel. Its attempt's future has completed with the channel. */
  private record Connected(Attempt attempt, Channel channel) implements State {}

  /** A transport made from one pre-claimed connection has used it, and cannot connect again. */
  private record Closed(Attempt attempt) implements State {}
}
