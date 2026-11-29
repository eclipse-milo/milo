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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.DefaultSelectStrategyFactory;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.DefaultEventExecutorChooserFactory;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.RejectedExecutionHandlers;
import io.netty.util.concurrent.UnorderedThreadPoolEventExecutor;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.channels.spi.SelectorProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.channel.messages.HelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.ReverseHelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

@Timeout(60)
class ReverseConnectManagerTest {

  private static final String SERVER_URI = "urn:server";

  private EventLoopGroup eventLoop;
  private ScheduledExecutorService scheduler;
  private ReverseConnectManager manager;

  @AfterEach
  void tearDown() throws Exception {
    if (manager != null) {
      manager.shutdown();
    }
    if (eventLoop != null) {
      eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  @Test
  void startupAndShutdownBindAndUnbindListeners() throws Exception {
    manager = newManagerBuilder().build();

    manager.startup();

    ReverseConnectManagerSnapshot started = manager.snapshot();
    assertTrue(started.running());
    assertEquals(1, started.listeners().size());
    assertTrue(started.listeners().get(0).bound());
    assertInstanceOf(InetSocketAddress.class, started.listeners().get(0).boundAddress());

    manager.shutdown();

    ReverseConnectManagerSnapshot stopped = manager.snapshot();
    assertFalse(stopped.running());
    assertFalse(stopped.listeners().get(0).bound());
  }

  // A shutdown completed during application customization must fence the later listener bind.
  @Test
  void shutdownDuringStartupPreventsLateListenerBind() throws Exception {
    CountDownLatch customizing = new CountDownLatch(1);
    CountDownLatch resumeStartup = new CountDownLatch(1);
    manager =
        newManagerBuilder()
            .setBootstrapCustomizer(
                bootstrap -> {
                  customizing.countDown();
                  try {
                    assertTrue(resumeStartup.await(5, TimeUnit.SECONDS));
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                  }
                })
            .build();
    ExecutorService startupExecutor = Executors.newSingleThreadExecutor();
    try {
      Future<?> startup =
          startupExecutor.submit(
              () -> {
                manager.startup();
                return null;
              });
      assertTrue(customizing.await(5, TimeUnit.SECONDS));
      manager.shutdown();
      resumeStartup.countDown();
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> startup.get(5, TimeUnit.SECONDS));
      assertInstanceOf(CancellationException.class, failure.getCause());
      assertFalse(manager.snapshot().running());
      assertFalse(manager.snapshot().listeners().get(0).bound());
    } finally {
      resumeStartup.countDown();
      startupExecutor.shutdownNow();
    }
  }

  // #2304: startup() once held the manager lock while it waited for a later listener's bind. The
  // bind runs on the event loop, and on a one-thread loop that thread was blocked on the same lock
  // by a connection to the earlier listener. Neither could move until startup() was interrupted.
  @Test
  void connectionDuringLaterListenerBindDoesNotDeadlockStartup() throws Exception {
    CompletableFuture<Channel> firstListener = new CompletableFuture<>();
    BindGate secondBind = new BindGate(false);
    AtomicInteger bootstraps = new AtomicInteger();
    RecordingListener listener = new RecordingListener();

    manager =
        newManagerBuilder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setBootstrapCustomizer(
                bootstrap -> {
                  if (bootstraps.getAndIncrement() == 0) {
                    bootstrap.handler(
                        new ChannelInitializer<Channel>() {
                          @Override
                          protected void initChannel(Channel channel) {
                            firstListener.complete(channel);
                          }
                        });
                  } else {
                    bootstrap.handler(secondBind);
                  }
                })
            .build();
    manager.addListener(listener);

    CompletableFuture<Void> startup = new CompletableFuture<>();
    Thread startupThread = startupThread(manager, startup);
    startupThread.start();

    try (Socket socket = new Socket()) {
      secondBind.awaitHeldBind();
      InetSocketAddress firstAddress =
          (InetSocketAddress) firstListener.get(5, TimeUnit.SECONDS).localAddress();

      // A server dials the first listener while the second one binds. The deadlocked loop never
      // got as far as accepting it.
      socket.connect(firstAddress);
      waitUntil(() -> !listener.accepted.isEmpty());

      secondBind.releaseBind();

      startup.get(5, TimeUnit.SECONDS);
      assertEquals(List.of("bound", "bound"), listener.listenerEvents);
    } finally {
      startupThread.interrupt();
      startupThread.join(5_000);
    }
  }

  // #2300: an interrupt while startup() waited for a bind once abandoned the bind still in flight
  // on the event loop. It completed after startup() threw and after shutdown(), and held the port
  // until the event loop shut down. The interrupt must still end the wait: the bind may never
  // complete.
  @Test
  void interruptDuringListenerBindClosesListenerBeforeStartupThrows() throws Exception {
    BindGate gate = new BindGate(false);
    manager =
        newManagerBuilder().setBootstrapCustomizer(bootstrap -> bootstrap.handler(gate)).build();

    CompletableFuture<Void> startup = new CompletableFuture<>();
    Thread startupThread = startupThread(manager, startup);
    startupThread.start();

    try {
      ChannelPromise heldBind = gate.awaitHeldBind();
      startupThread.interrupt();

      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> startup.get(5, TimeUnit.SECONDS));
      assertInstanceOf(InterruptedException.class, failure.getCause());
      assertFalse(heldBind.channel().isOpen(), "listener still open after startup() threw");

      gate.releaseBind();
      assertTrue(heldBind.await(5, TimeUnit.SECONDS));
      assertFalse(heldBind.isSuccess(), "abandoned bind took the port after startup() threw");
    } finally {
      gate.releaseBind();
      startupThread.join(5_000);
    }
  }

