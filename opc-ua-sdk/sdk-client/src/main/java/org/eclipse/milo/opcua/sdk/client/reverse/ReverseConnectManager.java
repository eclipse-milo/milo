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
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.FutureListener;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.ImmediateEventExecutor;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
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
 * in order. Every caller gets the outcome of the same startup, which completes once every listener
 * is bound. If one cannot bind, the manager stops, and the startup fails once that stop is over.
 * {@link #shutdownAsync()} closes the listeners and every socket they accepted that no one has
 * claimed, and cancels waiting registrations. Every caller gets the outcome of the same stop, which
 * completes once each listener's socket is closed and released by the operating system, each of
 * those accepted sockets is closed, and the manager's last listener callback has returned.
 *
 * <p>{@link #startup()} and {@link #shutdown()} request the same operations and wait for their
 * outcomes, for independent callers. Code the manager runs, such as listener callbacks, the
 * verifier, selectors, and continuations of the manager's futures, composes with the asynchronous
 * forms instead, just as a Netty handler does not call {@code close().sync()}: the work it would
 * wait for can be queued behind it. The blocking forms refuse only on the manager's own event loops
 * and its own threads, where the wait could never end, by requesting the operation and then
 * throwing; they promise nothing on other executors' threads.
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
 * newly verified candidate, listener callbacks, and the completion of claims and lifecycle futures
 * run on the callback executor set by {@link ReverseConnectManagerBuilder#setExecutor}, or on a
 * daemon thread of the manager's own if that executor refuses a task. The verifier and those
 * selectors run one candidate at a time. A selector matched against the candidates already pending
 * runs on the thread that registers it.
 *
 * <p>Listener callbacks are serialized and arrive in the order the manager's state changed: a
 * listener's bound event before any of its candidates, and for each candidate accepted, then
 * pending if it had to wait, then exactly one terminal event. No callback arrives after the stop
 * completes. Callbacks may call {@link #claim(UUID)}, {@link #reject(UUID, StatusCode, String)},
 * {@link #snapshot()}, and {@link #registerSelector(ReverseConnectSelector)}.
 */
public final class ReverseConnectManager implements AutoCloseable {

  private static final int UACP_HEADER_LENGTH = 8;
  private static final int MAX_REVERSE_HELLO_MESSAGE_SIZE = UACP_HEADER_LENGTH + (2 * (4 + 4096));

  /**
   * Whether listeners set {@code SO_REUSEADDR}: on Linux and macOS, where it has its POSIX meaning.
   * Windows gives it another, which lets a socket bind a port already in use; there the JDK binds
   * for exclusive use instead, unless told not to, and the option keeps its default.
   */
  private static final boolean POSIX_ADDRESS_REUSE =
      isLinuxOrMacOs(System.getProperty("os.name", ""));

  /** The candidate an accepted child channel belongs to, from the moment it is accepted. */
  private static final AttributeKey<Candidate> CANDIDATE =
      AttributeKey.valueOf(ReverseConnectManager.class, "candidate");

  private final Logger logger = LoggerFactory.getLogger(getClass());

  /*
   * Threading model:
   *
   * lock is a short state lock. It guards every mutable field below, including those of Candidate,
   * ListenerState, SerialLane and Stop, and it is never held across a wait, while user code runs,
   * or while Netty does I/O. A ReentrantLock rather than a monitor lets virtual-thread callers park
   * without pinning their carrier.
   *
   * Each transition commits its listener event, or a future completion that must follow it, to the
   * events lane while it holds the lock. Work for the verifier and selectors is committed the same
   * way to the matching lane. Every path that changes state calls afterChange() once it has
   * unlocked, which starts a lane that has work and is idle. A lane runs its tasks one at a time, in
   * commit order, on the callback executor, so listeners hear transitions in the order they were
   * made.
   *
   * Netty threads and timers only record what happened: an accepted socket, a decoded ReverseHello,
   * a close, a timer's expiry. Nothing the manager runs on an event loop calls user code or waits.
   *
   * A resource is owned from the moment it exists. A listener is reserved as BINDING before bind()
   * is called. A child channel is owned from the moment its listener accepts it, before Netty
   * registers it with a child event loop, until its close future completes or a claim hands it
   * over, whether or not a stop is under way. A stop waits for the result of each close it asks
   * for, and settles once, when it has them all. It has no deadline.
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

  private final ChannelInitializer<SocketChannel> childInitializer =
      new ChannelInitializer<>() {
        @Override
        protected void initChannel(SocketChannel channel) {
          onChildRegistered(channel);
        }
      };

  // Completed through the events lane, after the events committed before them.
  private final CompletableFuture<Void> startupFuture = new CompletableFuture<>();
  private final CompletableFuture<Void> shutdownFuture = new CompletableFuture<>();

  // Everything the manager runs on the callback executor runs on one of these lanes. Each runs one
  // task at a time, and has one fallback thread of its own for when the executor refuses it, so
  // the manager never has more than three threads, and no lane waits behind another: the stop's
  // completion on the events lane never waits behind a verifier or a slow registration.
  private final SerialLane events = new SerialLane("event");
  private final SerialLane matching = new SerialLane("matching");
  private final SerialLane deliveries = new SerialLane("delivery");

  private State state = State.NEW;
  private @Nullable Stop stop;
  private @Nullable Throwable startupFailure;

  private final Map<UUID, Candidate> candidates = new LinkedHashMap<>();
  private final Map<UUID, Candidate> pendingCandidates = new LinkedHashMap<>();
  private final Set<Channel> ownedChannels = new HashSet<>();
  private final Map<UUID, SelectorRegistration> selectorRegistrations = new LinkedHashMap<>();
  private final List<ScheduledFuture<?>> obsoleteExpiries = new ArrayList<>();
  private final Deque<ReverseConnectCandidateSnapshot> acceptedCandidates = new ArrayDeque<>();
  private final Deque<ReverseConnectCandidateSnapshot> rejectedCandidates = new ArrayDeque<>();
  private List<ReverseConnectListener> listeners = List.of();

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
   * <p>This is {@link #startupAsync()} for an independent caller, one whose thread nothing in the
   * startup depends on: it waits for the outcome. Listener callbacks, verifiers, selectors, and
   * continuations of the manager's futures use {@link #startupAsync()} instead. So does code on any
   * other executor that the startup could need; this method cannot tell, and promises nothing
   * there. Only on one of the manager's own event loops, or its own threads, where the wait could
   * never end, does it refuse: it requests the startup and then throws.
   *
   * <p>If a listener fails to bind, its snapshot records the diagnostic, the manager stops, and the
   * exception is thrown once the stop is over. An interrupt while waiting stops the manager the
   * same way before {@link InterruptedException} is thrown, so a failed startup leaves no listener
   * open.
   *
   * @throws IllegalStateException if the manager has already been stopped, or if called on one of
   *     the threads where it refuses, after requesting the startup.
   * @throws InterruptedException if the calling thread is interrupted while waiting.
   * @throws Exception if a listener fails to bind, or the manager is shut down during startup.
   */
  public void startup() throws Exception {
    CompletableFuture<Void> started = startupAsync();

    if (onOwnThread()) {
      throw new IllegalStateException(
          "startup() cannot wait on the manager's own event loop or thread, where the wait could"
              + " never end; the startup was requested, and startupAsync() reports its outcome");
    }

    try {
      started.get();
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
   * <p>Listeners bind in the order they were configured. The first call starts the binds; every
   * call while the manager is starting or running returns the outcome of that same startup. It
   * completes after every listener is bound and its {@link ReverseConnectListener#onListenerBound}
   * callback has returned. If a listener fails to bind, the manager stops, and the startup fails
   * with that error once the stop is over. A {@link #shutdownAsync()} during startup fails it with
   * a {@link CancellationException} the same way.
   *
   * <p>The bootstrap customizer runs on the thread that first calls this method, before it returns.
   *
   * <p>Once a startup has failed, every later call returns that same failure, and requests nothing.
   *
   * @return a future for the startup's outcome. It fails with {@link IllegalStateException} if the
   *     manager was stopped without a startup having failed.
   */
  public CompletableFuture<Void> startupAsync() {
    lock.lock();
    try {
      // A startup that failed, or that a stop interrupted, reports its own failure to every caller,
      // during the stop and after it.
      if (state == State.STARTING || state == State.RUNNING || startupFailure != null) {
        return startupFuture.copy();
      } else if (state != State.NEW) {
        return CompletableFuture.failedFuture(
            new IllegalStateException("ReverseConnectManager cannot be restarted"));
      }

      state = State.STARTING;
    } finally {
      lock.unlock();
    }

    List<ServerBootstrap> bootstraps = new ArrayList<>();
    for (ListenerState listener : listenerStates) {
      try {
        bootstraps.add(newServerBootstrap(listener));
      } catch (Throwable t) {
        failStartup(listener, t);
        return startupFuture.copy();
      }
    }

    bindNext(bootstraps, 0);

    return startupFuture.copy();
  }

  /**
   * Stop all listeners and close unclaimed candidates, and wait until the stop is complete.
   *
   * <p>This is {@link #shutdownAsync()} for an independent caller, one whose thread nothing in the
   * stop depends on. On return, every listener socket is closed and released, every accepted socket
   * no one claimed is closed, waiting registrations have been cancelled, and no further listener
   * callback will arrive. Listener callbacks, verifiers, selectors, and continuations of the
   * manager's futures use {@link #shutdownAsync()} instead. So does code on any other executor that
   * the stop could need; this method cannot tell, and promises nothing there. Only on one of the
   * manager's own event loops, or its own threads, where the wait could never end, does it refuse:
   * it requests the stop and then throws.
   *
   * @throws IllegalStateException if called on one of the threads where it refuses, after
   *     requesting the stop.
   * @throws RuntimeException if a socket failed to close, or the stop did not finish in time.
   */
  public void shutdown() {
    CompletableFuture<Void> stopped = shutdownAsync();

    if (onOwnThread()) {
      throw new IllegalStateException(
          "shutdown() cannot wait on the manager's own event loop or thread, where the wait could"
              + " never end; the stop was requested, and shutdownAsync() reports its outcome");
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
   * <p>The first call starts the stop; every call returns the outcome of that same stop. It
   * completes once each listener socket is closed and released by the operating system, each
   * accepted socket that no one claimed is closed, and the manager's last listener callback has
   * returned. A failure to close one socket does not stop the others from closing.
   *
   * <p>The stop fails with the close failure if one socket failed to close, or with a {@link
   * UaException} carrying every distinct close failure as a suppressed exception if several did,
   * naming the listener addresses that may still be bound and the accepted sockets still open. An
   * accepted socket that failed to close stays the manager's.
   *
   * <p>The stop has no deadline: it waits as long as its closes take. Each finishes by itself on an
   * event loop that runs, as Netty's own {@code close()} does; a handler that never completes a
   * close it was given, or one that never passes an accepted channel on, keeps the stop waiting. A
   * caller that wants a bound puts it on the future it got, with {@code orTimeout} or {@code
   * get(timeout)}. That ends this caller's wait, and no one else's; the stop goes on.
   *
   * <p>Only the listeners' addresses are promised free. An accepted socket is closed, but the
   * operating system can keep the connection for a while after, and the manager does not wait for
   * that. On Linux and macOS the listeners set {@code SO_REUSEADDR}, which their accepted sockets
   * inherit, so such a connection does not keep a new listener from binding the same address. On
   * Windows the manager leaves the option at its default. There the JDK binds listeners for
   * exclusive use, unless {@code sun.net.useExclusiveBind} is false, so that no other socket can
   * take their port, and such a connection can keep the address until Windows releases it. A
   * connection someone claimed is theirs to close, and another process can still hold an address.
   *
   * @return a future for the stop's outcome.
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
    afterChange();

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
   * claim it after. Later candidates are matched once their {@code ReverseHello} is verified, on
   * the callback executor. The registration stays active until a candidate matches, the
   * registration is closed, or the manager shuts down.
   *
   * <p>A claim completes the registration's future on the callback executor. Closing the
   * registration completes it on the closing thread, and a registration made after shutdown is
   * returned already failed.
   *
   * @param selector the selector used to claim a candidate.
   * @return the one-shot registration.
   */
  public ReverseConnectRegistration registerSelector(ReverseConnectSelector selector) {
    return registerSelector(selector, registration -> {});
  }

  /**
   * Register a one-shot selector, and hand its registration to {@code beforeMatching}, on the
   * calling thread, before any candidate is matched against it.
   *
   * <p>The registration becomes active, and visible to candidates, only once {@code beforeMatching}
   * returns. A caller that may decide to cancel while the selector is matched, as a transport that
   * disconnects does, takes the registration here: a close before activation means it never becomes
   * active, and after it a close and a claim contend under the manager's lock, and exactly one of
   * them wins. If {@code beforeMatching} throws, the registration is closed and the exception is
   * rethrown.
   */
  ReverseConnectRegistration registerSelector(
      ReverseConnectSelector selector, Consumer<ReverseConnectRegistration> beforeMatching) {

    SelectorRegistration registration = new SelectorRegistration(selector);
    ReverseConnectRegistration published = new ReverseConnectRegistration(this, registration);

    registration.connectionFuture.whenComplete(
        (connection, failure) -> {
          if (failure != null) {
            unregisterSelector(registration);
          }
        });

    // Handed over before it is active, so no candidate can match a registration its caller does
    // not hold yet. One closed here never becomes active; if the callback throws, nothing was.
    try {
      beforeMatching.accept(published);
    } catch (RuntimeException | Error e) {
      published.close();
      throw e;
    }

    List<Candidate> pending = new ArrayList<>();
    List<ReverseConnectCandidateSnapshot> snapshots = new ArrayList<>();
    boolean waiting;

    lock.lock();
    try {
      waiting = state != State.STOPPING && state != State.STOPPED;

      if (waiting && !registration.ended) {
        selectorRegistrations.put(registration.id, registration);

        // Taken with the insertion, so each candidate is matched against this selector exactly
        // once: by this scan if it is already claimable, or by its own matching if not.
        for (Candidate candidate : candidates.values()) {
          if (candidate.phase.isClaimable()) {
            pending.add(candidate);
            snapshots.add(candidate.snapshot());
          }
        }
      }
    } finally {
      lock.unlock();
    }

    if (!waiting) {
      registration.connectionFuture.completeExceptionally(
          new IllegalStateException("ReverseConnectManager is stopped"));
    }

    for (int i = 0; i < pending.size() && !registration.connectionFuture.isDone(); i++) {
      Match match = matches(registration, snapshots.get(i));

      if (match == Match.FAILED || match == Match.YES && claimFor(registration, pending.get(i))) {
        break;
      }
    }

    return published;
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

    afterChange();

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

  void unregisterSelector(SelectorRegistration registration) {
    boolean cancelled = false;

    lock.lock();
    try {
      selectorRegistrations.remove(registration.id, registration);

      // A registration that has claimed or failed keeps that outcome; one not yet active is closed
      // before it can become so.
      if (!registration.ended) {
        registration.ended = true;
        cancelled = true;
      }
    } finally {
      lock.unlock();
    }

    if (cancelled) {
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

  // region Startup

  private ServerBootstrap newServerBootstrap(ListenerState listener) {
    ServerBootstrap bootstrap =
        new ServerBootstrap()
            .channelFactory(
                (io.netty.channel.ChannelFactory<ListenerChannel>)
                    () ->
                        new ListenerChannel(
                            child -> onChildAccepted(listener, child), this::onChildClosed))
            .group(eventLoop)
            .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childHandler(childInitializer);

    if (POSIX_ADDRESS_REUSE) {
      // Accepted sockets inherit it, so one that the operating system has yet to release does not
      // keep a later listener from binding this address.
      bootstrap.option(ChannelOption.SO_REUSEADDR, true);
    }

    bootstrapCustomizer.accept(bootstrap);

    // Without its initializer the manager could neither read an accepted socket nor close it.
    if (bootstrap.config().childHandler() != childInitializer) {
      throw new IllegalStateException(
          "a bootstrap customizer must not replace the child handler: the manager handles each"
              + " accepted channel until it is claimed");
    }

    // A listener accepts nothing until its bound event is committed, so no candidate event can
    // precede it. The customizer's own read setting applies once the listener is bound.
    listener.autoRead =
        !Boolean.FALSE.equals(bootstrap.config().options().get(ChannelOption.AUTO_READ));

    return bootstrap.option(ChannelOption.AUTO_READ, false);
  }

  private void bindNext(List<ServerBootstrap> bootstraps, int index) {
    ListenerState listener = null;

    lock.lock();
    try {
      if (state != State.STARTING) {
        // A stop owns the rest of startup, and completes startupFuture when it settles.
        return;
      }

      if (index == bootstraps.size()) {
        state = State.RUNNING;
        events.addLocked(() -> startupFuture.complete(null));
      } else {
        listener = listenerStates.get(index);
        listener.phase = ListenerPhase.BINDING;
      }
    } finally {
      lock.unlock();
    }

    if (listener == null) {
      afterChange();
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
    boolean retired;

    lock.lock();
    try {
      listener.channel = channel;

      // A stop that began while bind() ran retired this listener, but could not see its channel.
      retired = listener.phase == ListenerPhase.CLOSING;

      if (channel == null && !retired) {
        listener.phase = ListenerPhase.UNBOUND;
      }
    } finally {
      lock.unlock();
    }

    if (retired) {
      if (channel != null) {
        closeListener(listener, channel);
      } else {
        onListenerClosed(listener, null);
      }
    } else if (bindFuture != null) {
      ListenerState bound = listener;
      whenDone(bindFuture, f -> onBindComplete(bootstraps, index, bound, f));
    } else {
      failStartup(listener, requireNonNull(bindError));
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
      if (listener.autoRead) {
        channel.config().setAutoRead(true);
      }
      afterChange();
      bindNext(bootstraps, index + 1);
    }
  }

  private void failStartup(ListenerState listener, Throwable cause) {
    StopWork work = null;

    lock.lock();
    try {
      // A failure after a stop began is that stop's doing, and not a startup error.
      if (state == State.STARTING) {
        listener.lastError = errorDiagnostic(cause);
        recordErrorLocked(cause);

        work = beginStopLocked(cause);
      }
    } finally {
      lock.unlock();
    }

    runStop(work);
    afterChange();
  }

  // endregion

  // region Stop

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
    Stop retiring = new Stop();
    stop = retiring;

    List<ListenerChannelRef> listenersToClose = new ArrayList<>();
    for (ListenerState listener : listenerStates) {
      if (listener.phase == ListenerPhase.BINDING || listener.phase == ListenerPhase.BOUND) {
        listener.phase = ListenerPhase.CLOSING;
        retiring.listeners.add(listener);

        // A listener without a channel is still inside bind(); bindNext() closes what it returns.
        Channel channel = listener.channel;
        if (channel != null) {
          listenersToClose.add(new ListenerChannelRef(listener, channel));
        }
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

    // The stop waits on every child it owns. One still waiting to register has its close requested
    // by onChildRegistered, once it can be.
    List<Channel> childrenToClose = new ArrayList<>();
    for (Channel channel : ownedChannels) {
      retiring.children.add(channel);

      Candidate candidate = channel.attr(CANDIDATE).get();
      if (candidate != null && candidate.registered) {
        childrenToClose.add(channel);
      }
    }

    List<SelectorRegistration> cancelled = List.copyOf(selectorRegistrations.values());
    selectorRegistrations.clear();

    if (!cancelled.isEmpty()) {
      CancellationException stopped = new CancellationException("ReverseConnectManager stopped");
      events.addLocked(
          () -> cancelled.forEach(r -> r.connectionFuture.completeExceptionally(stopped)));
    }

    return new StopWork(retiring, listenersToClose, childrenToClose);
  }

  private void runStop(@Nullable StopWork work) {
    if (work == null) {
      return;
    }

    for (ListenerChannelRef ref : work.listeners()) {
      closeListener(ref.listener(), ref.channel());
    }

    for (Channel child : work.children()) {
      requestChildClose(child, work.stop());
    }

    lock.lock();
    try {
      settleIfDoneLocked();
    } finally {
      lock.unlock();
    }
  }

  private void closeListener(ListenerState listener, Channel channel) {
    closeOnLoop(channel)
        .addListener(
            closed -> {
              if (closed.isSuccess()) {
                awaitSocketReleased(listener, channel);
              } else {
                onListenerClosed(listener, closed.cause());
              }
            });
  }

  private void onListenerClosed(ListenerState listener, @Nullable Throwable failure) {
    lock.lock();
    try {
      listener.phase = ListenerPhase.CLOSED;

      Stop current = stop;
      boolean retiring = current != null && current.listeners.remove(listener);

      if (failure != null) {
        listener.lastError = errorDiagnostic(failure);

        if (retiring) {
          current.failed(failure);
          current.unreleased.add(addressOf(listener));
        }
      } else {
        listener.boundAddress = null;

        if (listener.announced) {
          ReverseConnectListenerSnapshot snapshot = listenerSnapshotLocked(listener);
          commitEventLocked(l -> l.onListenerUnbound(snapshot));
        }
      }

      if (retiring) {
        settleIfDoneLocked();
      }
    } finally {
      lock.unlock();
    }

    afterChange();
  }

  // endregion

  // region Child retirement
  //
  // The manager owns an accepted child from the moment its listener accepts it until it closes, or
  // a claim hands it over. Nothing else ends ownership.
  //
  // Two facts are kept apart, and neither waits on a notification that an event loop can lose.
  // The child closed: ChildChannel.doClose() reports it, on whichever thread closes the socket,
  // the moment before its close future completes. That is the child's loop, Netty's global
  // executor for a socket with SO_LINGER set, or the caller whose registration a loop refused. A
  // close the manager requested has its result: the request carries a promise that Netty's global
  // executor notifies, and onChildCloseResult() records the result on the stop that asked. A
  // failed request leaves the child owned and open, so a stop asks again.

  /** Close a child the manager owns, and pass the result to the stop that asked, if any. */
  private void requestChildClose(Channel child, @Nullable Stop requestedBy) {
    closeOnLoop(child).addListener(f -> onChildCloseResult(child, requestedBy, f.cause()));
  }

  /** A close the manager requested has its result. Only a stop records it. */
  private void onChildCloseResult(
      Channel child, @Nullable Stop requestedBy, @Nullable Throwable failure) {

    boolean recorded = false;

    lock.lock();
    try {
      if (requestedBy != null && requestedBy.children.remove(child)) {
        if (failure != null) {
          requestedBy.failed(failure);
        }
        settleIfDoneLocked();
        recorded = true;
      }
    } finally {
      lock.unlock();
    }

    if (failure != null && !recorded) {
      logger.debug("A close the manager requested failed: {}", child, failure);
    }

    afterChange();
  }

  /** From {@link ChildChannel#doClose()}: the child has closed, by whatever path. */
  private void onChildClosed(Channel child) {
    lock.lock();
    try {
      // A claimed child belongs to its claimer, and a child is retired only once.
      if (ownedChannels.remove(child)) {
        Candidate candidate = requireNonNull(child.attr(CANDIDATE).get());

        if (!candidate.phase.isTerminal()) {
          terminateLocked(
              candidate,
              Phase.CLOSED,
              ReverseConnectRejectionReason.CHANNEL_CLOSED,
              new StatusCode(StatusCodes.Bad_ConnectionClosed),
              "reverse-connect channel closed before it was claimed");
        }

        // No close is ever requested of a child that never registered; its close is its result.
        Stop current = stop;
        if (current != null && !candidate.registered && current.children.remove(child)) {
          settleIfDoneLocked();
        }
      }
    } finally {
      lock.unlock();
    }

    afterChange();
  }

  // endregion

  // region Stop settlement

  /**
   * Finish the stop once it has nothing left to wait for, and seal listener events. This is the
   * only place a stop's outcome is decided.
   */
  private void settleIfDoneLocked() {
    Stop current = stop;
    if (current == null
        || current.settled
        || !current.listeners.isEmpty()
        || !current.children.isEmpty()) {

      return;
    }

    current.settled = true;
    state = State.STOPPED;

    Throwable failedStop = current.outcome();
    Throwable failedStartup = startupFailure;

    if (failedStartup != null && failedStop != null && failedStop != failedStartup) {
      failedStartup.addSuppressed(failedStop);
    }

    events.addLocked(
        () -> {
          if (failedStartup != null) {
            startupFuture.completeExceptionally(failedStartup);
          }

          if (failedStop != null) {
            shutdownFuture.completeExceptionally(failedStop);
          } else {
            shutdownFuture.complete(null);
          }
        });
  }

  private static boolean isLinuxOrMacOs(String osName) {
    return osName.startsWith("Linux") || osName.startsWith("Mac");
  }

  private static SocketAddress addressOf(ListenerState listener) {
    SocketAddress bound = listener.boundAddress;
    return bound != null ? bound : listener.bindAddress;
  }

  /**
   * Call {@code action} once {@code future} is done.
   *
   * <p>Netty notifies a channel future's listeners on its channel's event loop, and a loop that has
   * shut down loses them: a bind that a shut-down loop refused would never be reported. The loop's
   * termination future is completed by another thread, by when every task the loop accepted has
   * run, so it stands in for a notification the loop lost.
   */
  private static void whenDone(ChannelFuture future, Consumer<ChannelFuture> action) {
    // A registration a loop refused at once is done already, and its loop may be gone.
    if (future.isDone()) {
      action.accept(future);
      return;
    }

    EventLoop loop;
    try {
      loop = future.channel().eventLoop();
    } catch (IllegalStateException neverRegistered) {
      future.addListener(f -> action.accept(future));
      return;
    }

    AtomicBoolean delivered = new AtomicBoolean(false);
    io.netty.util.concurrent.Future<?> termination = loop.terminationFuture();
    FutureListener<Object> onTermination =
        f -> {
          if (future.isDone() && delivered.compareAndSet(false, true)) {
            action.accept(future);
          }
        };

    termination.addListener(onTermination);
    future.addListener(
        f -> {
          termination.removeListener(onTermination);
          if (delivered.compareAndSet(false, true)) {
            action.accept(future);
          }
        });
  }

  /**
   * Close {@code channel} on its own event loop, and return the result.
   *
   * <p>Netty notifies a future's listeners on its executor, and a channel's loop that has ended
   * loses them. The result here is a promise of the manager's own whose listeners run on the thread
   * that completes it, so it reaches them however the close goes: on the loop, or off it, as Netty
   * closes a socket with {@code SO_LINGER} set on its global executor. A loop that refuses the
   * request is a result too: one that is full reports its refusal, and one that is ending closes
   * every channel registered with it, so the result is then the channel's own state.
   */
  private static ChannelFuture closeOnLoop(Channel channel) {
    ChannelPromise result = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);

    EventLoop loop;
    try {
      loop = channel.eventLoop();
    } catch (IllegalStateException neverRegistered) {
      // Netty closes a channel outright when it cannot register it.
      completeFromState(channel, result);
      return result;
    }

    // Once the loop has ended, the channel's own state is the result, however many closes
    // overlapped: Netty answers a close requested while another is under way through the channel's
    // close future, whose notice the ended loop has lost.
    io.netty.util.concurrent.Future<?> termination = loop.terminationFuture();
    FutureListener<Object> onLoopEnd = f -> completeFromState(channel, result);
    termination.addListener(onLoopEnd);
    result.addListener(f -> termination.removeListener(onLoopEnd));

    if (loop.inEventLoop()) {
      channel.close(result);
    } else {
      try {
        loop.execute(() -> channel.close(result));
      } catch (RejectedExecutionException e) {
        // A loop that is shutting down leaves the result to its end.
        if (!loop.isShuttingDown()) {
          result.tryFailure(e);
        }
      }
    }

    return result;
  }

  /**
   * Complete a close the loop could not run from the channel's state. A channel deregistered from
   * its loop outlives the loop's end, still open.
   */
  private static void completeFromState(Channel channel, ChannelPromise result) {
    if (channel.isOpen()) {
      result.tryFailure(
          new IllegalStateException(channel + " is still open, and its event loop has ended"));
    } else {
      result.trySuccess();
    }
  }

  /**
   * Report a closed listener once the operating system has released its socket.
   *
   * <p>A closed NIO channel keeps its socket until the event loop's next selector pass: the JDK's
   * selector deregisters the channel's key, then closes its descriptor, in one call on the
   * event-loop thread. Checking on that same thread therefore cannot land between the two. The
   * check repeats each millisecond, from the loop's own queue of scheduled tasks, which has no
   * bound, until it succeeds or the loop ends.
   */
  private void awaitSocketReleased(ListenerState listener, Channel channel) {
    AtomicBoolean reported = new AtomicBoolean(false);
    Consumer<@Nullable Throwable> reportOnce =
        failure -> {
          if (reported.compareAndSet(false, true)) {
            onListenerClosed(listener, failure);
          }
        };

    // A customizer that replaced the listener's channel leaves nothing to check.
    if (!(channel instanceof ListenerChannel listenerChannel)) {
      reportOnce.accept(null);
      return;
    }

    EventLoop loop;
    try {
      loop = channel.eventLoop();
    } catch (IllegalStateException neverRegistered) {
      // A socket never registered with a selector is closed outright.
      reportOnce.accept(null);
      return;
    }

    // A loop that ends releases every socket registered with it; one deregistered from it before
    // is left as it was.
    io.netty.util.concurrent.Future<?> termination = loop.terminationFuture();
    FutureListener<Object> onTermination =
        f ->
            reportOnce.accept(
                listenerChannel.isSocketReleased()
                    ? null
                    : new IllegalStateException(
                        channel + " is still open, and its event loop has ended"));
    termination.addListener(onTermination);

    Runnable check =
        new Runnable() {
          @Override
          public void run() {
            if (reported.get()) {
              return;
            }

            if (listenerChannel.isSocketReleased()) {
              termination.removeListener(onTermination);
              reportOnce.accept(null);
            } else {
              try {
                loop.schedule(this, 1, TimeUnit.MILLISECONDS);
              } catch (RejectedExecutionException e) {
                // The loop is shutting down; its termination releases the socket.
              }
            }
          }
        };

    if (loop.inEventLoop()) {
      check.run();
    } else {
      try {
        loop.execute(check);
      } catch (RejectedExecutionException e) {
        if (!loop.isShuttingDown()) {
          // A full loop cannot check its socket; the address may still be bound.
          termination.removeListener(onTermination);
          reportOnce.accept(e);
        }
      }
    }
  }

  // endregion

  // region Candidates

  /** On the listener's event loop, as it accepts a child and before Netty registers the child. */
  private void onChildAccepted(ListenerState listener, Channel child) {
    lock.lock();
    try {
      Candidate candidate = new Candidate(listener, child);
      child.attr(CANDIDATE).set(candidate);

      candidates.put(candidate.id, candidate);
      ownedChannels.add(child);

      acceptedCount++;
      listener.acceptedCount++;

      ReverseConnectCandidateSnapshot snapshot = candidate.snapshot();
      commitEventLocked(l -> l.onCandidateAccepted(snapshot));

      // A listener still accepts while it closes, and after a close that failed. A socket it
      // accepts then ends at once, and is closed once it registers; a stop under way waits on it.
      Stop current = stop;
      if (current != null) {
        terminateLocked(
            candidate,
            Phase.REJECTED,
            ReverseConnectRejectionReason.MANAGER_STOPPED,
            new StatusCode(StatusCodes.Bad_Shutdown),
            "ReverseConnectManager stopped");

        if (!current.settled) {
          current.children.add(child);
        }
      }
    } finally {
      lock.unlock();
    }

    afterChange();
  }

  /** On the child's event loop, once Netty has registered it. */
  private void onChildRegistered(Channel child) {
    Candidate candidate = child.attr(CANDIDATE).get();
    if (candidate == null) {
      child.close();
      return;
    }

    boolean live;
    Stop requestedBy;

    lock.lock();
    try {
      candidate.registered = true;
      live = !candidate.phase.isTerminal();

      Stop current = stop;
      requestedBy = current != null && current.children.contains(child) ? current : null;
    } finally {
      lock.unlock();
    }

    if (live) {
      child.pipeline().addLast(new ReverseHelloHandler(candidate));
    } else {
      // It ended while it waited to register, by a stop or a rejection, and is closed only now.
      requestChildClose(child, requestedBy);
    }
  }

  private void onReverseHello(Candidate candidate, ReverseHelloMessage reverseHello) {
    lock.lock();
    try {
      if (candidate.phase != Phase.AWAITING_HELLO) {
        return;
      }

      candidate.phase = Phase.VERIFYING;
      candidate.serverUri = reverseHello.getServerUri();
      candidate.endpointUrl = reverseHello.getEndpointUrl();
      candidate.reverseHelloReceivedAt = Instant.now();

      matching.addLocked(() -> verifyCandidate(candidate));
    } finally {
      lock.unlock();
    }

    afterChange();
  }

  private void verifyCandidate(Candidate candidate) {
    ReverseConnectCandidateSnapshot snapshot;

    lock.lock();
    try {
      // A stop, a rejection or a close may have ended the candidate while this task was queued.
      if (candidate.phase != Phase.VERIFYING) {
        return;
      }

      snapshot = candidate.snapshot();
    } finally {
      lock.unlock();
    }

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
      registration.ended = true;
      connection = claimLocked(candidate);

      deliveries.addLocked(
          () -> {
            if (!registration.connectionFuture.complete(connection)) {
              logger.debug(
                  "Closing claimed reverse-connect candidate {} because its registration future"
                      + " no longer accepts delivery.",
                  connection.candidateId());
              connection.close();
            }
          });
    } finally {
      lock.unlock();
    }

    afterChange();

    return true;
  }

  private void holdCandidate(Candidate candidate) {
    Candidate replaced = null;
    ReverseConnectCandidateSnapshot rejected = null;
    boolean held = false;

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
        held = true;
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
    if (held && holdPolicy == ReverseConnectHoldPolicy.EXPIRE) {
      scheduleExpiry(candidate);
    }

    afterChange();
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

  /** Schedule a held candidate's expiry, outside the lock, and attach it if the hold remains. */
  private void scheduleExpiry(Candidate candidate) {
    ScheduledFuture<?> expiry;
    try {
      expiry =
          scheduler.schedule(
              () -> expireCandidate(candidate),
              pendingConnectionHoldTime.toMillis(),
              TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      // A hold that cannot be timed must not last forever.
      expireCandidate(candidate);
      return;
    }

    boolean attached;

    lock.lock();
    try {
      attached = candidate.phase == Phase.HELD;
      if (attached) {
        candidate.expiry = expiry;
      }
    } finally {
      lock.unlock();
    }

    if (!attached) {
      expiry.cancel(false);
    }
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

    afterChange();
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

  /**
   * Reject {@code candidate} if it has not ended, and is in {@code requiredPhase} when one is
   * given. An {@code error} is recorded only when the rejection takes effect.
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
      if (!candidate.phase.isTerminal()
          && (requiredPhase == null || candidate.phase == requiredPhase)) {

        if (error != null) {
          recordErrorLocked(error);
        }
        terminateLocked(candidate, Phase.REJECTED, reason, statusCode, diagnostic);
        rejected = true;
      }
    } finally {
      lock.unlock();
    }

    if (rejected) {
      closeWithError(candidate.channel, statusCode, diagnostic);
    }

    afterChange();

    return rejected;
  }

  private ReverseConnectConnection claimLocked(Candidate candidate) {
    candidates.remove(candidate.id);
    pendingCandidates.remove(candidate.id);
    ownedChannels.remove(candidate.channel);
    retireExpiryLocked(candidate);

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
    retireExpiryLocked(candidate);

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

  /** Leave a candidate's expiry for {@link #afterChange()} to cancel, outside the lock. */
  private void retireExpiryLocked(Candidate candidate) {
    ScheduledFuture<?> expiry = candidate.expiry;
    if (expiry != null) {
      obsoleteExpiries.add(expiry);
      candidate.expiry = null;
    }
  }

  private void failRegistration(SelectorRegistration registration, Throwable t) {
    lock.lock();
    try {
      if (selectorRegistrations.remove(registration.id) != null) {
        registration.ended = true;
        recordErrorLocked(t);
        deliveries.addLocked(() -> registration.connectionFuture.completeExceptionally(t));
      }
    } finally {
      lock.unlock();
    }

    afterChange();
  }

  // endregion

  // region Events and threads

  /** Commit a listener event. Nothing is committed once the stop has settled. */
  private void commitEventLocked(Consumer<ReverseConnectListener> event) {
    List<ReverseConnectListener> targets = listeners;

    if (state != State.STOPPED && !targets.isEmpty()) {
      events.addLocked(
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

  private void recordError(Throwable t) {
    lock.lock();
    try {
      recordErrorLocked(t);
    } finally {
      lock.unlock();
    }

    afterChange();
  }

  private void recordErrorLocked(Throwable t) {
    if (state != State.STOPPED) {
      lastError = errorDiagnostic(t);
      commitEventLocked(l -> l.onError(t));
    }
  }

  private static String errorDiagnostic(Throwable t) {
    return t.getMessage() != null ? t.getMessage() : t.toString();
  }

  /**
   * Call after unlocking, at the end of every path that changes state: cancel hold timers that no
   * longer apply, and start each lane that has work and is idle.
   */
  private void afterChange() {
    // A reentrant call, from code run while the lock is held, leaves this to its outer caller.
    if (lock.isHeldByCurrentThread()) {
      return;
    }

    List<ScheduledFuture<?>> cancelled;
    List<SerialLane> idle = new ArrayList<>();

    lock.lock();
    try {
      cancelled = List.copyOf(obsoleteExpiries);
      obsoleteExpiries.clear();

      for (SerialLane lane : List.of(events, deliveries, matching)) {
        if (lane.claimStartLocked()) {
          idle.add(lane);
        }
      }
    } finally {
      lock.unlock();
    }

    cancelled.forEach(expiry -> expiry.cancel(false));

    // Netty's global executor serves every Netty component in the process, and a lingering close
    // or a loop's end reaches the manager there. A lane started from it goes to its own thread
    // first, so that no callback, however the executor runs it, holds up anyone else's close.
    boolean shared = GlobalEventExecutor.INSTANCE.inEventLoop();

    for (SerialLane lane : idle) {
      if (shared) {
        lane.fallback.execute(() -> dispatch(lane));
      } else {
        dispatch(lane);
      }
    }
  }

  /**
   * Run {@code lane} once on the callback executor.
   *
   * <p>If the executor refuses it, the lane runs on its own fallback thread instead, never on this
   * thread, which may be a Netty event loop, and never behind another lane. An executor that runs
   * the lane and then throws cannot make it run twice.
   */
  private void dispatch(SerialLane lane) {
    AtomicBoolean ran = new AtomicBoolean(false);
    Runnable once =
        () -> {
          if (ran.compareAndSet(false, true)) {
            lane.run();
          }
        };

    try {
      executor.execute(once);
    } catch (RuntimeException e) {
      logger.debug("Callback executor refused a task; running it on the manager's own thread.", e);
      lane.fallback.execute(once);
    }
  }

  /**
   * True on one of the manager's own event loops, or its own threads, where waiting for the manager
   * could never end.
   */
  private boolean onOwnThread() {
    if (Thread.currentThread() instanceof ManagerThread thread && thread.manager == this) {
      return true;
    }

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

    if (!channel.isOpen() || !channel.isRegistered()) {
      // A child that has yet to register is closed by onChildRegistered once it does.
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

  private record ListenerChannelRef(ListenerState listener, Channel channel) {}

  private record StopWork(Stop stop, List<ListenerChannelRef> listeners, List<Channel> children) {}

  /**
   * The manager's one stop: what it waits for, and what has failed.
   *
   * <p>Guarded by the manager lock. It settles exactly once, in {@link #settleIfDoneLocked()}, when
   * every listener it retired is released or has failed to close, and every accepted socket it
   * owned has the result of the close it requested, or closed unregistered. It has no deadline.
   */
  private final class Stop {

    final Set<ListenerState> listeners = new LinkedHashSet<>();
    final Set<Channel> children = new HashSet<>();
    final List<Throwable> failures = new ArrayList<>();

    // Listeners whose close failed, so their addresses may still be bound.
    final Set<SocketAddress> unreleased = new LinkedHashSet<>();

    boolean settled = false;

    /** Record a close failure, once even if the same exception reports several failures. */
    void failed(Throwable failure) {
      for (Throwable recorded : failures) {
        if (recorded == failure) {
          return;
        }
      }
      failures.add(failure);
    }

    @Nullable Throwable outcome() {
      if (failures.isEmpty()) {
        return null;
      } else if (failures.size() == 1) {
        return failures.get(0);
      }

      List<String> stillOpen = new ArrayList<>();
      for (Channel child : ownedChannels) {
        if (child.isOpen()) {
          stillOpen.add(child.localAddress() + " from " + child.remoteAddress());
        }
      }

      UaException aggregate =
          new UaException(
              StatusCodes.Bad_UnexpectedError,
              "ReverseConnectManager failed to close "
                  + failures.size()
                  + " sockets; listener addresses that may still be bound: "
                  + unreleased
                  + "; accepted sockets still open: "
                  + stillOpen);
      failures.forEach(aggregate::addSuppressed);
      return aggregate;
    }
  }

  /**
   * Tasks that run one at a time, in the order they were added, on the callback executor.
   *
   * <p>Guarded by the manager lock. Tasks are added while it is held, so their order is commit
   * order; {@link #afterChange()} starts the lane once the lock is released.
   */
  private final class SerialLane implements Runnable {

    private final String name;
    private final Deque<Runnable> tasks = new ArrayDeque<>();
    private boolean running = false;

    // A daemon thread of the manager's own, which exists only while the lane has work there.
    final Executor fallback =
        new ThreadPoolExecutor(
            0,
            1,
            1,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            r -> new ManagerThread(ReverseConnectManager.this, r));

    SerialLane(String name) {
      this.name = name;
    }

    void addLocked(Runnable task) {
      tasks.add(task);
    }

    /** Returns true if the caller must now dispatch this lane, which is marked as running. */
    boolean claimStartLocked() {
      if (running || tasks.isEmpty()) {
        return false;
      }

      running = true;
      return true;
    }

    @Override
    public void run() {
      while (true) {
        Runnable task;

        lock.lock();
        try {
          task = tasks.poll();
          if (task == null) {
            running = false;
            return;
          }
        } finally {
          lock.unlock();
        }

        try {
          task.run();
        } catch (Throwable t) {
          logger.warn("ReverseConnectManager {} task failed.", name, t);
        }
      }
    }
  }

  static final class SelectorRegistration {

    final UUID id = UUID.randomUUID();
    final ReverseConnectSelector selector;
    final CompletableFuture<ReverseConnectConnection> connectionFuture = new CompletableFuture<>();

    // Guarded by the manager lock: it has claimed, failed, or been closed, and is active no more.
    boolean ended;

    SelectorRegistration(ReverseConnectSelector selector) {
      this.selector = selector;
    }
  }

  private static final class ListenerState {

    final InetSocketAddress bindAddress;

    ListenerPhase phase = ListenerPhase.UNBOUND;
    @Nullable Channel channel;
    @Nullable SocketAddress boundAddress;
    boolean announced;
    boolean autoRead = true;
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
    boolean registered;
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

  /** A thread of the manager's own, for work its callback executor refuses. */
  private static final class ManagerThread extends Thread {

    final ReverseConnectManager manager;

    ManagerThread(ReverseConnectManager manager, Runnable task) {
      super(task, "milo-reverse-connect-manager");
      this.manager = manager;
      setDaemon(true);
    }
  }

  /**
   * A listener channel that creates each child itself, as a {@link ChildChannel}, and reports it
   * the moment it accepts it, before Netty hands it to a child event loop to register.
   */
  private static final class ListenerChannel extends NioServerSocketChannel {

    private final Consumer<ChildChannel> onAccepted;
    private final Consumer<Channel> onChildClosed;

    ListenerChannel(Consumer<ChildChannel> onAccepted, Consumer<Channel> onChildClosed) {
      this.onAccepted = onAccepted;
      this.onChildClosed = onChildClosed;
    }

    @Override
    protected int doReadMessages(List<Object> buf) throws Exception {
      java.nio.channels.SocketChannel socket = javaChannel().accept();
      if (socket == null) {
        return 0;
      }

      ChildChannel child;
      try {
        child = new ChildChannel(this, socket, onChildClosed);
      } catch (Throwable t) {
        socket.close();
        throw t;
      }

      onAccepted.accept(child);
      buf.add(child);

      return 1;
    }

    /** True once the operating system has released the socket. Call on the channel's loop. */
    boolean isSocketReleased() {
      ServerSocketChannel socket = javaChannel();

      return !socket.isOpen() && !socket.isRegistered();
    }
  }

  /** An accepted socket that reports its close on every path that closes it. */
  private static final class ChildChannel extends NioSocketChannel {

    private final Consumer<Channel> onClosed;

    ChildChannel(
        Channel parent, java.nio.channels.SocketChannel socket, Consumer<Channel> onClosed) {

      super(parent, socket);
      this.onClosed = onClosed;
    }

    @Override
    protected void doClose() throws Exception {
      try {
        super.doClose();
      } finally {
        onClosed.accept(this);
      }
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
