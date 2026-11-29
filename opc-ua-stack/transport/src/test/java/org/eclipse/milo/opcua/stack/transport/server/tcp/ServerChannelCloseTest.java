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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultSelectStrategyFactory;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.concurrent.DefaultEventExecutorChooserFactory;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.RejectedExecutionHandlers;
import io.netty.util.concurrent.SingleThreadEventExecutor;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.spi.SelectorProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ServerChannelCloseTest {

  // B1: When a live event loop temporarily rejects a close or timer submission because its task
  // queue is full, closeOrForce() must retry once capacity returns instead of stranding the open
  // socket on a dead poll loop.
  @Test
  void temporaryLoopQueueRejectionRetriesAndClosesSocket() throws Exception {
    EventLoopGroup boundedGroup =
        new NioEventLoopGroup(
            1,
            (Executor) null,
            DefaultEventExecutorChooserFactory.INSTANCE,
            SelectorProvider.provider(),
            DefaultSelectStrategyFactory.INSTANCE,
            RejectedExecutionHandlers.reject(),
            maxCapacity -> new ArrayBlockingQueue<>(16));

    var holdLoop = new CountDownLatch(1);
    var loopBlocked = new CountDownLatch(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(boundedGroup)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        EventLoop loop = channel.eventLoop();
        loop.execute(
            () -> {
              loopBlocked.countDown();
              try {
                holdLoop.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(loopBlocked.await(3, TimeUnit.SECONDS));

        // Fill the bounded task queue until submissions are rejected.
        boolean rejected = false;
        for (int i = 0; i < 64; i++) {
          try {
            loop.execute(() -> {});
          } catch (RejectedExecutionException e) {
            rejected = true;
            break;
          }
        }
        assertTrue(rejected, "bounded event loop queue must reject submissions while full");

        CompletableFuture<Void> closeFuture = OpcTcpServerTransport.closeOrForce(channel);

        // Release the loop immediately and verify it recovered.
        holdLoop.countDown();
        awaitLoopRecovery(loop);

        closeFuture.get(3, TimeUnit.SECONDS);
        assertFalse(channel.isOpen(), "socket must close once the loop recovers capacity");
        assertEquals(-1, peer.getInputStream().read());
      }
    } finally {
      holdLoop.countDown();
      boundedGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B2 (old loop alive & old loop terminated): When a channel with a held polite close is
  // deregistered from loop1 and registered onto a second live loop2, closeOrForce() must force the
  // close on the channel's current owning loop (loop2) whether loop1 remains alive or terminates.
  @Test
  void reregisteredChannelForcesCloseOnNewOwnerLoop() throws Exception {
    long previousTimeout = ServerChannelClose.forceCloseTimeoutMillis;
    ServerChannelClose.forceCloseTimeoutMillis = 150L;

    try {
      verifyReregisteredChannelForceClose(false);
      verifyReregisteredChannelForceClose(true);
    } finally {
      ServerChannelClose.forceCloseTimeoutMillis = previousTimeout;
    }
  }

  private void verifyReregisteredChannelForceClose(boolean terminateOldLoop) throws Exception {
    EventLoopGroup loop1 = new NioEventLoopGroup(1);
    EventLoopGroup loop2 = new NioEventLoopGroup(1);
    var closeEntered = new CountDownLatch(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(loop1)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                      closeEntered.countDown();
                      // Hold polite close indefinitely so the force bound fires after migration.
                    }
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        CompletableFuture<Void> closeFuture = OpcTcpServerTransport.closeOrForce(channel);
        assertTrue(closeEntered.await(3, TimeUnit.SECONDS));

        channel.deregister().sync();
        loop2.register(channel).sync();
        assertTrue(channel.isRegistered());

        if (terminateOldLoop) {
          loop1.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        }

        closeFuture.get(3, TimeUnit.SECONDS);
        assertFalse(
            channel.isOpen(),
            "re-registered channel must be forced closed on its new loop (terminateOldLoop="
                + terminateOldLoop
                + ")");
        assertEquals(-1, peer.getInputStream().read());
      }
    } finally {
      loop1.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
      loop2.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B4: closeOrForce() must never complete while channel.isOpen() is still true, even when an
  // injected doClose() throws (Netty's doClose0() still completes closeFuture() and
  // closeForcibly() swallows exceptions). Once doClose() succeeds, closeOrForce() completes.
  @Test
  void physicalCloseFailureDoesNotCompleteWhileSocketRemainsOpen() throws Exception {
    verifyPhysicalCloseFailure(false);
    verifyPhysicalCloseFailure(true);
  }

  private void verifyPhysicalCloseFailure(boolean endLoopBeforeClose) throws Exception {
    EventLoopGroup group = new NioEventLoopGroup(1);
    var failDoClose = new AtomicBoolean(true);
    var doCloseCalls = new AtomicInteger(0);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(group)
              .channelFactory(
                  () ->
                      new NioSocketChannel() {
                        @Override
                        protected void doClose() throws Exception {
                          doCloseCalls.incrementAndGet();
                          if (failDoClose.get()) {
                            throw new IOException("injected physical close failure");
                          }
                          super.doClose();
                        }
                      })
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        if (endLoopBeforeClose) {
          channel.deregister().sync();
          group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        }

        CompletableFuture<Void> closeFuture = OpcTcpServerTransport.closeOrForce(channel);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (doCloseCalls.get() == 0 && System.nanoTime() < deadline) {
          Thread.sleep(5);
        }
        assertTrue(doCloseCalls.get() >= 1);

        assertThrows(
            TimeoutException.class,
            () -> closeFuture.get(200, TimeUnit.MILLISECONDS),
            "closeOrForce() must not report success while channel.isOpen() is still true"
                + " (endLoopBeforeClose="
                + endLoopBeforeClose
                + ")");
        assertTrue(channel.isOpen());

        // Allow subsequent physical close attempt to succeed.
        failDoClose.set(false);
        closeFuture.get(3, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());
        assertEquals(-1, peer.getInputStream().read());
      }
    } finally {
      failDoClose.set(false);
      group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B5: On an open deregistered channel whose loop has ended, closeOrForce() must dispatch the
  // potentially blocking closeForcibly() onto a worker thread rather than blocking the async caller
  // or Netty's single-threaded GlobalEventExecutor.
  @Test
  void endedLoopForcibleCloseDoesNotBlockAsyncCaller() throws Exception {
    EventLoopGroup group = new NioEventLoopGroup(1);
    var doCloseEntered = new CountDownLatch(1);
    var releaseDoClose = new CountDownLatch(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(group)
              .channelFactory(
                  () ->
                      new NioSocketChannel() {
                        @Override
                        protected void doClose() throws Exception {
                          doCloseEntered.countDown();
                          try {
                            releaseDoClose.await(5, TimeUnit.SECONDS);
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                          super.doClose();
                        }
                      })
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        channel.deregister().sync();
        group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

        var returnedFuture = new CompletableFuture<CompletableFuture<Void>>();
        Thread caller =
            new Thread(
                () -> returnedFuture.complete(OpcTcpServerTransport.closeOrForce(channel)),
                "async-close-caller");
        caller.setDaemon(true);
        caller.start();

        CompletableFuture<Void> closeFuture = returnedFuture.get(1, TimeUnit.SECONDS);
        assertTrue(
            doCloseEntered.await(3, TimeUnit.SECONDS),
            "ended-loop closeForcibly() must start on a background worker");
        assertFalse(closeFuture.isDone(), "future must stay pending while doClose() is running");

        // GlobalEventExecutor must remain responsive while doClose() blocks.
        assertEquals(
            "ok", GlobalEventExecutor.INSTANCE.submit(() -> "ok").get(1, TimeUnit.SECONDS));

        releaseDoClose.countDown();
        closeFuture.get(3, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());
        assertEquals(-1, peer.getInputStream().read());
        caller.join(3_000);
      }
    } finally {
      releaseDoClose.countDown();
      group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B7: Closing a channel normally must leave zero listeners retained on its EventLoop's
  // terminationFuture() so long-lived shared EventLoopGroups never retain closed channels.
  @Test
  void normalCloseDoesNotRetainTerminationListenerOnEventLoop() throws Exception {
    EventLoopGroup group = new NioEventLoopGroup(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(group)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        EventLoop loop = channel.eventLoop();
        int initialListenerCount = terminationListenerCount(loop.terminationFuture());

        var observed = new CountDownLatch(1);
        ServerChannelClose.observeClose(channel, observed::countDown);

        OpcTcpServerTransport.closeOrForce(channel).get(3, TimeUnit.SECONDS);
        assertTrue(observed.await(3, TimeUnit.SECONDS));
        assertFalse(channel.isOpen());
        assertEquals(-1, peer.getInputStream().read());

        // Also register observeClose on the already-closed channel to cover late registration.
        var lateObserved = new CountDownLatch(1);
        ServerChannelClose.observeClose(channel, lateObserved::countDown);
        assertTrue(lateObserved.await(3, TimeUnit.SECONDS));

        assertEquals(
            initialListenerCount,
            terminationListenerCount(loop.terminationFuture()),
            "closed channel must not retain a termination listener on a long-lived EventLoop");
      }
    } finally {
      group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // Finding 1: A temporary bounded-queue rejection retry must never cancel or overwrite the
  // original force-close deadline. When capacity returns and an outbound handler then holds the
  // retried polite close indefinitely, the original deadline must still fire and force closure.
  @Test
  void queueRejectionRetryPreservesForceCloseDeadline() throws Exception {
    long previousTimeout = ServerChannelClose.forceCloseTimeoutMillis;
    ServerChannelClose.forceCloseTimeoutMillis = 250L;

    EventLoopGroup boundedGroup = newBoundedGroup();
    var holdLoop = new CountDownLatch(1);
    var loopBlocked = new CountDownLatch(1);
    var closeEntered = new CountDownLatch(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(boundedGroup)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                      closeEntered.countDown();
                      // Hold polite close indefinitely after the queue-rejection retry submits it.
                    }
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        EventLoop loop = channel.eventLoop();
        blockAndFillBoundedLoop(loop, loopBlocked, holdLoop);

        CompletableFuture<Void> closeFuture = OpcTcpServerTransport.closeOrForce(channel);

        holdLoop.countDown();
        awaitLoopRecovery(loop);

        assertTrue(
            closeEntered.await(3, TimeUnit.SECONDS),
            "retried polite close must reach the outbound handler once capacity returns");

        closeFuture.get(2, TimeUnit.SECONDS);
        assertFalse(channel.isOpen(), "original force-close deadline must still force closure");
        assertEquals(-1, peer.getInputStream().read());
      }
    } finally {
      holdLoop.countDown();
      ServerChannelClose.forceCloseTimeoutMillis = previousTimeout;
      boundedGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // Finding 3: Completing a close discovered off the event loop (e.g. a stock SO_LINGER socket
  // whose Netty listener notification was dropped on a full queue) must never run caller
  // continuations on the sole watchdog thread, or a blocked continuation would stall unrelated
  // channels' force-close deadlines across transports.
  @Test
  void blockedContinuationOnDroppedNotificationDoesNotStallOtherChannelDeadlines()
      throws Exception {
    long previousTimeout = ServerChannelClose.forceCloseTimeoutMillis;
    ServerChannelClose.forceCloseTimeoutMillis = 200L;

    EventLoopGroup boundedGroup = newBoundedGroup();
    EventLoopGroup healthyGroup = new NioEventLoopGroup(1);
    var globalGateEntered = new CountDownLatch(1);
    var releaseGlobalExecutor = new CountDownLatch(1);
    var holdBoundedLoop = new CountDownLatch(1);
    var boundedLoopBlocked = new CountDownLatch(1);
    var callbackEntered = new CountDownLatch(1);
    var releaseCallback = new CountDownLatch(1);
    var callbackThread = new AtomicReference<String>();
    var observerThread = new AtomicReference<String>();
    var heldCloseEntered = new CountDownLatch(1);

    try (ServerSocket listener1 = new ServerSocket();
        ServerSocket listener2 = new ServerSocket()) {
      listener1.bind(new InetSocketAddress("127.0.0.1", 0));
      listener1.setSoTimeout(3_000);
      listener2.bind(new InetSocketAddress("127.0.0.1", 0));
      listener2.setSoTimeout(3_000);

      Channel lingerChannel =
          new Bootstrap()
              .group(boundedGroup)
              .channel(NioSocketChannel.class)
              .option(ChannelOption.SO_LINGER, 1)
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener1.getLocalPort()))
              .sync()
              .channel();

      Channel heldChannel =
          new Bootstrap()
              .group(healthyGroup)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                      heldCloseEntered.countDown();
                      // Hold polite close indefinitely so the watchdog deadline must force it.
                    }
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener2.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer1 = listener1.accept();
          Socket peer2 = listener2.accept()) {
        // Hold GlobalEventExecutor while lingerChannel initiates close on its loop, then fill the
        // loop's bounded queue before releasing GlobalEventExecutor so Netty drops the close
        // listener notification and the watchdog discovers physical closure.
        GlobalEventExecutor.INSTANCE.execute(
            () -> {
              globalGateEntered.countDown();
              try {
                releaseGlobalExecutor.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(globalGateEntered.await(3, TimeUnit.SECONDS));

        ServerChannelClose.observeClose(
            lingerChannel, () -> observerThread.set(Thread.currentThread().getName()));

        CompletableFuture<Void> lingerClose = OpcTcpServerTransport.closeOrForce(lingerChannel);
        lingerClose.thenRun(
            () -> {
              callbackThread.set(Thread.currentThread().getName());
              callbackEntered.countDown();
              try {
                releaseCallback.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });

        // Ensure polite close has run on bounded loop and queued SO_LINGER doClose0() on
        // GlobalEventExecutor before blocking and filling the loop queue.
        EventLoop boundedLoop = lingerChannel.eventLoop();
        boundedLoop.submit(() -> {}).get(3, TimeUnit.SECONDS);
        blockAndFillBoundedLoop(boundedLoop, boundedLoopBlocked, holdBoundedLoop);

        releaseGlobalExecutor.countDown();
        assertTrue(
            callbackEntered.await(3, TimeUnit.SECONDS),
            "dropped-notification close must still publish completion to caller continuation");

        assertNotEquals(
            "milo-channel-close-watchdog",
            callbackThread.get(),
            "caller continuation must not run on the sole watchdog thread");
        assertNotEquals(
            "milo-channel-close-watchdog",
            observerThread.get(),
            "close observer callback must not run on the sole watchdog thread");

        // While lingerClose's continuation is still blocked, an unrelated channel's force-close
        // deadline on a healthy loop must still fire promptly.
        CompletableFuture<Void> heldClose = OpcTcpServerTransport.closeOrForce(heldChannel);
        assertTrue(heldCloseEntered.await(3, TimeUnit.SECONDS));

        heldClose.get(1_500, TimeUnit.MILLISECONDS);
        assertFalse(
            heldChannel.isOpen(),
            "unrelated channel deadline must not stall behind a blocked continuation");
        assertEquals(-1, peer2.getInputStream().read());

        releaseCallback.countDown();
        holdBoundedLoop.countDown();
        assertFalse(lingerChannel.isOpen());
        assertEquals(-1, peer1.getInputStream().read());
      }
    } finally {
      releaseCallback.countDown();
      releaseGlobalExecutor.countDown();
      holdBoundedLoop.countDown();
      ServerChannelClose.forceCloseTimeoutMillis = previousTimeout;
      boundedGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
      healthyGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B10: The shared watchdog must never call EventLoop.execute() itself. When one loop uses
  // Netty's RejectedExecutionHandlers.backoff and its bounded queue is full, force-close dispatch
  // retries for that loop must run on a worker so deadlines on an unrelated responsive loop are
  // never delayed.
  @Test
  void backoffFullLoopDoesNotStallDeadlinesOnHealthyLoop() throws Exception {
    long previousTimeout = ServerChannelClose.forceCloseTimeoutMillis;
    ServerChannelClose.forceCloseTimeoutMillis = 250L;

    EventLoopGroup backoffGroup =
        new NioEventLoopGroup(
            1,
            (Executor) null,
            DefaultEventExecutorChooserFactory.INSTANCE,
            SelectorProvider.provider(),
            DefaultSelectStrategyFactory.INSTANCE,
            RejectedExecutionHandlers.backoff(10, 500, TimeUnit.MILLISECONDS),
            maxCapacity -> new ArrayBlockingQueue<>(16));
    EventLoopGroup healthyGroup = new NioEventLoopGroup(1);

    var backoffCloseEntered = new CountDownLatch(1);
    var backoffLoopBlocked = new CountDownLatch(1);
    var releaseBackoffLoop = new CountDownLatch(1);
    var healthyCloseEntered = new CountDownLatch(1);

    try (ServerSocket listener1 = new ServerSocket();
        ServerSocket listener2 = new ServerSocket()) {
      listener1.bind(new InetSocketAddress("127.0.0.1", 0));
      listener1.setSoTimeout(3_000);
      listener2.bind(new InetSocketAddress("127.0.0.1", 0));
      listener2.setSoTimeout(3_000);

      Channel backoffChannel =
          new Bootstrap()
              .group(backoffGroup)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                      backoffCloseEntered.countDown();
                      // Hold polite close so the deadline must dispatch a forced close.
                    }
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener1.getLocalPort()))
              .sync()
              .channel();

      Channel healthyChannel =
          new Bootstrap()
              .group(healthyGroup)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                      healthyCloseEntered.countDown();
                      // Hold polite close so the watchdog deadline must force it.
                    }
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener2.getLocalPort()))
              .sync()
              .channel();

      try (Socket backoffPeer = listener1.accept();
          Socket healthyPeer = listener2.accept()) {
        CompletableFuture<Void> backoffClose = OpcTcpServerTransport.closeOrForce(backoffChannel);
        assertTrue(backoffCloseEntered.await(3, TimeUnit.SECONDS));

        // Block backoffLoop and fill its 16-slot queue without parking this test thread, so when
        // backoffChannel's 250 ms deadline fires, executing on backoffLoop parks in backoff (5 s).
        EventLoop backoffLoop = backoffChannel.eventLoop();
        backoffLoop.execute(
            () -> {
              backoffLoopBlocked.countDown();
              try {
                releaseBackoffLoop.await(10, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(backoffLoopBlocked.await(3, TimeUnit.SECONDS));

        SingleThreadEventExecutor stExecutor = (SingleThreadEventExecutor) backoffLoop;
        while (stExecutor.pendingTasks() < 16) {
          backoffLoop.execute(() -> {});
        }

        // Wait past backoffChannel's 250 ms deadline so its force dispatch hits backoff.
        Thread.sleep(350);
        assertTrue(backoffChannel.isOpen());

        // Start a held close on an unrelated healthy loop; its 250 ms deadline must fire promptly
        // while backoffLoop remains blocked and parked in RejectedExecutionHandlers.backoff.
        CompletableFuture<Void> healthyClose = OpcTcpServerTransport.closeOrForce(healthyChannel);
        assertTrue(healthyCloseEntered.await(3, TimeUnit.SECONDS));
        healthyChannel.eventLoop().submit(() -> {}).get(3, TimeUnit.SECONDS);

        healthyClose.get(1_200, TimeUnit.MILLISECONDS);
        assertFalse(
            healthyChannel.isOpen(),
            "healthy loop deadline must not stall behind another loop's backoff handler");
        assertEquals(-1, healthyPeer.getInputStream().read());
        assertTrue(backoffChannel.isOpen());

        releaseBackoffLoop.countDown();
        backoffClose.get(5, TimeUnit.SECONDS);
        assertFalse(backoffChannel.isOpen());
        assertEquals(-1, backoffPeer.getInputStream().read());
      }
    } finally {
      releaseBackoffLoop.countDown();
      ServerChannelClose.forceCloseTimeoutMillis = previousTimeout;
      backoffGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
      healthyGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B13: Each caller that requests closeOrForce(channel) before physical closure must receive an
  // independently published future so a held continuation on one sibling caller cannot strand
  // another pre-close caller (in either attachment order).
  @Test
  void heldPublicCloseContinuationDoesNotBlockSiblingPreCloseCaller() throws Exception {
    verifySiblingPublicCloseIndependence(true);
    verifySiblingPublicCloseIndependence(false);
  }

  private void verifySiblingPublicCloseIndependence(boolean holdSecondCaller) throws Exception {
    EventLoopGroup group = new NioEventLoopGroup(1);
    var politeCloseEntered = new CountDownLatch(1);
    var releasePoliteClose = new CountDownLatch(1);
    var heldContinuationEntered = new CountDownLatch(1);
    var releaseHeldContinuation = new CountDownLatch(1);
    var observed = new CountDownLatch(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(group)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                      politeCloseEntered.countDown();
                      ctx.executor()
                          .execute(
                              () -> {
                                try {
                                  releasePoliteClose.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                  Thread.currentThread().interrupt();
                                }
                                ctx.close(promise);
                              });
                    }
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        ServerChannelClose.observeClose(channel, observed::countDown);

        CompletableFuture<Void> first = OpcTcpServerTransport.closeOrForce(channel);
        CompletableFuture<Void> second = OpcTcpServerTransport.closeOrForce(channel);

        CompletableFuture<Void> heldFuture = holdSecondCaller ? second : first;
        CompletableFuture<Void> siblingFuture = holdSecondCaller ? first : second;

        heldFuture.thenRun(
            () -> {
              heldContinuationEntered.countDown();
              try {
                releaseHeldContinuation.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });

        assertTrue(politeCloseEntered.await(3, TimeUnit.SECONDS));
        releasePoliteClose.countDown();

        assertTrue(
            heldContinuationEntered.await(3, TimeUnit.SECONDS),
            "held sibling continuation must run on close");
        assertTrue(observed.await(3, TimeUnit.SECONDS), "close observer must not stall");
        assertEquals(-1, peer.getInputStream().read());
        assertFalse(channel.isOpen());

        // While one pre-close caller's continuation is held, the other pre-close caller's future
        // and any independent late closeOrForce() call must complete without waiting.
        siblingFuture.get(1, TimeUnit.SECONDS);
        assertTrue(OpcTcpServerTransport.closeOrForce(channel).isDone());

        releaseHeldContinuation.countDown();
        heldFuture.get(1, TimeUnit.SECONDS);
      }
    } finally {
      releasePoliteClose.countDown();
      releaseHeldContinuation.countDown();
      group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  // B14 (thread-local inheritance): Watchdog and worker threads created by ServerChannelClose must
  // not inherit InheritableThreadLocal values (or invoke childValue()) from callers.
  @Test
  void closeThreadsDoNotInheritThreadLocals() throws Exception {
    var childValueCalls = new AtomicInteger(0);
    var workerSawInheritedValue = new AtomicBoolean(false);
    InheritableThreadLocal<String> local =
        new InheritableThreadLocal<>() {
          @Override
          protected String childValue(String parentValue) {
            childValueCalls.incrementAndGet();
            return parentValue;
          }
        };

    int existingWorkers = 0;
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.getName().startsWith("milo-channel-close-worker-")) {
        existingWorkers++;
      }
    }
    int channelCount = existingWorkers + 2;

    var allDoCloseEntered = new CountDownLatch(channelCount);
    var releaseDoClose = new CountDownLatch(1);
    List<CompletableFuture<Void>> closeFutures = new ArrayList<>(channelCount);

    local.set("caller-secret");
    try {
      for (int i = 0; i < channelCount; i++) {
        Channel channel =
            new NioSocketChannel() {
              @Override
              protected void doClose() throws Exception {
                if (local.get() != null) {
                  workerSawInheritedValue.set(true);
                }
                allDoCloseEntered.countDown();
                try {
                  releaseDoClose.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                super.doClose();
              }
            };
        closeFutures.add(OpcTcpServerTransport.closeOrForce(channel));
      }

      assertTrue(
          allDoCloseEntered.await(3, TimeUnit.SECONDS),
          "all off-loop physical closes must enter workers");
      assertEquals(
          0,
          childValueCalls.get(),
          "creating ServerChannelClose daemon threads must not invoke InheritableThreadLocal"
              + ".childValue()");
      assertFalse(
          workerSawInheritedValue.get(),
          "ServerChannelClose worker threads must not inherit caller thread-locals");
    } finally {
      local.remove();
      releaseDoClose.countDown();
      for (CompletableFuture<Void> future : closeFutures) {
        future.get(3, TimeUnit.SECONDS);
      }
    }
  }

  // B14 (tick error path): If polling a channel throws on the watchdog thread, error logging
  // (including Channel.toString()) must be handed off to the worker pool rather than executing on
  // the sole watchdog thread.
  @Test
  void tickErrorLoggingRunsOffWatchdogThread() throws Exception {
    var throwOnNextIsOpen = new AtomicBoolean(false);
    var threwOnce = new AtomicBoolean(false);
    var errorLogged = new CountDownLatch(1);
    var toStringThread = new AtomicReference<String>();
    var channelClosed = new AtomicBoolean(false);

    Channel failingChannel =
        new NioSocketChannel() {
          @Override
          public boolean isOpen() {
            if (throwOnNextIsOpen.compareAndSet(true, false)) {
              threwOnce.set(true);
              throw new IllegalStateException("injected poll failure");
            }
            return !channelClosed.get() && super.isOpen();
          }

          @Override
          public String toString() {
            if (threwOnce.get() && errorLogged.getCount() > 0) {
              toStringThread.set(Thread.currentThread().getName());
              errorLogged.countDown();
            }
            return super.toString();
          }
        };

    var observed = new CountDownLatch(1);
    try {
      ServerChannelClose.observeClose(failingChannel, observed::countDown);
      throwOnNextIsOpen.set(true);

      assertTrue(
          errorLogged.await(3, TimeUnit.SECONDS),
          "tick failure must log the error with the channel");
      assertNotEquals(
          "milo-channel-close-watchdog",
          toStringThread.get(),
          "tick error logging must not execute on the sole watchdog thread");
    } finally {
      throwOnNextIsOpen.set(false);
      channelClosed.set(true);
      failingChannel.unsafe().closeForcibly();
      assertTrue(observed.await(3, TimeUnit.SECONDS));
    }
  }

  @Test
  void publicObserveCloseFiresOnceForCloseOrForce() throws Exception {
    EventLoopGroup group = new NioEventLoopGroup(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(group)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        var calls = new AtomicInteger(0);
        var observed = new CountDownLatch(1);
        var callbackThread = new AtomicReference<String>();

        OpcTcpServerTransport.observeClose(
            channel,
            () -> {
              callbackThread.set(Thread.currentThread().getName());
              calls.incrementAndGet();
              observed.countDown();
            });

        // observeClose() must not initiate a close on an open channel.
        Thread.sleep(60);
        assertTrue(channel.isOpen());
        assertEquals(0, calls.get());

        OpcTcpServerTransport.closeOrForce(channel).get(3, TimeUnit.SECONDS);

        assertTrue(observed.await(3, TimeUnit.SECONDS));
        assertNotEquals("milo-channel-close-watchdog", callbackThread.get());
        assertFalse(channel.isOpen());
        assertEquals(-1, peer.getInputStream().read());

        // Repeat closeOrForce() and wait past a watchdog tick to ensure onClosed never runs twice.
        OpcTcpServerTransport.closeOrForce(channel).get(1, TimeUnit.SECONDS);
        Thread.sleep(60);
        assertEquals(1, calls.get());
      }
    } finally {
      group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  @Test
  void publicObserveCloseFiresOnceForPeerClose() throws Exception {
    EventLoopGroup group = new NioEventLoopGroup(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(group)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        var calls = new AtomicInteger(0);
        var observed = new CountDownLatch(1);
        var callbackThread = new AtomicReference<String>();

        OpcTcpServerTransport.observeClose(
            channel,
            () -> {
              callbackThread.set(Thread.currentThread().getName());
              calls.incrementAndGet();
              observed.countDown();
            });

        Thread.sleep(60);
        assertTrue(channel.isOpen());
        assertEquals(0, calls.get());

        peer.close();

        assertTrue(observed.await(3, TimeUnit.SECONDS));
        assertNotEquals("milo-channel-close-watchdog", callbackThread.get());
        assertFalse(channel.isOpen());

        Thread.sleep(60);
        assertEquals(1, calls.get());
      }
    } finally {
      group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  @Test
  void publicObserveCloseFiresOnceAfterLoopEndsNormally() throws Exception {
    // Case 1: Normal loop shutdown with SO_LINGER where Netty drops closeFuture() notification
    // after the loop terminates; the watchdog must observe closure off-loop and publish onClosed
    // on a worker thread.
    EventLoopGroup lingerGroup = new NioEventLoopGroup(1);
    var gateEntered = new CountDownLatch(1);
    var releaseGlobalExecutor = new CountDownLatch(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(lingerGroup)
              .channel(NioSocketChannel.class)
              .option(ChannelOption.SO_LINGER, 1)
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        var calls = new AtomicInteger(0);
        var observed = new CountDownLatch(1);
        var callbackThread = new AtomicReference<String>();

        OpcTcpServerTransport.observeClose(
            channel,
            () -> {
              callbackThread.set(Thread.currentThread().getName());
              calls.incrementAndGet();
              observed.countDown();
            });

        GlobalEventExecutor.INSTANCE.execute(
            () -> {
              gateEntered.countDown();
              try {
                releaseGlobalExecutor.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
        assertTrue(gateEntered.await(3, TimeUnit.SECONDS));

        lingerGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        releaseGlobalExecutor.countDown();

        assertTrue(observed.await(3, TimeUnit.SECONDS));
        assertNotEquals("milo-channel-close-watchdog", callbackThread.get());
        assertFalse(channel.isOpen());
        assertEquals(-1, peer.getInputStream().read());

        Thread.sleep(60);
        assertEquals(1, calls.get());
      }
    } finally {
      releaseGlobalExecutor.countDown();
      lingerGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }

    // Case 2: Deregistered channel whose loop has ended normally; observeClose() must not close
    // the open socket itself, and must still fire once on a worker when the socket closes later.
    EventLoopGroup endedGroup = new NioEventLoopGroup(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(endedGroup)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        channel.deregister().sync();
        endedGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();

        var calls = new AtomicInteger(0);
        var observed = new CountDownLatch(1);
        var callbackThread = new AtomicReference<String>();

        OpcTcpServerTransport.observeClose(
            channel,
            () -> {
              callbackThread.set(Thread.currentThread().getName());
              calls.incrementAndGet();
              observed.countDown();
            });

        Thread.sleep(60);
        assertTrue(channel.isOpen(), "observeClose() must not start a close on an ended loop");
        assertEquals(0, calls.get());

        channel.unsafe().closeForcibly();

        assertTrue(observed.await(3, TimeUnit.SECONDS));
        assertNotEquals("milo-channel-close-watchdog", callbackThread.get());
        assertFalse(channel.isOpen());
        assertEquals(-1, peer.getInputStream().read());

        Thread.sleep(60);
        assertEquals(1, calls.get());
      }
    } finally {
      endedGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  @Test
  void publicObserveCloseFiresImmediatelyWhenAlreadyClosedAndNeverTwice() throws Exception {
    EventLoopGroup group = new NioEventLoopGroup(1);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      Channel channel =
          new Bootstrap()
              .group(group)
              .channel(NioSocketChannel.class)
              .handler(
                  new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {}
                  })
              .connect(new InetSocketAddress("127.0.0.1", listener.getLocalPort()))
              .sync()
              .channel();

      try (Socket peer = listener.accept()) {
        // Close the socket and terminate its loop before calling observeClose().
        channel.close().sync();
        group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        assertFalse(channel.isOpen());
        assertEquals(-1, peer.getInputStream().read());

        var calls = new AtomicInteger(0);
        Thread callingThread = Thread.currentThread();
        var callbackThread = new AtomicReference<Thread>();

        OpcTcpServerTransport.observeClose(
            channel,
            () -> {
              callbackThread.set(Thread.currentThread());
              calls.incrementAndGet();
            });

        // Must run immediately (synchronously) and never a second time.
        assertEquals(1, calls.get());
        assertEquals(callingThread, callbackThread.get());

        OpcTcpServerTransport.closeOrForce(channel).get(1, TimeUnit.SECONDS);
        Thread.sleep(60);
        assertEquals(1, calls.get());
      }
    } finally {
      group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  private static EventLoopGroup newBoundedGroup() {
    return new NioEventLoopGroup(
        1,
        (Executor) null,
        DefaultEventExecutorChooserFactory.INSTANCE,
        SelectorProvider.provider(),
        DefaultSelectStrategyFactory.INSTANCE,
        RejectedExecutionHandlers.reject(),
        maxCapacity -> new ArrayBlockingQueue<>(16));
  }

  private static void blockAndFillBoundedLoop(
      EventLoop loop, CountDownLatch loopBlocked, CountDownLatch holdLoop) throws Exception {
    loop.execute(
        () -> {
          loopBlocked.countDown();
          try {
            holdLoop.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    assertTrue(loopBlocked.await(3, TimeUnit.SECONDS));

    boolean rejected = false;
    for (int i = 0; i < 64; i++) {
      try {
        loop.execute(() -> {});
      } catch (RejectedExecutionException e) {
        rejected = true;
        break;
      }
    }
    assertTrue(rejected, "bounded event loop queue must reject submissions while full");
  }

  private static void awaitLoopRecovery(EventLoop loop) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (true) {
      try {
        loop.submit(() -> {}).get(3, TimeUnit.SECONDS);
        return;
      } catch (RejectedExecutionException e) {
        if (System.nanoTime() >= deadline) {
          throw e;
        }
        Thread.sleep(5);
      }
    }
  }

  private static int terminationListenerCount(io.netty.util.concurrent.Future<?> terminationFuture)
      throws Exception {
    java.lang.reflect.Field listenersField =
        io.netty.util.concurrent.DefaultPromise.class.getDeclaredField("listeners");
    listenersField.setAccessible(true);
    Object listeners = listenersField.get(terminationFuture);
    if (listeners == null) {
      return 0;
    }
    if (listeners instanceof io.netty.util.concurrent.GenericFutureListener<?>) {
      return 1;
    }
    java.lang.reflect.Method sizeMethod = listeners.getClass().getDeclaredMethod("size");
    sizeMethod.setAccessible(true);
    return (Integer) sizeMethod.invoke(listeners);
  }
}
