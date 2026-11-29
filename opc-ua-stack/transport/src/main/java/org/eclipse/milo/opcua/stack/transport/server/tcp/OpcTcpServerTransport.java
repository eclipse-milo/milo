/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.tcp;

import static java.util.Objects.requireNonNull;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.util.concurrent.BlockingOperationException;
import io.netty.util.concurrent.EventExecutor;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class OpcTcpServerTransport implements OpcServerTransport {

  private static final Logger LOGGER = LoggerFactory.getLogger(OpcTcpServerTransport.class);

  private final Object lock = new Object();

  private final Map<InetSocketAddress, ListenerEntry> activeListeners = new HashMap<>();
  private final Set<ListenerEntry> retiringListeners = new HashSet<>();
  private final Set<ChildEntry> children = new HashSet<>();
  private final Set<GenerationShutdown> inFlightShutdowns = new HashSet<>();

  private final OpcTcpServerTransportConfig config;

  private @Nullable GenerationShutdown currentShutdown;
  private @Nullable OpcTcpServerReverseConnector reverseConnector;
  private boolean reverseConnectsClosed = false;
  private long generation = 0L;

  public OpcTcpServerTransport(OpcTcpServerTransportConfig config) {
    this.config = requireNonNull(config, "config");
  }

  /**
   * {@inheritDoc}
   *
   * <p>Binding an address that is already bound returns without re-binding. Channel registration is
   * separated from binding so a concurrent {@link #unbindAsync()} or {@link #unbind()} revokes
   * permission to bind before a registered channel acquires its address. If the calling thread is
   * interrupted, invoked on one of the transport's own event loops when binding or waiting would
   * block, or fails while registering or binding, any created listener channel is closed (forcing
   * closure past the pipeline if refused or stalled) before the failure is thrown so the address
   * does not stay bound without an owner. Neither the bind wait nor cleanup closes hold the
   * transport lock.
   */
  @Override
  public void bind(ServerApplicationContext applicationContext, InetSocketAddress bindAddress)
      throws Exception {

    requireNonNull(applicationContext, "applicationContext");
    requireNonNull(bindAddress, "bindAddress");

    while (true) {
      List<CompletableFuture<Void>> barriersToAwait = List.of();
      ListenerEntry myEntry = null;

      synchronized (lock) {
        if (!inFlightShutdowns.isEmpty()) {
          barriersToAwait = inFlightShutdowns.stream().map(GenerationShutdown::completion).toList();
        } else {
          ListenerEntry existing = activeListeners.get(bindAddress);
          if (existing != null) {
            if (existing.state == ListenerState.BOUND) {
              reverseConnectsClosed = false;
              return;
            }
            barriersToAwait = List.of(existing.bindAttemptDone);
          } else {
            if (isInEventLoop()) {
              throw new BlockingOperationException(
                  "OpcTcpServerTransport.bind() cannot be called on its event loop");
            }
            myEntry = new ListenerEntry(bindAddress, generation);
            activeListeners.put(bindAddress, myEntry);
          }
        }
      }

      if (!barriersToAwait.isEmpty()) {
        if (isInEventLoop()) {
          throw new BlockingOperationException(
              "OpcTcpServerTransport.bind() cannot be called on its event loop");
        }
        for (CompletableFuture<Void> barrier : barriersToAwait) {
          try {
            barrier.get();
          } catch (ExecutionException | CancellationException ignored) {
            // Re-check state once the concurrent bind or shutdown settles.
          }
        }
        continue;
      }

      try {
        bindEntry(applicationContext, myEntry);
        return;
      } finally {
        myEntry.bindAttemptDone.complete(null);
      }
    }
  }

  private void bindEntry(ServerApplicationContext applicationContext, ListenerEntry entry)
      throws Exception {

    try {
      ServerBootstrap bootstrap =
          new ServerBootstrap()
              .channel(NioServerSocketChannel.class)
              .group(config.getEventLoop())
              .handler(new LoggingHandler(OpcTcpServerTransport.class))
              .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
              .childOption(ChannelOption.TCP_NODELAY, true)
              .childHandler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                      onAcceptedPassiveChannel(channel, applicationContext, entry.generation);
                    }
                  });

      config.getBootstrapCustomizer().accept(bootstrap);

      boolean retiredBeforeRegister = false;
      CompletableFuture<Void> pendingBeforeRegister = null;
      synchronized (lock) {
        if (entry.state != ListenerState.BINDING) {
          retiredBeforeRegister = true;
          retiringListeners.remove(entry);
          pendingBeforeRegister = entry.abortBeforeRegistrationLocked();
        }
      }

      if (retiredBeforeRegister) {
        if (pendingBeforeRegister != null) {
          pendingBeforeRegister.complete(null);
        }
        throw new CancellationException("transport unbound during bind");
      }

      // Split registration from binding so retirement requested during registration revokes
      // permission to bind before the channel acquires its local address.
      ChannelFuture regFuture = bootstrap.register();
      Channel channel = regFuture.channel();

      PendingListenerClose revokedClose;
      synchronized (lock) {
        revokedClose = entry.attachChannelLocked(channel);
      }

      if (revokedClose != null) {
        initiateListenerClose(
            revokedClose.entry(), revokedClose.channel(), revokedClose.completion());
        awaitUninterruptibly(revokedClose.completion());
        throw new CancellationException("transport unbound during bind");
      }

      try {
        regFuture.sync();

        ChannelPromise bindPromise = channel.newPromise();
        channel
            .eventLoop()
            .execute(
                () -> {
                  boolean authorized;
                  synchronized (lock) {
                    authorized = (entry.state == ListenerState.BINDING);
                  }
                  if (authorized) {
                    channel.bind(entry.address, bindPromise);
                  } else {
                    bindPromise.tryFailure(
                        new CancellationException("transport unbound during bind"));
                  }
                });

        bindPromise.sync();
      } catch (Throwable t) {
        boolean retired;
        RetireAction cleanup;
        synchronized (lock) {
          retired = (entry.state != ListenerState.BINDING);
          if (entry.state == ListenerState.BINDING) {
            activeListeners.remove(entry.address, entry);
            retiringListeners.add(entry);
          }
          cleanup = entry.retireLocked();
        }

        executeAndAwaitRetire(cleanup);
        Throwable toThrow =
            (retired && (t instanceof ClosedChannelException || t instanceof CancellationException))
                ? new CancellationException("transport unbound during bind")
                : t;
        rethrow(toThrow);
      }

      boolean bound = false;
      RetireAction postBindCleanup = RetireAction.CLOSED;
      synchronized (lock) {
        if (entry.state == ListenerState.BINDING) {
          entry.state = ListenerState.BOUND;
          reverseConnectsClosed = false;
          bound = true;
        } else {
          postBindCleanup = entry.retireLocked();
        }
      }

      if (bound) {
        return;
      }

      executeAndAwaitRetire(postBindCleanup);
      throw new CancellationException("transport unbound during bind");
    } catch (Throwable t) {
      CompletableFuture<Void> strayPending = null;
      synchronized (lock) {
        if (entry.channel == null && entry.state != ListenerState.CLOSED) {
          activeListeners.remove(entry.address, entry);
          retiringListeners.remove(entry);
          strayPending = entry.abortBeforeRegistrationLocked();
        }
      }
      if (strayPending != null) {
        strayPending.complete(null);
      }
      rethrow(t);
    }
  }

  private void onAcceptedPassiveChannel(
      SocketChannel channel, ServerApplicationContext applicationContext, long bindGeneration) {

    var entry = new ChildEntry(channel);
    boolean accepted;
    synchronized (lock) {
      accepted = (generation == bindGeneration);
      if (accepted) {
        children.add(entry);
      }
    }

    if (!accepted) {
      ServerChannelClose.closeOrForce(channel);
      return;
    }

    ServerChannelClose.observeClose(
        channel,
        () -> {
          synchronized (lock) {
            children.remove(entry);
          }
        });

    OpcTcpServerChannelInitializer.initializePassiveChannel(channel, config, applicationContext);
  }

  /**
   * Request shutdown of the current generation without blocking and return a caller-owned
   * completion for the retiring generation.
   *
   * <p>Every active or admitted listener, every accepted child channel, and every open
   * reverse-connect socket are retired outside the transport lock through {@link
   * #closeOrForce(Channel)}. If a pipeline handler refuses a close or stalls past the force-close
   * bound, the channel is forced closed past the pipeline with one warning logged, and shutdown
   * completes normally once every socket in the retiring generation has closed. Overlapping calls
   * with nothing new to retire observe the same retiring generation, and each call receives its own
   * dependent future so completing, cancelling, or timing out one caller's future does not affect
   * other callers or an independent {@link #unbind()}.
   *
   * <p>Callbacks and handlers — including a {@code bootstrapCustomizer}, an {@link
   * io.netty.channel.EventLoopGroup#register(Channel)} hook, a pipeline handler on any executor, or
   * a reverse-connect attempt observer — must call this method instead of blocking in {@link
   * #unbind()}.
   *
   * <p>This method tracks Netty's channel-close completion and does not guarantee OS-level socket
   * file-descriptor or port release beyond Netty's close contract.
   *
   * @return a caller-owned future that completes once the retiring generation settles.
   */
  public CompletableFuture<Void> unbindAsync() {
    return dependentCopy(unbindAsyncInternal());
  }

  private CompletableFuture<Void> unbindAsyncInternal() {
    OpcTcpServerReverseConnector connectorToClose;
    List<OpcTcpServerReverseConnectAttempt> reverseAttemptsToClose = List.of();
    List<PendingListenerClose> listenersToInitiate = new ArrayList<>();
    List<PendingChildClose> childrenToInitiate = new ArrayList<>();
    List<CompletableFuture<Void>> participants = new ArrayList<>();
    GenerationShutdown shutdown = null;
    GenerationShutdown newShutdownToAttach = null;

    synchronized (lock) {
      generation++;
      reverseConnectsClosed = true;

      boolean hadNewWork = !activeListeners.isEmpty();

      connectorToClose = reverseConnector;
      reverseConnector = null;
      if (connectorToClose != null) {
        reverseAttemptsToClose = connectorToClose.markClosedAndSnapshotAttempts();
        for (OpcTcpServerReverseConnectAttempt attempt : reverseAttemptsToClose) {
          participants.add(attempt.closeFuture());
        }
        if (!reverseAttemptsToClose.isEmpty()) {
          hadNewWork = true;
        }
      }

      retiringListeners.addAll(activeListeners.values());
      activeListeners.clear();

      for (ListenerEntry entry : retiringListeners) {
        RetireAction action = entry.retireLocked();
        if (action.toInitiate() != null) {
          listenersToInitiate.add(action.toInitiate());
          hadNewWork = true;
        }
        if (action.completion() != null) {
          participants.add(action.completion());
        }
      }

      for (ChildEntry entry : children) {
        if (entry.closeInFlight == null) {
          var attempt = new CompletableFuture<Void>();
          entry.closeInFlight = attempt;
          childrenToInitiate.add(new PendingChildClose(entry, attempt));
          participants.add(attempt);
          hadNewWork = true;
        } else {
          participants.add(entry.closeInFlight);
        }
      }

      if (!hadNewWork && currentShutdown != null) {
        shutdown = currentShutdown;
      } else if (!participants.isEmpty()) {
        if (currentShutdown != null) {
          participants.add(currentShutdown.completion());
        }
        GenerationShutdown created =
            new GenerationShutdown(
                participants,
                completedShutdown -> {
                  synchronized (lock) {
                    inFlightShutdowns.remove(completedShutdown);
                    if (currentShutdown == completedShutdown) {
                      currentShutdown = null;
                    }
                  }
                });
        inFlightShutdowns.add(created);
        currentShutdown = created;
        shutdown = created;
        newShutdownToAttach = created;
      }
    }

    if (newShutdownToAttach != null) {
      newShutdownToAttach.attachParticipants();
    }

    for (PendingListenerClose pending : listenersToInitiate) {
      initiateListenerClose(pending.entry(), pending.channel(), pending.completion());
    }

    for (PendingChildClose pending : childrenToInitiate) {
      initiateChildClose(pending.entry(), pending.completion());
    }

    if (connectorToClose != null) {
      connectorToClose.closeAttempts(reverseAttemptsToClose);
    }

    return shutdown != null ? shutdown.completion() : CompletableFuture.completedFuture(null);
  }

  /**
   * {@inheritDoc}
   *
   * <p>Blocking shutdown for independent callers. Requests shutdown of the current generation and
   * waits until every participant in the retiring generation (including binds already admitted
   * before shutdown and open reverse-connect sockets) has closed.
   *
   * <p>Refuses immediately with {@link BlockingOperationException} (without waiting or starting
   * shutdown) when invoked on one of this transport's own event loops ({@link
   * OpcTcpServerTransportConfig#getEventLoop()}), just as Netty's {@code await()} refuses on its
   * event loop.
   *
   * <p>This method makes no guarantee about other executors (such as a separate pipeline {@link
   * EventExecutor} or {@code UnorderedThreadPoolEventExecutor}): a handler or callback on another
   * executor that blocks in {@code unbind()} on a close it must forward will deadlock, just as it
   * would in Netty. Callbacks and handlers must call {@link #unbindAsync()} instead.
   *
   * <p>This method waits only for Netty's channel-close completion and does not guarantee OS-level
   * socket file-descriptor or port release beyond Netty's close contract.
   *
   * @throws BlockingOperationException if called on one of this transport's own event loops.
   */
  @Override
  public void unbind() {
    if (isInEventLoop()) {
      throw new BlockingOperationException(
          "OpcTcpServerTransport.unbind() cannot be called on its event loop; use unbindAsync()");
    }

    awaitUninterruptibly(unbindAsyncInternal());
  }

  /**
   * Return whether the current thread is one of this transport's own event loops ({@link
   * OpcTcpServerTransportConfig#getEventLoop()}).
   *
   * <p>Higher-level managers built on this transport can use this predicate to enforce the same
   * contract as {@link #unbind()}: refuse blocking waits immediately with {@link
   * BlockingOperationException} on the transport's own event loops while making no guarantee about
   * unrelated executors.
   *
   * @return {@code true} if the current thread is one of this transport's own event loops.
   */
  public boolean isInEventLoop() {
    for (EventExecutor executor : config.getEventLoop()) {
      if (executor.inEventLoop()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Close a Netty channel cleanly through its pipeline once, and force it closed past the pipeline
   * if the close is refused, stalls past the force-close bound, or its event loop has shut down.
   *
   * <p>This contract is promised for Milo's own transports on Netty event loops in their normal
   * states—running or terminated normally. It is not promised for channels deregistered and moved
   * between event loops while a close is pending, custom {@link
   * io.netty.util.concurrent.RejectedExecutionHandler}s that park the submitting thread, or
   * application code that blocks a synchronous close continuation while waiting on another caller's
   * close.
   *
   * <p>Each call returns its own caller-owned future, published independently once the socket is
   * physically closed ({@code !channel.isOpen()}), that never completes exceptionally. At most one
   * warning is logged when a forced close is required. While a live event loop owns the channel,
   * forced closure runs {@code channel.unsafe().close(voidPromise())} on that loop (draining
   * outbound buffers and completing Netty's {@code closeFuture()}). Once a channel has been
   * deregistered and its loop has terminated, Netty only permits off-loop {@code
   * channel.unsafe().closeForcibly()}, which runs on a daemon worker so callers are not blocked and
   * closes the OS socket without draining queued outbound writes or completing Netty's {@code
   * closeFuture()}.
   *
   * @param channel the Netty channel to close.
   * @return a caller-owned future that completes once the channel is closed.
   */
  public static CompletableFuture<Void> closeOrForce(Channel channel) {
    return ServerChannelClose.closeOrForce(channel);
  }

  /**
   * Observe physical closure of a Netty channel, invoking {@code onClosed} exactly once after the
   * underlying socket is physically closed ({@code !channel.isOpen()}).
   *
   * <p>This method starts no close on {@code channel}. It observes closure whether initiated by
   * {@link #closeOrForce(Channel)}, by the peer, or after the channel's event loop has terminated
   * normally (including when Netty drops {@code closeFuture()} listener notifications or an
   * ended-loop socket closes via {@code unsafe().closeForcibly()}), without retaining a listener on
   * any {@code EventLoop#terminationFuture()}. If {@code channel} is already physically closed when
   * called, {@code onClosed} runs immediately on the calling thread.
   *
   * <p>Otherwise, {@code onClosed} runs where {@link #closeOrForce(Channel)} publishes completions
   * (on the closing event loop or a close worker thread, never on the shared watchdog thread).
   * {@code onClosed} must not block and should hand off any blocking or application work to another
   * executor. This method shares the same scope and contract limits as {@link
   * #closeOrForce(Channel)}: promised for Milo's own transports on Netty event loops running or
   * terminated normally.
   *
   * @param channel the Netty channel to observe.
   * @param onClosed the callback to invoke once the channel is physically closed.
   */
  public static void observeClose(Channel channel, Runnable onClosed) {
    ServerChannelClose.observeClose(channel, onClosed);
  }

  /**
   * Re-enable outbound reverse-connect attempts after {@link #unbind()} or {@link #unbindAsync()}
   * without binding a passive listener.
   *
   * <p>A newly constructed transport already permits reverse-connect attempts, and {@link
   * #bind(ServerApplicationContext, InetSocketAddress)} also re-enables them. Call this method
   * before restarting reverse-only operation after shutdown.
   */
  public void openReverseConnect() {
    synchronized (lock) {
      reverseConnectsClosed = false;
    }
  }

  /**
   * Start one outbound UA-TCP reverse-connect attempt.
   *
   * <p>The attempt opens a client-direction socket, sends {@code ReverseHello}, and then hands a
   * successful channel to the normal server-side UASC pipeline. This method does not bind or
   * require a passive server listener. The returned attempt owns the channel only until handoff;
   * after the client sends {@code Hello}, normal server transport and SecureChannel handling own
   * the channel lifecycle.
   *
   * <p>Per Netty's {@link io.netty.bootstrap.Bootstrap} contract, {@link
   * io.netty.channel.EventLoopGroup#register(Channel)} must report registration failure through a
   * failed {@link ChannelFuture} rather than registering a channel and then throwing synchronously.
   *
   * @param parameters the reverse-connect attempt parameters.
   * @return a handle that observes and controls the attempt.
   * @throws IllegalStateException if the transport is currently unbound.
   */
  public OpcTcpServerReverseConnectAttempt connectReverse(
      OpcTcpServerReverseConnectParameters parameters) {

    OpcTcpServerReverseConnector connector;
    synchronized (lock) {
      if (reverseConnectsClosed) {
        throw new IllegalStateException("transport is unbound");
      }

      if (reverseConnector == null) {
        reverseConnector = new OpcTcpServerReverseConnector(config);
      }
      connector = reverseConnector;
    }

    try {
      return connector.connect(parameters);
    } catch (OpcTcpServerReverseConnector.ConnectorClosedException e) {
      throw new IllegalStateException("transport is unbound", e);
    }
  }

  private void executeAndAwaitRetire(RetireAction action) {
    if (action.toInitiate() != null) {
      PendingListenerClose pending = action.toInitiate();
      initiateListenerClose(pending.entry(), pending.channel(), pending.completion());
    }
    CompletableFuture<Void> completion = action.completion();
    if (completion != null) {
      awaitUninterruptibly(completion);
    }
  }

  private void initiateListenerClose(
      ListenerEntry entry, Channel channel, CompletableFuture<Void> completion) {

    ServerChannelClose.closeOrForce(channel)
        .whenComplete(
            (ignored, error) -> {
              boolean handled;
              synchronized (lock) {
                if (entry.closeInFlight != completion) {
                  return;
                }
                handled = true;
                entry.finishCloseLocked(completion);
                retiringListeners.remove(entry);
              }
              if (handled) {
                completion.complete(null);
              }
            });
  }

  private void initiateChildClose(ChildEntry entry, CompletableFuture<Void> completion) {
    LOGGER.info("Closing child channel: {}", entry.channel);

    ServerChannelClose.closeOrForce(entry.channel)
        .whenComplete(
            (ignored, error) -> {
              synchronized (lock) {
                if (entry.closeInFlight != completion) {
                  return;
                }
                entry.closeInFlight = null;
                children.remove(entry);
              }
              completion.complete(null);
            });
  }

  private static CompletableFuture<Void> dependentCopy(CompletableFuture<Void> source) {
    var copy = new CompletableFuture<Void>();
    source.whenComplete((ignored, error) -> copy.complete(null));
    return copy;
  }

  private static void awaitUninterruptibly(CompletableFuture<Void> future) {
    boolean interrupted = false;
    try {
      while (true) {
        try {
          future.get();
          return;
        } catch (InterruptedException e) {
          interrupted = true;
        } catch (CancellationException | ExecutionException e) {
          return;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void rethrow(Throwable throwable) throws E {
    throw (E) throwable;
  }

  private enum ListenerState {
    BINDING,
    BOUND,
    RETIRING,
    CLOSED
  }

  /**
   * Owns one bound or binding address through retirement and close.
   *
   * <p>Who finishes this listener's close is determined solely by {@code state}, {@code channel},
   * and {@code closeInFlight} (all guarded by the enclosing transport lock):
   *
   * <ul>
   *   <li>{@code RETIRING} with {@code channel == null}: the bind path completes {@code
   *       closeInFlight} either by aborting before registration or by closing the channel in {@link
   *       #attachChannelLocked(Channel)}.
   *   <li>{@code RETIRING} with {@code channel != null} and {@code closeInFlight != null}: {@link
   *       ServerChannelClose#closeOrForce(Channel)} closes the channel and completes {@code
   *       closeInFlight} via {@link #finishCloseLocked(CompletableFuture)}.
   * </ul>
   */
  private static final class ListenerEntry {
    final InetSocketAddress address;
    final long generation;
    final CompletableFuture<Void> bindAttemptDone = new CompletableFuture<>();

    ListenerState state = ListenerState.BINDING;
    @Nullable Channel channel;
    @Nullable CompletableFuture<Void> closeInFlight;

    ListenerEntry(InetSocketAddress address, long generation) {
      this.address = address;
      this.generation = generation;
    }

    RetireAction retireLocked() {
      if (state == ListenerState.CLOSED) {
        return RetireAction.CLOSED;
      }

      state = ListenerState.RETIRING;

      if (closeInFlight != null) {
        return new RetireAction(null, closeInFlight);
      }

      var attempt = new CompletableFuture<Void>();
      closeInFlight = attempt;

      if (channel == null) {
        return new RetireAction(null, attempt);
      }

      return new RetireAction(new PendingListenerClose(this, channel, attempt), attempt);
    }

    @Nullable PendingListenerClose attachChannelLocked(Channel registeredChannel) {
      this.channel = registeredChannel;
      if (state == ListenerState.BINDING) {
        return null;
      }

      if (closeInFlight == null) {
        closeInFlight = new CompletableFuture<>();
      }
      return new PendingListenerClose(this, registeredChannel, closeInFlight);
    }

    @Nullable CompletableFuture<Void> abortBeforeRegistrationLocked() {
      state = ListenerState.CLOSED;
      CompletableFuture<Void> pending = closeInFlight;
      closeInFlight = null;
      return pending;
    }

    void finishCloseLocked(CompletableFuture<Void> completion) {
      if (closeInFlight == completion) {
        closeInFlight = null;
      }
      state = ListenerState.CLOSED;
    }
  }

  private static final class ChildEntry {
    final Channel channel;
    @Nullable CompletableFuture<Void> closeInFlight;

    ChildEntry(Channel channel) {
      this.channel = channel;
    }
  }

  /**
   * Shared completion for one retiring generation. Waits for every participant to close and runs
   * {@code onSettled} before completing the shared future.
   */
  private static final class GenerationShutdown {

    private final CompletableFuture<Void> completion = new CompletableFuture<>();
    private final List<CompletableFuture<Void>> participants;
    private final Consumer<GenerationShutdown> onSettled;

    GenerationShutdown(
        List<CompletableFuture<Void>> participants, Consumer<GenerationShutdown> onSettled) {
      this.participants = List.copyOf(participants);
      this.onSettled = onSettled;
    }

    CompletableFuture<Void> completion() {
      return completion;
    }

    void attachParticipants() {
      if (participants.isEmpty()) {
        onSettled.accept(this);
        completion.complete(null);
        return;
      }

      var remaining = new AtomicInteger(participants.size());

      for (CompletableFuture<Void> participant : participants) {
        participant.whenComplete(
            (ignored, error) -> {
              if (remaining.decrementAndGet() == 0) {
                onSettled.accept(this);
                completion.complete(null);
              }
            });
      }
    }
  }

  private record PendingListenerClose(
      ListenerEntry entry, Channel channel, CompletableFuture<Void> completion) {}

  private record PendingChildClose(ChildEntry entry, CompletableFuture<Void> completion) {}

  private record RetireAction(
      @Nullable PendingListenerClose toInitiate, @Nullable CompletableFuture<Void> completion) {
    static final RetireAction CLOSED = new RetireAction(null, null);
  }
}
