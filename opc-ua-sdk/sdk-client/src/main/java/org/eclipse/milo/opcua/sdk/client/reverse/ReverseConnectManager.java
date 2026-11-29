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

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFactory;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.FutureListener;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.channel.messages.ReverseHelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageDecoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.util.ExecutionQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client-side listener and matching manager for OPC UA Reverse Connect.
 *
 * <p>The manager owns only the pre-UASC control plane: listener bind and unbind, first-message
 * validation, verifier and selector matching, holding pending candidates, and immutable
 * observability. A claimed {@link ReverseConnectConnection} still needs later transport code to
 * attach the standard Milo client pipeline and continue with {@code Hello}, {@code Acknowledge},
 * SecureChannel, and Session negotiation.
 *
 * <h2>Lifecycle</h2>
 *
 * <p>A manager starts once and stops once. {@link #startupAsync()} binds the configured listeners
 * in order and completes once all of them are bound. If one cannot bind, the manager stops, and the
 * future fails only after every listener it opened is closed and its port is free. {@link
 * #shutdownAsync()} closes the listeners and unclaimed candidates and cancels waiting
 * registrations. It completes once every listener port is free, every channel the manager owned has
 * closed, and its last listener callback has returned. {@link #startup()} and {@link #shutdown()}
 * wait for the same outcomes.
 *
 * <h2>Candidates</h2>
 *
 * <p>An accepted socket is {@link ReverseConnectCandidateState#WAITING_FOR_REVERSE_HELLO} until its
 * first frame is decoded and the {@link ReverseHelloVerifier} has judged it, then becomes {@link
 * ReverseConnectCandidateState#PENDING}. From pending, exactly one terminal state is recorded:
 * {@link ReverseConnectCandidateState#CLAIMED}, {@link ReverseConnectCandidateState#REJECTED},
 * {@link ReverseConnectCandidateState#EXPIRED}, or {@link ReverseConnectCandidateState#CLOSED}.
 * Claiming transfers channel ownership to the caller. In every other terminal state the manager
 * closes the channel itself. How long an unclaimed candidate is held is set by the {@link
 * ReverseConnectHoldPolicy}.
 *
 * <p>Selectors are one-shot registrations. A new registration is matched against the pending
 * candidates before {@link #registerSelector(ReverseConnectSelector)} returns, then against later
 * candidates once their {@code ReverseHello} is verified.
 *
 * <h2>Threads and ordering</h2>
 *
 * <p>The manager runs no user code on Netty's event loops. The verifier, the selectors matching a
 * newly verified candidate, listener callbacks, and the completion of registration and lifecycle
 * futures run on the callback executor set by {@link ReverseConnectManagerBuilder#setExecutor}. The
 * verifier and those selectors run one candidate at a time. A selector matched against the
 * candidates already pending runs on the thread that registers it.
 *
 * <p>Listener callbacks are serialized and arrive in the order the manager's state changed: a
 * listener's bound event before any of its candidates, and for each candidate accepted, then
 * pending if it had to wait, then exactly one terminal event. Callbacks may call {@link
 * #claim(UUID)}, {@link #reject(UUID, StatusCode, String)}, {@link #snapshot()}, and {@link
 * #registerSelector(ReverseConnectSelector)}.
 */
public final class ReverseConnectManager implements AutoCloseable {

  private static final int UACP_HEADER_LENGTH = 8;
  private static final int MAX_REVERSE_HELLO_MESSAGE_SIZE = UACP_HEADER_LENGTH + (2 * (4 + 4096));

  private static final ChannelFactory<ListenerChannel> LISTENER_CHANNEL_FACTORY =
      ListenerChannel::new;

  /** How long a stop may take to close everything before it fails with Bad_Timeout. */
  private static final Duration STOP_TIMEOUT = Duration.ofSeconds(5);

  private final Logger logger = LoggerFactory.getLogger(getClass());

  /*
   * Threading model:
   *
   * lock is a short state lock. It guards every mutable field below, including those of Candidate
   * and ListenerState, and it is never held across a wait, while user code runs, or while Netty
   * does I/O. A ReentrantLock rather than a monitor lets virtual-thread callers park without
   * pinning their carrier.
   *
   * Each transition commits its listener event, or a future completion that must follow it, to the
   * outbox while still holding the lock. After unlocking, drainEvents() moves the outbox, in commit
   * order, into listenerQueue, which runs it serially on the callback executor. One thread drains
   * at a time, so listeners hear transitions in the order they were made.
   *
   * Netty threads and timers only record what happened: an accepted socket, a decoded ReverseHello,
   * a close, a deadline. The verifier and selectors run on matchQueue, serially on the callback
   * executor, and a claim reaches its registration future through dispatch(), on the same executor.
   *
   * A resource is owned from the moment it exists. Each ListenerState owns its bind, its channel,
   * and its close: it is reserved as BINDING before bind() is called, and its closed future
   * completes once its channel has closed and its socket is released. A candidate channel is owned
   * from accept until it closes or is claimed. A stop retires every listener and owned channel at
   * once, then finishes when all of their closes have settled, or at its deadline.
   */
  private final ReentrantLock lock = new ReentrantLock();

  private final List<ListenerState> listenerStates;
  private final Executor executor;
  private final ScheduledExecutorService scheduler;
  private final EventLoopGroup eventLoop;
  private final Duration firstMessageTimeout;
  private final Duration pendingConnectionHoldTime;
  private final ReverseConnectHoldPolicy holdPolicy;
  private final int maxPendingCandidates;
  private final int maxRetainedCandidateSnapshots;
  private final ReverseHelloVerifier reverseHelloVerifier;
  private final Consumer<ServerBootstrap> bootstrapCustomizer;

  private final ExecutionQueue matchQueue;
  private final ExecutionQueue listenerQueue;
  private final ThreadLocal<Boolean> runningManagerCode = new ThreadLocal<>();

  // Completed through listenerQueue, after the events committed before them.
  private final CompletableFuture<Void> startupFuture = new CompletableFuture<>();
  private final CompletableFuture<Void> shutdownFuture = new CompletableFuture<>();

  private State state = State.NEW;
  private @Nullable Throwable startupFailure;

  private final Map<UUID, Candidate> candidates = new LinkedHashMap<>();
  private final Map<UUID, Candidate> pendingCandidates = new LinkedHashMap<>();
  private final Set<Channel> ownedChannels = new HashSet<>();
  private final Map<UUID, SelectorRegistration> selectorRegistrations = new LinkedHashMap<>();
  private final Deque<ReverseConnectCandidateSnapshot> acceptedCandidates = new ArrayDeque<>();
  private final Deque<ReverseConnectCandidateSnapshot> rejectedCandidates = new ArrayDeque<>();
  private List<ReverseConnectListener> listeners = List.of();

  private final Deque<Runnable> outbox = new ArrayDeque<>();
  private boolean draining = false;

  private long acceptedCount = 0;
  private long claimedCount = 0;
  private long rejectedCount = 0;
  private long expiredCount = 0;
  private @Nullable String lastError = null;

  ReverseConnectManager(
      List<InetSocketAddress> bindAddresses,
      Executor callbackExecutor,
      ScheduledExecutorService scheduler,
      EventLoopGroup eventLoop,
      Duration firstMessageTimeout,
      Duration pendingConnectionHoldTime,
      ReverseConnectHoldPolicy holdPolicy,
      int maxPendingCandidates,
      int maxRetainedCandidateSnapshots,
      ReverseHelloVerifier reverseHelloVerifier,
      Consumer<ServerBootstrap> bootstrapCustomizer) {

    this.listenerStates = bindAddresses.stream().map(ListenerState::new).toList();
    this.executor = callbackExecutor;
    this.scheduler = scheduler;
    this.eventLoop = eventLoop;
    this.firstMessageTimeout = firstMessageTimeout;
    this.pendingConnectionHoldTime = pendingConnectionHoldTime;
    this.holdPolicy = holdPolicy;
    this.maxPendingCandidates = maxPendingCandidates;
    this.maxRetainedCandidateSnapshots = maxRetainedCandidateSnapshots;
    this.reverseHelloVerifier = reverseHelloVerifier;
    this.bootstrapCustomizer = bootstrapCustomizer;

    this.matchQueue = new ExecutionQueue(callbackExecutor);
    this.listenerQueue = new ExecutionQueue(callbackExecutor);
  }

  /**
   * Create a new manager builder.
   *
   * @return a new builder.
   */
  public static ReverseConnectManagerBuilder builder() {
    return new ReverseConnectManagerBuilder();
  }

  /**
   * Bind all configured listener addresses, and wait until they are bound.
   *
   * <p>If a listener fails to bind, its snapshot records the diagnostic, the manager stops, and the
   * exception is thrown once every listener the manager opened is closed and its port is free. An
   * interrupt while waiting stops the manager the same way before {@link InterruptedException} is
   * thrown, so a failed startup never leaves a port bound.
   *
   * <p>The wait ends on the callback executor, after the listeners' bound callbacks, so that
   * executor must be free to run while a thread waits here.
   *
   * @throws IllegalStateException if called on one of the manager's event-loop threads, which must
   *     run the bind; use {@link #startupAsync()} there. Also thrown if the manager has already
   *     been started or stopped.
   * @throws InterruptedException if the calling thread is interrupted while waiting.
   * @throws Exception if a listener fails to bind, or the manager is shut down during startup.
   */
  public void startup() throws Exception {
    if (inEventLoop()) {
      throw new IllegalStateException(
          "startup() cannot wait for a bind on the manager's event loop; use startupAsync()");
    }

    try {
      startupAsync().get();
    } catch (InterruptedException e) {
      recordError(e);

      Throwable stopError = awaitQuietly(shutdownAsync());
      if (stopError != null) {
        e.addSuppressed(stopError);
      }

      throw e;
    } catch (ExecutionException e) {
      throw asException(e.getCause());
    }
  }

  /**
   * Bind all configured listener addresses.
   *
   * <p>Listeners bind in the order they were configured. The future completes after every listener
   * is bound and its {@link ReverseConnectListener#onListenerBound} callback has returned. If a
   * listener fails to bind, the manager stops, and the future fails with that error once every
   * listener the manager opened is closed and its port is free. A {@link #shutdownAsync()} during
   * startup fails it with a {@link CancellationException} the same way.
   *
   * <p>The bootstrap customizer runs on the calling thread before this method returns.
   *
   * @return a future that completes when every listener is bound, or fails once a failed startup
   *     has stopped the manager. It fails with {@link IllegalStateException} if the manager has
   *     already been started or stopped.
   */
  public CompletableFuture<Void> startupAsync() {
    lock.lock();
    try {
      if (state != State.NEW) {
        String message =
            state == State.STARTING || state == State.RUNNING
                ? "ReverseConnectManager is already running"
                : "ReverseConnectManager cannot be restarted";

        return CompletableFuture.failedFuture(new IllegalStateException(message));
      }

      state = State.STARTING;
    } finally {
      lock.unlock();
    }

    List<ServerBootstrap> bootstraps = new ArrayList<>();
    try {
      for (ListenerState listener : listenerStates) {
        bootstraps.add(newServerBootstrap(listener));
      }
    } catch (Throwable t) {
      failStartup(null, t);
      return startupFuture.copy();
    }

    bindNext(bootstraps, 0);

    return startupFuture.copy();
  }

  /**
   * Stop all listeners and close unclaimed candidates, and wait until the stop is complete.
   *
   * <p>On return, every listener port is free, every channel the manager owned has closed, waiting
   * registrations have been cancelled, and no further listener callback will arrive. A failure to
   * close one channel does not stop the others from closing.
   *
   * <p>The stop needs the manager's event loops, which free the ports, and its callback executor,
   * which delivers the last callbacks. So this method starts the stop and returns at once, without
   * waiting, when it is called on one of the manager's event-loop threads or from one of its own
   * callbacks, including a continuation of a future it completed. Use {@link #shutdownAsync()}
   * there to learn when the stop is complete.
   *
   * @throws RuntimeException if a channel failed to close, or the stop did not finish within 5
   *     seconds. Every other channel was still closed.
   */
  public void shutdown() {
    CompletableFuture<Void> stopped = shutdownAsync();

    if (inEventLoop() || isRunningManagerCode()) {
      return;
    }

    Throwable failure = awaitQuietly(stopped);

    if (failure instanceof RuntimeException e) {
      throw e;
    } else if (failure instanceof Error e) {
      throw e;
    } else if (failure != null) {
      throw new IllegalStateException("ReverseConnectManager shutdown failed", failure);
    }
  }

  /**
   * Stop all listeners, close unclaimed candidates, and cancel waiting registrations.
   *
   * <p>Every caller gets a future for the same stop. It completes once every listener port is free,
   * every channel the manager owned has closed, and the manager's last listener callback has
   * returned. If a channel fails to close, the others are still closed, and the future then fails
   * with one close error, the rest attached as suppressed exceptions. A stop that an event loop has
   * not let finish within 5 seconds fails with {@code Bad_Timeout}, naming the listeners whose
   * ports may still be bound.
   *
   * @return a future that completes when the manager has stopped.
   */
  public CompletableFuture<Void> shutdownAsync() {
    StopWork work;

    lock.lock();
    try {
      work = beginStopLocked(null);
    } finally {
      lock.unlock();
    }

    runStop(work);
    drainEvents();

    return shutdownFuture.copy();
  }

  @Override
  public void close() {
    shutdown();
  }

  /**
   * Register a one-shot selector.
   *
   * <p>The selector is first matched, on the calling thread, against the candidates already
   * pending, so a matching candidate is claimed before this method returns and no one else can
   * claim it after. Later candidates are matched once their {@code ReverseHello} is verified. The
   * registration stays active until a candidate matches, the registration is closed, or the manager
   * shuts down. Its future completes on the callback executor.
   *
   * @param selector the selector used to claim a candidate.
   * @return the one-shot registration.
   */
  public ReverseConnectRegistration registerSelector(ReverseConnectSelector selector) {
    SelectorRegistration registration = new SelectorRegistration(selector);
    boolean waiting;

    lock.lock();
    try {
      waiting = state != State.STOPPING && state != State.STOPPED;
      if (waiting) {
        selectorRegistrations.put(registration.id, registration);
      }
    } finally {
      lock.unlock();
    }

    registration.connectionFuture.whenComplete(
        (connection, failure) -> {
          if (failure != null) {
            unregisterSelector(registration.id);
          }
        });

    if (waiting) {
      matchPendingCandidates(registration);
    } else {
      registration.connectionFuture.completeExceptionally(
          new IllegalStateException("ReverseConnectManager is stopped"));
    }

    return new ReverseConnectRegistration(this, registration);
  }

  /**
   * Claim a specific pending reverse-connect candidate.
   *
   * <p>This is the primitive used by dynamic inbound-client factories. The application observes a
   * pending candidate, claims that exact candidate by id, and then either resolves an {@link
   * org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig} for the returned {@link
   * ReverseConnectConnection} or closes the connection itself. A successful claim ends the hold,
   * records the candidate as claimed, and transfers channel ownership out of the manager; later
   * manager shutdown will not close the claimed channel.
   *
   * @param candidateId the manager-assigned candidate id.
   * @return the claimed connection, or {@link Optional#empty()} if the candidate is unknown or is
   *     no longer pending.
   */
  public Optional<ReverseConnectConnection> claim(UUID candidateId) {
    requireNonNull(candidateId, "candidateId");

    ReverseConnectConnection connection = null;

    lock.lock();
    try {
      Candidate candidate = candidates.get(candidateId);
      if (candidate != null && candidate.phase.isClaimable()) {
        connection = claimLocked(candidate);
      }
    } finally {
      lock.unlock();
    }

    drainEvents();

    return Optional.ofNullable(connection);
  }

  /**
   * Explicitly reject an unclaimed candidate.
   *
   * <p>Applications can use this to fail an unknown or unauthorized inbound server immediately,
   * including a candidate that is still waiting for its first {@code ReverseHello}, instead of
   * letting the candidate remain pending until its hold ends. A successful rejection writes an OPC
   * UA TCP {@code ErrorMessage} when the channel is still open, closes the channel, records the
   * diagnostic in retained snapshots, and emits a rejected-candidate event.
   *
   * @param candidateId the manager-assigned candidate id.
   * @param statusCode the TCP error status sent to the peer when possible.
   * @param diagnostic the diagnostic sent to the peer and retained in snapshots.
   * @return true if a waiting or pending candidate was rejected.
   */
  public boolean reject(UUID candidateId, StatusCode statusCode, String diagnostic) {
    requireNonNull(candidateId, "candidateId");
    requireNonNull(statusCode, "statusCode");
    requireNonNull(diagnostic, "diagnostic");

    Candidate candidate;

    lock.lock();
    try {
      candidate = candidates.get(candidateId);
    } finally {
      lock.unlock();
    }

    return candidate != null
        && rejectCandidate(
            candidate,
            null,
            ReverseConnectRejectionReason.APPLICATION_REJECTED,
            statusCode,
            diagnostic,
            null);
  }

  void unregisterSelector(UUID registrationId) {
    SelectorRegistration registration;

    lock.lock();
    try {
      registration = selectorRegistrations.remove(registrationId);
    } finally {
      lock.unlock();
    }

    if (registration != null) {
      registration.connectionFuture.completeExceptionally(
          new CancellationException("ReverseConnect selector registration closed"));
    }
  }

  /**
   * Add a listener for serialized manager events.
   *
   * <p>The listener hears every event of a state change made after this call returns.
   *
   * @param listener the listener to add.
   */
  public void addListener(ReverseConnectListener listener) {
    requireNonNull(listener, "listener");

    lock.lock();
    try {
      List<ReverseConnectListener> updated = new ArrayList<>(listeners);
      updated.add(listener);
      listeners = List.copyOf(updated);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Remove a previously added listener.
   *
   * <p>Events of state changes made before this call may still reach the listener.
   *
   * @param listener the listener to remove.
   * @return true if the listener was registered.
   */
  public boolean removeListener(ReverseConnectListener listener) {
    lock.lock();
    try {
      List<ReverseConnectListener> updated = new ArrayList<>(listeners);
      boolean removed = updated.remove(listener);
      listeners = List.copyOf(updated);
      return removed;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Get an immutable snapshot of the current manager state.
   *
   * @return the manager snapshot.
   */
  public ReverseConnectManagerSnapshot snapshot() {
    lock.lock();
    try {
      return managerSnapshotLocked();
    } finally {
      lock.unlock();
    }
  }

  // region Lifecycle

  private ServerBootstrap newServerBootstrap(ListenerState listener) {
    ServerBootstrap bootstrap =
        new ServerBootstrap()
            .channelFactory(LISTENER_CHANNEL_FACTORY)
            .group(eventLoop)
            .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childHandler(
                new ChannelInitializer<SocketChannel>() {
                  @Override
                  protected void initChannel(SocketChannel channel) {
                    onAcceptedChannel(listener, channel);
                  }
                });

    bootstrapCustomizer.accept(bootstrap);

    // A listener accepts nothing until its bound event is committed, so no candidate event can
    // precede it. Set after the customizer, so a customizer cannot lift the gate.
    return bootstrap.option(ChannelOption.AUTO_READ, false);
  }

  private void bindNext(List<ServerBootstrap> bootstraps, int index) {
    ListenerState listener = null;

    lock.lock();
    try {
      if (state != State.STARTING) {
        // A stop owns the rest of startup, and completes startupFuture when it finishes.
        return;
      }

      if (index == bootstraps.size()) {
        state = State.RUNNING;
        commitLocked(() -> startupFuture.complete(null));
      } else {
        listener = listenerStates.get(index);
        listener.phase = ListenerPhase.BINDING;
      }
    } finally {
      lock.unlock();
    }

    if (listener == null) {
      drainEvents();
      return;
    }

    ChannelFuture bindFuture = null;
    Throwable bindError = null;
    try {
      bindFuture = bootstraps.get(index).bind(listener.bindAddress);
    } catch (Throwable t) {
      bindError = t;
    }

    Channel channel = bindFuture != null ? bindFuture.channel() : null;
    boolean stopStarted;

    lock.lock();
    try {
      listener.channel = channel;

      // A stop that began while bind() ran retired this listener, but could not see its channel.
      stopStarted = listener.phase == ListenerPhase.CLOSING;

      if (channel == null && !stopStarted) {
        listener.phase = ListenerPhase.UNBOUND;
      }
    } finally {
      lock.unlock();
    }

    if (stopStarted) {
      if (channel != null) {
        closeListener(listener, channel);
      } else {
        onListenerClosed(listener, null);
      }
    } else if (bindFuture != null) {
      ListenerState bound = listener;
      bindFuture.addListener(
          (ChannelFutureListener) f -> onBindComplete(bootstraps, index, bound, f));
    } else {
      failStartup(listener, bindError);
    }
  }

  private void onBindComplete(
      List<ServerBootstrap> bootstraps, int index, ListenerState listener, ChannelFuture future) {

    if (!future.isSuccess()) {
      failStartup(listener, future.cause());
      return;
    }

    Channel channel = future.channel();
    boolean bound = false;

    lock.lock();
    try {
      if (state == State.STARTING && listener.phase == ListenerPhase.BINDING) {
        listener.phase = ListenerPhase.BOUND;
        listener.boundAddress = channel.localAddress();
        listener.lastError = null;
        listener.announced = true;

        ReverseConnectListenerSnapshot snapshot = listenerSnapshotLocked(listener);
        commitEventLocked(l -> l.onListenerBound(snapshot));
        bound = true;
      }
    } finally {
      lock.unlock();
    }

    if (bound) {
      channel.config().setAutoRead(true);
      drainEvents();
      bindNext(bootstraps, index + 1);
    }
  }

  private void failStartup(@Nullable ListenerState listener, Throwable cause) {
    StopWork work = null;

    lock.lock();
    try {
      // A failure after a stop began is that stop's doing, and not a startup error.
      if (state == State.STARTING) {
        if (listener != null) {
          listener.lastError = errorDiagnostic(cause);
        }
        recordErrorLocked(cause);

        work = beginStopLocked(cause);
      }
    } finally {
      lock.unlock();
    }

    runStop(work);
    drainEvents();
  }

  private @Nullable StopWork beginStopLocked(@Nullable Throwable startupCause) {
    if (state == State.STOPPING || state == State.STOPPED) {
      return null;
    }

    if (state == State.STARTING) {
      startupFailure =
          startupCause != null
              ? startupCause
              : new CancellationException("ReverseConnectManager stopped during startup");
    }

    state = State.STOPPING;

    List<RetiringListener> retiring = new ArrayList<>();
    for (ListenerState listener : listenerStates) {
      if (listener.phase == ListenerPhase.BINDING || listener.phase == ListenerPhase.BOUND) {
        listener.phase = ListenerPhase.CLOSING;
        retiring.add(new RetiringListener(listener, listener.channel));
      }
    }

    for (Candidate candidate : List.copyOf(candidates.values())) {
      terminateLocked(
          candidate,
          Phase.REJECTED,
          ReverseConnectRejectionReason.MANAGER_STOPPED,
          new StatusCode(StatusCodes.Bad_Shutdown),
          "ReverseConnectManager stopped");
    }

    List<SelectorRegistration> cancelled = List.copyOf(selectorRegistrations.values());
    selectorRegistrations.clear();

    if (!cancelled.isEmpty()) {
      CancellationException stopped = new CancellationException("ReverseConnectManager stopped");
      commitLocked(() -> cancelled.forEach(r -> r.connectionFuture.completeExceptionally(stopped)));
    }

    return new StopWork(retiring, List.copyOf(ownedChannels));
  }

  private void runStop(@Nullable StopWork work) {
    if (work == null) {
      return;
    }

    List<CompletableFuture<Void>> closes = new ArrayList<>();

    for (RetiringListener retiring : work.listeners()) {
      // A listener without a channel is still inside bind(); bindNext() closes what it returns.
      if (retiring.channel() != null) {
        closeListener(retiring.listener(), retiring.channel());
      }
      closes.add(retiring.listener().closed);
    }

    for (Channel channel : work.channels()) {
      closes.add(close(channel));
    }

    CompletableFuture<List<Throwable>> settled = failuresOf(closes);
    ScheduledFuture<?> deadline = scheduleStopDeadline(settled);

    settled.thenAccept(
        failures -> {
          if (deadline != null) {
            deadline.cancel(false);
          }
          finishStop(failures);
        });
  }

  /** Settle a stop that an event loop has not let finish in time, naming what is still open. */
  private @Nullable ScheduledFuture<?> scheduleStopDeadline(
      CompletableFuture<List<Throwable>> settled) {

    try {
      return scheduler.schedule(
          () -> settled.complete(List.of(stopTimeout())),
          STOP_TIMEOUT.toMillis(),
          TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      logger.debug("Scheduler refused the ReverseConnectManager stop deadline.", e);
      return null;
    }
  }

  private UaException stopTimeout() {
    List<InetSocketAddress> unreleased = new ArrayList<>();

    lock.lock();
    try {
      for (ListenerState listener : listenerStates) {
        if (listener.phase == ListenerPhase.CLOSING) {
          unreleased.add(listener.bindAddress);
        }
      }
    } finally {
      lock.unlock();
    }

    return new UaException(
        StatusCodes.Bad_Timeout,
        "ReverseConnectManager did not stop within "
            + STOP_TIMEOUT.toMillis()
            + " ms; listeners whose ports may still be bound: "
            + unreleased);
  }

  private void closeListener(ListenerState listener, Channel channel) {
    channel
        .close()
        .addListener(
            closed -> {
              if (closed.isSuccess()) {
                awaitSocketReleased(channel).thenRun(() -> onListenerClosed(listener, null));
              } else {
                onListenerClosed(listener, closed.cause());
              }
            });
  }

  private void onListenerClosed(ListenerState listener, @Nullable Throwable failure) {
    lock.lock();
    try {
      listener.phase = ListenerPhase.CLOSED;

      if (failure != null) {
        listener.lastError = errorDiagnostic(failure);
      } else {
        listener.boundAddress = null;

        // After a stop that timed out has finished, no callback may follow it.
        if (listener.announced && state == State.STOPPING) {
          ReverseConnectListenerSnapshot snapshot = listenerSnapshotLocked(listener);
          commitEventLocked(l -> l.onListenerUnbound(snapshot));
        }
      }
    } finally {
      lock.unlock();
    }

    drainEvents();

    if (failure != null) {
      listener.closed.completeExceptionally(failure);
    } else {
      listener.closed.complete(null);
    }
  }

  private void finishStop(List<Throwable> failures) {
    Throwable stopFailure = null;
    for (Throwable failure : failures) {
      if (stopFailure == null) {
        stopFailure = failure;
      } else {
        stopFailure.addSuppressed(failure);
      }
    }

    lock.lock();
    try {
      state = State.STOPPED;

      Throwable failedStartup = startupFailure;
      Throwable failedStop = stopFailure;

      commitLocked(
          () -> {
            if (failedStartup != null) {
              if (failedStop != null && failedStop != failedStartup) {
                failedStartup.addSuppressed(failedStop);
              }
              startupFuture.completeExceptionally(failedStartup);
            }

            if (failedStop != null) {
              shutdownFuture.completeExceptionally(failedStop);
            } else {
              shutdownFuture.complete(null);
            }
          });
    } finally {
      lock.unlock();
    }

    drainEvents();
  }

  private static CompletableFuture<Void> close(Channel channel) {
    CompletableFuture<Void> closed = new CompletableFuture<>();

    channel
        .close()
        .addListener(
            f -> {
              if (f.isSuccess()) {
                closed.complete(null);
              } else {
                closed.completeExceptionally(f.cause());
              }
            });

    return closed;
  }

  /** Complete, once every future has settled, with the failures among them. */
  private static CompletableFuture<List<Throwable>> failuresOf(
      List<CompletableFuture<Void>> futures) {

    List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

    CompletableFuture<?>[] settled =
        futures.stream()
            .map(
                f ->
                    f.handle(
                        (v, ex) -> {
                          if (ex != null) {
                            failures.add(ex instanceof CompletionException ? ex.getCause() : ex);
                          }
                          return null;
                        }))
            .toArray(CompletableFuture[]::new);

    return CompletableFuture.allOf(settled).thenApply(v -> List.copyOf(failures));
  }

  // endregion

  // region Candidates

  private void onAcceptedChannel(ListenerState listener, Channel channel) {
    Candidate candidate = null;

    lock.lock();
    try {
      if (listener.phase == ListenerPhase.BOUND) {
        candidate = new Candidate(listener, channel);
        candidates.put(candidate.id, candidate);
        ownedChannels.add(channel);

        acceptedCount++;
        listener.acceptedCount++;

        ReverseConnectCandidateSnapshot snapshot = candidate.snapshot();
        commitEventLocked(l -> l.onCandidateAccepted(snapshot));
      }
    } finally {
      lock.unlock();
    }

    if (candidate == null) {
      channel.close();
      return;
    }

    Candidate accepted = candidate;
    channel.closeFuture().addListener(f -> onCandidateChannelClosed(accepted));
    channel.pipeline().addLast(new ReverseHelloHandler(accepted));

    drainEvents();
  }

  private void onReverseHello(Candidate candidate, ReverseHelloMessage reverseHello) {
    ReverseConnectCandidateSnapshot snapshot;

    lock.lock();
    try {
      if (candidate.phase != Phase.AWAITING_HELLO) {
        return;
      }

      candidate.phase = Phase.VERIFYING;
      candidate.serverUri = reverseHello.getServerUri();
      candidate.endpointUrl = reverseHello.getEndpointUrl();
      candidate.reverseHelloReceivedAt = Instant.now();

      snapshot = candidate.snapshot();
    } finally {
      lock.unlock();
    }

    matchQueue.submit(asManagerCode(() -> verifyCandidate(candidate, snapshot)));
  }

  private void verifyCandidate(Candidate candidate, ReverseConnectCandidateSnapshot snapshot) {
    ReverseConnectVerificationResult result;
    try {
      result = reverseHelloVerifier.verify(snapshot);
    } catch (Throwable t) {
      rejectCandidate(
          candidate,
          Phase.VERIFYING,
          ReverseConnectRejectionReason.VERIFIER_REJECTED,
          new StatusCode(StatusCodes.Bad_TcpInternalError),
          "ReverseHello verifier failed: " + t.getMessage(),
          t);
      return;
    }

    if (!result.isAccepted()) {
      rejectCandidate(
          candidate,
          Phase.VERIFYING,
          Objects.requireNonNullElse(
              result.getRejectionReason(), ReverseConnectRejectionReason.VERIFIER_REJECTED),
          Objects.requireNonNullElse(
              result.getStatusCode(), new StatusCode(StatusCodes.Bad_TcpEndpointUrlInvalid)),
          Objects.requireNonNullElse(result.getDiagnostic(), "ReverseHello rejected"),
          null);
      return;
    }

    matchCandidate(candidate);
  }

  private void matchCandidate(Candidate candidate) {
    ReverseConnectCandidateSnapshot snapshot;
    List<SelectorRegistration> waiting;

    lock.lock();
    try {
      if (candidate.phase != Phase.VERIFYING) {
        return;
      }

      candidate.phase = Phase.MATCHING;
      snapshot = candidate.snapshot();
      waiting = List.copyOf(selectorRegistrations.values());
    } finally {
      lock.unlock();
    }

    // A registration made after this point sees this candidate as pending, and matches it itself.
    for (SelectorRegistration registration : waiting) {
      if (matches(registration, snapshot) == Match.YES && claimFor(registration, candidate)) {
        return;
      }
    }

    holdCandidate(candidate);
  }

  private void matchPendingCandidates(SelectorRegistration registration) {
    List<Candidate> pending = new ArrayList<>();
    List<ReverseConnectCandidateSnapshot> snapshots = new ArrayList<>();

    lock.lock();
    try {
      // Matching candidates as well as held ones: a candidate's own matching saw only the
      // registrations made before it began.
      for (Candidate candidate : candidates.values()) {
        if (candidate.phase.isClaimable()) {
          pending.add(candidate);
          snapshots.add(candidate.snapshot());
        }
      }
    } finally {
      lock.unlock();
    }

    for (int i = 0; i < pending.size(); i++) {
      Match match = matches(registration, snapshots.get(i));

      if (match == Match.FAILED) {
        return;
      } else if (match == Match.YES && claimFor(registration, pending.get(i))) {
        return;
      }
    }
  }

  private Match matches(
      SelectorRegistration registration, ReverseConnectCandidateSnapshot snapshot) {

    try {
      return registration.selector.matches(snapshot) ? Match.YES : Match.NO;
    } catch (Throwable t) {
      failRegistration(registration, t);
      return Match.FAILED;
    }
  }

  private boolean claimFor(SelectorRegistration registration, Candidate candidate) {
    ReverseConnectConnection connection;

    lock.lock();
    try {
      if (!candidate.phase.isClaimable()
          || selectorRegistrations.get(registration.id) != registration) {
        return false;
      }

      selectorRegistrations.remove(registration.id);
      connection = claimLocked(candidate);
    } finally {
      lock.unlock();
    }

    dispatch(
        () -> {
          if (!registration.connectionFuture.complete(connection)) {
            logger.debug(
                "Closing claimed reverse-connect candidate {} because its registration future no"
                    + " longer accepts delivery.",
                connection.candidateId());
            connection.close();
          }
        });

    drainEvents();

    return true;
  }

  private void holdCandidate(Candidate candidate) {
    Candidate replaced = null;
    ReverseConnectCandidateSnapshot rejected = null;
    boolean expireNow = false;

    lock.lock();
    try {
      if (candidate.phase != Phase.MATCHING) {
        return;
      }

      if (holdPolicy == ReverseConnectHoldPolicy.KEEP_NEWEST_PER_SERVER) {
        replaced = heldFromSameServerLocked(candidate);

        if (replaced != null) {
          terminateLocked(
              replaced,
              Phase.REJECTED,
              ReverseConnectRejectionReason.PENDING_REPLACED,
              new StatusCode(StatusCodes.Bad_ServerTooBusy),
              "replaced by a newer reverse connection from the same server");
        }
      }

      if (pendingCandidates.size() >= maxPendingCandidates) {
        // OPC 10000-6 Table 78: a Client without the resources to keep a socket sends
        // Bad_ServerTooBusy.
        rejected =
            terminateLocked(
                candidate,
                Phase.REJECTED,
                ReverseConnectRejectionReason.PENDING_LIMIT_EXCEEDED,
                new StatusCode(StatusCodes.Bad_ServerTooBusy),
                "maximum pending reverse-connect candidates exceeded");
      } else {
        candidate.phase = Phase.HELD;
        pendingCandidates.put(candidate.id, candidate);

        ReverseConnectCandidateSnapshot snapshot = candidate.snapshot();
        commitEventLocked(l -> l.onCandidatePending(snapshot));

        if (holdPolicy == ReverseConnectHoldPolicy.EXPIRE) {
          expireNow = !scheduleExpiryLocked(candidate);
        }
      }
    } finally {
      lock.unlock();
    }

    if (replaced != null) {
      closeWithError(
          replaced.channel,
          new StatusCode(StatusCodes.Bad_ServerTooBusy),
          "replaced by a newer reverse connection from the same server");
    }
    if (rejected != null) {
      closeWithError(candidate.channel, rejected.rejectionStatusCode(), rejected.diagnostic());
    }
    if (expireNow) {
      expireCandidate(candidate);
    }

    drainEvents();
  }

  private @Nullable Candidate heldFromSameServerLocked(Candidate candidate) {
    for (Candidate held : pendingCandidates.values()) {
      if (Objects.equals(held.serverUri, candidate.serverUri)
          && Objects.equals(held.endpointUrl, candidate.endpointUrl)) {
        return held;
      }
    }

    return null;
  }

  /** Returns false if the scheduler refused the expiry. */
  private boolean scheduleExpiryLocked(Candidate candidate) {
    ScheduledFuture<?> expiry;
    try {
      expiry =
          scheduler.schedule(
              () -> expireCandidate(candidate),
              pendingConnectionHoldTime.toMillis(),
              TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      return false;
    }

    // A scheduler that runs code of its own may already have ended the hold.
    if (candidate.phase == Phase.HELD) {
      candidate.expiry = expiry;
    } else {
      expiry.cancel(false);
    }

    return true;
  }

  private void expireCandidate(Candidate candidate) {
    ReverseConnectCandidateSnapshot expired = null;

    lock.lock();
    try {
      if (candidate.phase == Phase.HELD) {
        expired =
            terminateLocked(
                candidate,
                Phase.EXPIRED,
                ReverseConnectRejectionReason.PENDING_EXPIRED,
                new StatusCode(StatusCodes.Bad_Timeout),
                "reverse-connect candidate was not claimed before hold time elapsed");
      }
    } finally {
      lock.unlock();
    }

    if (expired != null) {
      closeWithError(candidate.channel, expired.rejectionStatusCode(), expired.diagnostic());
    }

    drainEvents();
  }

  private void onFirstMessageTimeout(UUID candidateId) {
    Candidate candidate;

    lock.lock();
    try {
      candidate = candidates.get(candidateId);
    } finally {
      lock.unlock();
    }

    if (candidate != null) {
      rejectCandidate(
          candidate,
          Phase.AWAITING_HELLO,
          ReverseConnectRejectionReason.FIRST_MESSAGE_TIMEOUT,
          new StatusCode(StatusCodes.Bad_Timeout),
          "timed out waiting for ReverseHello",
          null);
    }
  }

  private void onFirstMessageException(Candidate candidate, Throwable cause) {
    String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();

    rejectCandidate(
        candidate,
        null,
        ReverseConnectRejectionReason.MALFORMED_REVERSE_HELLO,
        statusCode(cause),
        message,
        null);
  }

  private void onCandidateChannelClosed(Candidate candidate) {
    lock.lock();
    try {
      ownedChannels.remove(candidate.channel);

      if (!candidate.phase.isTerminal()) {
        terminateLocked(
            candidate,
            Phase.CLOSED,
            ReverseConnectRejectionReason.CHANNEL_CLOSED,
            new StatusCode(StatusCodes.Bad_ConnectionClosed),
            "reverse-connect channel closed before it was claimed");
      }
    } finally {
      lock.unlock();
    }

    drainEvents();
  }

  /**
   * Reject {@code candidate} if it has not ended, and is in {@code requiredPhase} when one is
   * given.
   *
   * @return true if the candidate was rejected.
   */
  private boolean rejectCandidate(
      Candidate candidate,
      @Nullable Phase requiredPhase,
      ReverseConnectRejectionReason reason,
      StatusCode statusCode,
      String diagnostic,
      @Nullable Throwable error) {

    boolean rejected = false;

    lock.lock();
    try {
      if (error != null) {
        recordErrorLocked(error);
      }

      if (!candidate.phase.isTerminal()
          && (requiredPhase == null || candidate.phase == requiredPhase)) {

        terminateLocked(candidate, Phase.REJECTED, reason, statusCode, diagnostic);
        rejected = true;
      }
    } finally {
      lock.unlock();
    }

    if (rejected) {
      closeWithError(candidate.channel, statusCode, diagnostic);
    }

    drainEvents();

    return rejected;
  }

  private ReverseConnectConnection claimLocked(Candidate candidate) {
    candidates.remove(candidate.id);
    pendingCandidates.remove(candidate.id);
    ownedChannels.remove(candidate.channel);
    cancelExpiryLocked(candidate);

    candidate.phase = Phase.CLAIMED;
    candidate.completedAt = Instant.now();

    claimedCount++;
    candidate.listener.claimedCount++;

    ReverseConnectCandidateSnapshot snapshot = candidate.snapshot();
    retainSnapshotLocked(acceptedCandidates, snapshot);
    commitEventLocked(l -> l.onCandidateClaimed(snapshot));

    return new ReverseConnectConnection(candidate.channel, snapshot);
  }

  private ReverseConnectCandidateSnapshot terminateLocked(
      Candidate candidate,
      Phase terminal,
      ReverseConnectRejectionReason reason,
      StatusCode statusCode,
      String diagnostic) {

    candidates.remove(candidate.id);
    pendingCandidates.remove(candidate.id);
    cancelExpiryLocked(candidate);

    candidate.phase = terminal;
    candidate.completedAt = Instant.now();
    candidate.rejectionReason = reason;
    candidate.rejectionStatusCode = statusCode;
    candidate.diagnostic = diagnostic;

    ReverseConnectCandidateSnapshot snapshot = candidate.snapshot();
    retainSnapshotLocked(rejectedCandidates, snapshot);

    if (terminal == Phase.EXPIRED) {
      expiredCount++;
      candidate.listener.expiredCount++;
      commitEventLocked(l -> l.onCandidateExpired(snapshot));
    } else {
      rejectedCount++;
      candidate.listener.rejectedCount++;
      commitEventLocked(l -> l.onCandidateRejected(snapshot));
    }

    return snapshot;
  }

  private static void cancelExpiryLocked(Candidate candidate) {
    ScheduledFuture<?> expiry = candidate.expiry;
    if (expiry != null) {
      expiry.cancel(false);
      candidate.expiry = null;
    }
  }

  private void failRegistration(SelectorRegistration registration, Throwable t) {
    boolean removed;

    lock.lock();
    try {
      removed = selectorRegistrations.remove(registration.id) != null;
      recordErrorLocked(t);
    } finally {
      lock.unlock();
    }

    if (removed) {
      dispatch(() -> registration.connectionFuture.completeExceptionally(t));
    }

    drainEvents();
  }

  // endregion

  // region Events

  private void commitEventLocked(Consumer<ReverseConnectListener> event) {
    List<ReverseConnectListener> targets = listeners;

    if (!targets.isEmpty()) {
      commitLocked(
          () -> {
            for (ReverseConnectListener listener : targets) {
              try {
                event.accept(listener);
              } catch (Throwable t) {
                logger.warn("ReverseConnectListener callback failed.", t);
              }
            }
          });
    }
  }

  private void commitLocked(Runnable task) {
    outbox.add(asManagerCode(task));
  }

  /**
   * Move committed events, in commit order, to {@link #listenerQueue}. Call after unlocking.
   *
   * <p>One thread drains at a time. Events committed while it drains, including by the callbacks it
   * runs inline on a direct executor, are taken by that same thread.
   */
  private void drainEvents() {
    // A reentrant call, from code run while the lock is held, leaves the drain to its outer caller.
    if (lock.isHeldByCurrentThread()) {
      return;
    }

    lock.lock();
    try {
      if (draining) {
        return;
      }
      draining = true;
    } finally {
      lock.unlock();
    }

    try {
      while (true) {
        List<Runnable> batch;

        lock.lock();
        try {
          if (outbox.isEmpty()) {
            draining = false;
            return;
          }

          batch = new ArrayList<>(outbox);
          outbox.clear();
        } finally {
          lock.unlock();
        }

        batch.forEach(listenerQueue::submit);
      }
    } catch (Throwable t) {
      lock.lock();
      try {
        draining = false;
      } finally {
        lock.unlock();
      }
      throw t;
    }
  }

  private void recordError(Throwable t) {
    lock.lock();
    try {
      recordErrorLocked(t);
    } finally {
      lock.unlock();
    }

    drainEvents();
  }

  private void recordErrorLocked(Throwable t) {
    lastError = errorDiagnostic(t);
    commitEventLocked(l -> l.onError(t));
  }

  private static String errorDiagnostic(Throwable t) {
    return t.getMessage() != null ? t.getMessage() : t.toString();
  }

  // endregion

  // region Threads

  /** Run {@code task} on the callback executor, or on this thread if the executor refuses it. */
  private void dispatch(Runnable task) {
    Runnable managed = asManagerCode(task);

    try {
      executor.execute(managed);
    } catch (RuntimeException e) {
      managed.run();
    }
  }

  /** Mark {@code task} as the manager's own code while it runs, for {@link #shutdown()}. */
  private Runnable asManagerCode(Runnable task) {
    return () -> {
      if (runningManagerCode.get() != null) {
        task.run();
        return;
      }

      runningManagerCode.set(Boolean.TRUE);
      try {
        task.run();
      } finally {
        runningManagerCode.remove();
      }
    };
  }

  private boolean isRunningManagerCode() {
    return runningManagerCode.get() != null;
  }

  private boolean inEventLoop() {
    for (EventExecutor loop : eventLoop) {
      if (loop.inEventLoop()) {
        return true;
      }
    }

    return false;
  }

  private static @Nullable Throwable awaitQuietly(CompletableFuture<?> future) {
    try {
      future.join();
      return null;
    } catch (CompletionException e) {
      return e.getCause() != null ? e.getCause() : e;
    } catch (CancellationException e) {
      return e;
    }
  }

  private static Exception asException(@Nullable Throwable t) {
    if (t instanceof Exception e) {
      return e;
    } else if (t instanceof Error e) {
      throw e;
    } else {
      return new IllegalStateException("ReverseConnectManager startup failed", t);
    }
  }

  /**
   * Complete once the operating system has released a closed listener's socket.
   *
   * <p>A closed {@link NioServerSocketChannel} keeps its port until the event loop's next selector
   * pass: the JDK's selector deregisters the channel's key, then closes its descriptor, in one call
   * on the event-loop thread. Checking on that same thread therefore cannot land between the two.
   * The check repeats each millisecond until it succeeds; the stop's deadline bounds the wait.
   */
  private static CompletableFuture<Void> awaitSocketReleased(Channel channel) {
    CompletableFuture<Void> released = new CompletableFuture<>();

    if (!(channel instanceof ListenerChannel listenerChannel)) {
      released.complete(null);
      return released;
    }

    EventLoop loop;
    try {
      loop = channel.eventLoop();
    } catch (IllegalStateException neverRegistered) {
      // A socket never registered with a selector is closed outright.
      released.complete(null);
      return released;
    }

    // A loop that terminates closes its selector, which releases every socket registered with it.
    io.netty.util.concurrent.Future<?> termination = loop.terminationFuture();
    FutureListener<Object> onTermination = f -> released.complete(null);
    termination.addListener(onTermination);
    released.whenComplete((v, ex) -> termination.removeListener(onTermination));

    if (loop.inEventLoop()) {
      checkSocketReleased(listenerChannel, loop, released);
    } else {
      try {
        loop.execute(() -> checkSocketReleased(listenerChannel, loop, released));
      } catch (RejectedExecutionException e) {
        // The loop is shutting down; its termination completes the future.
      }
    }

    return released;
  }

  private static void checkSocketReleased(
      ListenerChannel channel, EventLoop loop, CompletableFuture<Void> released) {

    if (channel.isSocketReleased()) {
      released.complete(null);
      return;
    }

    try {
      loop.schedule(() -> checkSocketReleased(channel, loop, released), 1, TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      // The loop is shutting down; its termination completes the future.
    }
  }

  // endregion

  // region Snapshots

  private ReverseConnectManagerSnapshot managerSnapshotLocked() {
    return new ReverseConnectManagerSnapshot(
        state == State.STARTING || state == State.RUNNING,
        listenerStates.stream().map(this::listenerSnapshotLocked).toList(),
        pendingCandidates.values().stream().map(Candidate::snapshot).toList(),
        new ArrayList<>(acceptedCandidates),
        new ArrayList<>(rejectedCandidates),
        acceptedCount,
        claimedCount,
        rejectedCount,
        expiredCount,
        lastError);
  }

  private ReverseConnectListenerSnapshot listenerSnapshotLocked(ListenerState listener) {
    int pendingCount = 0;
    for (Candidate candidate : pendingCandidates.values()) {
      if (candidate.listener == listener) {
        pendingCount++;
      }
    }

    Channel channel = listener.channel;
    boolean bound = listener.announced && channel != null && channel.isOpen();

    return new ReverseConnectListenerSnapshot(
        listener.bindAddress,
        listener.boundAddress,
        bound,
        listener.acceptedCount,
        listener.claimedCount,
        listener.rejectedCount,
        listener.expiredCount,
        pendingCount,
        listener.lastError);
  }

  private void retainSnapshotLocked(
      Deque<ReverseConnectCandidateSnapshot> snapshots, ReverseConnectCandidateSnapshot snapshot) {

    if (maxRetainedCandidateSnapshots == 0) {
      return;
    }

    while (snapshots.size() >= maxRetainedCandidateSnapshots) {
      snapshots.removeFirst();
    }

    snapshots.addLast(snapshot);
  }

  // endregion

  private void closeWithError(
      Channel channel, @Nullable StatusCode statusCode, @Nullable String diagnostic) {

    if (!channel.isOpen()) {
      return;
    }

    StatusCode actualStatusCode =
        statusCode != null ? statusCode : new StatusCode(StatusCodes.Bad_TcpInternalError);
    String actualDiagnostic = diagnostic != null ? diagnostic : "reverse-connect candidate closed";

    ByteBuf errorBuffer = null;

    try {
      errorBuffer =
          TcpMessageEncoder.encode(new ErrorMessage(actualStatusCode.value(), actualDiagnostic));

      ScheduledFuture<?> forcedCloseFuture =
          scheduler.schedule(() -> channel.close(), 2, TimeUnit.SECONDS);

      channel.closeFuture().addListener(f -> forcedCloseFuture.cancel(false));
      ChannelFuture writeFuture = channel.writeAndFlush(errorBuffer);
      errorBuffer = null;
      writeFuture.addListener((ChannelFutureListener) f -> channel.close());
    } catch (Exception e) {
      if (errorBuffer != null && errorBuffer.refCnt() > 0) {
        errorBuffer.release();
      }

      logger.debug("Error while writing reverse-connect TCP error message.", e);
      channel.close();
    }
  }

  private static StatusCode statusCode(Throwable t) {
    if (t instanceof UaException ex) {
      return ex.getStatusCode();
    } else if (t.getCause() instanceof UaException ex) {
      return ex.getStatusCode();
    } else {
      return new StatusCode(StatusCodes.Bad_TcpMessageTypeInvalid);
    }
  }

  private enum State {
    NEW,
    STARTING,
    RUNNING,
    STOPPING,
    STOPPED
  }

  private enum ListenerPhase {
    UNBOUND,
    BINDING,
    BOUND,
    CLOSING,
    CLOSED
  }

  /** A candidate's phase, finer than the public state it reports. */
  private enum Phase {
    AWAITING_HELLO(ReverseConnectCandidateState.WAITING_FOR_REVERSE_HELLO),
    VERIFYING(ReverseConnectCandidateState.WAITING_FOR_REVERSE_HELLO),
    MATCHING(ReverseConnectCandidateState.PENDING),
    HELD(ReverseConnectCandidateState.PENDING),
    CLAIMED(ReverseConnectCandidateState.CLAIMED),
    REJECTED(ReverseConnectCandidateState.REJECTED),
    EXPIRED(ReverseConnectCandidateState.EXPIRED),
    CLOSED(ReverseConnectCandidateState.CLOSED);

    final ReverseConnectCandidateState state;

    Phase(ReverseConnectCandidateState state) {
      this.state = state;
    }

    boolean isClaimable() {
      return state == ReverseConnectCandidateState.PENDING;
    }

    boolean isTerminal() {
      return state != ReverseConnectCandidateState.WAITING_FOR_REVERSE_HELLO
          && state != ReverseConnectCandidateState.PENDING;
    }
  }

  private enum Match {
    YES,
    NO,
    FAILED
  }

  private record RetiringListener(ListenerState listener, @Nullable Channel channel) {}

  private record StopWork(List<RetiringListener> listeners, List<Channel> channels) {}

  static final class SelectorRegistration {

    final UUID id = UUID.randomUUID();
    final ReverseConnectSelector selector;
    final CompletableFuture<ReverseConnectConnection> connectionFuture = new CompletableFuture<>();

    SelectorRegistration(ReverseConnectSelector selector) {
      this.selector = selector;
    }
  }

  private static final class ListenerState {

    final InetSocketAddress bindAddress;

    // Completes once the channel has closed and its socket is released, or with the close failure.
    final CompletableFuture<Void> closed = new CompletableFuture<>();

    ListenerPhase phase = ListenerPhase.UNBOUND;
    @Nullable Channel channel;
    @Nullable SocketAddress boundAddress;
    boolean announced;
    long acceptedCount;
    long claimedCount;
    long rejectedCount;
    long expiredCount;
    @Nullable String lastError;

    ListenerState(InetSocketAddress bindAddress) {
      this.bindAddress = bindAddress;
    }
  }

  private static final class Candidate {

    final UUID id = UUID.randomUUID();
    final ListenerState listener;
    final Channel channel;
    final @Nullable SocketAddress remoteAddress;
    final @Nullable SocketAddress localAddress;
    final Instant acceptedAt = Instant.now();

    Phase phase = Phase.AWAITING_HELLO;
    @Nullable String serverUri;
    @Nullable String endpointUrl;
    @Nullable Instant reverseHelloReceivedAt;
    @Nullable Instant completedAt;
    @Nullable ReverseConnectRejectionReason rejectionReason;
    @Nullable StatusCode rejectionStatusCode;
    @Nullable String diagnostic;
    @Nullable ScheduledFuture<?> expiry;

    Candidate(ListenerState listener, Channel channel) {
      this.listener = listener;
      this.channel = channel;
      this.remoteAddress = channel.remoteAddress();
      this.localAddress = channel.localAddress();
    }

    ReverseConnectCandidateSnapshot snapshot() {
      return new ReverseConnectCandidateSnapshot(
          id,
          phase.state,
          serverUri,
          endpointUrl,
          remoteAddress,
          localAddress,
          acceptedAt,
          reverseHelloReceivedAt,
          completedAt,
          rejectionReason,
          rejectionStatusCode,
          diagnostic);
    }
  }

  /** A listener channel that can tell when the operating system has released its socket. */
  private static final class ListenerChannel extends NioServerSocketChannel {

    /** Call on the channel's event loop. */
    boolean isSocketReleased() {
      ServerSocketChannel socket = javaChannel();

      return !socket.isOpen() && !socket.isRegistered();
    }
  }

  private final class ReverseHelloHandler extends ByteToMessageDecoder {

    private final Candidate candidate;
    private final AtomicBoolean firstMessageReceived = new AtomicBoolean(false);
    private @Nullable ScheduledFuture<?> firstMessageTimeoutFuture;

    ReverseHelloHandler(Candidate candidate) {
      this.candidate = candidate;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
      firstMessageTimeoutFuture =
          scheduler.schedule(
              () -> {
                if (!firstMessageReceived.get()) {
                  onFirstMessageTimeout(candidate.id);
                }
              },
              firstMessageTimeout.toMillis(),
              TimeUnit.MILLISECONDS);
    }

    @Override
    protected void handlerRemoved0(ChannelHandlerContext ctx) throws Exception {
      firstMessageReceived.set(true);
      cancelFirstMessageTimeout();

      super.handlerRemoved0(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      firstMessageReceived.set(true);
      cancelFirstMessageTimeout();

      super.channelInactive(ctx);
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf buffer, List<Object> out)
        throws Exception {

      if (buffer.readableBytes() < UACP_HEADER_LENGTH) {
        return;
      }

      int messageLength = getMessageLength(buffer);
      if (buffer.readableBytes() < messageLength) {
        return;
      }

      // Only a complete first frame satisfies the first-message deadline. Once the full declared
      // frame is available, mark it before validation so malformed complete frames cannot race a
      // concurrent timeout and be reported as FIRST_MESSAGE_TIMEOUT.
      firstMessageReceived.set(true);
      cancelFirstMessageTimeout();

      MessageType messageType = MessageType.fromMediumInt(buffer.getMediumLE(buffer.readerIndex()));
      char chunkType = (char) buffer.getByte(buffer.readerIndex() + 3);

      if (messageType != MessageType.ReverseHello || chunkType != 'F') {
        throw new UaException(
            StatusCodes.Bad_TcpMessageTypeInvalid,
            "expected ReverseHello RHE/F, received " + messageType + "/" + chunkType);
      }

      ReverseHelloMessage reverseHello =
          TcpMessageDecoder.decodeReverseHello(buffer.readSlice(messageLength));

      ctx.pipeline().remove(this);

      onReverseHello(candidate, reverseHello);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      firstMessageReceived.set(true);
      cancelFirstMessageTimeout();

      onFirstMessageException(candidate, cause);
    }

    private void cancelFirstMessageTimeout() {
      ScheduledFuture<?> timeoutFuture = firstMessageTimeoutFuture;
      if (timeoutFuture != null) {
        timeoutFuture.cancel(false);
        firstMessageTimeoutFuture = null;
      }
    }

    private int getMessageLength(ByteBuf buffer) throws UaException {
      long messageLength = buffer.getUnsignedIntLE(buffer.readerIndex() + 4);

      if (messageLength < UACP_HEADER_LENGTH) {
        firstMessageReceived.set(true);
        cancelFirstMessageTimeout();
        throw new UaException(
            StatusCodes.Bad_DecodingError, "invalid ReverseHello message length: " + messageLength);
      }

      if (messageLength > MAX_REVERSE_HELLO_MESSAGE_SIZE) {
        firstMessageReceived.set(true);
        cancelFirstMessageTimeout();
        throw new UaException(
            StatusCodes.Bad_TcpMessageTooLarge,
            "ReverseHello message length exceeds maximum: " + messageLength);
      }

      return (int) messageLength;
    }
  }
}