  // #2300: a failed startup must not throw until its listeners are closed, even when a concurrent
  // shutdown() owns the close. A caller that binds the same address as soon as it catches the
  // exception would otherwise find it still in use.
  @Test
  void failedStartupWaitsForListenerCloseOwnedByConcurrentShutdown() throws Exception {
    BindGate gate = new BindGate(true);
    CountDownLatch startupFailed = new CountDownLatch(1);
    ExecutorService shutdownExecutor = Executors.newSingleThreadExecutor();

    manager =
        newManagerBuilder().setBootstrapCustomizer(bootstrap -> bootstrap.handler(gate)).build();
    manager.addListener(
        new ReverseConnectListener() {
          @Override
          public void onError(@NonNull Throwable error) {
            startupFailed.countDown();
          }
        });

    CompletableFuture<Void> startup = new CompletableFuture<>();
    Thread startupThread = startupThread(manager, startup);
    startupThread.start();

    try {
      ChannelPromise heldBind = gate.awaitHeldBind();

      Future<?> concurrentShutdown = shutdownExecutor.submit(manager::shutdown);
      waitUntil(() -> concurrentShutdown.isDone() || gate.closeHeld());

      startupThread.interrupt();
      assertTrue(startupFailed.await(5, TimeUnit.SECONDS), "startup() did not see the interrupt");

      // From here startup() either throws at once, or parks until the held close completes.
      waitUntil(() -> startup.isDone() || startupThread.getState() == Thread.State.WAITING);
      assertFalse(startup.isDone(), "startup() threw while its listener was still open");

      gate.releaseClose();

      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> startup.get(5, TimeUnit.SECONDS));
      assertInstanceOf(InterruptedException.class, failure.getCause());
      assertFalse(heldBind.channel().isOpen(), "listener still open after startup() threw");

      concurrentShutdown.get(5, TimeUnit.SECONDS);
    } finally {
      gate.releaseClose();
      gate.releaseBind();
      startupThread.join(5_000);
      shutdownExecutor.shutdownNow();
    }
  }

  // On the manager's own event loop, startup() could never finish waiting for a bind that loop
  // must run. It once threw there before requesting anything, and later returned without a word.
  // As Netty's sync() does on an event loop, it must request the startup and then refuse to wait.
  @Test
  void startupOnTheManagersOwnEventLoopRequestsThenRefuses() throws Exception {
    manager = newManagerBuilder().build();

    Throwable thrown =
        eventLoop
            .submit(
                () -> {
                  try {
                    manager.startup();
                    return null;
                  } catch (Throwable t) {
                    return t;
                  }
                })
            .get(5, TimeUnit.SECONDS);

    assertInstanceOf(IllegalStateException.class, thrown);

    manager.startupAsync().get(5, TimeUnit.SECONDS);
    assertTrue(
        manager.snapshot().listeners().get(0).bound(), "the refused startup was not requested");
  }

  // Every starter must get the outcome of the one startup. A second startupAsync() while the first
  // bind was in flight once failed at once with "already running", though the startup went on to
  // succeed.
  @Test
  void concurrentStartersShareOneOutcome() throws Exception {
    BindGate gate = new BindGate(false);
    manager =
        newManagerBuilder().setBootstrapCustomizer(bootstrap -> bootstrap.handler(gate)).build();

    try {
      CompletableFuture<Void> first = manager.startupAsync();
      gate.awaitHeldBind();
      CompletableFuture<Void> second = manager.startupAsync();

      assertFalse(second.isDone(), "the second starter had an outcome before the bind finished");

      gate.releaseBind();
      first.get(5, TimeUnit.SECONDS);
      second.get(5, TimeUnit.SECONDS);
    } finally {
      gate.releaseBind();
    }
  }

  // Every caller of a startup that failed must get its failure. A caller that joined while the
  // failed startup was still closing what it had opened, or after, once got "cannot be restarted"
  // in its place, and the bind failure was lost to it.
  @Test
  void everyJoinerOfAFailedStartupGetsItsFailure() throws Exception {
    BindGate firstListener = new BindGate(true);
    AtomicInteger bootstraps = new AtomicInteger();

    try (ServerSocket occupied = new ServerSocket()) {
      occupied.bind(new InetSocketAddress("127.0.0.1", 0));

      manager =
          newManagerBuilder()
              .addBindAddress((InetSocketAddress) occupied.getLocalSocketAddress())
              .setBootstrapCustomizer(
                  bootstrap -> {
                    if (bootstraps.getAndIncrement() == 0) {
                      bootstrap.handler(firstListener);
                    }
                  })
              .build();

      CompletableFuture<Void> first = manager.startupAsync();
      firstListener.awaitHeldBind();
      firstListener.releaseBind();

      // The second listener cannot bind, and the first one's held close keeps the rollback open.
      waitUntil(firstListener::closeHeld);
      CompletableFuture<Void> joined = manager.startupAsync();
      assertFalse(
          joined.isDone(), "a caller that joined the rollback had an outcome before it ended");

      firstListener.releaseClose();

      Throwable failure =
          assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS)).getCause();
      assertInstanceOf(BindException.class, failure);
      assertSame(
          failure,
          assertThrows(ExecutionException.class, () -> joined.get(5, TimeUnit.SECONDS)).getCause());
      assertSame(
          failure,
          assertThrows(
                  ExecutionException.class, () -> manager.startupAsync().get(5, TimeUnit.SECONDS))
              .getCause());
    } finally {
      firstListener.releaseClose();
      firstListener.releaseBind();
    }
  }

  // The blocking forms promise nothing on executors the manager does not own, since no test sees
  // every Netty executor. The asynchronous forms are how code there starts and stops a manager.
  @Test
  void asyncFormsWorkFromAnotherNettyExecutorsThread() throws Exception {
    UnorderedThreadPoolEventExecutor worker = new UnorderedThreadPoolEventExecutor(1);
    manager = newManagerBuilder().build();

    try {
      CompletableFuture<Void> startedThenStopped =
          worker
              .submit(
                  () ->
                      manager
                          .startupAsync()
                          .thenCompose(v -> manager.shutdownAsync())
                          .toCompletableFuture())
              .get(5, TimeUnit.SECONDS);

      startedThenStopped.get(5, TimeUnit.SECONDS);
      assertFalse(manager.snapshot().running());
    } finally {
      worker.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).await(5, TimeUnit.SECONDS);
    }
  }

  // The outcome every caller shares stays private. Each caller gets its own dependent future, so
  // one that completes, cancels or times out its future cannot change another's.
  @Test
  void callersCannotCompleteEachOthersOutcome() throws Exception {
    BindGate gate = new BindGate(true);
    manager =
        newManagerBuilder().setBootstrapCustomizer(bootstrap -> bootstrap.handler(gate)).build();

    try {
      CompletableFuture<Void> impatientStarter = manager.startupAsync();
      gate.awaitHeldBind();
      impatientStarter.completeExceptionally(new TimeoutException("gave up"));

      CompletableFuture<Void> starter = manager.startupAsync();
      assertFalse(starter.isDone(), "another caller completed this caller's startup");
      gate.releaseBind();
      starter.get(5, TimeUnit.SECONDS);

      CompletableFuture<Void> impatientStopper = manager.shutdownAsync();
      waitUntil(gate::closeHeld);
      impatientStopper.complete(null);

      CompletableFuture<Void> stopper = manager.shutdownAsync();
      assertFalse(stopper.isDone(), "another caller completed this caller's stop");
      gate.releaseClose();
      stopper.get(5, TimeUnit.SECONDS);
    } finally {
      gate.releaseBind();
      gate.releaseClose();
    }
  }

  // The manager's own thread runs what its callback executor refuses. A callback there that waited
  // in shutdown() would wait for work queued behind itself on that thread. It must request the
  // stop and then refuse to wait.
  @Test
  void shutdownOnTheManagersOwnThreadRequestsThenRefuses() throws Exception {
    AtomicBoolean refuse = new AtomicBoolean(false);
    Executor refusing =
        task -> {
          if (refuse.get()) {
            throw new RejectedExecutionException("refused");
          }
          task.run();
        };
    CompletableFuture<Throwable> thrown = new CompletableFuture<>();

    manager = newManagerBuilder().setExecutor(refusing).build();
    manager.addListener(
        new ReverseConnectListener() {
          @Override
          public void onCandidateAccepted(@NonNull ReverseConnectCandidateSnapshot snapshot) {
            try {
              manager.shutdown();
              thrown.complete(null);
            } catch (Throwable t) {
              thrown.complete(t);
            }
          }
        });
    manager.startup();
    refuse.set(true);

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      assertInstanceOf(IllegalStateException.class, thrown.get(5, TimeUnit.SECONDS));

      manager.shutdownAsync().get(5, TimeUnit.SECONDS);
      assertFalse(manager.snapshot().running(), "the refused stop was not requested");
    }
  }

  // shutdown() once stopped at the first listener whose close failed. Later listeners stayed
  // bound, waiting registrations were never cancelled, and no unbound event was reported. A close
  // a listener's pipeline refuses is forced past it, and the stop frees both ports.
  @Test
  void refusedListenerCloseIsForcedAndTheStopGoesOn() throws Exception {
    AtomicBoolean failClose = new AtomicBoolean(true);
    AtomicReference<Channel> failingListener = new AtomicReference<>();
    AtomicInteger bootstraps = new AtomicInteger();
    RecordingListener listener = new RecordingListener();

    manager =
        newManagerBuilder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setBootstrapCustomizer(
                bootstrap -> {
                  if (bootstraps.getAndIncrement() == 0) {
                    bootstrap.handler(new FailingCloseHandler(failClose, failingListener));
                  }
                })
            .build();
    manager.addListener(listener);
    manager.startup();

    ReverseConnectRegistration registration = manager.registerSelector(candidate -> false);
    List<ReverseConnectListenerSnapshot> listeners = manager.snapshot().listeners();
    int refusingPort =
        assertInstanceOf(InetSocketAddress.class, listeners.get(0).boundAddress()).getPort();
    int secondPort =
        assertInstanceOf(InetSocketAddress.class, listeners.get(1).boundAddress()).getPort();

    manager.shutdown();

    assertFalse(requireNonNull(failingListener.get()).isOpen(), "a refused close left it open");
    assertTrue(isPortFree(refusingPort), "a refused close left its listener bound");
    assertTrue(isPortFree(secondPort), "a refused close left a later listener bound");
    assertTrue(registration.connectionFuture().isCompletedExceptionally());
    assertEquals(2, listener.unboundListeners.size());
  }

  // A claim that lands between a candidate being parked and its pending event once reached
  // listeners first, so they heard claimed before pending: 5 of 300 dial-ins in a stress probe.
  // This scheduler claims the candidate when the manager schedules its expiry, the earliest point
  // another thread can see it pending.
  @Test
  void claimRacingParkIsHeardAfterPending() throws Exception {
    Duration holdTime = Duration.ofMillis(7_321);
    AtomicReference<ReverseConnectConnection> claimed = new AtomicReference<>();
    AtomicReference<ReverseConnectManager> managerRef = new AtomicReference<>();
    ScheduledExecutorService claimingScheduler =
        new ScheduledThreadPoolExecutor(1) {
          @Override
          public @NonNull ScheduledFuture<?> schedule(
              @NonNull Runnable command, long delay, @NonNull TimeUnit unit) {

            if (unit.toMillis(delay) == holdTime.toMillis()) {
              ReverseConnectManager m = managerRef.get();
              m.snapshot().pendingCandidates().stream()
                  .findFirst()
                  .flatMap(candidate -> m.claim(candidate.id()))
                  .ifPresent(claimed::set);
            }

            return super.schedule(command, delay, unit);
          }
        };
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder(claimingScheduler).setPendingConnectionHoldTime(holdTime).build();
    managerRef.set(manager);
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> listener.events.size() == 3);

      assertEquals(List.of("accepted", "pending", "claimed"), listener.events);
    } finally {
      if (claimed.get() != null) {
        claimed.get().close().sync();
      }
    }
  }

  // The stop once completed when the listener's close completed. The JDK frees a registered socket
  // only on the event loop's next selector pass, so an immediate rebind failed in 8 of 300 cycles.
  // Holding the loop in channelInactive delays that pass; the stop must not complete before it.
  @Test
  void stopCompletesOnlyOnceListenerSocketIsReleased() throws Exception {
    int port = freePort();
    CountDownLatch inactive = new CountDownLatch(1);
    CountDownLatch releaseLoop = new CountDownLatch(1);

    manager =
        newManagerBuilder(new InetSocketAddress("127.0.0.1", port))
            .setBootstrapCustomizer(
                bootstrap -> bootstrap.handler(new HeldInactive(inactive, releaseLoop)))
            .build();
    manager.startup();

    try {
      CompletableFuture<Boolean> portFreeOnCompletion =
          manager.shutdownAsync().thenApply(v -> isPortFree(port));

      assertTrue(inactive.await(5, TimeUnit.SECONDS));
      assertFalse(portFreeOnCompletion.isDone(), "the stop completed while the loop held the port");

      releaseLoop.countDown();
      assertTrue(
          portFreeOnCompletion.get(5, TimeUnit.SECONDS),
          "the stop completed before the listener's socket was released");
    } finally {
      releaseLoop.countDown();
    }
  }

  // A listener's release is checked on its event loop. A loop whose queue was full refused the
  // check, and the stop completed while the closed socket still held the port, so a new listener
  // could not bind it. The stop must wait until the loop has room for the check.
  @Test
  void stopWaitsForTheReleaseOfAListenerWhoseLoopIsFull() throws Exception {
    int port = freePort();
    CompletableFuture<Channel> listenerChannel = new CompletableFuture<>();

    eventLoop = boundedLoops(16);
    scheduler = Executors.newSingleThreadScheduledExecutor();
    manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", port))
            .setExecutor(Runnable::run)
            .setScheduler(scheduler)
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannel.complete(ctx.channel());
                          }
                        }))
            .build();
    manager.startup();

    EventLoop loop = listenerChannel.get(5, TimeUnit.SECONDS).eventLoop();
    CompletableFuture<CompletableFuture<Boolean>> stop = new CompletableFuture<>();
    CountDownLatch releaseLoop = new CountDownLatch(1);

    // Fill the listener's loop, stop, and hold the loop before its next selector pass.
    loop.execute(
        () -> {
          try {
            while (true) {
              loop.execute(() -> {});
            }
          } catch (RejectedExecutionException full) {
            stop.complete(manager.shutdownAsync().thenApply(v -> isPortFree(port)));
          }
          awaitGate(releaseLoop);
        });

    try {
      CompletableFuture<Boolean> portFreeOnCompletion = stop.get(5, TimeUnit.SECONDS);

      assertThrows(
          TimeoutException.class,
          () -> portFreeOnCompletion.get(500, TimeUnit.MILLISECONDS),
          "the stop completed while the full loop held the port");

      releaseLoop.countDown();
      assertTrue(
          portFreeOnCompletion.get(5, TimeUnit.SECONDS),
          "the stop completed before the listener's socket was released");
    } finally {
      releaseLoop.countDown();
    }
  }

  // Refused tasks once shared one fallback thread. A verifier the callback executor refused ran
  // there, and the stop's completion, refused too, waited behind it. Each refused task gets a
  // thread of its own, so the stop completes while the verifier still runs.
  @Test
  void stopCompletionDoesNotWaitBehindARefusedVerifier() throws Exception {
    AtomicBoolean refuse = new AtomicBoolean(false);
    CountDownLatch verifying = new CountDownLatch(1);
    CountDownLatch releaseVerifier = new CountDownLatch(1);

    manager =
        newManagerBuilder()
            .setExecutor(
                task -> {
                  if (refuse.get()) {
                    throw new RejectedExecutionException("refused");
                  }
                  task.run();
                })
            .setReverseHelloVerifier(
                candidate -> {
                  verifying.countDown();
                  awaitGate(releaseVerifier);
                  return ReverseConnectVerificationResult.accept();
                })
            .build();
    manager.startup();
    refuse.set(true);

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      assertTrue(verifying.await(5, TimeUnit.SECONDS));

      manager.shutdownAsync().get(5, TimeUnit.SECONDS);
    } finally {
      releaseVerifier.countDown();
    }
  }

  // A candidate rejected before it registers is closed once it does. A failure of that close once
  // ended the manager's ownership of a socket still open, and a later stop succeeded and left the
  // socket open. A close the pipeline refuses is forced past it, so no stop leaves it open.
  @Test
  void socketWhoseCloseFailedBeforeTheStopIsClosedByIt() throws Exception {
    AtomicBoolean failNextClose = new AtomicBoolean(true);
    CompletableFuture<Void> closeFailed = new CompletableFuture<>();
    CompletableFuture<Channel> accepted = new CompletableFuture<>();

    manager =
        newManagerBuilder()
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            Channel child = (Channel) msg;
                            child
                                .pipeline()
                                .addLast(
                                    new ChannelOutboundHandlerAdapter() {
                                      @Override
                                      public void close(
                                          ChannelHandlerContext c, ChannelPromise promise) {
                                        if (failNextClose.getAndSet(false)) {
                                          promise.setFailure(new IOException("close failed"));
                                          closeFailed.complete(null);
                                        } else {
                                          c.close(promise);
                                        }
                                      }
                                    });
                            ctx.fireChannelRead(msg);
                            accepted.complete(child);
                          }
                        }))
            .build();

    // With an inline executor, this runs as the listener accepts, before the socket registers.
    ReverseConnectManager rejecting = manager;
    manager.addListener(
        new ReverseConnectListener() {
          @Override
          public void onCandidateAccepted(@NonNull ReverseConnectCandidateSnapshot snapshot) {
            rejecting.reject(
                snapshot.id(), new StatusCode(StatusCodes.Bad_Shutdown), "rejected unregistered");
          }
        });
    manager.startup();

    try (Socket ignored = new Socket()) {
      ignored.connect(boundAddress(manager));
      Channel child = accepted.get(5, TimeUnit.SECONDS);
      closeFailed.get(5, TimeUnit.SECONDS);
      assertTrue(child.closeFuture().await(5, TimeUnit.SECONDS), "a refused close was not forced");

      manager.shutdownAsync().get(5, TimeUnit.SECONDS);
      assertFalse(child.isOpen(), "the stop succeeded and left an accepted socket open");
    }
  }

  // A stop once had a deadline of its own, and three reviews found faults in it, the last a close
  // that ended after the deadline being reported as on time. The stop now has none: it waits as
  // long as its closes take. A caller that wants a bound puts one on its own future, which ends
  // that caller's wait alone.
  @Test
  void stopWaitsAsLongAsItsClosesTake() throws Exception {
    BindGate gate = new BindGate(true);

    manager =
        newManagerBuilder().setBootstrapCustomizer(bootstrap -> bootstrap.handler(gate)).build();

    try {
      CompletableFuture<Void> started = manager.startupAsync();
      gate.awaitHeldBind();
      gate.releaseBind();
      started.get(5, TimeUnit.SECONDS);

      CompletableFuture<Void> bounded =
          manager.shutdownAsync().orTimeout(100, TimeUnit.MILLISECONDS);
      CompletableFuture<Void> unbounded = manager.shutdownAsync();

      ExecutionException timedOut =
          assertThrows(ExecutionException.class, () -> bounded.get(5, TimeUnit.SECONDS));
      assertInstanceOf(TimeoutException.class, timedOut.getCause());
      assertThrows(TimeoutException.class, () -> unbounded.get(500, TimeUnit.MILLISECONDS));

      gate.releaseClose();
      unbounded.get(5, TimeUnit.SECONDS);
    } finally {
      gate.releaseClose();
    }
  }

  // With SO_LINGER set, Netty closes an accepted socket on its global executor instead of the
  // socket's event loop, and notifies the close's futures on that loop. A loop that ended before
  // the close finished lost both notices: the stop waited for ever, and kept the closed socket.
  @Test
  void stopObservesACloseThatOutlivesItsEventLoop() throws Exception {
    TwoLoopFixture fixture = new TwoLoopFixture();
    CompletableFuture<Void> closeRequested = new CompletableFuture<>();
    CountDownLatch globalHeld = new CountDownLatch(1);
    CountDownLatch releaseGlobal = new CountDownLatch(1);
    fixture.onChild =
        child ->
            child
                .pipeline()
                .addLast(
                    new ChannelOutboundHandlerAdapter() {
                      @Override
                      public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        ctx.close(promise);
                        closeRequested.complete(null);
                      }
                    });

    ReverseConnectManager twoLoops =
        fixture
            .builder()
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap
                        .childOption(ChannelOption.SO_LINGER, 1)
                        .handler(fixture.parentHandler()))
            .build();

    try {
      twoLoops.startup();

      try (Socket ignored = new Socket()) {
        ignored.connect(boundAddress(twoLoops));
        Channel accepted = fixture.child.get(5, TimeUnit.SECONDS);
        accepted.eventLoop().submit(() -> {}).get(5, TimeUnit.SECONDS);

        GlobalEventExecutor.INSTANCE.execute(
            () -> {
              globalHeld.countDown();
              awaitGate(releaseGlobal);
            });
        assertTrue(globalHeld.await(5, TimeUnit.SECONDS));

        // The close is handed to the held global executor, and its loop ends before it runs.
        CompletableFuture<Void> stopped = twoLoops.shutdownAsync();
        closeRequested.get(5, TimeUnit.SECONDS);
        accepted.eventLoop().shutdownGracefully(0, 0, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS);
        releaseGlobal.countDown();

        stopped.get(5, TimeUnit.SECONDS);
        assertFalse(accepted.isOpen());
        assertEquals(0, ownedChannelCount(twoLoops), "the manager kept a closed socket");
      }
    } finally {
      releaseGlobal.countDown();
      fixture.close(twoLoops);
    }
  }

  // Netty answers a close requested while another is under way through the channel's close
  // future, on the channel's loop. With SO_LINGER set, a rejection's close ran on Netty's global
  // executor while the stop asked for its own; the loop ended first, the answer to the stop's
  // request was lost, and the stop waited with the socket closed. The stop's close now joins the
  // one under way, and the stop waits only for the socket's close, observed where it happens.
  @Test
  void stopObservesOverlappingClosesThatOutliveTheirEventLoop() throws Exception {
    TwoLoopFixture fixture = new TwoLoopFixture();
    RecordingListener listener = new RecordingListener();
    AtomicInteger closes = new AtomicInteger();
    CountDownLatch globalHeld = new CountDownLatch(1);
    CountDownLatch releaseGlobal = new CountDownLatch(1);
    fixture.onChild =
        child ->
            child
                .pipeline()
                .addLast(
                    new ChannelOutboundHandlerAdapter() {
                      @Override
                      public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        ctx.close(promise);
                        closes.incrementAndGet();
                      }
                    });

    ReverseConnectManager twoLoops =
        fixture
            .builder()
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap
                        .childOption(ChannelOption.SO_LINGER, 1)
                        .handler(fixture.parentHandler()))
            .build();
    twoLoops.addListener(listener);

    try {
      twoLoops.startup();

      try (Socket ignored = sendReverseHello(boundAddress(twoLoops), endpointUrl())) {
        Channel accepted = fixture.child.get(5, TimeUnit.SECONDS);
        waitUntil(() -> listener.pending.size() == 1);

        GlobalEventExecutor.INSTANCE.execute(
            () -> {
              globalHeld.countDown();
              awaitGate(releaseGlobal);
            });
        assertTrue(globalHeld.await(5, TimeUnit.SECONDS));

        // The rejection's close waits on the held global executor; the stop's close joins it.
        UUID candidateId = listener.pending.get(0).id();
        assertTrue(
            twoLoops.reject(candidateId, new StatusCode(StatusCodes.Bad_Shutdown), "rejected"));
        waitUntil(() -> closes.get() == 1);

        CompletableFuture<Void> stopped = twoLoops.shutdownAsync();

        accepted.eventLoop().shutdownGracefully(0, 0, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS);
        releaseGlobal.countDown();

        stopped.get(2, TimeUnit.SECONDS);
        assertFalse(accepted.isOpen());
      }
    } finally {
      releaseGlobal.countDown();
      fixture.close(twoLoops);
    }
  }

  // A channel deregistered from its event loop stays open, and the loop's end does not close it.
  // The stop once took the end of a listener's loop for its close and release, and succeeded with
  // the port still bound. Such a close is forced outright, and the stop frees the port.
  @Test
  void stopClosesAListenerThatOutlivesItsEventLoop() throws Exception {
    AtomicReference<Channel> listenerChannel = new AtomicReference<>();

    manager =
        newManagerBuilder()
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannel.set(ctx.channel());
                          }
                        }))
            .build();
    manager.startup();

    Channel listener = requireNonNull(listenerChannel.get());
    int port = boundAddress(manager).getPort();
    EventLoop loop = listener.eventLoop();
    listener.deregister().sync();
    loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

    manager.shutdownAsync().get(10, TimeUnit.SECONDS);

    assertFalse(listener.isOpen(), "the stop completed with its listener open");
    assertTrue(isPortFree(port), "the stop completed with its port bound");
  }

  // The same for an accepted socket: the stop once succeeded with it open, and still owned.
  @Test
  void stopClosesAnAcceptedSocketThatOutlivesItsEventLoop() throws Exception {
    TwoLoopFixture fixture = new TwoLoopFixture();

    ReverseConnectManager twoLoops =
        fixture
            .builder()
            .setBootstrapCustomizer(bootstrap -> bootstrap.handler(fixture.parentHandler()))
            .build();

    Channel accepted = null;
    try {
      twoLoops.startup();

      try (Socket ignored = new Socket()) {
        ignored.connect(boundAddress(twoLoops));
        accepted = fixture.child.get(5, TimeUnit.SECONDS);
        accepted.eventLoop().submit(() -> {}).get(5, TimeUnit.SECONDS);

        EventLoop loop = accepted.eventLoop();
        accepted.deregister().sync();
        loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

        twoLoops.shutdownAsync().get(10, TimeUnit.SECONDS);
        assertFalse(accepted.isOpen(), "the stop completed with an accepted socket open");
        assertEquals(0, ownedChannelCount(twoLoops), "the manager kept a closed socket");
      }
    } finally {
      fixture.close(twoLoops);
    }
  }

  // A rejection closes a socket that is not registered once Netty registers it. A socket
  // deregistered after it registered never registers again, and once stayed open until the stop.
  @Test
  void rejectClosesACandidateDeregisteredFromItsEventLoop() throws Exception {
    TwoLoopFixture fixture = new TwoLoopFixture();
    RecordingListener listener = new RecordingListener();

    ReverseConnectManager twoLoops =
        fixture
            .builder()
            .setPendingConnectionHoldTime(Duration.ofSeconds(30))
            .setBootstrapCustomizer(bootstrap -> bootstrap.handler(fixture.parentHandler()))
            .build();
    twoLoops.addListener(listener);

    try {
      twoLoops.startup();

      try (Socket peer = sendReverseHello(boundAddress(twoLoops), endpointUrl())) {
        waitUntil(() -> !listener.pending.isEmpty());
        Channel accepted = fixture.child.get(5, TimeUnit.SECONDS);

        EventLoop loop = accepted.eventLoop();
        accepted.deregister().sync();
        loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

        assertTrue(
            twoLoops.reject(
                listener.pending.get(0).id(),
                new StatusCode(StatusCodes.Bad_Shutdown),
                "application rejected"));

        assertPeerClosed(peer);
        assertFalse(accepted.isOpen(), "a rejected socket stayed open");
      }
    } finally {
      fixture.close(twoLoops);
    }
  }

  // A listener accepts a socket on its own event loop, and Netty registers it on a child loop,
  // which may be another one. A stop once missed a socket still waiting to register there, and
  // finished with it open and its port still in use.
  @Test
  void stopWaitsForAcceptedSocketStillRegistering() throws Exception {
    EventLoopGroup loops = new NioEventLoopGroup(2);
    scheduler = Executors.newSingleThreadScheduledExecutor();
    CompletableFuture<Channel> parent = new CompletableFuture<>();
    CompletableFuture<Channel> child = new CompletableFuture<>();
    CountDownLatch childLoopHeld = new CountDownLatch(1);
    CountDownLatch releaseChildLoop = new CountDownLatch(1);

    ReverseConnectManager twoLoops =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setExecutor(Runnable::run)
            .setScheduler(scheduler)
            .setEventLoop(loops)
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            parent.complete(ctx.channel());
                          }

                          @Override
                          public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            ctx.fireChannelRead(msg);
                            child.complete((Channel) msg);
                          }
                        }))
            .build();

    try {
      twoLoops.startup();
      int port = boundAddress(twoLoops).getPort();
      EventLoop parentLoop = parent.get(5, TimeUnit.SECONDS).eventLoop();

      for (EventExecutor loop : loops) {
        if (loop != parentLoop) {
          loop.execute(
              () -> {
                childLoopHeld.countDown();
                awaitGate(releaseChildLoop);
              });
        }
      }
      assertTrue(childLoopHeld.await(5, TimeUnit.SECONDS));

      try (Socket ignored = new Socket()) {
        ignored.connect(boundAddress(twoLoops));
        Channel accepted = child.get(5, TimeUnit.SECONDS);
        assertNotSame(parentLoop, accepted.eventLoop(), "the socket registers on the held loop");

        CompletableFuture<Void> stopped = twoLoops.shutdownAsync();

        // Let the listener's loop finish everything a stop that missed the socket would wait for.
        waitUntil(() -> isPortFree(port));
        parentLoop.schedule(() -> {}, 20, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS);
        assertFalse(stopped.isDone(), "the stop finished while an accepted socket was open");

        releaseChildLoop.countDown();
        stopped.get(5, TimeUnit.SECONDS);
        assertFalse(accepted.isOpen(), "the stop finished before the accepted socket closed");
      }
    } finally {
      releaseChildLoop.countDown();
      twoLoops.shutdownAsync();
      loops.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).await(5, TimeUnit.SECONDS);
    }
  }

  // The stop promises released ports for its listeners alone. An accepted socket it has closed can
  // linger in the operating system; here its event loop is held before the selector pass that
  // would release it. Accepted sockets inherit their listener's SO_REUSEADDR, so the lingering one
  // must not keep a new listener from binding the same address. Windows binds listeners for
  // exclusive use instead, and there such a socket does keep the address until Windows releases it.
  @DisabledOnOs(OS.WINDOWS)
  @Test
  void listenerAddressCanBeBoundAgainWhileAnAcceptedSocketLingers() throws Exception {
    TwoLoopFixture fixture = new TwoLoopFixture();
    CountDownLatch inactive = new CountDownLatch(1);
    CountDownLatch releaseChildLoop = new CountDownLatch(1);
    fixture.onChild =
        child -> child.pipeline().addLast(new HeldInactive(inactive, releaseChildLoop));

    ReverseConnectManager first =
        fixture
            .builder()
            .setBootstrapCustomizer(bootstrap -> bootstrap.handler(fixture.parentHandler()))
            .build();

    try {
      first.startup();
      InetSocketAddress address = boundAddress(first);

      try (Socket peer = new Socket()) {
        peer.connect(address);
        Channel accepted = fixture.child.get(5, TimeUnit.SECONDS);
        accepted.eventLoop().submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertNotSame(
            fixture.parentLoop(), accepted.eventLoop(), "the socket has a loop of its own");

        first.shutdownAsync().get(5, TimeUnit.SECONDS);
        assertTrue(inactive.await(5, TimeUnit.SECONDS));

        eventLoop = new NioEventLoopGroup(1);
        manager =
            ReverseConnectManager.builder()
                .addBindAddress(address)
                .setExecutor(Runnable::run)
                .setScheduler(scheduler)
                .setEventLoop(eventLoop)
                .build();
        manager.startup();

        assertEquals(address, boundAddress(manager));
      }
    } finally {
      releaseChildLoop.countDown();
      fixture.close(first);
    }
  }

  // The manager once set SO_REUSEADDR on every platform. On Windows the JDK keeps the option only
  // as a flag while it binds for exclusive use, and with exclusive binding turned off the option
  // reaches Winsock, where it lets another socket bind a port already in use. Windows keeps its
  // default.
  @EnabledOnOs(OS.WINDOWS)
  @Test
  void windowsListenersKeepTheirSocketDefault() throws Exception {
    AtomicReference<@Nullable Object> reuseAddress = new AtomicReference<>();

    manager =
        newManagerBuilder()
            .setBootstrapCustomizer(
                bootstrap ->
                    reuseAddress.set(bootstrap.config().options().get(ChannelOption.SO_REUSEADDR)))
            .build();
    manager.startup();

    assertNull(reuseAddress.get());
  }

  // A child event loop that refuses a socket's registration leaves Netty to close it. The manager
  // once never noticed, and later waited for the closed socket's release with a check that the same
  // loop refused: either way it kept the socket as owned, and a stop waited for it until its
  // deadline. A loop refuses when its task queue is full, as here, or when it is shutting down.
  @Test
  void acceptedSocketWhoseRegistrationIsRefusedIsRetired() throws Exception {
    int queueCapacity = 16;
    TwoLoopFixture fixture = new TwoLoopFixture(boundedLoops(queueCapacity));
    RecordingListener listener = new RecordingListener();
    CountDownLatch childLoopHeld = new CountDownLatch(1);
    CountDownLatch releaseChildLoop = new CountDownLatch(1);

    ReverseConnectManager twoLoops =
        fixture
            .builder()
            .setBootstrapCustomizer(bootstrap -> bootstrap.handler(fixture.parentHandler()))
            .build();
    twoLoops.addListener(listener);

    try {
      twoLoops.startup();

      EventExecutor childLoop = fixture.childLoop();
      childLoop.execute(
          () -> {
            childLoopHeld.countDown();
            awaitGate(releaseChildLoop);
          });
      assertTrue(childLoopHeld.await(5, TimeUnit.SECONDS));
      for (int i = 0; i < queueCapacity; i++) {
        childLoop.execute(() -> {});
      }

      try (Socket ignored = new Socket()) {
        ignored.connect(boundAddress(twoLoops));
        assertFalse(fixture.child.get(5, TimeUnit.SECONDS).isOpen());

        waitUntil(() -> listener.rejected.size() == 1);
        assertEquals(
            ReverseConnectRejectionReason.CHANNEL_CLOSED,
            listener.rejected.get(0).rejectionReason());

        releaseChildLoop.countDown();
        twoLoops.shutdownAsync().get(5, TimeUnit.SECONDS);
      }
    } finally {
      releaseChildLoop.countDown();
      fixture.close(twoLoops);
    }
  }

  // A close the stop asks of an accepted socket that its pipeline refuses once left the stop
  // waiting for a result, or reporting a failure with the socket still open. It is forced past the
  // pipeline, and the stop completes with the socket closed.
  @Test
  void refusedCloseOfAnAcceptedSocketIsForcedAndTheStopCompletes() throws Exception {
    TwoLoopFixture fixture = new TwoLoopFixture();
    IOException closeFailure = new IOException("close refused");
    AtomicBoolean failClose = new AtomicBoolean(true);
    fixture.onChild =
        child ->
            child
                .pipeline()
                .addLast(
                    new ChannelOutboundHandlerAdapter() {
                      @Override
                      public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        if (failClose.get()) {
                          promise.setFailure(closeFailure);
                        } else {
                          ctx.close(promise);
                        }
                      }
                    });

    ReverseConnectManager twoLoops =
        fixture
            .builder()
            .setBootstrapCustomizer(bootstrap -> bootstrap.handler(fixture.parentHandler()))
            .build();

    try {
      twoLoops.startup();

      try (Socket ignored = new Socket()) {
        ignored.connect(boundAddress(twoLoops));
        Channel accepted = fixture.child.get(5, TimeUnit.SECONDS);
        accepted.eventLoop().submit(() -> {}).get(5, TimeUnit.SECONDS);

        twoLoops.shutdownAsync().get(10, TimeUnit.SECONDS);
        assertFalse(accepted.isOpen(), "the stop completed with a refused socket open");
      }
    } finally {
      failClose.set(false);
      fixture.close(twoLoops);
    }
  }

  // A manager's callbacks once kept arriving after its stop completed. An application that
  // replaced a stopped manager with a new one saw the old manager's late events overwrite the new
  // one's.
  @Test
  void noCallbackArrivesAfterTheStopCompletes() throws Exception {
    ExecutorService callbacks = Executors.newSingleThreadExecutor();
    CountDownLatch pendingDelivered = new CountDownLatch(1);
    CountDownLatch releaseCallbacks = new CountDownLatch(1);
    AtomicBoolean stopCompleted = new AtomicBoolean(false);
    List<String> lateEvents = new CopyOnWriteArrayList<>();

    manager = newManagerBuilder().setExecutor(callbacks).build();
    manager.addListener(
        new ReverseConnectListener() {
          @Override
          public void onCandidatePending(@NonNull ReverseConnectCandidateSnapshot snapshot) {
            pendingDelivered.countDown();
            awaitGate(releaseCallbacks);
          }

          @Override
          public void onCandidateRejected(@NonNull ReverseConnectCandidateSnapshot snapshot) {
            recordIfLate("rejected");
          }

          @Override
          public void onListenerUnbound(@NonNull ReverseConnectListenerSnapshot snapshot) {
            recordIfLate("unbound");
          }

          private void recordIfLate(String event) {
            if (stopCompleted.get()) {
              lateEvents.add(event);
            }
          }
        });
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      assertTrue(pendingDelivered.await(5, TimeUnit.SECONDS));

      CompletableFuture<Void> stop = manager.shutdownAsync().thenRun(() -> stopCompleted.set(true));
      releaseCallbacks.countDown();
      stop.get(5, TimeUnit.SECONDS);

      callbacks.submit(() -> {}).get(5, TimeUnit.SECONDS);
      assertEquals(List.of(), lateEvents, "callbacks delivered after the stop completed");
    } finally {
      releaseCallbacks.countDown();
      callbacks.shutdownNow();
    }
  }

  // A verifier still running when the manager stopped once reported its failure afterwards: the
  // listener heard onError after the stop, and the stopped manager's snapshot changed.
  @Test
  void verifierFailingAfterTheStopReportsNothing() throws Exception {
    ExecutorService callbacks = Executors.newFixedThreadPool(2);
    CountDownLatch verifying = new CountDownLatch(1);
    CountDownLatch releaseVerifier = new CountDownLatch(1);
    List<Throwable> errors = new CopyOnWriteArrayList<>();

    manager =
        newManagerBuilder()
            .setExecutor(callbacks)
            .setReverseHelloVerifier(
                candidate -> {
                  verifying.countDown();
                  awaitGate(releaseVerifier);
                  throw new IllegalStateException("late verifier");
                })
            .build();
    manager.addListener(
        new ReverseConnectListener() {
          @Override
          public void onError(@NonNull Throwable error) {
            errors.add(error);
          }
        });
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      assertTrue(verifying.await(5, TimeUnit.SECONDS));

      manager.shutdownAsync().get(5, TimeUnit.SECONDS);
      ReverseConnectManagerSnapshot stopped = manager.snapshot();

      releaseVerifier.countDown();
      callbacks.shutdown();
      assertTrue(callbacks.awaitTermination(5, TimeUnit.SECONDS));

      assertEquals(List.of(), errors, "an error was reported after the stop completed");
      assertEquals(stopped.lastError(), manager.snapshot().lastError());
    } finally {
      releaseVerifier.countDown();
      callbacks.shutdownNow();
    }
  }

  // Two managers can share an event-loop group. A shutdown() that waited on another loop of the
  // group, from a loop of the group, deadlocked when each manager was stopped from the other's
  // listener loop. Every loop of the group is each manager's own: shutdown() requests the stop
  // there, and refuses to wait.
  @Test
  void managersSharingEventLoopsStopFromEachOthersLoops() throws Exception {
    EventLoopGroup shared = new NioEventLoopGroup(2);
    scheduler = Executors.newSingleThreadScheduledExecutor();

    try {
      ReverseConnectManager first = sharedLoopManager(shared);
      ReverseConnectManager second = sharedLoopManager(shared);
      first.startup();
      second.startup();

      ReverseConnectManager[] managers = {first, second};
      CyclicBarrier together = new CyclicBarrier(2);
      List<Future<Integer>> stops = new ArrayList<>();

      for (EventExecutor loop : shared) {
        stops.add(
            loop.submit(
                () -> {
                  together.await(5, TimeUnit.SECONDS);
                  int refused = 0;
                  for (ReverseConnectManager m : managers) {
                    try {
                      m.shutdown();
                    } catch (IllegalStateException expected) {
                      refused++;
                    }
                  }
                  return refused;
                }));
      }

      for (Future<Integer> stop : stops) {
        assertEquals(2, stop.get(5, TimeUnit.SECONDS));
      }
      first.shutdownAsync().get(5, TimeUnit.SECONDS);
      second.shutdownAsync().get(5, TimeUnit.SECONDS);
    } finally {
      // Loops stuck in shutdown() would never terminate.
      shared.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).await(5, TimeUnit.SECONDS);
    }
  }

  // Part 6 §7.1.3, Table 78: a Client that lacks the resources to keep a reverse socket open sends
  // an Error with Bad_ServerTooBusy.
  @Test
  void pendingLimitRejectsWithServerTooBusy() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder().setMaxPendingCandidates(0).build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !listener.rejected.isEmpty());
    }

    ReverseConnectCandidateSnapshot rejected = listener.rejected.get(0);
    assertEquals(ReverseConnectRejectionReason.PENDING_LIMIT_EXCEEDED, rejected.rejectionReason());
    assertEquals(
        StatusCodes.Bad_ServerTooBusy, requireNonNull(rejected.rejectionStatusCode()).value());
  }

  // A claim completed on the event loop ran the claimer's continuation there, and the verifier and
  // selectors ran there too. A continuation that waited on that loop, as shutdown() does,
  // deadlocked. They now run on the callback executor.
  @Test
  void verifierSelectorAndClaimRunOffTheEventLoop() throws Exception {
    ExecutorService callbacks = Executors.newSingleThreadExecutor();
    List<Thread> threads = new CopyOnWriteArrayList<>();

    manager =
        newManagerBuilder()
            .setExecutor(callbacks)
            .setReverseHelloVerifier(
                candidate -> {
                  threads.add(Thread.currentThread());
                  return ReverseConnectVerificationResult.accept();
                })
            .build();
    manager.startup();

    ReverseConnectRegistration registration =
        manager.registerSelector(
            candidate -> {
              threads.add(Thread.currentThread());
              return true;
            });
    CompletableFuture<ReverseConnectConnection> claimed =
        registration
            .connectionFuture()
            .whenComplete((connection, ex) -> threads.add(Thread.currentThread()));

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      claimed.get(5, TimeUnit.SECONDS).close().sync();

      assertEquals(3, threads.size());
      for (Thread thread : threads) {
        assertFalse(
            eventLoop.next().inEventLoop(thread), "manager ran user code on its event loop");
      }
    } finally {
      callbacks.shutdownNow();
    }
  }

  // A callback executor that refused a task once made the manager run it on the submitting
  // thread, which can be a Netty event loop: the verifier, the selector and the claim's
  // continuation all ran there. Later it ran them on the JVM's common pool instead. They must run
  // on the manager's own thread.
  @Test
  void refusedCallbacksRunOffTheEventLoop() throws Exception {
    AtomicBoolean refuse = new AtomicBoolean(false);
    Executor refusing =
        task -> {
          if (refuse.get()) {
            throw new RejectedExecutionException("refused");
          }
          task.run();
        };
    List<Thread> threads = new CopyOnWriteArrayList<>();

    manager =
        newManagerBuilder()
            .setExecutor(refusing)
            .setReverseHelloVerifier(
                candidate -> {
                  threads.add(Thread.currentThread());
                  return ReverseConnectVerificationResult.accept();
                })
            .build();
    manager.startup();
    refuse.set(true);

    ReverseConnectRegistration registration =
        manager.registerSelector(
            candidate -> {
              threads.add(Thread.currentThread());
              return true;
            });
    CompletableFuture<ReverseConnectConnection> claimed =
        registration
            .connectionFuture()
            .whenComplete((connection, ex) -> threads.add(Thread.currentThread()));

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      claimed.get(5, TimeUnit.SECONDS).close().sync();

      assertEquals(3, threads.size());
      for (Thread thread : threads) {
        assertFalse(eventLoop.next().inEventLoop(thread), "a refused task ran on the event loop");

        // The common pool may have no worker at all
        // (java.util.concurrent.ForkJoinPool.common.parallelism=0), and would then never run it.
        assertFalse(
            thread instanceof ForkJoinWorkerThread, "a refused task ran on the common pool");
        assertTrue(thread.isDaemon());
      }
    }
  }

  // With an inline callback executor, a callback once ran on Netty's global executor, which every
  // Netty component in the process shares. A lingering close reports there; a shutdown
  // continuation that blocked on it held up every other close in the process. A lane started from
  // that executor goes to its own thread first.
  @Test
  void noCallbackRunsOnNettysGlobalExecutor() throws Exception {
    RecordingListener listener = new RecordingListener();
    CompletableFuture<Channel> accepted = new CompletableFuture<>();
    CompletableFuture<Runnable> heldClose = new CompletableFuture<>();
    AtomicReference<Thread> continuedOn = new AtomicReference<>();
    CountDownLatch continued = new CountDownLatch(1);
    CountDownLatch releaseContinuation = new CountDownLatch(1);

    manager =
        newManagerBuilder()
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap
                        .childOption(ChannelOption.SO_LINGER, 1)
                        .handler(
                            new ChannelInboundHandlerAdapter() {
                              @Override
                              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                Channel child = (Channel) msg;
                                child
                                    .pipeline()
                                    .addLast(
                                        new ChannelOutboundHandlerAdapter() {
                                          @Override
                                          public void close(
                                              ChannelHandlerContext c, ChannelPromise promise) {
                                            heldClose.complete(
                                                () -> c.executor().execute(() -> c.close(promise)));
                                          }
                                        });
                                ctx.fireChannelRead(msg);
                                accepted.complete(child);
                              }
                            }))
            .build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = new Socket()) {
      ignored.connect(boundAddress(manager));
      accepted.get(5, TimeUnit.SECONDS).eventLoop().submit(() -> {}).get(5, TimeUnit.SECONDS);

      manager
          .shutdownAsync()
          .thenRun(
              () -> {
                continuedOn.set(Thread.currentThread());
                continued.countDown();
                awaitGate(releaseContinuation);
              });

      // The listener is released first, so the lingering close, on the global executor, is last.
      waitUntil(() -> listener.unboundListeners.size() == 1);
      heldClose.get(5, TimeUnit.SECONDS).run();
      assertTrue(continued.await(5, TimeUnit.SECONDS));

      assertFalse(
          GlobalEventExecutor.INSTANCE.inEventLoop(continuedOn.get()),
          "a callback ran on Netty's global executor");
      GlobalEventExecutor.INSTANCE.submit(() -> {}).get(5, TimeUnit.SECONDS);
    } finally {
      releaseContinuation.countDown();
    }
  }

  // A lingering close reports on Netty's global executor. Retiring the candidate it ended once
  // cancelled the candidate's hold expiry there, running the application scheduler's code on a
  // thread that every Netty component in the process shares.
  @Test
  void lingeringCloseCancelsTheHoldExpiryOffNettysGlobalExecutor() throws Exception {
    ManualScheduledExecutor manualScheduler = new ManualScheduledExecutor();
    RecordingListener listener = new RecordingListener();
    Duration holdTime = Duration.ofSeconds(77);

    manager =
        newManagerBuilder(manualScheduler)
            .setPendingConnectionHoldTime(holdTime)
            .setBootstrapCustomizer(bootstrap -> bootstrap.childOption(ChannelOption.SO_LINGER, 1))
            .build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> manualScheduler.taskWithDelay(holdTime).isPresent());
    }

    ManualScheduledFuture<?> expiry = manualScheduler.taskWithDelay(holdTime).orElseThrow();
    waitUntil(() -> listener.rejected.size() == 1);
    waitUntil(expiry::isCancelled);

    assertFalse(
        GlobalEventExecutor.INSTANCE.inEventLoop(expiry.cancelledOn),
        "the scheduler's cancellation ran on Netty's global executor");
  }

  // Each delivery of a registration's outcome that the executor refused once got a thread of its
  // own, so continuations that blocked could grow the manager's threads without bound. Deliveries
  // run one at a time on a lane of their own, and the events lane still finishes a stop.
  @Test
  void refusedDeliveriesRunOneAtATime() throws Exception {
    AtomicInteger running = new AtomicInteger();
    AtomicInteger mostAtOnce = new AtomicInteger();
    CountDownLatch firstEntered = new CountDownLatch(1);
    CountDownLatch allDelivered = new CountDownLatch(3);
    CountDownLatch release = new CountDownLatch(1);

    manager =
        newManagerBuilder()
            .setExecutor(
                task -> {
                  throw new RejectedExecutionException("refused");
                })
            .build();
    manager.startup();

    for (int i = 0; i < 3; i++) {
      manager
          .registerSelector(
              candidate -> {
                throw new IllegalStateException("selector failed");
              })
          .connectionFuture()
          .handle(
              (connection, failure) -> {
                mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
                firstEntered.countDown();
                awaitGate(release);
                running.decrementAndGet();
                allDelivered.countDown();
                return null;
              });
    }

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      assertTrue(firstEntered.await(5, TimeUnit.SECONDS));

      // Give a second delivery the time it would need to start beside the first.
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
      manager.shutdownAsync().get(5, TimeUnit.SECONDS);

      release.countDown();
      assertTrue(allDelivered.await(5, TimeUnit.SECONDS));
      assertEquals(1, mostAtOnce.get(), "refused deliveries ran at the same time");
    } finally {
      release.countDown();
    }
  }

  // An executor that ran a task and then threw once made the manager run it again. The second run
  // found the registration complete, and closed the connection its caller now owned.
  @Test
  void claimIsDeliveredAtMostOnce() throws Exception {
    AtomicBoolean throwAfterRunning = new AtomicBoolean(false);
    Executor decorator =
        task -> {
          task.run();
          if (throwAfterRunning.get()) {
            throw new RejectedExecutionException("refused after running");
          }
        };

    manager = newManagerBuilder().setExecutor(decorator).build();
    manager.startup();
    throwAfterRunning.set(true);

    ReverseConnectRegistration registration =
        manager.registerSelector(ReverseConnectSelector.any());

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      ReverseConnectConnection connection =
          registration.connectionFuture().get(5, TimeUnit.SECONDS);

      // The delivery ran inline on the event loop; let anything it left behind finish.
      connection.channel().eventLoop().submit(() -> {}).get(5, TimeUnit.SECONDS);

      assertFalse(
          connection.channel().closeFuture().await(200, TimeUnit.MILLISECONDS),
          "a second delivery closed the claimed connection");
      connection.close().sync();
    }
  }

  // The manager once called the application's scheduler while holding its state lock. A
  // scheduler that handed the work to a thread that needed the manager deadlocked.
  @Test
  void holdExpiryIsScheduledOutsideTheStateLock() throws Exception {
    Duration holdTime = Duration.ofMillis(7_777);
    ExecutorService other = Executors.newSingleThreadExecutor();
    AtomicReference<ReverseConnectManager> managerRef = new AtomicReference<>();
    ScheduledExecutorService handingOff =
        new ScheduledThreadPoolExecutor(1) {
          @Override
          public @NonNull ScheduledFuture<?> schedule(
              @NonNull Runnable command, long delay, @NonNull TimeUnit unit) {

            if (unit.toMillis(delay) == holdTime.toMillis()) {
              try {
                other.submit(() -> managerRef.get().snapshot()).get(2, TimeUnit.SECONDS);
              } catch (Exception e) {
                throw new IllegalStateException("the scheduler could not reach the manager", e);
              }
            }

            return super.schedule(command, delay, unit);
          }
        };
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder(handingOff).setPendingConnectionHoldTime(holdTime).build();
    managerRef.set(manager);
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !listener.pending.isEmpty());

      assertTrue(listener.rejected.isEmpty());
      assertEquals(1, manager.snapshot().pendingCandidates().size());
    } finally {
      other.shutdownNow();
    }
  }

  // A startup on an event loop group of the wrong kind fails at once. With that group already shut
  // down, Netty reported the failure through the group, which lost it, and the startup waited for
  // ever. An outcome already in hand is used at once.
  @Test
  void startupOnAShutDownGroupOfTheWrongKindFails() throws Exception {
    EventLoopGroup wrongKind = new DefaultEventLoopGroup(1);
    wrongKind.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    scheduler = Executors.newSingleThreadScheduledExecutor();

    manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setExecutor(Runnable::run)
            .setScheduler(scheduler)
            .setEventLoop(wrongKind)
            .build();

    ExecutionException failure =
        assertThrows(
            ExecutionException.class, () -> manager.startupAsync().get(5, TimeUnit.SECONDS));
    assertInstanceOf(IllegalStateException.class, failure.getCause());

    manager.shutdownAsync().get(5, TimeUnit.SECONDS);
  }

  // A stop asks each listener's event loop to close it, and once waited for Netty to report the
  // result. A loop that has shut down refuses the close, and Netty loses its report of the refusal
  // too, so only the stop's deadline ended that wait. A loop that is shutting down closes all its
  // sockets as it ends, and the stop takes that end as the result.
  @Test
  void startupOnAShutDownEventLoopFailsWithoutWaiting() throws Exception {
    manager = newManagerBuilder().build();
    eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

    ExecutionException failure =
        assertThrows(
            ExecutionException.class, () -> manager.startupAsync().get(2, TimeUnit.SECONDS));
    assertInstanceOf(RejectedExecutionException.class, failure.getCause());

    manager.shutdownAsync().get(2, TimeUnit.SECONDS);
  }

  // A bootstrap customizer that replaced the manager's child handler left accepted sockets the
  // manager could neither read nor close, and a stop waited for them for ever. Startup refuses it.
  @Test
  void customizerCannotReplaceTheChildHandler() {
    manager =
        newManagerBuilder()
            .setBootstrapCustomizer(
                bootstrap -> bootstrap.childHandler(new ChannelInboundHandlerAdapter()))
            .build();

    ExecutionException failure =
        assertThrows(
            ExecutionException.class, () -> manager.startupAsync().get(5, TimeUnit.SECONDS));
    assertInstanceOf(IllegalStateException.class, failure.getCause());
  }

  // A bootstrap customizer that throws must be reported against the listener it was customizing.
  @Test
  void customizerFailureIsRecordedOnItsListener() throws Exception {
    AtomicInteger bootstraps = new AtomicInteger();

    manager =
        newManagerBuilder()
            .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
            .setBootstrapCustomizer(
                bootstrap -> {
                  if (bootstraps.getAndIncrement() == 1) {
                    throw new IllegalStateException("customizer failed");
                  }
                })
            .build();

    assertThrows(IllegalStateException.class, () -> manager.startup());

    List<ReverseConnectListenerSnapshot> listeners = manager.snapshot().listeners();
    assertNull(listeners.get(0).lastError());
    assertEquals("customizer failed", listeners.get(1).lastError());
  }

  // A transport that disconnects while its selector is matched cancels the registration. It once
  // had nothing to cancel until registerSelector returned, after matching, so a claim could commit
  // after the transport had decided to cancel. The registration is handed over before matching,
  // and from then on a cancel and a claim contend under the manager's lock.
  @Test
  void registrationCancelledWhileMatchedDoesNotClaim() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder().setPendingConnectionHoldTime(Duration.ofSeconds(30)).build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> listener.pending.size() == 1);

      // The selector stands for a transport that decides to cancel while it is matched.
      AtomicReference<ReverseConnectRegistration> published = new AtomicReference<>();
      ReverseConnectRegistration registration =
          manager.registerSelector(
              candidate -> {
                requireNonNull(published.get()).close();
                return true;
              },
              published::set);

      assertSame(published.get(), registration);
      assertTrue(registration.connectionFuture().isCompletedExceptionally());
      assertEquals(
          1, manager.snapshot().pendingCandidates().size(), "a cancelled selector claimed");
    }
  }

  // A registration once became active before its callback handed it over, so a candidate arriving
  // meanwhile could be claimed by a registration its caller did not hold yet, and so could not
  // cancel. It becomes active only once the callback returns, and one closed there never does.
  @Test
  void registrationClosedBeforeItIsActiveNeverClaims() throws Exception {
    RecordingListener listener = new RecordingListener();
    AtomicReference<Socket> arriving = new AtomicReference<>();

    manager = newManagerBuilder().setPendingConnectionHoldTime(Duration.ofSeconds(30)).build();
    manager.addListener(listener);
    manager.startup();
    InetSocketAddress address = boundAddress(manager);

    try {
      ReverseConnectRegistration registration =
          manager.registerSelector(
              candidate -> true,
              published -> {
                // A candidate arrives, and is verified, before the caller holds the registration.
                try {
                  arriving.set(sendReverseHello(address, endpointUrl()));
                } catch (Exception e) {
                  throw new AssertionError(e);
                }
                waitUntil(() -> listener.pending.size() + listener.claimed.size() == 1);
                published.close();
              });

      assertTrue(registration.connectionFuture().isCompletedExceptionally());
      assertEquals(0, listener.claimed.size(), "a registration claimed before it was handed over");
      assertEquals(1, manager.snapshot().pendingCandidates().size());
    } finally {
      if (arriving.get() != null) {
        arriving.get().close();
      }
    }
  }

  // A cancelled raw registration must leave later candidates available to another caller.
  @Test
  void cancelledRegistrationDoesNotClaimLaterCandidate() throws Exception {
    manager = newManagerBuilder().build();
    manager.startup();
    ReverseConnectRegistration abandoned = manager.registerSelector(ReverseConnectSelector.any());
    abandoned.connectionFuture().cancel(false);
    ReverseConnectRegistration replacement = manager.registerSelector(ReverseConnectSelector.any());
    try (Socket socket = sendReverseHello(boundAddress(manager), endpointUrl())) {
      ReverseConnectConnection connection = replacement.connectionFuture().get(5, TimeUnit.SECONDS);
      assertEquals(1, manager.snapshot().claimedCount());
      connection.close();
      assertPeerClosed(socket);
    }
  }

  // Completing a claim future can race cancellation after the manager relinquishes ownership. The
  // undelivered socket was once closed through its pipeline alone, so a handler that refused left
  // it open, and owned by no one, after the stop.
  @Test
  void cancellationAfterClaimClosesUndeliverableConnection() throws Exception {
    ManualExecutor callbacks = new ManualExecutor();
    CompletableFuture<Channel> accepted = new CompletableFuture<>();

    manager =
        newManagerBuilder()
            .setExecutor(callbacks)
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            Channel child = (Channel) msg;
                            child
                                .pipeline()
                                .addLast(
                                    new ChannelOutboundHandlerAdapter() {
                                      @Override
                                      public void close(
                                          ChannelHandlerContext c, ChannelPromise promise) {
                                        promise.setFailure(new IOException("close refused"));
                                      }
                                    });
                            ctx.fireChannelRead(msg);
                            accepted.complete(child);
                          }
                        }))
            .build();

    try {
      CompletableFuture<Void> started = manager.startupAsync();
      callbacks.runUntil(started::isDone);

      ReverseConnectRegistration registration =
          manager.registerSelector(ReverseConnectSelector.any());

      try (Socket socket = sendReverseHello(boundAddress(manager), endpointUrl())) {
        // The manager claims the candidate, and queues its delivery to the registration.
        callbacks.runUntil(() -> manager.snapshot().claimedCount() == 1);
        registration.connectionFuture().cancel(false);
        callbacks.runAll();

        CompletableFuture<Void> stopped = manager.shutdownAsync();
        callbacks.runUntil(stopped::isDone);

        assertFalse(
            accepted.get(5, TimeUnit.SECONDS).isOpen(),
            "the stop completed with an undelivered socket open");
        assertPeerClosed(socket);
      }
    } finally {
      callbacks.runInline();
    }
  }

  // A claim's delivery waits on the deliveries lane, behind the continuations of earlier
  // deliveries. A cancelled claim once returned to the manager only when its delivery ran, and
  // then only when the manager's own completion action ran, which the JDK runs after an
  // application's later one. Either way, a cancellation that finished before the stop began still
  // let the stop complete with the claim's socket open. The future's state decides.
  @Test
  void stopWaitsForACancelledClaimWhoseDeliveryIsQueued() throws Exception {
    ExecutorService callbacks = Executors.newFixedThreadPool(3);
    ExecutorService canceller = Executors.newSingleThreadExecutor();
    RecordingListener listener = new RecordingListener();
    BlockingQueue<Channel> accepted = new LinkedBlockingQueue<>();
    CountDownLatch firstDelivered = new CountDownLatch(1);
    CountDownLatch releaseContinuation = new CountDownLatch(1);
    CountDownLatch cancelSeen = new CountDownLatch(1);
    CountDownLatch releaseAction = new CountDownLatch(1);

    manager =
        newManagerBuilder()
            .setExecutor(callbacks)
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            accepted.add((Channel) msg);
                            ctx.fireChannelRead(msg);
                          }
                        }))
            .build();
    manager.addListener(listener);
    manager.startup();

    try {
      ReverseConnectRegistration first = manager.registerSelector(ReverseConnectSelector.any());
      first
          .connectionFuture()
          .thenRun(
              () -> {
                firstDelivered.countDown();
                awaitGate(releaseContinuation);
              });

      try (Socket firstPeer = sendReverseHello(boundAddress(manager), endpointUrl())) {
        assertTrue(firstDelivered.await(5, TimeUnit.SECONDS));
        Channel firstChannel = requireNonNull(accepted.poll(5, TimeUnit.SECONDS));

        // The second claim's delivery waits behind the first delivery's continuation.
        ReverseConnectRegistration second = manager.registerSelector(ReverseConnectSelector.any());

        try (Socket secondPeer = sendReverseHello(boundAddress(manager), endpointUrl())) {
          waitUntil(() -> listener.claimed.size() == 2);
          Channel secondChannel = requireNonNull(accepted.poll(5, TimeUnit.SECONDS));

          // The application's action runs before the manager's, and holds the cancelling thread,
          // so the future reports cancelled before the manager hears of it.
          CompletableFuture<ReverseConnectConnection> future = second.connectionFuture();
          future.whenComplete(
              (connection, failure) -> {
                cancelSeen.countDown();
                awaitGate(releaseAction);
              });
          canceller.execute(() -> future.cancel(false));
          assertTrue(cancelSeen.await(5, TimeUnit.SECONDS));
          assertTrue(future.isCancelled());

          CompletableFuture<Void> stopped = manager.shutdownAsync();
          assertThrows(
              TimeoutException.class,
              () -> stopped.get(500, TimeUnit.MILLISECONDS),
              "the stop completed with a cancelled claim's socket open");

          releaseAction.countDown();
          stopped.get(5, TimeUnit.SECONDS);

          assertFalse(
              secondChannel.isOpen(), "the stop completed with a cancelled claim's socket open");
          assertPeerClosed(secondPeer);
          assertTrue(firstChannel.isOpen(), "the stop closed a delivered claim");
        }
      }
    } finally {
      releaseAction.countDown();
      releaseContinuation.countDown();
      canceller.shutdownNow();
      callbacks.shutdownNow();
    }
  }

  // A registration's future can report done before the manager's own completion action runs: the
  // JDK runs an application's later action first. A claim once committed to such a registration,
  // closing the socket, while a second matching selector went on waiting. The future's state
  // decides, so the candidate goes on to the next selector.
  @Test
  void claimPassesOverARegistrationWhoseFutureIsDone() throws Exception {
    ExecutorService callbacks = Executors.newFixedThreadPool(3);
    ExecutorService canceller = Executors.newSingleThreadExecutor();
    CountDownLatch matching = new CountDownLatch(1);
    CountDownLatch releaseMatch = new CountDownLatch(1);
    CountDownLatch cancelSeen = new CountDownLatch(1);
    CountDownLatch releaseAction = new CountDownLatch(1);

    manager = newManagerBuilder().setExecutor(callbacks).build();
    manager.startup();

    try {
      CompletableFuture<ReverseConnectConnection> primary =
          manager
              .registerSelector(
                  candidate -> {
                    matching.countDown();
                    awaitGate(releaseMatch);
                    return true;
                  })
              .connectionFuture();
      CompletableFuture<ReverseConnectConnection> backup =
          manager.registerSelector(ReverseConnectSelector.any()).connectionFuture();

      try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
        assertTrue(matching.await(5, TimeUnit.SECONDS));

        // The application's action runs before the manager's, and holds the cancelling thread.
        primary.whenComplete(
            (connection, failure) -> {
              cancelSeen.countDown();
              awaitGate(releaseAction);
            });
        canceller.execute(() -> primary.cancel(false));
        assertTrue(cancelSeen.await(5, TimeUnit.SECONDS));
        releaseMatch.countDown();

        ReverseConnectConnection connection = backup.get(5, TimeUnit.SECONDS);
        assertTrue(connection.channel().isOpen(), "the backup selector got a closed connection");
        connection.close();
      }
    } finally {
      releaseMatch.countDown();
      releaseAction.countDown();
      canceller.shutdownNow();
      callbacks.shutdownNow();
    }
  }

  // Part 6 §7.1.3, Table 78: a Client may save a socket after ReverseHello for later use. A spare
  // that expired after the hold time with an Error made the server wait its configured delay
  // before it dialled again, so a client with an active Session had a spare only part of the time.
  @Test
  void keepNewestHoldsSpareWithoutExpiryUntilNewerOneReplacesIt() throws Exception {
    Duration holdTime = Duration.ofMillis(50);
    ManualScheduledExecutor manualScheduler = new ManualScheduledExecutor();
    RecordingListener listener = new RecordingListener();

    manager =
        newManagerBuilder(manualScheduler)
            .setPendingConnectionHoldTime(holdTime)
            .setPendingConnectionHoldPolicy(ReverseConnectHoldPolicy.KEEP_NEWEST_PER_SERVER)
            .build();
    manager.addListener(listener);
    manager.startup();

    try (Socket older = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> listener.pending.size() == 1);
      assertTrue(manualScheduler.taskWithDelay(holdTime).isEmpty(), "spare scheduled to expire");

      try (Socket ignoredNewer = sendReverseHello(boundAddress(manager), endpointUrl())) {
        waitUntil(() -> listener.pending.size() == 2 && listener.rejected.size() == 1);

        ReverseConnectCandidateSnapshot replaced = listener.rejected.get(0);
        assertEquals(listener.pending.get(0).id(), replaced.id());
        assertEquals(ReverseConnectRejectionReason.PENDING_REPLACED, replaced.rejectionReason());
        assertEquals(
            StatusCodes.Bad_ServerTooBusy, requireNonNull(replaced.rejectionStatusCode()).value());
        assertPeerClosed(older);

        List<ReverseConnectCandidateSnapshot> held = manager.snapshot().pendingCandidates();
        assertEquals(1, held.size());
        assertEquals(listener.pending.get(1).id(), held.get(0).id());
      }
    }
  }

  @Test
  void shutdownCancelsPreStartupRegistrations() {
    manager = newManagerBuilder().build();

    ReverseConnectRegistration registration =
        manager.registerSelector(ReverseConnectSelector.any());

    manager.shutdown();

    assertTrue(registration.connectionFuture().isCompletedExceptionally());
  }

  @Test
  void shutdownClosesListenerBeforeReturning() throws Exception {
    AtomicReference<Channel> listenerChannel = new AtomicReference<>();

    manager =
        newManagerBuilder()
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelInitializer<Channel>() {
                          @Override
                          protected void initChannel(Channel channel) {
                            listenerChannel.set(channel);
                          }
                        }))
            .build();
    manager.startup();
    Channel channel = requireNonNull(listenerChannel.get());

    manager.shutdown();

    assertFalse(channel.isOpen());
    assertTrue(channel.closeFuture().isDone());
  }

  @Test
  void partialStartupFailureDoesNotEmitOrphanListenerUnbound() throws Exception {
    RecordingListener listener = new RecordingListener();

    try (ServerSocket occupiedSocket = new ServerSocket()) {
      occupiedSocket.bind(new InetSocketAddress("127.0.0.1", 0));
      InetSocketAddress occupiedAddress =
          assertInstanceOf(InetSocketAddress.class, occupiedSocket.getLocalSocketAddress());

      manager = newManagerBuilder().addBindAddress(occupiedAddress).build();
      manager.addListener(listener);

      assertThrows(Exception.class, () -> manager.startup());

      ReverseConnectListenerSnapshot failedListener =
          manager.snapshot().listeners().stream()
              .filter(snapshot -> occupiedAddress.equals(snapshot.bindAddress()))
              .findFirst()
              .orElseThrow();

      assertFalse(failedListener.bound());
      assertNotNull(failedListener.lastError());
    }

    assertEquals(List.of("bound", "unbound"), listener.listenerEvents);
    assertEquals(1, listener.boundListeners.size());
    assertEquals(1, listener.unboundListeners.size());
    assertTrue(listener.boundListeners.get(0).bound());
    assertFalse(listener.unboundListeners.get(0).bound());
  }

  // Listener callbacks run outside the manager's lock: a callback that waits for another thread
  // that needs the manager would otherwise deadlock.
  @Test
  void listenerCallbackRunsOutsideManagerLock() throws Exception {
    ExecutorService other = Executors.newSingleThreadExecutor();
    AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    manager = newManagerBuilder().build();
    manager.addListener(
        new ReverseConnectListener() {
          @Override
          public void onListenerBound(@NonNull ReverseConnectListenerSnapshot snapshot) {
            try {
              other.submit(() -> manager.snapshot()).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
              failure.set(e);
            }
          }
        });

    try {
      manager.startup();
      assertNull(failure.get());
    } finally {
      other.shutdownNow();
    }
  }

  @Test
  void malformedFirstMessageIsRejected() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder().build();
    manager.addListener(listener);
    manager.startup();

    try (Socket socket = new Socket()) {
      socket.connect(boundAddress(manager));
      writeMessage(socket, TcpMessageEncoder.encode(newHelloMessage()));

      waitUntil(() -> !listener.rejected.isEmpty());
    }

    ReverseConnectCandidateSnapshot rejected = listener.rejected.get(0);
    assertEquals(ReverseConnectCandidateState.REJECTED, rejected.state());
    assertEquals(ReverseConnectRejectionReason.MALFORMED_REVERSE_HELLO, rejected.rejectionReason());
    assertNotNull(rejected.rejectionStatusCode());
    assertEquals(StatusCodes.Bad_TcpMessageTypeInvalid, rejected.rejectionStatusCode().value());
  }

  @Test
  void lateFirstMessageIsRejected() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder().setFirstMessageTimeout(Duration.ofMillis(50)).build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = new Socket()) {
      ignored.connect(boundAddress(manager));

      waitUntil(() -> !listener.rejected.isEmpty());
    }

    ReverseConnectCandidateSnapshot rejected = listener.rejected.get(0);
    assertEquals(ReverseConnectCandidateState.REJECTED, rejected.state());
    assertEquals(ReverseConnectRejectionReason.FIRST_MESSAGE_TIMEOUT, rejected.rejectionReason());
  }

  @Test
  void partialFirstFrameIsRejectedByFirstMessageTimeout() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder().setFirstMessageTimeout(Duration.ofMillis(50)).build();
    manager.addListener(listener);
    manager.startup();

    try (Socket socket = new Socket()) {
      socket.connect(boundAddress(manager));
      writePartialReverseHelloHeader(socket, 32);

      waitUntil(() -> !listener.rejected.isEmpty());

      ReverseConnectCandidateSnapshot rejected = listener.rejected.get(0);
      assertEquals(ReverseConnectCandidateState.REJECTED, rejected.state());
      assertEquals(ReverseConnectRejectionReason.FIRST_MESSAGE_TIMEOUT, rejected.rejectionReason());

      assertPeerClosed(socket);
    }
  }

  @Test
  void firstMessageTimeoutDoesNotRejectCandidateAfterReverseHelloReceived() throws Exception {
    RecordingListener listener = new RecordingListener();
    CountDownLatch verifierEntered = new CountDownLatch(1);
    CountDownLatch releaseVerifier = new CountDownLatch(1);

    manager =
        newManagerBuilder()
            .setPendingConnectionHoldTime(Duration.ofSeconds(5))
            .setReverseHelloVerifier(
                candidate -> {
                  verifierEntered.countDown();
                  awaitVerifierRelease(releaseVerifier);
                  return ReverseConnectVerificationResult.accept();
                })
            .build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      assertTrue(verifierEntered.await(3, TimeUnit.SECONDS));

      UUID candidateId = listener.accepted.get(0).id();
      invokeFirstMessageTimeout(manager, candidateId);

      ReverseConnectManagerSnapshot snapshot = manager.snapshot();
      assertEquals(0, snapshot.rejectedCount());
      assertTrue(listener.rejected.isEmpty());

      releaseVerifier.countDown();
      waitUntil(() -> !listener.pending.isEmpty());

      assertEquals(candidateId, listener.pending.get(0).id());
    } finally {
      releaseVerifier.countDown();
    }
  }

  @Test
  void verifierRejectionClosesCandidate() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager =
        newManagerBuilder()
            .setReverseHelloVerifier(
                candidate ->
                    ReverseConnectVerificationResult.reject(
                        ReverseConnectRejectionReason.VERIFIER_REJECTED,
                        new StatusCode(StatusCodes.Bad_TcpEndpointUrlInvalid),
                        "blocked"))
            .build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !listener.rejected.isEmpty());
    }

    ReverseConnectCandidateSnapshot rejected = listener.rejected.get(0);
    assertEquals(ReverseConnectRejectionReason.VERIFIER_REJECTED, rejected.rejectionReason());
    assertEquals(SERVER_URI, rejected.serverUri());
    assertEquals(endpointUrl(), rejected.endpointUrl());
  }

  @Test
  void closeWithErrorReleasesEncodedBufferWhenWriteAndFlushThrows() throws Exception {
    manager = newManagerBuilder(new ManualScheduledExecutor()).build();
    ThrowingWriteChannel channel = new ThrowingWriteChannel();

    invokeCloseWithError(manager, channel, new StatusCode(StatusCodes.Bad_TcpInternalError));

    assertEquals(0, channel.errorBuffer().refCnt());
    assertFalse(channel.isOpen());
  }

  @Test
  void forcedCloseTimeoutIsCancelledAfterErrorCloseCompletes() throws Exception {
    ManualScheduledExecutor manualScheduler = new ManualScheduledExecutor();
    RecordingListener listener = new RecordingListener();

    manager =
        newManagerBuilder(manualScheduler)
            .setFirstMessageTimeout(Duration.ofSeconds(10))
            .setReverseHelloVerifier(
                candidate -> ReverseConnectVerificationResult.reject("blocked"))
            .build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !listener.rejected.isEmpty());
      waitUntil(
          () ->
              manualScheduler
                  .taskWithDelay(Duration.ofSeconds(2))
                  .map(ManualScheduledFuture::isCancelled)
                  .orElse(false));
    }

    ManualScheduledFuture<?> forcedCloseFuture =
        manualScheduler.taskWithDelay(Duration.ofSeconds(2)).orElseThrow();

    assertFalse(forcedCloseFuture.runIfPending());
    assertEquals(0, forcedCloseFuture.runCount());
  }

  @Test
  void firstMessageTimeoutIsCancelledWhenChannelClosesBeforeReverseHello() throws Exception {
    Duration firstMessageTimeout = Duration.ofSeconds(10);
    ManualScheduledExecutor manualScheduler = new ManualScheduledExecutor();
    RecordingListener listener = new RecordingListener();

    manager =
        newManagerBuilder(manualScheduler).setFirstMessageTimeout(firstMessageTimeout).build();
    manager.addListener(listener);
    manager.startup();

    try (Socket socket = new Socket()) {
      socket.connect(boundAddress(manager));
      waitUntil(() -> manualScheduler.taskWithDelay(firstMessageTimeout).isPresent());
    }

    waitUntil(() -> !listener.rejected.isEmpty());
    waitUntil(
        () ->
            manualScheduler
                .taskWithDelay(firstMessageTimeout)
                .map(ManualScheduledFuture::isCancelled)
                .orElse(false));

    ReverseConnectCandidateSnapshot rejected = listener.rejected.get(0);
    assertEquals(ReverseConnectRejectionReason.CHANNEL_CLOSED, rejected.rejectionReason());

    ManualScheduledFuture<?> timeoutFuture =
        manualScheduler.taskWithDelay(firstMessageTimeout).orElseThrow();

    assertFalse(timeoutFuture.runIfPending());
    assertEquals(0, timeoutFuture.runCount());
  }

  @Test
  void terminalCandidateHistoryIsBounded() throws Exception {
    manager =
        newManagerBuilder()
            .setMaxRetainedCandidateSnapshots(1)
            .setReverseHelloVerifier(
                candidate -> ReverseConnectVerificationResult.reject("blocked"))
            .build();
    manager.startup();

    try (Socket ignoredFirst = sendReverseHello(boundAddress(manager), endpointUrl());
        Socket ignoredSecond = sendReverseHello(boundAddress(manager), endpointUrl())) {

      waitUntil(() -> manager.snapshot().rejectedCount() == 2);
    }

    ReverseConnectManagerSnapshot snapshot = manager.snapshot();
    assertEquals(2, snapshot.rejectedCount());
    assertEquals(1, snapshot.rejectedCandidates().size());
  }

  @Test
  void unclaimedCandidateExpiresAndSnapshotsAreImmutable() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder().setPendingConnectionHoldTime(Duration.ofMillis(50)).build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !listener.pending.isEmpty());

      List<ReverseConnectCandidateSnapshot> pending = manager.snapshot().pendingCandidates();
      assertEquals(1, pending.size());
      assertThrows(UnsupportedOperationException.class, () -> pending.add(pending.get(0)));

      waitUntil(() -> !listener.expired.isEmpty());
    }

    ReverseConnectCandidateSnapshot expired = listener.expired.get(0);
    assertEquals(ReverseConnectCandidateState.EXPIRED, expired.state());
    assertEquals(ReverseConnectRejectionReason.PENDING_EXPIRED, expired.rejectionReason());

    assertTrue(listener.events.indexOf("accepted") < listener.events.indexOf("pending"));
    assertTrue(listener.events.indexOf("pending") < listener.events.indexOf("expired"));
  }

  @Test
  void claimPendingCandidateTransfersOwnership() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder().setPendingConnectionHoldTime(Duration.ofSeconds(5)).build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !listener.pending.isEmpty());

      ReverseConnectCandidateSnapshot pending = listener.pending.get(0);
      Optional<ReverseConnectConnection> claimed = manager.claim(pending.id());

      assertTrue(claimed.isPresent());
      assertEquals(pending.id(), claimed.orElseThrow().candidateId());
      waitUntil(() -> !listener.claimed.isEmpty());

      ReverseConnectManagerSnapshot snapshot = manager.snapshot();
      assertEquals(1, snapshot.claimedCount());
      assertTrue(snapshot.pendingCandidates().isEmpty());
      assertEquals(pending.id(), snapshot.acceptedCandidates().get(0).id());

      assertTrue(manager.claim(pending.id()).isEmpty());

      manager.shutdown();
      assertTrue(claimed.orElseThrow().channel().isOpen());

      claimed.orElseThrow().close().sync();
    }
  }

  @Test
  void claimReturnsEmptyForExpiredAndRejectedCandidates() throws Exception {
    RecordingListener expiringListener = new RecordingListener();

    manager = newManagerBuilder().setPendingConnectionHoldTime(Duration.ofMillis(50)).build();
    manager.addListener(expiringListener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !expiringListener.pending.isEmpty());
      UUID expiredCandidateId = expiringListener.pending.get(0).id();
      waitUntil(() -> !expiringListener.expired.isEmpty());
      assertTrue(manager.claim(expiredCandidateId).isEmpty());
    }

    manager.shutdown();
    eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    scheduler.shutdownNow();
    eventLoop = null;
    scheduler = null;
    RecordingListener rejectingListener = new RecordingListener();

    manager =
        newManagerBuilder()
            .setReverseHelloVerifier(
                candidate -> ReverseConnectVerificationResult.reject("blocked"))
            .build();
    manager.addListener(rejectingListener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !rejectingListener.rejected.isEmpty());
      assertTrue(manager.claim(rejectingListener.rejected.get(0).id()).isEmpty());
    }
  }

  @Test
  void rejectPendingCandidateClosesAndReportsApplicationRejection() throws Exception {
    RecordingListener listener = new RecordingListener();

    manager = newManagerBuilder().setPendingConnectionHoldTime(Duration.ofSeconds(5)).build();
    manager.addListener(listener);
    manager.startup();

    try (Socket ignored = sendReverseHello(boundAddress(manager), endpointUrl())) {
      waitUntil(() -> !listener.pending.isEmpty());
      UUID candidateId = listener.pending.get(0).id();

      assertTrue(
          manager.reject(
              candidateId,
              new StatusCode(StatusCodes.Bad_TcpEndpointUrlInvalid),
              "application rejected"));
      assertFalse(
          manager.reject(
              candidateId,
              new StatusCode(StatusCodes.Bad_TcpEndpointUrlInvalid),
              "already rejected"));

      waitUntil(() -> !listener.rejected.isEmpty());
    }

    ReverseConnectCandidateSnapshot rejected = listener.rejected.get(0);
    assertEquals(ReverseConnectCandidateState.REJECTED, rejected.state());
    assertEquals(ReverseConnectRejectionReason.APPLICATION_REJECTED, rejected.rejectionReason());
    assertEquals(
        StatusCodes.Bad_TcpEndpointUrlInvalid,
        requireNonNull(rejected.rejectionStatusCode()).value());
    assertEquals("application rejected", rejected.diagnostic());
    assertTrue(manager.snapshot().pendingCandidates().isEmpty());
  }

  @Test
  void concurrentArrivalsOnlyClaimOneSelector() throws Exception {
    RecordingListener listener = new RecordingListener();
    ExecutorService arrivals = Executors.newFixedThreadPool(2);

    manager = newManagerBuilder().setPendingConnectionHoldTime(Duration.ofSeconds(1)).build();
    manager.addListener(listener);
    manager.startup();

    ReverseConnectRegistration registration =
        manager.registerSelector(ReverseConnectSelector.any());

    CyclicBarrier barrier = new CyclicBarrier(3);
    Callable<Socket> arrival =
        () -> {
          barrier.await();
          return sendReverseHello(boundAddress(manager), endpointUrl());
        };

    Future<Socket> first = arrivals.submit(arrival);
    Future<Socket> second = arrivals.submit(arrival);

    barrier.await();

    try (Socket ignoredFirst = first.get(2, TimeUnit.SECONDS);
        Socket ignoredSecond = second.get(2, TimeUnit.SECONDS)) {

      ReverseConnectConnection connection =
          registration.connectionFuture().get(2, TimeUnit.SECONDS);

      waitUntil(() -> manager.snapshot().acceptedCount() == 2);

      assertEquals(1, manager.snapshot().claimedCount());
      assertEquals(1, manager.snapshot().acceptedCandidates().size());
      assertEquals(connection.candidateId(), manager.snapshot().acceptedCandidates().get(0).id());

      connection.close().sync();
    } finally {
      arrivals.shutdownNow();
    }
  }

  private ReverseConnectManagerBuilder newManagerBuilder() {
    return newManagerBuilder(Executors.newSingleThreadScheduledExecutor());
  }

  private ReverseConnectManagerBuilder newManagerBuilder(
      ScheduledExecutorService scheduledExecutor) {
    return newManagerBuilder(scheduledExecutor, new InetSocketAddress("127.0.0.1", 0));
  }

  private ReverseConnectManagerBuilder newManagerBuilder(InetSocketAddress bindAddress) {
    return newManagerBuilder(Executors.newSingleThreadScheduledExecutor(), bindAddress);
  }

  private ReverseConnectManagerBuilder newManagerBuilder(
      ScheduledExecutorService scheduledExecutor, InetSocketAddress bindAddress) {
    eventLoop = new NioEventLoopGroup(1);
    scheduler = scheduledExecutor;

    return ReverseConnectManager.builder()
        .addBindAddress(bindAddress)
        .setExecutor(Runnable::run)
        .setScheduler(scheduler)
        .setEventLoop(eventLoop)
        .setFirstMessageTimeout(Duration.ofSeconds(1))
        .setPendingConnectionHoldTime(Duration.ofSeconds(1));
  }

  private ReverseConnectManager sharedLoopManager(EventLoopGroup shared) {
    return ReverseConnectManager.builder()
        .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
        .setExecutor(Runnable::run)
        .setScheduler(scheduler)
        .setEventLoop(shared)
        .build();
  }

  private static Thread startupThread(
      ReverseConnectManager manager, CompletableFuture<Void> result) {

    return new Thread(
        () -> {
          try {
            manager.startup();
            result.complete(null);
          } catch (Throwable t) {
            result.completeExceptionally(t);
          }
        },
        "reverse-connect-startup");
  }

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket()) {
      socket.bind(new InetSocketAddress("127.0.0.1", 0));
      return socket.getLocalPort();
    }
  }

  private static boolean isPortFree(int port) {
    try (ServerSocket probe = new ServerSocket()) {
      probe.bind(new InetSocketAddress("127.0.0.1", port));
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  /** Two loops, each of which queues at most {@code capacity} tasks and refuses any more. */
  private static EventLoopGroup boundedLoops(int capacity) {
    return new NioEventLoopGroup(
        2,
        (Executor) null,
        DefaultEventExecutorChooserFactory.INSTANCE,
        SelectorProvider.provider(),
        DefaultSelectStrategyFactory.INSTANCE,
        RejectedExecutionHandlers.reject(),
        maxCapacity -> new ArrayBlockingQueue<>(capacity));
  }

  private static int ownedChannelCount(ReverseConnectManager manager) {
    try {
      Field field = ReverseConnectManager.class.getDeclaredField("ownedChannels");
      field.setAccessible(true);
      return ((Set<?>) field.get(manager)).size();
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private static InetSocketAddress boundAddress(ReverseConnectManager manager) {
    SocketAddress boundAddress = manager.snapshot().listeners().get(0).boundAddress();

    return assertInstanceOf(InetSocketAddress.class, boundAddress);
  }

  private static Socket sendReverseHello(InetSocketAddress bindAddress, String endpointUrl)
      throws Exception {

    Socket socket = new Socket();
    socket.connect(bindAddress);
    writeMessage(
        socket, TcpMessageEncoder.encode(new ReverseHelloMessage(SERVER_URI, endpointUrl)));
    return socket;
  }

  private static void writeMessage(Socket socket, ByteBuf buffer) throws Exception {
    try {
      byte[] bytes = new byte[buffer.readableBytes()];
      buffer.readBytes(bytes);

      OutputStream outputStream = socket.getOutputStream();
      outputStream.write(bytes);
      outputStream.flush();
    } finally {
      buffer.release();
    }
  }

  private static void writePartialReverseHelloHeader(Socket socket, int messageLength)
      throws Exception {

    byte[] header = {
      'R',
      'H',
      'E',
      'F',
      (byte) messageLength,
      (byte) (messageLength >>> 8),
      (byte) (messageLength >>> 16),
      (byte) (messageLength >>> 24)
    };

    OutputStream outputStream = socket.getOutputStream();
    outputStream.write(header);
    outputStream.flush();
  }

  private static void assertPeerClosed(Socket socket) throws Exception {
    socket.setSoTimeout(1_000);
    while (socket.getInputStream().read() != -1) {}
  }

  private static HelloMessage newHelloMessage() {
    return new HelloMessage(0L, 8192L, 8192L, 8192L, 8L, endpointUrl());
  }

  private static String endpointUrl() {
    return "opc.tcp://localhost:12685/milo";
  }

  private static void invokeFirstMessageTimeout(ReverseConnectManager manager, UUID candidateId)
      throws Exception {

    Method method =
        ReverseConnectManager.class.getDeclaredMethod("onFirstMessageTimeout", UUID.class);
    method.setAccessible(true);
    method.invoke(manager, candidateId);
  }

  private static void awaitGate(CountDownLatch gate) {
    try {
      if (!gate.await(30, TimeUnit.SECONDS)) {
        throw new AssertionError("the test never released its gate");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void invokeCloseWithError(
      ReverseConnectManager manager, Channel channel, StatusCode statusCode) throws Exception {

    Method method =
        ReverseConnectManager.class.getDeclaredMethod(
            "closeWithError", Channel.class, StatusCode.class, String.class);
    method.setAccessible(true);
    method.invoke(manager, channel, statusCode, "write failed");
  }

  private static void awaitVerifierRelease(CountDownLatch releaseVerifier) {
    try {
      if (!releaseVerifier.await(3, TimeUnit.SECONDS)) {
        throw new AssertionError("verifier was not released");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void waitUntil(BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);

    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
    }

    assertTrue(condition.getAsBoolean());
  }

  private static final class ThrowingWriteChannel extends EmbeddedChannel {

    private @Nullable ByteBuf errorBuffer;

    @Override
    public ChannelFuture writeAndFlush(Object msg) {
      errorBuffer = (ByteBuf) msg;
      throw new IllegalStateException("write failed");
    }

    ByteBuf errorBuffer() {
      ByteBuf captured = errorBuffer;
      assertNotNull(captured);
      return captured;
    }
  }

  private static final class ManualScheduledExecutor extends AbstractExecutorService
      implements ScheduledExecutorService {

    private final List<ManualScheduledFuture<?>> tasks = new CopyOnWriteArrayList<>();
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    Optional<ManualScheduledFuture<?>> taskWithDelay(Duration delay) {
      long delayNanos = delay.toNanos();

      return tasks.stream().filter(task -> task.delayNanos == delayNanos).findFirst();
    }

    @Override
    public void shutdown() {
      shutdown.set(true);
    }

    @Override
    public @NonNull List<Runnable> shutdownNow() {
      shutdown.set(true);
      return List.of();
    }

    @Override
    public boolean isShutdown() {
      return shutdown.get();
    }

    @Override
    public boolean isTerminated() {
      return shutdown.get();
    }

    @Override
    public boolean awaitTermination(long timeout, @NonNull TimeUnit unit) {
      return true;
    }

    @Override
    public void execute(Runnable command) {
      command.run();
    }

    @Override
    public @NonNull ScheduledFuture<?> schedule(
        @NonNull Runnable command, long delay, @NonNull TimeUnit unit) {
      return schedule(Executors.callable(command, null), delay, unit);
    }

    @Override
    public <V> @NonNull ScheduledFuture<V> schedule(
        @NonNull Callable<V> callable, long delay, @NonNull TimeUnit unit) {
      ManualScheduledFuture<V> task = new ManualScheduledFuture<>(callable, delay, unit);

      tasks.add(task);

      return task;
    }

    @Override
    public @NonNull ScheduledFuture<?> scheduleAtFixedRate(
        @NonNull Runnable command, long initialDelay, long period, @NonNull TimeUnit unit) {

      throw new UnsupportedOperationException();
    }

    @Override
    public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(
        @NonNull Runnable command, long initialDelay, long delay, @NonNull TimeUnit unit) {

      throw new UnsupportedOperationException();
    }
  }

  private static final class ManualScheduledFuture<V> implements ScheduledFuture<V> {

    private final Callable<V> callable;
    private final long delayNanos;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean done = new AtomicBoolean(false);
    private final AtomicInteger runCount = new AtomicInteger();

    private @Nullable V value;
    private @Nullable Throwable failure;

    volatile @Nullable Thread cancelledOn;

    ManualScheduledFuture(Callable<V> callable, long delay, TimeUnit unit) {
      this.callable = callable;
      this.delayNanos = unit.toNanos(delay);
    }

    boolean runIfPending() {
      if (cancelled.get() || !done.compareAndSet(false, true)) {
        return false;
      }

      runCount.incrementAndGet();

      try {
        value = callable.call();
      } catch (Throwable t) {
        failure = t;
      }

      return true;
    }

    int runCount() {
      return runCount.get();
    }

    @Override
    public long getDelay(TimeUnit unit) {
      return unit.convert(delayNanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public int compareTo(Delayed other) {
      return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      if (!done.compareAndSet(false, true)) {
        return false;
      }

      cancelledOn = Thread.currentThread();
      cancelled.set(true);

      return true;
    }

    @Override
    public boolean isCancelled() {
      return cancelled.get();
    }

    @Override
    public boolean isDone() {
      return done.get();
    }

    @Override
    public V get() throws ExecutionException {
      if (cancelled.get()) {
        throw new CancellationException();
      }
      if (!done.get()) {
        throw new IllegalStateException("task has not run");
      }
      if (failure != null) {
        throw new ExecutionException(failure);
      }

      return value;
    }

    @Override
    public V get(long timeout, @NonNull TimeUnit unit) throws ExecutionException, TimeoutException {
      if (!done.get()) {
        throw new TimeoutException();
      }

      return get();
    }
  }

  /**
   * Holds a listener's bind, and optionally its close, without blocking the event loop, until the
   * test releases them.
   */
  private static final class BindGate extends ChannelOutboundHandlerAdapter {

    private final boolean holdClose;

    private final CompletableFuture<ChannelPromise> heldBind = new CompletableFuture<>();
    private final CompletableFuture<Void> heldClose = new CompletableFuture<>();
    private final AtomicReference<@Nullable Runnable> proceedBind = new AtomicReference<>();
    private final AtomicReference<@Nullable Runnable> proceedClose = new AtomicReference<>();

    BindGate(boolean holdClose) {
      this.holdClose = holdClose;
    }

    @Override
    public void bind(
        ChannelHandlerContext ctx, SocketAddress localAddress, ChannelPromise promise) {
      proceedBind.set(() -> ctx.executor().execute(() -> ctx.bind(localAddress, promise)));
      heldBind.complete(promise);
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
      if (holdClose) {
        proceedClose.set(() -> ctx.executor().execute(() -> ctx.close(promise)));
        heldClose.complete(null);
      } else {
        ctx.close(promise);
      }
    }

    ChannelPromise awaitHeldBind() throws Exception {
      return heldBind.get(5, TimeUnit.SECONDS);
    }

    boolean closeHeld() {
      return heldClose.isDone();
    }

    void releaseBind() {
      release(proceedBind);
    }

    void releaseClose() {
      release(proceedClose);
    }

    private static void release(AtomicReference<@Nullable Runnable> proceed) {
      Runnable next = proceed.getAndSet(null);
      if (next != null) {
        next.run();
      }
    }
  }

  /** Queues tasks until the test runs them, or runs them at once after {@link #runInline()}. */
  private static final class ManualExecutor implements Executor {

    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private volatile boolean inline = false;

    @Override
    public void execute(Runnable task) {
      tasks.add(task);
      if (inline) {
        runAll();
      }
    }

    void runUntil(BooleanSupplier condition) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);

      while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
        Runnable task = tasks.poll();
        if (task != null) {
          task.run();
        } else {
          LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
        }
      }

      assertTrue(condition.getAsBoolean());
    }

    void runAll() {
      Runnable task;
      while ((task = tasks.poll()) != null) {
        task.run();
      }
    }

    void runInline() {
      inline = true;
      runAll();
    }
  }

  /**
   * A manager on a two-loop group, whose listener's first accepted socket registers on the other
   * loop. The parent handler reports each accepted socket, after offering it to {@code onChild}.
   */
  private final class TwoLoopFixture {

    final EventLoopGroup loops;
    final CompletableFuture<Channel> parent = new CompletableFuture<>();
    final CompletableFuture<Channel> child = new CompletableFuture<>();
    Consumer<Channel> onChild = channel -> {};

    TwoLoopFixture() {
      this(new NioEventLoopGroup(2));
    }

    TwoLoopFixture(EventLoopGroup loops) {
      this.loops = loops;
    }

    ReverseConnectManagerBuilder builder() {
      scheduler = Executors.newSingleThreadScheduledExecutor();

      return ReverseConnectManager.builder()
          .addBindAddress(new InetSocketAddress("127.0.0.1", 0))
          .setExecutor(Runnable::run)
          .setScheduler(scheduler)
          .setEventLoop(loops);
    }

    ChannelInboundHandlerAdapter parentHandler() {
      return new ChannelInboundHandlerAdapter() {
        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
          parent.complete(ctx.channel());
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
          Channel accepted = (Channel) msg;
          onChild.accept(accepted);
          ctx.fireChannelRead(msg);
          child.complete(accepted);
        }
      };
    }

    EventLoop parentLoop() throws Exception {
      return parent.get(5, TimeUnit.SECONDS).eventLoop();
    }

    EventExecutor childLoop() throws Exception {
      EventLoop parentLoop = parentLoop();
      for (EventExecutor loop : loops) {
        if (loop != parentLoop) {
          return loop;
        }
      }
      throw new AssertionError("no second loop");
    }

    void close(ReverseConnectManager manager) throws Exception {
      manager.shutdownAsync();
      loops.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).await(5, TimeUnit.SECONDS);
    }
  }

  /** Holds a listener's event loop in channelInactive, after its close, until released. */
  private static final class HeldInactive extends ChannelInboundHandlerAdapter {

    private final CountDownLatch inactive;
    private final CountDownLatch release;

    HeldInactive(CountDownLatch inactive, CountDownLatch release) {
      this.inactive = inactive;
      this.release = release;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      inactive.countDown();
      awaitGate(release);
      super.channelInactive(ctx);
    }
  }

  /** Fails a listener's close, leaving it open, while {@code failClose} is set. */
  private static final class FailingCloseHandler extends ChannelOutboundHandlerAdapter {

    private final AtomicBoolean failClose;
    private final AtomicReference<Channel> channel;

    FailingCloseHandler(AtomicBoolean failClose, AtomicReference<Channel> channel) {
      this.failClose = failClose;
      this.channel = channel;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
      channel.set(ctx.channel());
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
      if (failClose.get()) {
        promise.setFailure(new IOException("close failed"));
      } else {
        ctx.close(promise);
      }
    }
  }

  private static final class RecordingListener implements ReverseConnectListener {

    final List<String> events = new CopyOnWriteArrayList<>();
    final List<ReverseConnectCandidateSnapshot> accepted = new CopyOnWriteArrayList<>();
    final List<ReverseConnectCandidateSnapshot> pending = new CopyOnWriteArrayList<>();
    final List<ReverseConnectCandidateSnapshot> claimed = new CopyOnWriteArrayList<>();
    final List<ReverseConnectCandidateSnapshot> rejected = new CopyOnWriteArrayList<>();
    final List<ReverseConnectCandidateSnapshot> expired = new CopyOnWriteArrayList<>();
    final List<String> listenerEvents = new CopyOnWriteArrayList<>();
    final List<ReverseConnectListenerSnapshot> boundListeners = new CopyOnWriteArrayList<>();
    final List<ReverseConnectListenerSnapshot> unboundListeners = new CopyOnWriteArrayList<>();

    @Override
    public void onListenerBound(@NonNull ReverseConnectListenerSnapshot snapshot) {
      listenerEvents.add("bound");
      boundListeners.add(snapshot);
    }

    @Override
    public void onListenerUnbound(@NonNull ReverseConnectListenerSnapshot snapshot) {
      listenerEvents.add("unbound");
      unboundListeners.add(snapshot);
    }

    @Override
    public void onCandidateAccepted(@NonNull ReverseConnectCandidateSnapshot snapshot) {
      events.add("accepted");
      accepted.add(snapshot);
    }

    @Override
    public void onCandidatePending(@NonNull ReverseConnectCandidateSnapshot snapshot) {
      events.add("pending");
      pending.add(snapshot);
    }

    @Override
    public void onCandidateClaimed(@NonNull ReverseConnectCandidateSnapshot snapshot) {
      events.add("claimed");
      claimed.add(snapshot);
    }

    @Override
    public void onCandidateRejected(@NonNull ReverseConnectCandidateSnapshot snapshot) {
      events.add("rejected");
      rejected.add(snapshot);
    }

    @Override
    public void onCandidateExpired(@NonNull ReverseConnectCandidateSnapshot snapshot) {
      events.add("expired");
      expired.add(snapshot);
    }
  }
}
