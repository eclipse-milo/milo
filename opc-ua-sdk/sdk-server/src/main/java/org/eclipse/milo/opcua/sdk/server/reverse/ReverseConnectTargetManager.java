/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.reverse;

import static java.util.Objects.requireNonNull;

import io.netty.channel.Channel;
import io.netty.util.concurrent.BlockingOperationException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.core.util.ExecutionQueue;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttempt;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptEvent;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectParameters;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registry and dialer for server-side Reverse Connect targets.
 *
 * <p>Application code normally reaches the manager through {@link
 * org.eclipse.milo.opcua.sdk.server.OpcUaServer}. For each registered target, the manager dials the
 * client's reverse listener, hands each socket to the normal server SecureChannel path when the
 * client sends {@code Hello}, and closes the sockets it owns when the target is paused, updated,
 * removed, or shut down.
 *
 * <p>While the manager is running and a target is enabled and not paused, the manager follows OPC
 * 10000-6 §7.1.3, Table 78: it keeps one socket open toward the client that has no SecureChannel
 * yet. It dials that socket as soon as there is none, so the target holds a spare while a client's
 * Session is active, and at most one handshake is unfinished at a time. Two things delay a dial:
 *
 * <ul>
 *   <li>after a failed connect, a client {@code ErrorMessage}, or a close before {@code Hello}, the
 *       target's {@link ReverseConnectRetryPolicy} sets the delay;
 *   <li>a pacer lets a few dials through at once and then spaces them at most one per second, or
 *       one per registration period if that is shorter, so neither a client that keeps failing its
 *       handshakes nor a retry policy with short delays can drive a tight dial loop.
 * </ul>
 *
 * <p>{@link #update(ReverseConnectTarget) Updating} a target closes the sockets of its previous
 * configuration that have not received the client's {@code Hello}, keeps the rest, and dials with
 * the new configuration. {@link ReverseConnectTargetHandle#pause() Pausing} closes the same kind of
 * socket and dials nothing more. {@link #remove(UUID) Removal} and {@link #shutdownAsync()
 * shutdown} close every socket the target owns, and complete once those sockets have closed. A
 * socket whose pipeline refuses or holds its close is closed past it by the transport, so every
 * close the manager asks for settles. The manager supports a {@code startup → shutdown → startup}
 * cycle: shutdown keeps the registered targets; until the next {@link #startupAsync() startup},
 * adding or updating a target fails with {@link IllegalStateException}, and a startup fails the
 * same way while a shutdown is still closing sockets.
 *
 * <p>Threading. The manager keeps its state on one serial lane on the server executor; nothing else
 * reads or writes it, and the stack's callbacks only post to it. Every operation has an
 * asynchronous form, which returns a future completed on the server executor. Listener callbacks,
 * retry policies, and other code that runs on the manager's or the transport's threads must use
 * those forms. The blocking forms, such as {@link #addTarget} and {@link #shutdown()}, are for
 * independent callers, and wait. They refuse with {@link BlockingOperationException} where the wait
 * could never end: on the manager's own lane, and on the event loops of the transport it is
 * configured with and of any transport that still has one of its sockets, where those sockets
 * close. They promise nothing about other executors: a task on a single-threaded server executor,
 * for example, must not call them. Listener callbacks run on the server executor, one at a time, in
 * the order the changes happened, and a snapshot read from a callback reflects at least the change
 * the callback reports. {@link ReverseConnectTargetListener#onTargetRemoved} is a removed target's
 * last callback. The manager never shuts down the executor or the scheduler.
 */
public final class ReverseConnectTargetManager {

  /** How many dials the pacer lets through at once before it spaces them. */
  static final int PACER_BURST = 4;

  /** The longest spacing the pacer puts between dials, in milliseconds. */
  static final long PACER_MAX_INTERVAL_MILLIS = 1_000L;

  private final Logger logger = LoggerFactory.getLogger(getClass());

  private final ServerApplicationContext applicationContext;
  private final Supplier<List<EndpointDescription>> endpointDescriptions;
  private final Function<TransportProfile, OpcServerTransport> transportSupplier;
  private final String serverUri;
  private final Executor executor;
  private final ScheduledExecutorService scheduler;
  private final LongSupplier nanoTime;

  private final ExecutionQueue lane;
  private final ExecutionQueue listenerQueue;
  private final List<ReverseConnectTargetListener> listeners = new CopyOnWriteArrayList<>();

  /** Set while this thread runs one of the lane's tasks, so blocking forms can refuse there. */
  private final ThreadLocal<Boolean> onLane = ThreadLocal.withInitial(() -> false);

  /**
   * Each transport that has a socket of the manager's, with the number of its socket records that
   * have not retired. Those sockets close on the transport's event loops, so blocking forms refuse
   * there. A transport leaves when its last record retires. Connect tasks add to it and the lane
   * takes away; blocking forms read it on any thread.
   */
  private final Map<OpcTcpServerTransport, Integer> socketTransports = new ConcurrentHashMap<>();

  /** Published by the lane as it announces each change; read from any thread. */
  private volatile Map<UUID, ReverseConnectTargetSnapshot> published = Map.of();

  // Lane state: only tasks posted to the lane touch these fields.
  private final Map<UUID, Target> targets = new LinkedHashMap<>();
  private final Map<UUID, Target> removing = new LinkedHashMap<>();
  private Lifecycle lifecycle = Lifecycle.NEW;
  private CompletableFuture<Void> stopped = CompletableFuture.completedFuture(null);

  /**
   * Construct a target manager for one server instance.
   *
   * <p>The manager does not take ownership of {@code executor} or {@code scheduler}; the caller
   * remains responsible for shutting them down.
   *
   * @param applicationContext the server application context used by reverse-opened channels.
   * @param endpointDescriptions supplies current endpoint descriptions for target validation.
   * @param transportSupplier supplies the server transport for a transport profile.
   * @param serverUri the server application URI advertised in {@code ReverseHello}.
   * @param executor runs the manager, connect attempts, retry policies, and listener callbacks.
   * @param scheduler fires the timers that delay a target's next connect attempt.
   * @param initialTargets the targets registered when the server is constructed.
   */
  public ReverseConnectTargetManager(
      ServerApplicationContext applicationContext,
      Supplier<List<EndpointDescription>> endpointDescriptions,
      Function<TransportProfile, OpcServerTransport> transportSupplier,
      String serverUri,
      ExecutorService executor,
      ScheduledExecutorService scheduler,
      Collection<ReverseConnectTarget> initialTargets) {

    this(
        applicationContext,
        endpointDescriptions,
        transportSupplier,
        serverUri,
        executor,
        scheduler,
        initialTargets,
        System::nanoTime);
  }

  ReverseConnectTargetManager(
      ServerApplicationContext applicationContext,
      Supplier<List<EndpointDescription>> endpointDescriptions,
      Function<TransportProfile, OpcServerTransport> transportSupplier,
      String serverUri,
      ExecutorService executor,
      ScheduledExecutorService scheduler,
      Collection<ReverseConnectTarget> initialTargets,
      LongSupplier nanoTime) {

    this.applicationContext = requireNonNull(applicationContext, "applicationContext");
    this.endpointDescriptions = requireNonNull(endpointDescriptions, "endpointDescriptions");
    this.transportSupplier = requireNonNull(transportSupplier, "transportSupplier");
    this.serverUri = requireNonNull(serverUri, "serverUri");
    this.executor = requireNonNull(executor, "executor");
    this.scheduler = requireNonNull(scheduler, "scheduler");
    this.nanoTime = requireNonNull(nanoTime, "nanoTime");

    this.lane = new ExecutionQueue(executor);
    this.listenerQueue = new ExecutionQueue(executor);

    requireNonNull(initialTargets, "initialTargets");
    for (ReverseConnectTarget target : initialTargets) {
      requireNonNull(target, "target");
      if (targets.containsKey(target.getId())) {
        throw new IllegalArgumentException(
            "duplicate Reverse Connect target id: " + target.getId());
      }
      var added = new Target(target, nanoTime.getAsLong());
      targets.put(target.getId(), added);
      publish(added, added.snapshot());
    }
  }

  // region Lifecycle

  /**
   * Start dialing all enabled, unpaused targets.
   *
   * <p>Targets are validated before any is dialed; if one is invalid, the future fails and the
   * manager stays stopped. Starting a running manager has no effect.
   *
   * @return a future completed once the manager has started, or failed with {@link
   *     IllegalArgumentException} if the server cannot use an enabled, unpaused target, or with
   *     {@link IllegalStateException} if a shutdown is still closing sockets.
   */
  public CompletableFuture<Void> startupAsync() {
    return forCaller(ask(this::start));
  }

  /**
   * Start dialing all enabled, unpaused targets, and wait until the manager has started.
   *
   * <p>A blocking form of {@link #startupAsync()}, for independent callers.
   *
   * @throws IllegalArgumentException if the server cannot use an enabled, unpaused target.
   * @throws IllegalStateException if a shutdown is still closing sockets.
   * @throws BlockingOperationException if called on the manager's lane or on an event loop where
   *     its sockets close.
   */
  public void startup() {
    refuseToWaitHere("startup", "startupAsync");
    join(ask(this::start));
  }

  /**
   * Stop dialing and close every socket the targets own.
   *
   * <p>Shutdown cancels pending dials and closes each target's sockets, including those already
   * handed to the server's SecureChannel path. Registered targets are kept for a later startup.
   * Every call made while the closes are under way completes with the same shutdown.
   *
   * @return a future completed, on the server executor, once every socket the targets owned has
   *     closed.
   */
  public CompletableFuture<Void> shutdownAsync() {
    return forCaller(stop());
  }

  /**
   * Stop dialing, close every socket the targets own, and wait for those sockets to close.
   *
   * <p>A blocking form of {@link #shutdownAsync()}, for independent callers.
   *
   * @throws BlockingOperationException if called on the manager's lane or on an event loop where
   *     its sockets close.
   */
  public void shutdown() {
    refuseToWaitHere("shutdown", "shutdownAsync");
    join(stop());
  }

  private @Nullable Void start() {
    if (lifecycle == Lifecycle.RUNNING) {
      return null;
    }
    if (lifecycle == Lifecycle.STOPPING) {
      throw new IllegalStateException("ReverseConnectTargetManager is still shutting down");
    }

    validateSchedulableTargets();
    lifecycle = Lifecycle.RUNNING;

    // An unbound transport refuses reverse connects until it is reopened; a bind reopens it, but a
    // reverse-only server never binds.
    if (transportSupplier.apply(TransportProfile.TCP_UASC_UABINARY)
        instanceof OpcTcpServerTransport transport) {
      transport.openReverseConnect();
    }

    for (Target target : targets.values()) {
      if (admit(target)) {
        announceUpdated(target);
      }
    }
    return null;
  }

  /** Begin a shutdown, or join the one under way; the result completes once its closes have. */
  private CompletableFuture<Void> stop() {
    return ask(this::beginStop).thenCompose(Function.identity());
  }

  private CompletableFuture<Void> beginStop() {
    if (lifecycle == Lifecycle.STOPPING || lifecycle == Lifecycle.STOPPED) {
      return stopped;
    }

    lifecycle = Lifecycle.STOPPING;
    var completion = new CompletableFuture<Void>();
    stopped = completion;

    List<SocketRecord> closing = new ArrayList<>();
    targets.values().forEach(target -> closing.addAll(target.sockets));
    removing.values().forEach(target -> closing.addAll(target.sockets));

    for (Target target : List.copyOf(targets.values())) {
      cancelTimer(target);
      List.copyOf(target.sockets).forEach(this::retire);
      announceUpdated(target);
    }

    allClosed(closing)
        .thenRun(
            () ->
                post(
                    () -> {
                      lifecycle = Lifecycle.STOPPED;
                      completion.complete(null);
                    }));

    return completion;
  }

  /**
   * Validate all enabled, unpaused targets against the current server transports and endpoints.
   *
   * @return a future completed once the targets are valid, or failed with {@link
   *     IllegalArgumentException} if the server cannot use one of them.
   */
  public CompletableFuture<Void> validateTargetsAsync() {
    return forCaller(ask(this::validateSchedulableTargets));
  }

  /**
   * Validate all enabled, unpaused targets against the current server transports and endpoints.
   *
   * <p>A blocking form of {@link #validateTargetsAsync()}, for independent callers.
   *
   * @throws IllegalArgumentException if the server cannot use one of those targets.
   * @throws BlockingOperationException if called on the manager's lane or on an event loop where
   *     its sockets close.
   */
  public void validateTargets() {
    refuseToWaitHere("validateTargets", "validateTargetsAsync");
    join(ask(this::validateSchedulableTargets));
  }

  // endregion

  // region Targets

  /**
   * Register a target at runtime.
   *
   * <p>If the server is already running, the target is validated, and if it is enabled and not
   * paused the manager starts dialing it. If a target with the same id is still closing the sockets
   * of its removal, the new target is registered once that removal completes, so listeners hear the
   * two in order.
   *
   * @param target the target to register.
   * @return a future completed with a runtime handle for the registered target, or failed with
   *     {@link IllegalArgumentException} if another target with the same id is registered or the
   *     running server cannot use the target endpoint, or with {@link IllegalStateException} if the
   *     manager has been shut down.
   */
  public CompletableFuture<ReverseConnectTargetHandle> addTargetAsync(ReverseConnectTarget target) {
    return forCaller(add(target));
  }

  /**
   * Register a target at runtime, and wait until it is registered.
   *
   * <p>A blocking form of {@link #addTargetAsync(ReverseConnectTarget)}, for independent callers.
   *
   * @param target the target to register.
   * @return a runtime handle for the registered target.
   * @throws IllegalArgumentException if another target with the same id is already registered or
   *     the running server cannot use the target endpoint.
   * @throws IllegalStateException if the manager has been shut down.
   * @throws BlockingOperationException if called on the manager's lane or on an event loop where
   *     its sockets close.
   */
  public ReverseConnectTargetHandle addTarget(ReverseConnectTarget target) {
    refuseToWaitHere("addTarget", "addTargetAsync");
    return join(add(target));
  }

  private CompletableFuture<ReverseConnectTargetHandle> add(ReverseConnectTarget target) {
    requireNonNull(target, "target");

    var added = new CompletableFuture<ReverseConnectTargetHandle>();
    post(() -> add(target, added));
    return added;
  }

  private void add(
      ReverseConnectTarget config, CompletableFuture<ReverseConnectTargetHandle> added) {
    Target previous = removing.get(config.getId());
    if (previous != null) {
      // The id's previous registration is still closing its sockets. Register this one after it,
      // so a listener that keys targets by id hears the removal before the add.
      previous.removed.whenComplete((snapshot, failure) -> post(() -> add(config, added)));
      return;
    }

    try {
      if (lifecycle == Lifecycle.STOPPING || lifecycle == Lifecycle.STOPPED) {
        throw new IllegalStateException("ReverseConnectTargetManager is shut down");
      }
      if (targets.containsKey(config.getId())) {
        throw new IllegalArgumentException(
            "duplicate Reverse Connect target id: " + config.getId());
      }
      if (lifecycle == Lifecycle.RUNNING) {
        validateTarget(config);
      }
    } catch (RuntimeException e) {
      added.completeExceptionally(e);
      return;
    }

    var target = new Target(config, nanoTime.getAsLong());
    targets.put(config.getId(), target);
    announceAdded(target);

    if (admit(target)) {
      announceUpdated(target);
    }

    added.complete(new ReverseConnectTargetHandle(this, config.getId()));
  }

  /**
   * Replace an existing target configuration.
   *
   * <p>Updating a target cancels a pending dial and closes the sockets of the previous
   * configuration that the client has not yet sent {@code Hello} on, since they advertise the old
   * endpoint. Sockets already handed to the server's SecureChannel path stay open. The target then
   * dials with the new configuration, once the previous configuration's spare has closed.
   *
   * @param target the replacement target configuration.
   * @return a future completed with the updated target snapshot once the manager has applied the
   *     update, or failed if the target id is unknown, the running server cannot use the
   *     replacement endpoint, or the manager has been shut down.
   */
  public CompletableFuture<ReverseConnectTargetSnapshot> update(ReverseConnectTarget target) {
    return forCaller(
        ask(
            () -> {
              requireNonNull(target, "target");
              if (lifecycle == Lifecycle.STOPPING || lifecycle == Lifecycle.STOPPED) {
                throw new IllegalStateException("ReverseConnectTargetManager is shut down");
              }

              Target existing = requireTarget(target.getId());

              if (lifecycle == Lifecycle.RUNNING && target.isEnabled() && !target.isPaused()) {
                validateTarget(target);
              }

              existing.config = target;
              existing.paused = target.isPaused();
              existing.version++;

              // The interval may have changed; a new configuration starts with a full burst.
              existing.pacerTat = nanoTime.getAsLong();

              cancelTimer(existing);
              List.copyOf(existing.sockets).forEach(this::closeIfUnwanted);
              admit(existing);

              announceUpdated(existing);
              return existing.snapshot();
            }));
  }

  /**
   * Remove a target and close every socket it owns.
   *
   * <p>The target leaves the registry at once. Its sockets, including those already handed to the
   * server's SecureChannel path, are closed, and {@link
   * ReverseConnectTargetListener#onTargetRemoved} follows once they have closed. A target added
   * with the same id meanwhile is registered after that. Removing the target again while its
   * sockets are closing joins the removal.
   *
   * @param targetId the target id to remove.
   * @return a future completed with the final snapshot for the removed target once its sockets have
   *     closed, or failed if the target id is unknown. Listener callbacks are asynchronous, so the
   *     future may complete before a listener has heard {@code onTargetRemoved}.
   */
  public CompletableFuture<ReverseConnectTargetSnapshot> remove(UUID targetId) {
    return forCaller(ask(() -> beginRemoval(targetId)).thenCompose(Function.identity()));
  }

  private CompletableFuture<ReverseConnectTargetSnapshot> beginRemoval(UUID targetId) {
    Target removal = removing.get(requireNonNull(targetId, "targetId"));
    if (removal != null) {
      // Its sockets are still closing; join the removal.
      return removal.removed;
    }

    Target target = requireTarget(targetId);

    targets.remove(targetId);
    removing.put(targetId, target);
    unpublish(targetId);

    cancelTimer(target);
    List<SocketRecord> closing = List.copyOf(target.sockets);
    closing.forEach(this::retire);

    allClosed(closing).thenRun(() -> post(() -> finishRemoval(target)));

    return target.removed;
  }

  private void finishRemoval(Target target) {
    removing.remove(target.config.getId());

    ReverseConnectTargetSnapshot snapshot = target.snapshot();
    notifyListeners(listener -> listener.onTargetRemoved(snapshot));
    target.removed.complete(snapshot);
  }

  CompletableFuture<ReverseConnectTargetSnapshot> pause(UUID targetId) {
    return forCaller(
        ask(
            () -> {
              Target target = requireTarget(targetId);

              target.paused = true;
              cancelTimer(target);
              List.copyOf(target.sockets).forEach(this::closeIfUnwanted);

              announceUpdated(target);
              return target.snapshot();
            }));
  }

  CompletableFuture<ReverseConnectTargetSnapshot> resume(UUID targetId) {
    return forCaller(
        ask(
            () -> {
              Target target = requireTarget(targetId);

              if (lifecycle == Lifecycle.RUNNING && target.config.isEnabled()) {
                validateTarget(target.config);
              }

              target.paused = false;
              admit(target);

              announceUpdated(target);
              return target.snapshot();
            }));
  }

  /** Dial at once if the rule allows a dial, overriding a retry or pacing delay. */
  CompletableFuture<ReverseConnectTargetSnapshot> trigger(UUID targetId) {
    return forCaller(
        ask(
            () -> {
              Target target = requireTarget(targetId);

              if (canDial(target)) {
                validateTarget(target.config);
                cancelTimer(target);
                // An explicit request is not paced and does not count against the pacer, so it
                // cannot delay the target's later dials.
                dial(target);
                announceUpdated(target);
              }
              return target.snapshot();
            }));
  }

  // endregion

  // region Observability

  /**
   * Add a listener for target and attempt lifecycle events.
   *
   * <p>Callbacks are serialized on the server executor supplied to the manager. If that executor
   * rejects work, callbacks run on the submitting thread instead. Callbacks must use the
   * asynchronous forms of this manager's operations.
   *
   * @param listener the listener to register.
   */
  public void addListener(ReverseConnectTargetListener listener) {
    listeners.add(requireNonNull(listener, "listener"));
  }

  /**
   * Remove a previously registered lifecycle listener.
   *
   * @param listener the listener to remove.
   */
  public void removeListener(ReverseConnectTargetListener listener) {
    listeners.remove(listener);
  }

  /**
   * Get immutable snapshots for all registered targets.
   *
   * @return a snapshot list ordered by target registration order.
   */
  public List<ReverseConnectTargetSnapshot> snapshots() {
    return List.copyOf(published.values());
  }

  /**
   * Get an immutable snapshot for one target.
   *
   * @param targetId the target id to inspect.
   * @return the target snapshot, or {@link Optional#empty()} if the target is not registered.
   */
  public Optional<ReverseConnectTargetSnapshot> snapshot(UUID targetId) {
    requireNonNull(targetId, "targetId");
    return Optional.ofNullable(published.get(targetId));
  }

  /**
   * Check whether any registered target is enabled and not paused.
   *
   * @return true if at least one target may be scheduled.
   */
  public boolean hasSchedulableTargets() {
    return published.values().stream().anyMatch(s -> s.enabled() && !s.paused());
  }

  // endregion

  // region The rule

  /**
   * Admit the target's next automatic dial: the rule from Table 78, then the pacer.
   *
   * <p>OPC 10000-6 §7.1.3, Table 78: a server keeps at least one open socket without an active
   * SecureChannel toward each client it connects to. So the target dials unless one of its sockets
   * is still short of a SecureChannel, or a timer already holds the next dial. Since a target dials
   * only when none of its sockets is {@code DIALING}, {@code AWAITING_HELLO} or {@code
   * NEGOTIATING}, at most one of them is unfinished. The pacer may then hold the dial back with the
   * timer. Every automatic dial passes here; only {@code trigger()} dials around it.
   *
   * @return true if the target dialed or armed its timer.
   */
  private boolean admit(Target target) {
    if (target.timer != null || !canDial(target)) {
      return false;
    }

    long now = nanoTime.getAsLong();
    long intervalNanos = pacerIntervalNanos(target.config);
    long delayNanos = Pacer.delayNanos(target.pacerTat, now, intervalNanos);

    if (delayNanos > 0L) {
      armTimer(target, ceilMillis(delayNanos));
    } else {
      target.pacerTat = Pacer.tatAfterDial(target.pacerTat, now, intervalNanos);
      dial(target);
    }
    return true;
  }

  private boolean canDial(Target target) {
    return isActive(target) && target.sockets.stream().noneMatch(SocketRecord::isUnfinished);
  }

  /** Whether the manager is running and the target is registered, enabled, and not paused. */
  private boolean isActive(Target target) {
    return lifecycle == Lifecycle.RUNNING
        && targets.get(target.config.getId()) == target
        && target.config.isEnabled()
        && !target.paused;
  }

  private void dial(Target target) {
    var socket = new SocketRecord(target, ++target.attemptCount, target.version);
    target.sockets.add(socket);
    target.lastAttemptTime = Instant.now();

    ReverseConnectTarget config = target.config;
    try {
      executor.execute(
          () -> {
            if (socket.claimDial()) {
              connect(socket, config);
            }
          });
    } catch (RejectedExecutionException e) {
      onDialFailed(socket, e);
    }
  }

  /**
   * Start the stack's attempt for a socket the lane has recorded and that its connect task has
   * claimed.
   *
   * <p>Runs on the executor, not the lane: resolving the client listener's host can block.
   */
  private void connect(SocketRecord socket, ReverseConnectTarget config) {
    OpcTcpServerReverseConnectAttempt attempt;
    try {
      OpcTcpServerTransport transport = reverseTransport();

      // Counted before it opens anything, so its event loops refuse a blocking wait from the moment
      // a socket of the manager's can close there.
      socket.transport = transport;
      socketTransports.merge(transport, 1, Integer::sum);

      attempt =
          transport.connectReverse(
              OpcTcpServerReverseConnectParameters.fromUrl(
                  applicationContext,
                  config.getClientListenerUrl(),
                  config.getEndpointUrl(),
                  serverUri,
                  config.getConnectTimeout().intValue(),
                  event -> post(() -> onAttemptEvent(socket, event))));
    } catch (Throwable t) {
      post(() -> onDialFailed(socket, t));
      return;
    }

    attempt.channelFuture().thenAccept(channel -> post(() -> onChannel(socket, channel)));

    attempt
        .secureChannelFuture()
        .whenComplete((channel, failure) -> post(() -> onSecureChannel(socket, failure)));

    attempt.closeFuture().whenComplete((ignored, failure) -> post(() -> onSocketClosed(socket)));

    post(() -> onDialStarted(socket, attempt));
  }

  // endregion

  // region Socket events, each posted to the lane by the stack and routed by the socket's identity

  private void onDialStarted(SocketRecord socket, OpcTcpServerReverseConnectAttempt attempt) {
    socket.attempt = attempt;
    closeIfUnwanted(socket);
  }

  /**
   * The dial failed before the stack opened a socket: {@code connectReverse()} threw, or the
   * executor refused it.
   */
  private void onDialFailed(SocketRecord socket, Throwable cause) {
    StatusCode statusCode =
        cause instanceof RejectedExecutionException
            ? new StatusCode(StatusCodes.Bad_ResourceUnavailable)
            : UaException.extractStatusCode(cause)
                .orElse(new StatusCode(StatusCodes.Bad_UnexpectedError));

    var event =
        new ReverseConnectAttemptEvent(
            socket.target.config.getId(),
            socket.attemptNumber,
            ReverseConnectAttemptState.FAILED,
            Instant.now(),
            statusCode,
            cause,
            cause.getMessage());

    notifyAttemptEvent(event);
    recordFailure(socket.target, event);

    socket.outcome = event;
    socket.socketClosed = true;
    finishIfClosed(socket);
  }

  /** The lane cancelled a dial before its connect task started it, so no socket ever opened. */
  private void onDialCancelled(SocketRecord socket) {
    var event =
        new ReverseConnectAttemptEvent(
            socket.target.config.getId(),
            socket.attemptNumber,
            ReverseConnectAttemptState.CANCELLED,
            Instant.now(),
            null,
            null,
            "reverse-connect dial cancelled before it started");

    notifyAttemptEvent(event);

    socket.outcome = event;
    socket.socketClosed = true;
    finishIfClosed(socket);
  }

  private void onAttemptEvent(
      SocketRecord socket, OpcTcpServerReverseConnectAttemptEvent transportEvent) {

    Target target = socket.target;

    var event =
        new ReverseConnectAttemptEvent(
            target.config.getId(),
            socket.attemptNumber,
            mapState(transportEvent.state()),
            transportEvent.timestamp(),
            transportEvent.statusCode(),
            transportEvent.exception(),
            transportEvent.message());

    notifyAttemptEvent(event);

    switch (transportEvent.state()) {
      case CONNECTING, CONNECTED, HELLO_HANDLER_INSTALLED -> {}

      case REVERSE_HELLO_SENT -> {
        if (socket.state == SocketState.DIALING) {
          socket.state = SocketState.AWAITING_HELLO;
        }
      }

      case HANDOFF -> {
        target.lastSuccessTime = event.timestamp();
        target.lastStatusCode = null;
        target.lastError = null;
        startNegotiating(socket);
        socket.outcome = event;
        announceUpdated(target);
        finishIfClosed(socket);
      }

      case FAILED, CLIENT_ERROR -> {
        recordFailure(target, event);
        socket.outcome = event;
        finishIfClosed(socket);
      }

      case CANCELLED, CLOSED -> {
        socket.outcome = event;
        finishIfClosed(socket);
      }
    }
  }

  private void onChannel(SocketRecord socket, Channel channel) {
    socket.channel = channel;

    if (socket.isPreHello()) {
      // The channel can arrive before the HANDOFF event that also reports it.
      startNegotiating(socket);
      announceUpdated(socket.target);
    } else {
      closeIfUnwanted(socket);
    }
  }

  private void onSecureChannel(SocketRecord socket, @Nullable Throwable failure) {
    if (socket.state != SocketState.NEGOTIATING) {
      return;
    }

    if (failure != null) {
      // The channel is closing; its close reports why.
      socket.negotiationFailure = failure;
    } else {
      socket.state = SocketState.ESTABLISHED;
      if (admit(socket.target)) {
        announceUpdated(socket.target);
      }
    }
  }

  /** The attempt's channel has closed: the stack's one signal that the socket is gone. */
  private void onSocketClosed(SocketRecord socket) {
    socket.socketClosed = true;
    finishIfClosed(socket);
  }

  private void onTimer(Target target, DialTimer timer) {
    if (target.timer != timer) {
      // Cancelled after it fired.
      return;
    }

    target.timer = null;
    admit(target);
    announceUpdated(target);
  }

  private void onRetryDelay(Target target, DialTimer timer, long delayMillis) {
    if (target.timer != timer) {
      // Paused, updated, triggered, or removed while the policy decided.
      return;
    }

    schedule(target, timer, delayMillis);
    announceUpdated(target);
  }

  // endregion

  // region Socket transitions

  private void startNegotiating(SocketRecord socket) {
    if (socket.isPreHello()) {
      socket.state = SocketState.NEGOTIATING;
    }
    closeIfUnwanted(socket);
  }

  /**
   * Finish a socket once it has closed and the stack has reported how its attempt ended.
   *
   * <p>The two arrive separately: the stack settles an attempt before its channel finishes closing,
   * and may report either first. How the attempt ended sets the target's next dial: a failed
   * connect, a client {@code ErrorMessage}, or a close before {@code Hello} waits for the retry
   * policy; any other close only for the rule and the pacer.
   */
  private void finishIfClosed(SocketRecord socket) {
    ReverseConnectAttemptEvent outcome = socket.outcome;
    if (!socket.socketClosed || outcome == null || socket.state == SocketState.CLOSED) {
      return;
    }

    Target target = socket.target;
    boolean handedOff = !socket.isPreHello();
    Throwable negotiationFailure =
        socket.state == SocketState.NEGOTIATING ? socket.negotiationFailure : null;

    socket.state = SocketState.CLOSED;
    target.sockets.remove(socket);
    releaseTransport(socket);
    socket.closed.complete(null);

    if (handedOff) {
      notifyAttemptEvent(
          new ReverseConnectAttemptEvent(
              target.config.getId(),
              socket.attemptNumber,
              ReverseConnectAttemptState.CLOSED,
              Instant.now(),
              negotiationFailure != null
                  ? UaException.extractStatusCode(negotiationFailure).orElse(null)
                  : null,
              negotiationFailure,
              negotiationFailure != null
                  ? "reverse-connect channel closed before its SecureChannel was established"
                  : "reverse-connect channel closed"));
    }

    boolean failed =
        outcome.state() == ReverseConnectAttemptState.FAILED
            || outcome.state() == ReverseConnectAttemptState.CLIENT_ERROR;

    if (failed && isActive(target) && socket.version == target.version) {
      armRetry(target, outcome);
    } else {
      // A clean close, or a socket of a configuration the target has since replaced.
      admit(target);
    }

    announceUpdated(target);
  }

  /** A retired socket no longer closes on its transport's event loops. */
  private void releaseTransport(SocketRecord socket) {
    OpcTcpServerTransport transport = socket.transport;
    if (transport != null) {
      socketTransports.computeIfPresent(transport, (t, count) -> count > 1 ? count - 1 : null);
    }
  }

  private void recordFailure(Target target, ReverseConnectAttemptEvent event) {
    target.lastStatusCode = event.statusCode();
    target.lastError = ReverseConnectTargetSnapshot.copyThrowable(event.exception());
  }

  /** Mark a socket for removal or shutdown: it closes whatever state it reaches. */
  private void retire(SocketRecord socket) {
    socket.mustClose = true;
    closeIfUnwanted(socket);
  }

  /**
   * Close a socket its target no longer wants.
   *
   * <p>Before {@code Hello}, a socket is wanted while its target is active and still has the
   * configuration the socket was dialed with. A dial whose connect task has not started is
   * cancelled, so it never opens a socket; one that has started is closed once its attempt handle
   * arrives. After {@code Hello}, the socket belongs to a client, and only removal or shutdown
   * closes it, through its channel. Closing an attempt that the client's {@code Hello} has just
   * handed off does nothing; the socket then moves to {@code NEGOTIATING} and is kept.
   *
   * <p>Either close settles: the attempt, or {@link OpcTcpServerTransport#closeOrForce} for a
   * channel, closes the socket past its pipeline if the pipeline refuses or holds the close. The
   * attempt's close future reports when the socket has closed.
   */
  private void closeIfUnwanted(SocketRecord socket) {
    switch (socket.state) {
      case DIALING, AWAITING_HELLO -> {
        Target target = socket.target;
        boolean wanted = !socket.mustClose && isActive(target) && socket.version == target.version;

        if (wanted) {
          return;
        }
        if (socket.attempt != null) {
          socket.attempt.closeAsync();
        } else if (socket.claimDial()) {
          onDialCancelled(socket);
        }
      }

      case NEGOTIATING, ESTABLISHED -> {
        if (socket.mustClose && socket.channel != null) {
          OpcTcpServerTransport.closeOrForce(socket.channel);
        }
      }

      case CLOSED -> {}
    }
  }

  // endregion

  // region Timer, retry, and pacer

  /**
   * Hold the target's next dial while its retry policy decides the delay.
   *
   * <p>The policy is application code, so it runs on the executor, not the lane. If the executor
   * refuses it, the target waits its registration period without consulting the policy.
   */
  private void armRetry(Target target, ReverseConnectAttemptEvent failure) {
    cancelTimer(target);

    var timer = new DialTimer();
    target.timer = timer;

    ReverseConnectTarget config = target.config;
    try {
      executor.execute(
          () -> {
            long delayMillis = retryDelayMillis(config, failure);
            post(() -> onRetryDelay(target, timer, delayMillis));
          });
    } catch (RejectedExecutionException e) {
      logger.warn(
          "Server executor rejected Reverse Connect retry evaluation for target {}; retrying after"
              + " the registration period.",
          config.getId(),
          e);
      schedule(target, timer, config.getRegistrationPeriod().longValue());
    }
  }

  private void armTimer(Target target, long delayMillis) {
    cancelTimer(target);

    var timer = new DialTimer();
    target.timer = timer;
    schedule(target, timer, delayMillis);
  }

  private void schedule(Target target, DialTimer timer, long delayMillis) {
    timer.due = Instant.now().plusMillis(delayMillis);
    timer.future =
        scheduler.schedule(
            () -> post(() -> onTimer(target, timer)), delayMillis, TimeUnit.MILLISECONDS);
  }

  private static void cancelTimer(Target target) {
    DialTimer timer = target.timer;
    if (timer != null) {
      if (timer.future != null) {
        timer.future.cancel(false);
      }
      target.timer = null;
    }
  }

  private long retryDelayMillis(ReverseConnectTarget config, ReverseConnectAttemptEvent event) {
    try {
      return Math.max(0L, config.getRetryPolicy().getRetryDelayMillis(config, event));
    } catch (Throwable t) {
      logger.warn(
          "Reverse Connect retry policy failed for target {}; using registration period.",
          config.getId(),
          t);
      return config.getRegistrationPeriod().longValue();
    }
  }

  private static long pacerIntervalNanos(ReverseConnectTarget config) {
    long intervalMillis =
        Math.min(PACER_MAX_INTERVAL_MILLIS, config.getRegistrationPeriod().longValue());

    return TimeUnit.MILLISECONDS.toNanos(intervalMillis);
  }

  private static long ceilMillis(long nanos) {
    return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(nanos + 999_999L));
  }

  // endregion

  // region The lane

  /** Run a task on the lane. */
  private void post(Runnable task) {
    lane.submit(
        () -> {
          onLane.set(true);
          try {
            task.run();
          } catch (Throwable t) {
            logger.error("Reverse Connect target manager task failed.", t);
          } finally {
            onLane.remove();
          }
        });
  }

  /**
   * Run a command on the lane.
   *
   * <p>The result is the manager's own completion: it completes on the lane, and only the manager
   * waits on it or builds on it. Callers get their own futures from {@link #forCaller}.
   */
  private <T> CompletableFuture<T> ask(Supplier<T> command) {
    var result = new CompletableFuture<T>();

    post(
        () -> {
          try {
            result.complete(command.get());
          } catch (Throwable t) {
            result.completeExceptionally(t);
          }
        });

    return result;
  }

  /**
   * Give a caller its own future for one of the manager's completions, completed on the executor so
   * the caller's stages never run on the lane.
   */
  private <T> CompletableFuture<T> forCaller(CompletableFuture<T> completion) {
    var future = new CompletableFuture<T>();

    completion.whenComplete(
        (value, failure) -> {
          Runnable complete =
              failure == null
                  ? () -> future.complete(value)
                  : () -> future.completeExceptionally(unwrap(failure));
          try {
            executor.execute(complete);
          } catch (RejectedExecutionException e) {
            complete.run();
          }
        });

    return future;
  }

  /**
   * Refuse to wait where the wait could never end: on the manager's own lane, whose tasks the wait
   * would hold up, and on an event loop where the manager's sockets close.
   */
  private void refuseToWaitHere(String method, String asyncMethod) {
    if (onLane.get() || isTransportEventLoop()) {
      throw new BlockingOperationException(
          method
              + "() cannot wait on the Reverse Connect manager's lane or on an event loop where"
              + " its sockets close; use "
              + asyncMethod
              + "()");
    }
  }

  /**
   * Whether this thread is an event loop of the configured transport, which the next dial uses, or
   * of a transport that still has a socket of the manager's.
   */
  private boolean isTransportEventLoop() {
    if (transportSupplier.apply(TransportProfile.TCP_UASC_UABINARY)
            instanceof OpcTcpServerTransport configured
        && configured.isInEventLoop()) {
      return true;
    }

    return socketTransports.keySet().stream().anyMatch(OpcTcpServerTransport::isInEventLoop);
  }

  private static <T> T join(CompletableFuture<T> future) {
    try {
      return future.join();
    } catch (CompletionException e) {
      Throwable cause = unwrap(e);
      if (cause instanceof RuntimeException runtimeException) {
        throw runtimeException;
      } else if (cause instanceof Error error) {
        throw error;
      } else {
        throw e;
      }
    }
  }

  private static Throwable unwrap(Throwable failure) {
    return failure instanceof CompletionException && failure.getCause() != null
        ? failure.getCause()
        : failure;
  }

  private static CompletableFuture<Void> allClosed(Collection<SocketRecord> sockets) {
    return CompletableFuture.allOf(
        sockets.stream().map(socket -> socket.closed).toArray(CompletableFuture[]::new));
  }

  // endregion

  // region Validation and transport

  private Target requireTarget(UUID targetId) {
    Target target = targets.get(requireNonNull(targetId, "targetId"));
    if (target == null) {
      throw new IllegalArgumentException("unknown Reverse Connect target id: " + targetId);
    }
    return target;
  }

  private @Nullable Void validateSchedulableTargets() {
    targets.values().stream()
        .filter(target -> target.config.isEnabled() && !target.paused)
        .forEach(target -> validateTarget(target.config));
    return null;
  }

  private void validateTarget(ReverseConnectTarget target) {
    if (!(transportSupplier.apply(TransportProfile.TCP_UASC_UABINARY)
        instanceof OpcTcpServerTransport)) {
      throw new IllegalArgumentException(
          "Reverse Connect requires OpcTcpServerTransport for opc.tcp targets");
    }

    String targetPath = EndpointUtil.getPath(target.getEndpointUrl());

    boolean match =
        endpointDescriptions.get().stream()
            .filter(
                endpoint ->
                    TransportProfile.TCP_UASC_UABINARY
                        .getUri()
                        .equals(endpoint.getTransportProfileUri()))
            .anyMatch(
                endpoint ->
                    target.getEndpointUrl().equals(endpoint.getEndpointUrl())
                        || targetPath.equals(EndpointUtil.getPath(endpoint.getEndpointUrl())));

    if (!match) {
      throw new IllegalArgumentException(
          "Reverse Connect target endpointUrl does not match a configured opc.tcp endpoint: "
              + target.getEndpointUrl());
    }
  }

  private OpcTcpServerTransport reverseTransport() throws UaException {
    if (transportSupplier.apply(TransportProfile.TCP_UASC_UABINARY)
        instanceof OpcTcpServerTransport transport) {
      return transport;
    }

    throw new UaException(
        StatusCodes.Bad_ConfigurationError,
        "Reverse Connect requires OpcTcpServerTransport for opc.tcp targets");
  }

  // endregion

  // region Announcements: publish the change, then tell the listeners

  private void announceAdded(Target target) {
    ReverseConnectTargetSnapshot snapshot = target.snapshot();
    publish(target, snapshot);
    notifyListeners(listener -> listener.onTargetAdded(snapshot));
  }

  private void announceUpdated(Target target) {
    ReverseConnectTargetSnapshot snapshot = target.snapshot();
    publish(target, snapshot);
    notifyListeners(listener -> listener.onTargetUpdated(snapshot));
  }

  private void notifyAttemptEvent(ReverseConnectAttemptEvent event) {
    notifyListeners(listener -> listener.onAttemptEvent(event));
  }

  /** Publish a registered target's snapshot; a removed target is no longer in the registry. */
  private void publish(Target target, ReverseConnectTargetSnapshot snapshot) {
    UUID id = target.config.getId();
    if (targets.get(id) == target) {
      var next = new LinkedHashMap<>(published);
      next.put(id, snapshot);
      published = Collections.unmodifiableMap(next);
    }
  }

  private void unpublish(UUID targetId) {
    var next = new LinkedHashMap<>(published);
    next.remove(targetId);
    published = Collections.unmodifiableMap(next);
  }

  private void notifyListeners(Consumer<ReverseConnectTargetListener> consumer) {
    List<ReverseConnectTargetListener> listenersSnapshot = List.copyOf(listeners);

    if (listenersSnapshot.isEmpty()) {
      return;
    }

    listenerQueue.submit(
        () -> listenersSnapshot.forEach(listener -> safelyNotify(() -> consumer.accept(listener))));
  }

  private void safelyNotify(Runnable notify) {
    try {
      notify.run();
    } catch (Throwable t) {
      logger.warn("Reverse Connect target listener failed.", t);
    }
  }

  private static ReverseConnectAttemptState mapState(OpcTcpServerReverseConnectAttemptState state) {
    return switch (state) {
      case CONNECTING -> ReverseConnectAttemptState.CONNECTING;
      case CONNECTED -> ReverseConnectAttemptState.CONNECTED;
      case REVERSE_HELLO_SENT -> ReverseConnectAttemptState.REVERSE_HELLO_SENT;
      case HELLO_HANDLER_INSTALLED -> ReverseConnectAttemptState.HELLO_HANDLER_INSTALLED;
      case HANDOFF -> ReverseConnectAttemptState.HANDOFF;
      case CLIENT_ERROR -> ReverseConnectAttemptState.CLIENT_ERROR;
      case FAILED -> ReverseConnectAttemptState.FAILED;
      case CANCELLED -> ReverseConnectAttemptState.CANCELLED;
      case CLOSED -> ReverseConnectAttemptState.CLOSED;
    };
  }

  // endregion

  /**
   * The manager's lifecycle. A shutdown moves it to {@code STOPPING} until every socket has closed;
   * nothing dials, and nothing starts, until it is {@code STOPPED}.
   */
  private enum Lifecycle {
    NEW,
    RUNNING,
    STOPPING,
    STOPPED
  }

  /**
   * The life of one socket a target dials.
   *
   * <pre>
   * DIALING ─ReverseHello sent─▶ AWAITING_HELLO ─Hello─▶ NEGOTIATING ─OpenSecureChannel─▶ ESTABLISHED
   *    │                               │                     │                                │
   *    └─connect failure, cancel───────┴─client Error, close─┴─close──────────────────────────┴─▶ CLOSED
   * </pre>
   *
   * <p>A socket reaches {@code CLOSED} only once its channel has closed, or it never opened one.
   */
  private enum SocketState {

    /** The TCP connect and the {@code ReverseHello} write. */
    DIALING,

    /**
     * The spare: {@code ReverseHello} sent, and the client may park the socket until it needs it.
     */
    AWAITING_HELLO,

    /** The client sent {@code Hello}; the handshake up to the first {@code OpenSecureChannel}. */
    NEGOTIATING,

    /** The SecureChannel is open. */
    ESTABLISHED,

    CLOSED
  }

  /** One registered target: its configuration, its timer, and the sockets it has open. */
  private static final class Target {

    ReverseConnectTarget config;
    boolean paused;

    /** The configuration version; {@code update()} starts a new one. */
    long version = 0L;

    /** A wait before the next dial, held by the retry policy or the pacer. */
    @Nullable DialTimer timer;

    /** The pacer's theoretical arrival time, on the {@link System#nanoTime()} scale. */
    long pacerTat;

    final Set<SocketRecord> sockets = new LinkedHashSet<>();

    /** Completed with the final snapshot once a removal has closed the target's sockets. */
    final CompletableFuture<ReverseConnectTargetSnapshot> removed = new CompletableFuture<>();

    long attemptCount = 0L;
    @Nullable Instant lastAttemptTime;
    @Nullable Instant lastSuccessTime;
    @Nullable StatusCode lastStatusCode;
    @Nullable Throwable lastError;

    Target(ReverseConnectTarget config, long nowNanos) {
      this.config = config;
      this.paused = config.isPaused();
      this.pacerTat = nowNanos;
    }

    ReverseConnectTargetSnapshot snapshot() {
      int activeChannelCount =
          (int) sockets.stream().filter(socket -> !socket.isPreHello()).count();

      return new ReverseConnectTargetSnapshot(
          config.getId(),
          config.getClientListenerUrl(),
          config.getEndpointUrl(),
          config.getRegistrationPeriod(),
          config.getConnectTimeout(),
          config.isEnabled(),
          paused,
          timer != null ? timer.due : null,
          lastAttemptTime,
          lastSuccessTime,
          activeChannelCount,
          lastStatusCode,
          lastError);
    }
  }

  /** One socket a target dialed, from the moment its dial is decided until it closes. */
  private static final class SocketRecord {

    final Target target;
    final long attemptNumber;
    final long version;

    /** Completed once the socket reaches {@code CLOSED}. */
    final CompletableFuture<Void> closed = new CompletableFuture<>();

    /**
     * Settled once, by whichever comes first: the connect task starting the dial, or the lane
     * cancelling a dial not yet started.
     */
    private final AtomicBoolean dialClaimed = new AtomicBoolean(false);

    SocketState state = SocketState.DIALING;

    /** Set by removal and shutdown: the socket closes whatever state it reaches. */
    boolean mustClose = false;

    /**
     * The transport the socket's connect task dialed through, counted in {@code socketTransports}
     * until the record retires. Written by the connect task.
     */
    volatile @Nullable OpcTcpServerTransport transport;

    /** Set once the stack's {@code connectReverse()} returns. */
    @Nullable OpcTcpServerReverseConnectAttempt attempt;

    /** Set once the client's {@code Hello} hands the channel to the server's UASC path. */
    @Nullable Channel channel;

    /** Why the first {@code OpenSecureChannel} did not complete, if it did not. */
    @Nullable Throwable negotiationFailure;

    /** How the stack reported the attempt ended: {@code HANDOFF}, or a failure or close. */
    @Nullable ReverseConnectAttemptEvent outcome;

    /** Whether the socket's channel has closed, or the dial never opened one. */
    boolean socketClosed = false;

    SocketRecord(Target target, long attemptNumber, long version) {
      this.target = target;
      this.attemptNumber = attemptNumber;
      this.version = version;
    }

    boolean claimDial() {
      return dialClaimed.compareAndSet(false, true);
    }

    boolean isPreHello() {
      return state == SocketState.DIALING || state == SocketState.AWAITING_HELLO;
    }

    boolean isUnfinished() {
      return isPreHello() || state == SocketState.NEGOTIATING;
    }
  }

  /**
   * A wait before a target's next dial. Its identity tells a current timer from a cancelled one.
   * While the retry policy decides, it has no due time yet.
   */
  private static final class DialTimer {

    @Nullable Instant due;
    @Nullable ScheduledFuture<?> future;
  }

  /**
   * The dial pacer: a generic cell rate algorithm (GCRA) that lets {@link #PACER_BURST} dials
   * through at once, then one per interval. Its only state is a target's theoretical arrival time
   * (TAT), on the {@link System#nanoTime()} scale; each admitted dial moves it one interval later.
   */
  static final class Pacer {

    private Pacer() {}

    /**
     * Get how long the next dial must wait.
     *
     * @param tatNanos the target's theoretical arrival time.
     * @param nowNanos the current time.
     * @param intervalNanos the spacing between dials once the burst is spent.
     * @return the delay in nanoseconds, or 0 to dial now.
     */
    static long delayNanos(long tatNanos, long nowNanos, long intervalNanos) {
      long delay = tatNanos - (PACER_BURST - 1) * intervalNanos - nowNanos;
      return Math.max(0L, delay);
    }

    /**
     * Get the theoretical arrival time after a dial.
     *
     * @param tatNanos the target's theoretical arrival time before the dial.
     * @param nowNanos the time of the dial.
     * @param intervalNanos the spacing between dials once the burst is spent.
     * @return the theoretical arrival time after the dial.
     */
    static long tatAfterDial(long tatNanos, long nowNanos, long intervalNanos) {
      return (tatNanos - nowNanos > 0 ? tatNanos : nowNanos) + intervalNanos;
    }
  }
}
