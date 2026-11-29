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
import io.netty.channel.EventLoop;
import io.netty.util.Timeout;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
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
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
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
 * <p>No method of this transport blocks, and none waits for another thread. Netty's event loops,
 * and the threads on which the stack sees a socket close, only report a handshake's outcome and a
 * socket's close; the transport acts on them from its executor.
 *
 * <ul>
 *   <li>The future from {@link #connect(ClientApplicationContext)} completes on the transport's
 *       executor when a claimed channel's SecureChannel opens or fails to. It fails on the thread
 *       calling {@link #disconnect()} when that ends the wait, and on the thread that delivers the
 *       manager's outcome when the manager cannot hand over a channel.
 *   <li>The future from {@link #disconnect()} completes on the transport's executor once its
 *       teardown, and that of every earlier disconnect, is done.
 *   <li>A channel-bound request whose wait for a channel times out fails on the JDK's own delay
 *       thread.
 *   <li>Transition listeners are called from the transport's executor.
 *   <li>The selector runs on the thread that registers it, as well as on the manager's callback
 *       executor: the thread calling {@link #connect(ClientApplicationContext)}, or the transport's
 *       executor when it waits again.
 * </ul>
 *
 * <p>The executor must run its tasks on threads of its own. One that runs them on the submitting
 * thread is outside this contract: the work then runs wherever the transport submits it, which can
 * be a Netty event loop or the thread that closes a socket. A task the executor refuses runs on the
 * thread that submitted it.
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

  /**
   * How long a disconnect waits for the pipeline to close the socket after CloseSecureChannel,
   * before closing it by the shared rule.
   */
  private static final long CLOSE_SECURE_CHANNEL_TIMEOUT_SECONDS = 5;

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
   * A waiting attempt's registration is recorded before the manager matches it against any
   * candidate, so disconnect() can always close it, and that close and a claim contend under the
   * manager's lock: an attempt that has ended, even before it registered or while its selector
   * decides, claims nothing.
   *
   * A connected channel that has closed is lost. OpcTcpServerTransport.observeClose() reports the
   * close off the channel's loop, even once that loop has ended; the loss is recorded once, from
   * the executor, and the requests written to the channel fail, as the pipeline fails them when it
   * sees the channel go inactive. A channel-bound request or a connect() that finds the channel
   * inactive first records it then and there. A channel-bound request is built only for a channel
   * it has just found serving, and fails if the channel stops serving while it is built.
   *
   * A request waiting for a channel, plain or channel-bound, waits on one attempt at a time as a
   * waiter the attempt can drop, and leaves it when the request ends: one release per request,
   * however many attempts it waits through.
   *
   * Every close the transport makes goes through OpcTcpServerTransport.closeOrForce(): the
   * pipeline is asked once, and a close it refuses, that stalls past 5 seconds, or whose event loop
   * has ended is forced past it. An open SecureChannel is first sent CloseSecureChannel, which the
   * pipeline follows with its own close once written; the rule's close waits for that, up to a
   * bound of its own, which is scheduled only once the close has started. A timer that refuses it
   * means the rule's close at once.
   *
   * disconnect() records the retired attempt's teardown under the lock, removes its registration
   * and starts closing its channel before any callback runs, and gives each caller a dependent
   * future of every teardown so far, so an overlapping disconnect() cannot succeed early.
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

  // Completes once every teardown that disconnect() has started is done: the registration removed
  // and the channel closed. Private; each disconnect() caller gets a dependent future of its own.
  private CompletableFuture<Void> teardown = CompletableFuture.completedFuture(null);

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
   * <p>An open SecureChannel is closed with CloseSecureChannel, and the socket only once that
   * request is written. A channel whose SecureChannel is still opening is closed without it. The
   * socket is closed as {@link OpcTcpServerTransport#closeOrForce(Channel)} closes it, and closed
   * by that rule regardless if CloseSecureChannel has not closed it within 5 seconds. A selector
   * still registered is removed, and requests waiting for a channel fail. After this call, requests
   * fail at once until the transport is connected again. Disconnecting does not shut down the
   * shared {@link ReverseConnectManager}, which may serve other clients.
   *
   * @return a future that completes once the teardown of this and every earlier disconnect is done:
   *     the registration removed and the channel closed. Cancelling it does not stop the channel
   *     from closing.
   */
  @Override
  public CompletableFuture<Unit> disconnect() {
    State previous;
    var retired = new CompletableFuture<Void>();
    CompletableFuture<Void> allRetired;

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

      // Recorded as the attempt is retired, before any callback runs, so a disconnect() that
      // overlaps this one waits for this teardown too.
      teardown =
          allRetired = teardown.isDone() ? retired : CompletableFuture.allOf(teardown, retired);
    } finally {
      lock.unlock();
    }

    // The teardown starts before any callback, so none of them can find the attempt still armed.
    if (previous instanceof Waiting waiting && waiting.registration() != null) {
      try {
        waiting.registration().close();
      } finally {
        retired.complete(null);
      }
    } else if (previous instanceof Handshaking handshaking) {
      closeChannel(handshaking.channel(), () -> succeeded(handshaking.handshake()), retired);
    } else if (previous instanceof Connected connected) {
      closeChannel(connected.channel(), () -> true, retired);
    } else if (previous instanceof Idle && directConnection != null) {
      closeChannel(directConnection.channel(), () -> false, retired);
    } else {
      retired.complete(null);
    }

    execute(this::deliverNotices);

    previous
        .attempt()
        .ready()
        .completeExceptionally(new UaException(StatusCodes.Bad_SessionClosed));

    var disconnected = new CompletableFuture<Unit>();
    allRetired.whenComplete((ignored, failure) -> execute(() -> disconnected.complete(Unit.VALUE)));

    return disconnected;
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
  @Override
  protected CompletableFuture<Channel> getChannel() {
    return state.attempt().ready();
  }

  // A plain request on a channel that has just closed fails with it, as on the outbound transport,
  // instead of waiting for the next one: a CloseSession for the lost channel's Session must not
  // wait for a channel that may never come. It waits on its attempt as a waiter that leaves when
  // the request ends, so a request that times out during an outage holds nothing of the attempt.
  @Override
  protected CompletableFuture<Channel> getChannel(CompletableFuture<?> response) {
    Attempt attempt = state.attempt();
    var channel = new CompletableFuture<Channel>();

    BiConsumer<Channel, Throwable> waiter =
        (ready, failure) -> {
          if (failure != null) {
            channel.completeExceptionally(failure);
          } else {
            channel.complete(ready);
          }
        };

    attempt.await(waiter);
    response.whenComplete((ignored, failure) -> attempt.forget(waiter));

    return channel;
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
    var wait = new ChannelWait(target);
    wait.next();

    // One release for the request, however many attempts it waits through: at its deadline it
    // leaves the attempt it waits on, so an attempt that waits through an outage holds only the
    // requests still waiting.
    target.whenComplete((channel, failure) -> wait.leave());
  }

  private boolean isServing(Channel channel) {
    return state instanceof Connected connected
        && connected.channel() == channel
        && channel.isActive();
  }

  /** A channel-bound request's wait for a serving channel, on one attempt at a time. */
  private final class ChannelWait implements BiConsumer<Channel, Throwable> {

    private final CompletableFuture<Channel> target;

    private volatile @Nullable Attempt attempt;

    ChannelWait(CompletableFuture<Channel> target) {
      this.target = target;
    }

    /** Wait on the attempt under way, first recording a connected channel that has closed. */
    void next() {
      State current = state;

      if (current instanceof Connected connected && !connected.channel().isActive()) {
        channelLost(connected);
        current = state;
      }

      Attempt next = current.attempt();
      attempt = next;
      next.await(this);

      // The request ended while it moved here, and leave() may have looked at the last attempt.
      if (target.isDone()) {
        next.forget(this);
      }
    }

    @Override
    public void accept(@Nullable Channel channel, @Nullable Throwable failure) {
      if (target.isDone()) {
        return;
      }

      if (failure != null) {
        target.completeExceptionally(failure);
      } else if (channel != null && isServing(channel)) {
        target.complete(channel);
      } else {
        next();
      }
    }

    void leave() {
      Attempt current = attempt;

      if (current != null) {
        current.forget(this);
      }
    }
  }

  // region Waiting for a claim

  /**
   * Register the selector for {@code waiting}, outside the lock: the manager matches it against the
   * pending candidates on this thread before it returns.
   */
  private void register(Waiting waiting) {
    ReverseConnectManager manager = requireNonNull(this.manager, "manager");
    ReverseConnectSelector selector = requireNonNull(this.selector, "selector");

    try {
      // The registration is recorded before the manager matches it against any candidate. From
      // then on, disconnect() closes it, and that close and any claim contend under the manager's
      // lock; one the attempt has already left is closed before it ever becomes active.
      manager.registerSelector(selector, registration -> adopt(waiting, registration));
    } catch (Throwable t) {
      registrationFailed(waiting, t);
    }
  }

  private void adopt(Waiting waiting, ReverseConnectRegistration registration) {
    boolean current;

    lock.lock();
    try {
      // Still the same attempt: no disconnect(), and no newer attempt, since it started.
      current = state == waiting;

      if (current) {
        state = new Waiting(waiting.attempt(), registration);
      }
    } finally {
      lock.unlock();
    }

    if (current) {
      registration
          .connectionFuture()
          .whenComplete((connection, failure) -> onClaim(registration, connection, failure));
    } else {
      registration.close();
    }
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
      OpcTcpServerTransport.closeOrForce(connection.channel());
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
      // Acted on from the executor, as every handshake's outcome is.
      var failure =
          new UaException(
              StatusCodes.Bad_TcpEndpointUrlInvalid, "ReverseHello endpointUrl is null or blank");
      execute(() -> handshakeFailed(handshaking, failure));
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
    channel
        .closeFuture()
        .addListener(
            future -> {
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
                  OpcTcpServerTransport.closeOrForce(channel);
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

    // Observed before the state is published, so no close can go unseen, and off the channel's
    // loop, so a socket that finishes closing after that loop has ended is still seen. Recording
    // the loss does nothing if this handshake is stale. The requests written to the channel fail
    // as the pipeline fails them when it sees the channel go inactive, which an ended loop cannot
    // tell it; each fails once, whether or not the transport has moved on.
    OpcTcpServerTransport.observeClose(
        connected.channel(),
        () -> {
          execute(() -> channelLost(connected));
          handleChannelInactive(connected.channel());
        });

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

    OpcTcpServerTransport.closeOrForce(handshaking.channel());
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
   * Close the channel {@code disconnect()} took from the state it left, and complete {@code closed}
   * once the socket is closed.
   *
   * <p>A channel whose SecureChannel is open is sent CloseSecureChannel, and its pipeline closes
   * the socket once that write settles. If it has not within 5 seconds, because the write stalled
   * or a handler refused the close, the transport closes it by the rule Milo's own transports
   * share, {@link OpcTcpServerTransport#closeOrForce(Channel)}. A channel with no open
   * SecureChannel, or whose loop has ended, is closed by that rule at once, and so is one whose
   * 5-second bound the timer cannot take. However the socket closes, the transport learns of it
   * from {@link OpcTcpServerTransport#observeClose(Channel, Runnable)}.
   *
   * <p>Whether the SecureChannel is open is decided on the channel's event loop, where
   * OpenSecureChannel completes, so a disconnect just after it succeeded still sends
   * CloseSecureChannel, and nothing closes the socket before that write has had its chance.
   */
  private void closeChannel(
      Channel channel, BooleanSupplier secureChannelOpen, CompletableFuture<Void> closed) {

    Runnable closeByRule = () -> OpcTcpServerTransport.closeOrForce(channel);

    // Armed first, so closed completes however the socket closes: by the pipeline after
    // CloseSecureChannel, by the rule, or by the peer.
    OpcTcpServerTransport.observeClose(channel, () -> closed.complete(null));

    Runnable decide =
        () -> {
          if (!secureChannelOpen.getAsBoolean() || !sendCloseSecureChannel(channel)) {
            closeByRule.run();
          }
        };

    EventLoop loop = channel.eventLoop();
    if (loop.inEventLoop()) {
      decide.run();
    } else {
      try {
        loop.execute(decide);
      } catch (RejectedExecutionException e) {
        closeByRule.run();
      }
    }

    // Only once the close has started: a timer that refuses the bound, full or stopped, cannot
    // keep the socket open, and the transport closes it by the rule at once instead.
    try {
      Timeout bound =
          config
              .getWheelTimer()
              .newTimeout(
                  t -> closeByRule.run(), CLOSE_SECURE_CHANNEL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      closed.whenComplete((ignored, failure) -> bound.cancel());
    } catch (RejectedExecutionException | IllegalStateException e) {
      closeByRule.run();
    }
  }

  /**
   * Ask the pipeline to send CloseSecureChannel, which closes the socket once the request is
   * written.
   *
   * @return {@code false} if the channel's event loop has ended, so there is nothing to send on.
   */
  private static boolean sendCloseSecureChannel(Channel channel) {
    var requestHeader =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(0), null);

    try {
      channel.pipeline().fireUserEventTriggered(new CloseSecureChannelRequest(requestHeader));
      return true;
    } catch (RejectedExecutionException e) {
      return false;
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
   * until it connects, fails or is ended. Its future is what {@code connect()} callers join; the
   * transition that ends the attempt completes it.
   *
   * <p>Requests wait on it as waiters rather than as dependents of its future, so each can leave
   * when it ends: the future keeps one dependent for all of them.
   */
  private static final class Attempt {

    private final CompletableFuture<Channel> ready;
    private final Set<BiConsumer<Channel, Throwable>> waiters = ConcurrentHashMap.newKeySet();

    private Attempt(CompletableFuture<Channel> ready) {
      this.ready = ready;

      ready.whenComplete((channel, failure) -> waiters.forEach(w -> release(w, channel, failure)));
    }

    static Attempt start() {
      return new Attempt(new CompletableFuture<>());
    }

    static Attempt failed(Throwable failure) {
      return new Attempt(CompletableFuture.failedFuture(failure));
    }

    CompletableFuture<Channel> ready() {
      return ready;
    }

    boolean isPending() {
      return !ready.isDone();
    }

    /** Call {@code waiter} once with the attempt's outcome, unless it is forgotten first. */
    void await(BiConsumer<Channel, Throwable> waiter) {
      waiters.add(waiter);

      if (ready.isDone()) {
        // The outcome arrived while the waiter was being added; on a done future this runs now.
        ready.whenComplete((channel, failure) -> release(waiter, channel, failure));
      }
    }

    void forget(BiConsumer<Channel, Throwable> waiter) {
      waiters.remove(waiter);
    }

    private void release(
        BiConsumer<Channel, Throwable> waiter, Channel channel, Throwable failure) {
      if (waiters.remove(waiter)) {
        waiter.accept(channel, failure);
      }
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
