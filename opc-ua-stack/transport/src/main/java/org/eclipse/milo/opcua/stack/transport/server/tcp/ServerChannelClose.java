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

import static java.util.Objects.requireNonNull;

import io.netty.channel.Channel;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Closes a Netty {@link Channel} cleanly through its pipeline once, and forces closure past the
 * pipeline if the close is refused, stalls past a bound, or cannot run on a terminated event loop.
 *
 * <p>This helper's contract covers Milo's own transports on Netty event loops in their normal
 * states—either running or terminated normally. It does not promise behavior for channels
 * deregistered and moved to another event loop while a close is pending, custom {@link
 * io.netty.util.concurrent.RejectedExecutionHandler}s that park the submitting thread, or
 * application code that blocks a synchronous close continuation while waiting on another caller's
 * close.
 *
 * <p>One per-channel state coordinates both {@link #closeOrForce(Channel)} and {@link
 * #observeClose(Channel, Runnable)} on a single shared watchdog tick. Each close arms one immutable
 * deadline when it starts; dispatch retries never overwrite or cancel it. The watchdog only reads
 * state and hands off work (including error logging) to {@code WORKER_EXECUTOR}—never calling
 * {@link EventLoop#execute(Runnable)}, {@code closeForcibly()}, future completions, observer
 * callbacks, or the logger on the watchdog thread—with at most one pending worker per channel.
 * Watchdog and worker threads do not inherit caller thread-locals. On physical closure, every
 * pre-close caller future and every close observer publishes independently.
 */
final class ServerChannelClose {

  private static final Logger LOGGER = LoggerFactory.getLogger(ServerChannelClose.class);

  static final long DEFAULT_FORCE_CLOSE_TIMEOUT_MILLIS = 5_000L;
  static volatile long forceCloseTimeoutMillis = DEFAULT_FORCE_CLOSE_TIMEOUT_MILLIS;

  private static final long POLL_INTERVAL_MILLIS = 25L;

  private static final AttributeKey<ChannelState> STATE_KEY =
      AttributeKey.valueOf(ServerChannelClose.class, "state");

  private static final Set<ChannelState> ACTIVE = ConcurrentHashMap.newKeySet();
  private static final Object TICK_LOCK = new Object();
  private static @Nullable ScheduledFuture<?> tickTask;

  private static final ScheduledThreadPoolExecutor WATCHDOG = createWatchdog();
  private static final ExecutorService WORKER_EXECUTOR = createWorkerExecutor();

  private ServerChannelClose() {}

  /**
   * Close {@code channel} through its pipeline once, forcing it closed past the pipeline on refusal
   * or after {@link #forceCloseTimeoutMillis}. The returned future is caller-owned, completes
   * normally only once the socket is closed, and never fails.
   */
  static CompletableFuture<Void> closeOrForce(Channel channel) {
    requireNonNull(channel, "channel");

    if (isSettledClosed(channel)) {
      settleIfTracked(channel);
      return CompletableFuture.completedFuture(null);
    }

    ChannelState state = getOrCreateState(channel);
    var callerFuture = new CompletableFuture<Void>();
    state.addCallback(() -> callerFuture.complete(null));
    state.startClose(Math.max(1L, forceCloseTimeoutMillis));
    return isSettledClosed(channel) ? CompletableFuture.completedFuture(null) : callerFuture;
  }

  /**
   * Reliably observe physical closure of {@code channel}, invoking {@code onClosed} at most once
   * after {@link #isSettledClosed(Channel)} becomes {@code true}, without retaining any listener on
   * any {@link EventLoop#terminationFuture()}.
   */
  static void observeClose(Channel channel, Runnable onClosed) {
    requireNonNull(channel, "channel");
    requireNonNull(onClosed, "onClosed");

    if (isSettledClosed(channel)) {
      settleIfTracked(channel);
      runCallback(onClosed);
      return;
    }

    ChannelState state = getOrCreateState(channel);
    state.addCallback(onClosed);
    if (!state.settled.get()) {
      activate(state);
      state.step(System.nanoTime(), false);
    }
  }

  /**
   * Returns {@code true} only when {@code channel} is physically closed ({@code !isOpen()}) and no
   * further Netty {@code closeFuture()} listener notification should be awaited.
   */
  static boolean isSettledClosed(Channel channel) {
    if (channel.isOpen()) {
      return false;
    }
    return channel.closeFuture().isDone() || !channel.isRegistered() || isExecutorShutdown(channel);
  }

  static boolean isExecutorShutdown(Channel channel) {
    EventLoop loop = eventLoopOrNull(channel);
    return loop == null || loop.isShutdown();
  }

  private static void settleIfTracked(Channel channel) {
    ChannelState existing = channel.attr(STATE_KEY).get();
    if (existing != null) {
      existing.settle(true);
    }
  }

  private static ChannelState getOrCreateState(Channel channel) {
    ChannelState existing = channel.attr(STATE_KEY).get();
    if (existing != null) {
      return existing;
    }

    var created = new ChannelState(channel);
    ChannelState raced = channel.attr(STATE_KEY).setIfAbsent(created);
    if (raced != null) {
      return raced;
    }

    if (!isSettledClosed(channel) && !channel.closeFuture().isDone()) {
      channel.closeFuture().addListener(f -> created.onCloseFutureDone());
    }
    return created;
  }

  private static void activate(ChannelState state) {
    if (state.settled.get() || !ACTIVE.add(state)) {
      return;
    }
    if (state.settled.get()) {
      deactivate(state);
      return;
    }
    synchronized (TICK_LOCK) {
      if (!ACTIVE.isEmpty() && tickTask == null) {
        tickTask =
            WATCHDOG.scheduleWithFixedDelay(
                ServerChannelClose::tick,
                POLL_INTERVAL_MILLIS,
                POLL_INTERVAL_MILLIS,
                TimeUnit.MILLISECONDS);
      }
    }
  }

  private static void deactivate(ChannelState state) {
    if (ACTIVE.remove(state) && ACTIVE.isEmpty()) {
      synchronized (TICK_LOCK) {
        if (ACTIVE.isEmpty() && tickTask != null) {
          tickTask.cancel(false);
          tickTask = null;
        }
      }
    }
  }

  // Watchdog entry point: reads state and hands off all work (including error logging) to
  // WORKER_EXECUTOR without calling EventLoop.execute(), closeForcibly(), future completions,
  // observer callbacks, or the logger on the watchdog thread.
  private static void tick() {
    long nowNanos = System.nanoTime();
    for (ChannelState state : ACTIVE) {
      try {
        state.poll(nowNanos);
      } catch (Throwable t) {
        Channel channel = state.channel;
        try {
          WORKER_EXECUTOR.execute(
              () -> LOGGER.warn("Channel close tick failed for {}", channel, t));
        } catch (Throwable ignored) {
          // Never let an uncaught throwable cancel the shared fixed-delay watchdog task.
        }
      }
    }
  }

  private static @Nullable EventLoop eventLoopOrNull(Channel channel) {
    try {
      return channel.eventLoop();
    } catch (IllegalStateException e) {
      return null;
    }
  }

  private static String unregisteredReason(@Nullable EventLoop loop) {
    return loop == null
        ? "channel not registered to an event loop"
        : "event loop shut down while channel unregistered";
  }

  private static Throwable closeFailureCause(Future<?> future) {
    Throwable cause = future.cause();
    if (cause != null) {
      return cause;
    }
    return future.isCancelled()
        ? new CancellationException("Channel close cancelled")
        : new IllegalStateException("Channel close failed without cause");
  }

  private static void runCallback(Runnable callback) {
    try {
      callback.run();
    } catch (Throwable t) {
      LOGGER.warn("Channel close callback failed", t);
    }
  }

  private static Thread newDaemonThread(Runnable target, String name) {
    Thread thread = new Thread(null, target, name, 0L, false);
    thread.setDaemon(true);
    thread.setContextClassLoader(ServerChannelClose.class.getClassLoader());
    return thread;
  }

  private static ScheduledThreadPoolExecutor createWatchdog() {
    var executor =
        new ScheduledThreadPoolExecutor(1, r -> newDaemonThread(r, "milo-channel-close-watchdog"));
    executor.setKeepAliveTime(5, TimeUnit.SECONDS);
    executor.allowCoreThreadTimeOut(true);
    executor.setRemoveOnCancelPolicy(true);
    return executor;
  }

  private static ExecutorService createWorkerExecutor() {
    var counter = new AtomicInteger(0);
    return Executors.newCachedThreadPool(
        r -> newDaemonThread(r, "milo-channel-close-worker-" + counter.incrementAndGet()));
  }

  private record CloseDeadline(long timeoutMillis, long deadlineNanos) {}

  private static final class ChannelState {

    private final Channel channel;
    private final AtomicBoolean settled = new AtomicBoolean(false);
    private final AtomicReference<@Nullable CloseDeadline> closeDeadline = new AtomicReference<>();
    private final AtomicBoolean forcing = new AtomicBoolean(false);
    private final AtomicBoolean politeInPipeline = new AtomicBoolean(false);
    private final AtomicBoolean workerInFlight = new AtomicBoolean(false);
    private final AtomicReference<@Nullable EventLoop> loopTaskTarget = new AtomicReference<>();

    private @Nullable List<Runnable> callbacks = new ArrayList<>(1);

    ChannelState(Channel channel) {
      this.channel = channel;
    }

    void addCallback(Runnable onClosed) {
      synchronized (this) {
        if (callbacks != null) {
          callbacks.add(onClosed);
          return;
        }
      }
      runCallback(onClosed);
    }

    void startClose(long requestedTimeoutMillis) {
      long nowNanos = System.nanoTime();
      var deadline =
          new CloseDeadline(
              requestedTimeoutMillis,
              nowNanos + TimeUnit.MILLISECONDS.toNanos(requestedTimeoutMillis));
      try {
        if (closeDeadline.compareAndSet(null, deadline)) {
          step(nowNanos, false);
        }
      } finally {
        activate(this);
      }
    }

    // Runs exclusively on the watchdog thread: only reads state and hands off to WORKER_EXECUTOR.
    void poll(long nowNanos) {
      if (settled.get()) {
        return;
      }
      if (isSettledClosed(channel)) {
        settle(true);
        return;
      }
      if (workerInFlight.get()) {
        return;
      }

      boolean wantForce = forcing.get() || forceReason(nowNanos) != null;
      if (!wantForce && closeDeadline.get() == null) {
        return;
      }

      EventLoop loop = eventLoopOrNull(channel);
      boolean needsDispatch =
          (loop == null || loop.isShutdown())
              ? !channel.isRegistered()
              : (wantForce || !politeInPipeline.get()) && loopTaskTarget.get() != loop;
      if (needsDispatch) {
        dispatchOnWorker();
      }
    }

    private void dispatchOnWorker() {
      if (!workerInFlight.compareAndSet(false, true)) {
        return;
      }

      try {
        WORKER_EXECUTOR.execute(
            () -> {
              try {
                step(System.nanoTime(), true);
              } finally {
                workerInFlight.set(false);
              }
            });
      } catch (Throwable t) {
        workerInFlight.set(false);
        throw t;
      }
    }

    void step(long nowNanos, boolean onWorker) {
      if (settled.get()) {
        return;
      }
      if (isSettledClosed(channel)) {
        settle(false);
        return;
      }
      if (!checkForceTriggers(nowNanos) && closeDeadline.get() == null) {
        return;
      }

      EventLoop loop = eventLoopOrNull(channel);
      if (loop == null || loop.isShutdown()) {
        if (!channel.isRegistered()) {
          markForcing(unregisteredReason(loop), null);
          if (onWorker) {
            if (!channel.isRegistered()) {
              channel.unsafe().closeForcibly();
            }
            if (isSettledClosed(channel)) {
              settle(false);
            }
          } else {
            dispatchOnWorker();
          }
        }
        return;
      }

      if (forcing.get() || !politeInPipeline.get()) {
        submitOnLoop(loop, onWorker);
      }
    }

    void onCloseFutureDone() {
      if (settled.get()) {
        return;
      }
      if (isSettledClosed(channel)) {
        settle(false);
      } else if (channel.isOpen() && !forcing.get()) {
        forceNow("physical close failed while channel remained open", null, false);
      }
    }

    private @Nullable String forceReason(long nowNanos) {
      if (channel.closeFuture().isDone() && channel.isOpen()) {
        return "physical close failed while channel remained open";
      }
      CloseDeadline deadline = closeDeadline.get();
      if (deadline != null && deadline.deadlineNanos() - nowNanos <= 0L) {
        return "close timed out after " + deadline.timeoutMillis() + " ms";
      }
      return null;
    }

    private boolean checkForceTriggers(long nowNanos) {
      if (forcing.get()) {
        return true;
      }
      String reason = forceReason(nowNanos);
      if (reason != null) {
        markForcing(reason, null);
        return true;
      }
      return false;
    }

    private void forceNow(String reason, @Nullable Throwable cause, boolean onWorker) {
      if (settled.get() || isSettledClosed(channel)) {
        settle(false);
        return;
      }
      markForcing(reason, cause);
      step(System.nanoTime(), onWorker);
    }

    private void markForcing(String reason, @Nullable Throwable cause) {
      if (forcing.compareAndSet(false, true)) {
        LOGGER.warn("Forcing close of channel {} ({})", channel, reason, cause);
      }
      activate(this);
    }

    private void submitOnLoop(EventLoop loop, boolean onWorker) {
      if (loop.inEventLoop()) {
        runOnLoop(loop);
        return;
      }

      EventLoop previous = loopTaskTarget.get();
      if ((previous == loop && !loop.isShutdown())
          || !loopTaskTarget.compareAndSet(previous, loop)) {
        return;
      }

      try {
        loop.execute(
            () -> {
              loopTaskTarget.compareAndSet(loop, null);
              runOnLoop(loop);
            });
      } catch (RejectedExecutionException e) {
        loopTaskTarget.compareAndSet(loop, null);
        if (loop.isShutdown() && !channel.isRegistered()) {
          forceNow("event loop shut down while channel unregistered", e, onWorker);
        }
      }
    }

    private void runOnLoop(EventLoop loop) {
      if (settled.get() || isSettledClosed(channel)) {
        settle(false);
        return;
      }

      EventLoop ownerNow = eventLoopOrNull(channel);
      if (channel.isRegistered() && ownerNow != loop) {
        return;
      }
      if (!channel.isRegistered() && (ownerNow == null || ownerNow.isShutdown())) {
        forceNow(unregisteredReason(ownerNow), null, false);
        return;
      }
      if (checkForceTriggers(System.nanoTime())) {
        if (channel.closeFuture().isDone()) {
          // AbstractUnsafe.close() already ran and doClose() threw leaving the socket open;
          // unsafe().close() would be a no-op because closeInitiated is already set.
          channel.unsafe().closeForcibly();
        } else {
          channel.unsafe().close(channel.unsafe().voidPromise());
        }
        if (isSettledClosed(channel)) {
          settle(false);
        }
        return;
      }
      if (!politeInPipeline.compareAndSet(false, true)) {
        return;
      }

      try {
        ChannelPromise closePromise = channel.newPromise();
        closePromise.addListener(
            future -> {
              if (isSettledClosed(channel)) {
                settle(false);
              } else if (!future.isSuccess()) {
                forceNow("close refused", closeFailureCause(future), false);
              } else {
                forceNow("close succeeded while channel remained open", null, false);
              }
            });
        channel.close(closePromise);
      } catch (Throwable t) {
        forceNow("close threw", t, false);
      }
    }

    void settle(boolean offloadAll) {
      if (!settled.compareAndSet(false, true)) {
        return;
      }
      deactivate(this);

      List<Runnable> toRun;
      synchronized (this) {
        toRun = callbacks;
        callbacks = null;
      }

      if (toRun == null || toRun.isEmpty()) {
        return;
      }

      int startOffload = offloadAll ? 0 : 1;
      for (int i = startOffload; i < toRun.size(); i++) {
        Runnable callback = toRun.get(i);
        WORKER_EXECUTOR.execute(() -> runCallback(callback));
      }
      if (!offloadAll) {
        runCallback(toRun.get(0));
      }
    }
  }
}
