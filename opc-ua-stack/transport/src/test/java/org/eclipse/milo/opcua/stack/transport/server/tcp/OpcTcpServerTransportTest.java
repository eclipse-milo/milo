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

import static org.eclipse.milo.opcua.stack.transport.TestPortAllocator.allocatePort;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.BlockingOperationException;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.UnorderedThreadPoolEventExecutor;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OpcTcpServerTransportTest {

  private static final String SERVER_URI = "urn:server";
  private static final String ENDPOINT_URL = "opc.tcp://localhost:12685/milo";

  private EventLoopGroup eventLoop;

  @AfterEach
  void tearDown() throws Exception {
    if (eventLoop != null) {
      eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
    }
  }

  @Test
  void unbindRejectsLaterReverseConnectWithoutOpeningSocket() throws Exception {
    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();

    var transport = new OpcTcpServerTransport(config);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(50);

      transport.unbind();

      var parameters =
          OpcTcpServerReverseConnectParameters.fromAddress(
              newServerApplicationContext(),
              new InetSocketAddress("127.0.0.1", listener.getLocalPort()),
              ENDPOINT_URL,
              SERVER_URI,
              1_000,
              event -> {});

      IllegalStateException exception =
          assertThrows(IllegalStateException.class, () -> transport.connectReverse(parameters));

      assertEquals("transport is unbound", exception.getMessage());
      assertThrows(SocketTimeoutException.class, listener::accept);
    }
  }

  // Unbind is the server teardown barrier; returning with accepted channels still open lets one
  // test invocation leak network activity into the next. Peers observe EOF and the transport can
  // rebind the same address afterward.
  @Test
  void unbindClosesAcceptedChannelsBeforeReturning() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var acceptedChannel = new AtomicReference<Channel>();
    var channelAccepted = new CountDownLatch(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setChannelPipelineCustomizer(
                pipeline -> {
                  acceptedChannel.set(pipeline.channel());
                  channelAccepted.countDown();
                })
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try (var socket = new Socket()) {
      socket.setSoTimeout(3_000);
      transport.bind(newServerApplicationContext(), bindAddress);
      socket.connect(bindAddress);

      assertTrue(channelAccepted.await(3, TimeUnit.SECONDS));
      Channel channel = acceptedChannel.get();

      transport.unbind();

      assertFalse(channel.isOpen());
      assertTrue(channel.closeFuture().isDone());
      assertEquals(-1, socket.getInputStream().read(), "peer socket must observe EOF after unbind");

      // Rebinding the same address on the transport succeeds after unbind and accepts connections.
      bindWithTransientRetry(transport, newServerApplicationContext(), bindAddress);
      try (var reboundSocket = new Socket()) {
        reboundSocket.connect(bindAddress, 3_000);
        assertTrue(reboundSocket.isConnected());
      }
    } finally {
      transport.unbind();
    }
  }

  // OpcUaServer.bindEndpoints() calls bind() once per endpoint sharing a host:port, so binding an
  // already-bound address must return idempotently without starting another listener.
  @Test
  void bindOnAlreadyBoundAddressIsIdempotent() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var bootstrapCalls = new AtomicInteger(0);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(bootstrap -> bootstrapCalls.incrementAndGet())
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try {
      transport.bind(newServerApplicationContext(), bindAddress);
      transport.bind(newServerApplicationContext(), bindAddress);
      eventLoop
          .next()
          .submit(
              () -> {
                transport.bind(newServerApplicationContext(), bindAddress);
                return null;
              })
          .get(3, TimeUnit.SECONDS);

      assertEquals(1, bootstrapCalls.get(), "idempotent bind must not create a second listener");
    } finally {
      transport.unbind();
    }
  }

  // An interrupted bind() once abandoned the bind still in flight on the event loop, leaving the
  // port bound and unknown to unbind(). Neither the bind wait nor the cleanup close may hold the
  // transport lock, because event-loop work such as connectReverse() must be able to enter the
  // transport without deadlocking (#2300).
  @Test
  void interruptedBindClosesListenerBeforeThrowing() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var gate = new BindGate();
    var firstBind = new AtomicBoolean(true);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        firstBind.getAndSet(false) ? gate : new ChannelInboundHandlerAdapter()))
            .build();

    var transport = new OpcTcpServerTransport(config);
    // Mark reverse connects closed so probeReentry() exercises the transport lock without dialing.
    transport.unbind();
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());
    gate.transport = transport;

    var firstAttempt = new CompletableFuture<Void>();
    Thread bindThread =
        new Thread(
            () -> {
              try {
                transport.bind(newServerApplicationContext(), bindAddress);
                firstAttempt.complete(null);
              } catch (Throwable t) {
                firstAttempt.completeExceptionally(t);
              }
            },
            "transport-bind");
    bindThread.start();

    try {
      gate.awaitHeldBind();

      assertTrue(
          probeTransportLockFree(transport),
          "bind() must not hold the transport lock while waiting for bind completion");

      bindThread.interrupt();

      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> firstAttempt.get(5, TimeUnit.SECONDS));
      assertInstanceOf(InterruptedException.class, failure.getCause());

      ChannelPromise heldBind = gate.releaseBind();
      assertTrue(heldBind.await(5, TimeUnit.SECONDS));

      bindWithTransientRetry(transport, newServerApplicationContext(), bindAddress);

      assertTrue(
          gate.lockFreeDuringClose.getNow(false),
          "bind() must not hold the transport lock while closing an abandoned listener");
    } finally {
      gate.releaseBind();
      bindThread.join(5_000);
      transport.unbind();
    }
  }

  // Calling bind() on the transport's own event loop throws BlockingOperationException from
  // Netty's sync(); the transport must not leave a queued bind owning the port.
  @Test
  void bindOnEventLoopDoesNotLeakBoundPort() throws Exception {
    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try {
      ExecutionException ex =
          assertThrows(
              ExecutionException.class,
              () ->
                  eventLoop
                      .next()
                      .submit(
                          () -> {
                            transport.bind(newServerApplicationContext(), bindAddress);
                            return null;
                          })
                      .get(5, TimeUnit.SECONDS));
      assertInstanceOf(BlockingOperationException.class, ex.getCause());

      // Drain any queued bind/close tasks on the event loop before probing the port.
      eventLoop.next().submit(() -> {}).get(5, TimeUnit.SECONDS);

      try (var probe = new ServerSocket()) {
        probe.setReuseAddress(false);
        probe.bind(bindAddress);
      }
    } finally {
      transport.unbind();
    }
  }

  // Reverse-only servers do not call bind(), so unbind() permanently blocked connectReverse()
  // until openReverseConnect() resets reverseConnectsClosed for a restart.
  @Test
  void openReverseConnectAllowsReverseOnlyRestartAfterUnbind() throws Exception {
    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();

    var transport = new OpcTcpServerTransport(config);

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      var parameters =
          OpcTcpServerReverseConnectParameters.fromAddress(
              newServerApplicationContext(),
              new InetSocketAddress("127.0.0.1", listener.getLocalPort()),
              ENDPOINT_URL,
              SERVER_URI,
              1_000,
              event -> {});

      transport.unbind();

      IllegalStateException unboundEx =
          assertThrows(IllegalStateException.class, () -> transport.connectReverse(parameters));
      assertEquals("transport is unbound", unboundEx.getMessage());

      transport.openReverseConnect();

      OpcTcpServerReverseConnectAttempt attempt = transport.connectReverse(parameters);
      try (Socket accepted = listener.accept()) {
        assertTrue(accepted.isConnected());
      } finally {
        attempt.cancel();
      }
    } finally {
      transport.unbind();
    }
  }

  // connectReverse() invokes the bootstrap customizer and CONNECTING observer; holding the
  // transport lock across them deadlocks if concurrent code enters the transport from the
  // callback or another thread waiting on it.
  @Test
  void connectReverseDoesNotHoldTransportLockDuringObserverCallback() throws Exception {
    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();

    var transport = new OpcTcpServerTransport(config);
    var lockFreeDuringObserver = new CompletableFuture<Boolean>();

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      var parameters =
          OpcTcpServerReverseConnectParameters.fromAddress(
              newServerApplicationContext(),
              new InetSocketAddress("127.0.0.1", listener.getLocalPort()),
              ENDPOINT_URL,
              SERVER_URI,
              1_000,
              event -> {
                if (event.state() == OpcTcpServerReverseConnectAttemptState.CONNECTING) {
                  lockFreeDuringObserver.complete(
                      runProbeOnDedicatedThread(
                          () -> {
                            synchronized (transport) {
                              transport.openReverseConnect();
                              return true;
                            }
                          }));
                }
              });

      OpcTcpServerReverseConnectAttempt attempt = transport.connectReverse(parameters);
      try {
        assertTrue(
            lockFreeDuringObserver.get(3, TimeUnit.SECONDS),
            "connectReverse() must not hold the transport lock while notifying attempt observers");
      } finally {
        attempt.cancel();
      }
    } finally {
      transport.unbind();
    }
  }

  // unbind() must not hold the transport lock while waiting for listener closes, otherwise
  // event-loop code entering the transport deadlocks.
  @Test
  void unbindDoesNotHoldTransportLockWhileClosingListener() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var gate = new CloseGate();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(bootstrap -> bootstrap.handler(gate))
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());
    transport.bind(newServerApplicationContext(), bindAddress);

    var unbindDone = new CompletableFuture<Void>();
    Thread unbindThread =
        new Thread(
            () -> {
              try {
                transport.unbind();
                unbindDone.complete(null);
              } catch (Throwable t) {
                unbindDone.completeExceptionally(t);
              }
            },
            "transport-unbind");
    unbindThread.start();

    try {
      gate.awaitHeldClose();

      assertTrue(
          probeTransportLockFree(transport),
          "unbind() must not hold the transport lock while closing listeners");

      gate.releaseClose();
      unbindDone.get(5, TimeUnit.SECONDS);
    } finally {
      gate.releaseClose();
      unbindThread.join(5_000);
    }
  }

  // A3: An asynchronous (deferred) close failure on whichever listener closes first must not
  // abort unbind() or leave remaining listeners open; the failure is surfaced to the off-loop
  // caller while the failed listener stays owned for retry and subsequent same-address rebind.
  @Test
  void unbindClosesRemainingListenersWhenOneCloseFails() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var failFirstClose = new AtomicBoolean(true);
    var listeners = new CopyOnWriteArrayList<Channel>();
    var failedListener = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelOutboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listeners.add(ctx.channel());
                          }

                          @Override
                          public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                            if (failFirstClose.compareAndSet(true, false)) {
                              failedListener.set(ctx.channel());
                              ctx.executor()
                                  .execute(
                                      () ->
                                          promise.setFailure(
                                              new IOException("deferred listener close failure")));
                            } else {
                              ctx.close(promise);
                            }
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    var firstAddress = new InetSocketAddress("127.0.0.1", allocatePort());
    var secondAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try {
      transport.bind(newServerApplicationContext(), firstAddress);
      transport.bind(newServerApplicationContext(), secondAddress);

      assertEquals(2, listeners.size());
      assertThrows(IOException.class, transport::unbind);

      Channel failed = failedListener.get();
      assertTrue(failed != null && failed.isOpen(), "failed listener must remain open until retry");

      Channel healthy = listeners.get(0) == failed ? listeners.get(1) : listeners.get(0);
      assertFalse(healthy.isOpen(), "remaining listener must still close despite the first error");

      // A second unbind() retries the failed listener and closes it cleanly.
      transport.unbind();
      assertFalse(failed.isOpen(), "retry unbind must close the previously failed listener");

      // Both addresses can be rebound cleanly after retry succeeds.
      bindWithTransientRetry(transport, newServerApplicationContext(), firstAddress);
      bindWithTransientRetry(transport, newServerApplicationContext(), secondAddress);
    } finally {
      failFirstClose.set(false);
      transport.unbind();
    }
  }

  // A3: When both a listener close and an accepted child close fail during an off-loop unbind(),
  // both closes are attempted, the first failure is thrown with the second attached via
  // addSuppressed, both channels stay owned for retry, and the next unbind() closes both.
  @Test
  void unbindSurfacesFirstCloseFailureWithRemainingFailuresSuppressed() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var failListenerOnce = new AtomicBoolean(true);
    var failChildOnce = new AtomicBoolean(true);
    var listenerChannel = new AtomicReference<Channel>();
    var childChannel = new AtomicReference<Channel>();
    var childAccepted = new CountDownLatch(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelOutboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannel.set(ctx.channel());
                          }

                          @Override
                          public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                            if (failListenerOnce.compareAndSet(true, false)) {
                              ctx.executor()
                                  .execute(
                                      () ->
                                          promise.setFailure(
                                              new IOException("deferred listener close failure")));
                            } else {
                              ctx.close(promise);
                            }
                          }
                        }))
            .setChannelPipelineCustomizer(
                pipeline -> {
                  pipeline.addFirst(
                      new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                          if (failChildOnce.compareAndSet(true, false)) {
                            ctx.executor()
                                .execute(
                                    () ->
                                        promise.setFailure(
                                            new IOException("deferred child close failure")));
                          } else {
                            ctx.close(promise);
                          }
                        }
                      });
                  childChannel.set(pipeline.channel());
                  childAccepted.countDown();
                })
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try (var socket = new Socket()) {
      socket.setSoTimeout(3_000);
      transport.bind(newServerApplicationContext(), bindAddress);
      socket.connect(bindAddress);
      assertTrue(childAccepted.await(3, TimeUnit.SECONDS));

      IOException thrown = assertThrows(IOException.class, transport::unbind);
      assertEquals(
          1,
          thrown.getSuppressed().length,
          "second close failure must be attached via addSuppressed");
      assertInstanceOf(IOException.class, thrown.getSuppressed()[0]);
      assertTrue(listenerChannel.get().isOpen());
      assertTrue(childChannel.get().isOpen());

      transport.unbind();
      assertFalse(listenerChannel.get().isOpen());
      assertFalse(childChannel.get().isOpen());
      assertEquals(-1, socket.getInputStream().read());
    } finally {
      failListenerOnce.set(false);
      failChildOnce.set(false);
      transport.unbind();
    }
  }

  // unbind() is for independent callers and refuses immediately on any of the transport's own
  // event loops (both the listener's loop and sibling loops in config.getEventLoop()) without
  // waiting or closing bound listeners.
  @Test
  void unbindOnTransportEventLoopThrowsBlockingOperationException() throws Exception {
    eventLoop = new NioEventLoopGroup(2);
    var listenerChannelRef = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void channelRegistered(ChannelHandlerContext ctx)
                              throws Exception {
                            listenerChannelRef.set(ctx.channel());
                            super.channelRegistered(ctx);
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try {
      transport.bind(newServerApplicationContext(), bindAddress);
      Channel listenerChannel = listenerChannelRef.get();
      assertTrue(listenerChannel != null && listenerChannel.isOpen());

      EventExecutor foundSibling = null;
      for (EventExecutor executor : eventLoop) {
        if (executor != listenerChannel.eventLoop()) {
          foundSibling = executor;
          break;
        }
      }
      assertTrue(foundSibling != null);
      EventExecutor siblingLoop = foundSibling;

      ExecutionException ownLoopEx =
          assertThrows(
              ExecutionException.class,
              () ->
                  listenerChannel
                      .eventLoop()
                      .submit(
                          () -> {
                            transport.unbind();
                            return null;
                          })
                      .get(3, TimeUnit.SECONDS));
      assertInstanceOf(BlockingOperationException.class, ownLoopEx.getCause());
      assertTrue(
          listenerChannel.isOpen(),
          "refused unbind() on listener's own event loop must leave listener open");

      ExecutionException siblingLoopEx =
          assertThrows(
              ExecutionException.class,
              () ->
                  siblingLoop
                      .submit(
                          () -> {
                            transport.unbind();
                            return null;
                          })
                      .get(3, TimeUnit.SECONDS));
      assertInstanceOf(BlockingOperationException.class, siblingLoopEx.getCause());
      assertTrue(
          listenerChannel.isOpen(),
          "refused unbind() on sibling transport event loop must leave listener open");

      transport.unbind();
      assertFalse(listenerChannel.isOpen());
    } finally {
      transport.unbind();
    }
  }

  // A3: When an on-loop unbindAsync() leaves an asynchronous close in flight, a subsequent
  // off-loop unbind() must wait until that pending close settles and surface its failure if it
  // fails.
  @Test
  void offLoopUnbindWaitsForPendingOnLoopCloseAndSurfacesFailure() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var closeEntered = new CountDownLatch(1);
    var heldPromise = new AtomicReference<ChannelPromise>();
    var listenerChannel = new AtomicReference<Channel>();
    var failFirst = new AtomicBoolean(true);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                bootstrap ->
                    bootstrap.handler(
                        new ChannelOutboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannel.set(ctx.channel());
                          }

                          @Override
                          public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                            if (failFirst.compareAndSet(true, false)) {
                              heldPromise.set(promise);
                              closeEntered.countDown();
                            } else {
                              ctx.close(promise);
                            }
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());
    transport.bind(newServerApplicationContext(), bindAddress);

    var offLoopUnbindResult = new CompletableFuture<Void>();
    Thread offLoopThread =
        new Thread(
            () -> {
              try {
                transport.unbind();
                offLoopUnbindResult.complete(null);
              } catch (Throwable t) {
                offLoopUnbindResult.completeExceptionally(t);
              }
            },
            "off-loop-unbind-await-pending");

    try {
      // On-loop unbindAsync() returns immediately while the close promise is still pending.
      CompletableFuture<Void> asyncShutdown =
          eventLoop.next().submit(transport::unbindAsync).get(3, TimeUnit.SECONDS);
      assertTrue(closeEntered.await(3, TimeUnit.SECONDS));
      assertFalse(asyncShutdown.isDone());

      offLoopThread.start();
      assertThrows(
          TimeoutException.class,
          () -> offLoopUnbindResult.get(150, TimeUnit.MILLISECONDS),
          "off-loop unbind must wait for the pending on-loop close to settle");

      // Failing the pending close wakes both callers with that IOException.
      eventLoop
          .next()
          .execute(
              () -> heldPromise.get().setFailure(new IOException("pending on-loop close failed")));

      ExecutionException ex =
          assertThrows(
              ExecutionException.class, () -> offLoopUnbindResult.get(3, TimeUnit.SECONDS));
      assertInstanceOf(IOException.class, ex.getCause());
      ExecutionException asyncEx =
          assertThrows(ExecutionException.class, () -> asyncShutdown.get(3, TimeUnit.SECONDS));
      assertInstanceOf(IOException.class, asyncEx.getCause());
      assertTrue(listenerChannel.get().isOpen());

      // Retry unbind succeeds and closes the listener.
      transport.unbind();
      assertFalse(listenerChannel.get().isOpen());
    } finally {
      failFirst.set(false);
      ChannelPromise pending = heldPromise.get();
      if (pending != null && !pending.isDone()) {
        eventLoop.next().execute(() -> pending.tryFailure(new IOException("cleanup")));
      }
      offLoopThread.join(5_000);
      transport.unbind();
    }
  }

  // A1: unbind() invokes connector.close() synchronously, which notifies attempt CLOSED observers
  // on the calling thread. A callback that calls unbind() reentrantly must return immediately
  // instead of waiting on the outer shutdown barrier.
  @Test
  void reentrantUnbindFromShutdownCallbackReturnsWithoutDeadlock() throws Exception {
    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();
    var transport = new OpcTcpServerTransport(config);

    var installed = new CountDownLatch(1);
    var reentrantUnbindReturned = new CompletableFuture<Boolean>();

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      var parameters =
          OpcTcpServerReverseConnectParameters.fromAddress(
              newServerApplicationContext(),
              new InetSocketAddress("127.0.0.1", listener.getLocalPort()),
              ENDPOINT_URL,
              SERVER_URI,
              1_000,
              event -> {
                if (event.state()
                    == OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED) {
                  installed.countDown();
                } else if (event.state() == OpcTcpServerReverseConnectAttemptState.CLOSED) {
                  transport.unbind();
                  reentrantUnbindReturned.complete(true);
                }
              });

      transport.connectReverse(parameters);
      try (Socket accepted = listener.accept()) {
        assertTrue(installed.await(3, TimeUnit.SECONDS));
        // Drain the event loop so HELLO_HANDLER_INSTALLED emission finishes before unbind().
        eventLoop.next().submit(() -> {}).get(3, TimeUnit.SECONDS);

        var outerUnbindDone = new CompletableFuture<Void>();
        Thread unbindThread =
            new Thread(
                () -> {
                  try {
                    transport.unbind();
                    outerUnbindDone.complete(null);
                  } catch (Throwable t) {
                    outerUnbindDone.completeExceptionally(t);
                  }
                },
                "outer-unbind-reentrant-unbind");
        unbindThread.setDaemon(true);
        unbindThread.start();

        outerUnbindDone.get(2, TimeUnit.SECONDS);
        assertTrue(
            reentrantUnbindReturned.get(1, TimeUnit.SECONDS),
            "reentrant unbind() inside unbind() callback must return immediately");
      }
    }
  }

  // A1: A reverse-connect CLOSED observer invoking bind() during connector shutdown does not
  // deadlock on the outer unbind() once thread-identity tracking is removed and shutdown barriers
  // track only listener and child settlements.
  @Test
  void reentrantBindFromShutdownCallbackDoesNotDeadlock() throws Exception {
    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();
    var transport = new OpcTcpServerTransport(config);

    var installed = new CountDownLatch(1);
    var reentrantBindResult = new CompletableFuture<@Nullable Throwable>();
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      var parameters =
          OpcTcpServerReverseConnectParameters.fromAddress(
              newServerApplicationContext(),
              new InetSocketAddress("127.0.0.1", listener.getLocalPort()),
              ENDPOINT_URL,
              SERVER_URI,
              1_000,
              event -> {
                if (event.state()
                    == OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED) {
                  installed.countDown();
                } else if (event.state() == OpcTcpServerReverseConnectAttemptState.CLOSED) {
                  try {
                    transport.bind(newServerApplicationContext(), bindAddress);
                    reentrantBindResult.complete(null);
                  } catch (Throwable t) {
                    reentrantBindResult.complete(t);
                  }
                }
              });

      transport.connectReverse(parameters);
      try (Socket accepted = listener.accept()) {
        assertTrue(installed.await(3, TimeUnit.SECONDS));
        // Drain the event loop so HELLO_HANDLER_INSTALLED emission finishes before unbind(),
        // ensuring the CLOSED observer runs on outer-unbind rather than the event loop.
        eventLoop.next().submit(() -> {}).get(3, TimeUnit.SECONDS);

        var outerUnbindDone = new CompletableFuture<Void>();
        Thread unbindThread =
            new Thread(
                () -> {
                  try {
                    transport.unbind();
                    outerUnbindDone.complete(null);
                  } catch (Throwable t) {
                    outerUnbindDone.completeExceptionally(t);
                  }
                },
                "outer-unbind-reentrant-bind");
        unbindThread.setDaemon(true);
        unbindThread.start();

        outerUnbindDone.get(2, TimeUnit.SECONDS);
        assertNull(
            reentrantBindResult.get(1, TimeUnit.SECONDS),
            "reentrant bind() inside CLOSED observer must complete without deadlocking");
      }
    } finally {
      transport.unbind();
    }
  }

  // A2: Two transports sharing a multi-thread EventLoopGroup must never deadlock when each
  // requests shutdown via unbindAsync() from a sibling event loop in the same group.
  @Test
  void simultaneousUnbindAsyncFromSiblingEventLoopsDoesNotDeadlock() throws Exception {
    eventLoop = new NioEventLoopGroup(2);

    var channel1Ref = new AtomicReference<Channel>();
    var channel2Ref = new AtomicReference<Channel>();

    var transport1 =
        new OpcTcpServerTransport(
            OpcTcpServerTransportConfig.newBuilder()
                .setEventLoop(eventLoop)
                .setBootstrapCustomizer(
                    b ->
                        b.handler(
                            new ChannelInboundHandlerAdapter() {
                              @Override
                              public void channelRegistered(ChannelHandlerContext ctx)
                                  throws Exception {
                                channel1Ref.set(ctx.channel());
                                super.channelRegistered(ctx);
                              }
                            }))
                .build());

    var transport2 =
        new OpcTcpServerTransport(
            OpcTcpServerTransportConfig.newBuilder()
                .setEventLoop(eventLoop)
                .setBootstrapCustomizer(
                    b ->
                        b.handler(
                            new ChannelInboundHandlerAdapter() {
                              @Override
                              public void channelRegistered(ChannelHandlerContext ctx)
                                  throws Exception {
                                channel2Ref.set(ctx.channel());
                                super.channelRegistered(ctx);
                              }
                            }))
                .build());

    transport1.bind(
        newServerApplicationContext(), new InetSocketAddress("127.0.0.1", allocatePort()));
    transport2.bind(
        newServerApplicationContext(), new InetSocketAddress("127.0.0.1", allocatePort()));

    Channel ch1 = channel1Ref.get();
    Channel ch2 = channel2Ref.get();
    assertTrue(ch1 != null && ch2 != null && ch1.eventLoop() != ch2.eventLoop());

    var barrier = new CyclicBarrier(2);
    var unbind1OnLoop2 =
        ch2.eventLoop()
            .submit(
                () -> {
                  barrier.await(2, TimeUnit.SECONDS);
                  return transport1.unbindAsync();
                });
    var unbind2OnLoop1 =
        ch1.eventLoop()
            .submit(
                () -> {
                  barrier.await(2, TimeUnit.SECONDS);
                  return transport2.unbindAsync();
                });

    CompletableFuture<Void> shutdown1 = unbind1OnLoop2.get(2, TimeUnit.SECONDS);
    CompletableFuture<Void> shutdown2 = unbind2OnLoop1.get(2, TimeUnit.SECONDS);

    shutdown1.get(2, TimeUnit.SECONDS);
    shutdown2.get(2, TimeUnit.SECONDS);
    assertTrue(ch1.closeFuture().await(2, TimeUnit.SECONDS));
    assertTrue(ch2.closeFuture().await(2, TimeUnit.SECONDS));
  }

  // A3: An asynchronous (deferred) close failure during an on-loop unbindAsync() must keep the
  // listener owned by the transport so a subsequent off-loop unbind() retries the close and
  // surfaces close failures.
  @Test
  void deferredCloseFailureDuringOnLoopUnbindAsyncRetainsOwnershipAndSurfacesOnRetry()
      throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var closeCalls = new AtomicInteger(0);
    var listenerChannelRef = new AtomicReference<Channel>();
    var firstFailureCompleted = new CountDownLatch(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelOutboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannelRef.set(ctx.channel());
                          }

                          @Override
                          public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                            int attempt = closeCalls.incrementAndGet();
                            if (attempt <= 2) {
                              ctx.executor()
                                  .execute(
                                      () -> {
                                        promise.setFailure(
                                            new IOException("deferred close failure #" + attempt));
                                        if (attempt == 1) {
                                          firstFailureCompleted.countDown();
                                        }
                                      });
                            } else {
                              ctx.close(promise);
                            }
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());
    transport.bind(newServerApplicationContext(), bindAddress);

    try {
      // Trigger first shutdown via unbindAsync() on the event loop; close fails one turn later.
      CompletableFuture<Void> firstShutdown =
          eventLoop.next().submit(transport::unbindAsync).get(3, TimeUnit.SECONDS);
      assertTrue(firstFailureCompleted.await(3, TimeUnit.SECONDS));
      ExecutionException firstEx =
          assertThrows(ExecutionException.class, () -> firstShutdown.get(3, TimeUnit.SECONDS));
      assertInstanceOf(IOException.class, firstEx.getCause());
      assertTrue(listenerChannelRef.get().isOpen());

      // Second unbind off-loop must retry the close and surface the deferred IOException.
      assertThrows(IOException.class, transport::unbind);
      assertEquals(2, closeCalls.get(), "failed listener must stay owned for retry");
      assertTrue(listenerChannelRef.get().isOpen());

      // Third unbind succeeds and closes the listener cleanly.
      transport.unbind();
      assertEquals(3, closeCalls.get());
      assertFalse(listenerChannelRef.get().isOpen());
    } finally {
      closeCalls.set(10);
      transport.unbind();
    }
  }

  // A3 (child ownership): A failed child channel close must remain owned for retry and surface
  // its failure to an off-loop unbind().
  @Test
  void failedChildCloseRetainsOwnershipAndSurfacesFailure() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var childCloseCalls = new AtomicInteger(0);
    var acceptedChild = new AtomicReference<Channel>();
    var childAccepted = new CountDownLatch(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setChannelPipelineCustomizer(
                pipeline -> {
                  pipeline.addFirst(
                      new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                          if (childCloseCalls.incrementAndGet() == 1) {
                            ctx.executor()
                                .execute(
                                    () ->
                                        promise.setFailure(
                                            new IOException("deferred child close failure")));
                          } else {
                            ctx.close(promise);
                          }
                        }
                      });
                  acceptedChild.set(pipeline.channel());
                  childAccepted.countDown();
                })
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try (var socket = new Socket()) {
      transport.bind(newServerApplicationContext(), bindAddress);
      socket.connect(bindAddress);
      assertTrue(childAccepted.await(3, TimeUnit.SECONDS));

      assertThrows(IOException.class, transport::unbind);
      assertEquals(1, childCloseCalls.get());
      assertTrue(
          acceptedChild.get().isOpen(), "child with failed close must stay open until retry");

      transport.unbind();
      assertEquals(2, childCloseCalls.get());
      assertFalse(acceptedChild.get().isOpen());
    } finally {
      childCloseCalls.set(10);
      transport.unbind();
    }
  }

  // A4: A bind() already admitted before unbind() starts must count in unbind()'s completion so
  // unbind() cannot return before the retiring bind settles and closes its channel.
  @Test
  void unbindWaitsForAlreadyAdmittedBindToSettle() throws Exception {
    var enteredBootstrapBind = new CountDownLatch(1);
    var allowBootstrapBindReturn = new CountDownLatch(1);
    var listenerChannelRef = new AtomicReference<Channel>();

    eventLoop =
        new NioEventLoopGroup(1) {
          @Override
          public ChannelFuture register(Channel channel) {
            listenerChannelRef.set(channel);
            enteredBootstrapBind.countDown();
            try {
              assertTrue(allowBootstrapBindReturn.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return super.register(channel);
          }
        };

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    var bindResult = new CompletableFuture<Void>();
    Thread bindThread =
        new Thread(
            () -> {
              try {
                transport.bind(newServerApplicationContext(), bindAddress);
                bindResult.complete(null);
              } catch (Throwable t) {
                bindResult.completeExceptionally(t);
              }
            },
            "admitted-bind");
    bindThread.start();

    var unbindResult = new CompletableFuture<Void>();
    Thread unbindThread =
        new Thread(
            () -> {
              try {
                transport.unbind();
                unbindResult.complete(null);
              } catch (Throwable t) {
                unbindResult.completeExceptionally(t);
              }
            },
            "waiting-unbind");

    try {
      assertTrue(enteredBootstrapBind.await(3, TimeUnit.SECONDS));
      unbindThread.start();

      // unbind() must wait for the already-admitted bind to settle instead of returning early.
      assertThrows(
          TimeoutException.class,
          () -> unbindResult.get(150, TimeUnit.MILLISECONDS),
          "unbind() returned before an already-admitted bind settled");

      allowBootstrapBindReturn.countDown();
      unbindResult.get(5, TimeUnit.SECONDS);

      assertThrows(CancellationException.class, () -> bindResult.get(5, TimeUnit.SECONDS));
      assertFalse(
          listenerChannelRef.get().isOpen(),
          "retiring bind's listener channel must be closed before unbind() returns");
    } finally {
      allowBootstrapBindReturn.countDown();
      bindThread.join(5_000);
      unbindThread.join(5_000);
      transport.unbind();
    }
  }

  // A5: unbind() completes once channel.close() completes and must not park waiting on
  // channelInactive / NIO selector deregistration after the close promise has already succeeded.
  @Test
  void unbindCompletesWhenChannelCloseCompletesWithoutBlockingOnChannelInactive() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var enteredChannelInactive = new CountDownLatch(1);
    var releaseChannelInactive = new CountDownLatch(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                            enteredChannelInactive.countDown();
                            releaseChannelInactive.await(5, TimeUnit.SECONDS);
                            super.channelInactive(ctx);
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());
    transport.bind(newServerApplicationContext(), bindAddress);

    var unbindDone = new CompletableFuture<Void>();
    Thread unbindThread =
        new Thread(
            () -> {
              try {
                transport.unbind();
                unbindDone.complete(null);
              } catch (Throwable t) {
                unbindDone.completeExceptionally(t);
              }
            },
            "unbind-a5");
    unbindThread.start();

    try {
      assertTrue(enteredChannelInactive.await(3, TimeUnit.SECONDS));
      // closeFuture already succeeded before channelInactive ran; unbind() must return promptly.
      unbindDone.get(1, TimeUnit.SECONDS);
    } finally {
      releaseChannelInactive.countDown();
      unbindThread.join(5_000);
    }
  }

  // A1: A pipeline close handler running on a separate ordered Netty EventExecutorGroup follows
  // the callback contract by calling unbindAsync() before forwarding ctx.close(promise), returning
  // cleanly while the outer unbind() settles.
  @Test
  void unbindAsyncFromOrderedPipelineExecutorDoesNotDeadlock() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var handlerExecutor = new DefaultEventExecutorGroup(1);
    var transportRef = new AtomicReference<OpcTcpServerTransport>();
    var handlerFuture = new AtomicReference<CompletableFuture<Void>>();
    var enteredClose = new CountDownLatch(1);
    var listenerChannel = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannel.set(ctx.channel());
                            ctx.pipeline()
                                .addLast(
                                    handlerExecutor,
                                    new ChannelOutboundHandlerAdapter() {
                                      @Override
                                      public void close(
                                          ChannelHandlerContext hCtx, ChannelPromise promise) {
                                        enteredClose.countDown();
                                        handlerFuture.set(transportRef.get().unbindAsync());
                                        hCtx.close(promise);
                                      }
                                    });
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    transportRef.set(transport);

    try {
      transport.bind(
          newServerApplicationContext(), new InetSocketAddress("127.0.0.1", allocatePort()));

      var outerUnbindDone = new CompletableFuture<Void>();
      Thread outer =
          new Thread(
              () -> {
                try {
                  transport.unbind();
                  outerUnbindDone.complete(null);
                } catch (Throwable t) {
                  outerUnbindDone.completeExceptionally(t);
                }
              },
              "outer-unbind-handler-executor");
      outer.setDaemon(true);
      outer.start();

      assertTrue(enteredClose.await(3, TimeUnit.SECONDS));
      outerUnbindDone.get(2, TimeUnit.SECONDS);
      handlerFuture.get().get(2, TimeUnit.SECONDS);
      assertFalse(listenerChannel.get().isOpen());
    } finally {
      handlerExecutor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).await(2, TimeUnit.SECONDS);
    }
  }

  // A1 (contract): A pipeline close handler running on UnorderedThreadPoolEventExecutor (which is
  // outside ThreadExecutorMap and the transport's EventLoopGroup) must call unbindAsync() rather
  // than blocking in unbind(); calling unbindAsync() before forwarding ctx.close(promise) returns
  // cleanly and lets both callers settle.
  @Test
  void unbindAsyncFromUnorderedPipelineExecutorDoesNotDeadlock() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var handlerExecutor = new UnorderedThreadPoolEventExecutor(1);
    var transportRef = new AtomicReference<OpcTcpServerTransport>();
    var handlerFuture = new AtomicReference<CompletableFuture<Void>>();
    var enteredClose = new CountDownLatch(1);
    var listenerChannel = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannel.set(ctx.channel());
                            ctx.pipeline()
                                .addLast(
                                    handlerExecutor,
                                    new ChannelOutboundHandlerAdapter() {
                                      @Override
                                      public void close(
                                          ChannelHandlerContext hCtx, ChannelPromise promise) {
                                        enteredClose.countDown();
                                        handlerFuture.set(transportRef.get().unbindAsync());
                                        hCtx.close(promise);
                                      }
                                    });
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    transportRef.set(transport);

    try {
      transport.bind(
          newServerApplicationContext(), new InetSocketAddress("127.0.0.1", allocatePort()));

      var outerUnbindDone = new CompletableFuture<Void>();
      Thread outer =
          new Thread(
              () -> {
                try {
                  transport.unbind();
                  outerUnbindDone.complete(null);
                } catch (Throwable t) {
                  outerUnbindDone.completeExceptionally(t);
                }
              },
              "outer-unbind-unordered-executor");
      outer.setDaemon(true);
      outer.start();

      assertTrue(enteredClose.await(3, TimeUnit.SECONDS));
      outerUnbindDone.get(2, TimeUnit.SECONDS);
      handlerFuture.get().get(2, TimeUnit.SECONDS);
      assertFalse(listenerChannel.get().isOpen());
    } finally {
      handlerExecutor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).await(2, TimeUnit.SECONDS);
    }
  }

  // A1 (probes-2): A CLOSED attempt observer that hands work off to another executor thread and
  // waits for it must not deadlock the outer shutdown.
  @Test
  void delegatedObserverUnbindOnAnotherExecutorDoesNotDeadlock() throws Exception {
    eventLoop = new NioEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();
    var transport = new OpcTcpServerTransport(config);

    var installed = new CountDownLatch(1);
    var delegatedDone = new CompletableFuture<Boolean>();

    try (ServerSocket listener = new ServerSocket()) {
      listener.bind(new InetSocketAddress("127.0.0.1", 0));
      listener.setSoTimeout(3_000);

      var parameters =
          OpcTcpServerReverseConnectParameters.fromAddress(
              newServerApplicationContext(),
              new InetSocketAddress("127.0.0.1", listener.getLocalPort()),
              ENDPOINT_URL,
              SERVER_URI,
              1_000,
              event -> {
                if (event.state()
                    == OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED) {
                  installed.countDown();
                } else if (event.state() == OpcTcpServerReverseConnectAttemptState.CLOSED) {
                  var workerDone = new CountDownLatch(1);
                  Thread worker =
                      new Thread(
                          () -> {
                            transport.unbind();
                            workerDone.countDown();
                          },
                          "observer-worker");
                  worker.setDaemon(true);
                  worker.start();
                  try {
                    delegatedDone.complete(workerDone.await(2, TimeUnit.SECONDS));
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    delegatedDone.complete(false);
                  }
                }
              });

      transport.connectReverse(parameters);
      try (Socket accepted = listener.accept()) {
        assertTrue(installed.await(3, TimeUnit.SECONDS));
        eventLoop.next().submit(() -> {}).get(3, TimeUnit.SECONDS);

        var outerUnbindDone = new CompletableFuture<Void>();
        Thread outer =
            new Thread(
                () -> {
                  try {
                    transport.unbind();
                    outerUnbindDone.complete(null);
                  } catch (Throwable t) {
                    outerUnbindDone.completeExceptionally(t);
                  }
                },
                "outer-unbind-delegated-observer");
        outer.setDaemon(true);
        outer.start();

        outerUnbindDone.get(2, TimeUnit.SECONDS);
        assertTrue(delegatedDone.get(1, TimeUnit.SECONDS));
      }
    }
  }

  // A1: Even when a listener close is held, a CLOSED observer delegating to another thread can
  // request shutdown via unbindAsync() without blocking and observe the shared completion once the
  // held close is released.
  @Test
  void delegatedObserverUnbindAsyncWithHeldListenerCloseDoesNotDeadlock() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var gate = new CloseGate();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(b -> b.handler(gate))
            .build();
    var transport = new OpcTcpServerTransport(config);

    var installed = new CountDownLatch(1);
    var nestedFuture = new AtomicReference<CompletableFuture<Void>>();
    var delegatedDone = new CompletableFuture<Boolean>();

    try (ServerSocket peerListener = new ServerSocket()) {
      peerListener.bind(new InetSocketAddress("127.0.0.1", 0));
      peerListener.setSoTimeout(3_000);

      transport.bind(
          newServerApplicationContext(), new InetSocketAddress("127.0.0.1", allocatePort()));

      var parameters =
          OpcTcpServerReverseConnectParameters.fromAddress(
              newServerApplicationContext(),
              new InetSocketAddress("127.0.0.1", peerListener.getLocalPort()),
              ENDPOINT_URL,
              SERVER_URI,
              1_000,
              event -> {
                if (event.state()
                    == OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED) {
                  installed.countDown();
                } else if (event.state() == OpcTcpServerReverseConnectAttemptState.CLOSED) {
                  var workerDone = new CountDownLatch(1);
                  Thread worker =
                      new Thread(
                          () -> {
                            nestedFuture.set(transport.unbindAsync());
                            workerDone.countDown();
                          },
                          "observer-async-worker");
                  worker.setDaemon(true);
                  worker.start();
                  try {
                    delegatedDone.complete(workerDone.await(2, TimeUnit.SECONDS));
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    delegatedDone.complete(false);
                  }
                }
              });

      transport.connectReverse(parameters);
      try (Socket accepted = peerListener.accept()) {
        assertTrue(installed.await(3, TimeUnit.SECONDS));
        eventLoop.next().submit(() -> {}).get(3, TimeUnit.SECONDS);

        CompletableFuture<Void> outerShutdown = transport.unbindAsync();
        gate.awaitHeldClose();

        assertTrue(
            delegatedDone.get(2, TimeUnit.SECONDS),
            "delegated observer calling unbindAsync() must return even while listener close is"
                + " held");
        assertNotSame(outerShutdown, nestedFuture.get());
        assertFalse(outerShutdown.isDone());
        assertFalse(nestedFuture.get().isDone());

        gate.releaseClose();
        outerShutdown.get(3, TimeUnit.SECONDS);
        nestedFuture.get().get(3, TimeUnit.SECONDS);
      }
    } finally {
      gate.releaseClose();
      transport.unbind();
    }
  }

  // A1 (probes-2): A bind bootstrapCustomizer requesting shutdown via unbindAsync() while an
  // independent shutdown is already waiting for that admitted bind must return the shared
  // completion without deadlocking either thread.
  @Test
  void customizerShutdownWithEarlierShutdownWaitingDoesNotDeadlock() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var enteredCustomizer = new CountDownLatch(1);
    var proceedCustomizer = new CountDownLatch(1);
    var customizerReturned = new CountDownLatch(1);
    var nestedShutdownFuture = new AtomicReference<CompletableFuture<Void>>();
    var transportRef = new AtomicReference<OpcTcpServerTransport>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b -> {
                  enteredCustomizer.countDown();
                  try {
                    assertTrue(proceedCustomizer.await(5, TimeUnit.SECONDS));
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  nestedShutdownFuture.set(transportRef.get().unbindAsync());
                  customizerReturned.countDown();
                })
            .build();

    var transport = new OpcTcpServerTransport(config);
    transportRef.set(transport);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    var bindResult = new CompletableFuture<Void>();
    Thread bindThread =
        new Thread(
            () -> {
              try {
                transport.bind(newServerApplicationContext(), bindAddress);
                bindResult.complete(null);
              } catch (Throwable t) {
                bindResult.completeExceptionally(t);
              }
            },
            "bind-customizer");
    bindThread.setDaemon(true);
    bindThread.start();

    var earlierUnbindDone = new CompletableFuture<Void>();
    Thread earlierUnbindThread =
        new Thread(
            () -> {
              try {
                transport.unbind();
                earlierUnbindDone.complete(null);
              } catch (Throwable t) {
                earlierUnbindDone.completeExceptionally(t);
              }
            },
            "earlier-shutdown-owner");
    earlierUnbindThread.setDaemon(true);

    try {
      assertTrue(enteredCustomizer.await(3, TimeUnit.SECONDS));
      earlierUnbindThread.start();
      assertThrows(TimeoutException.class, () -> earlierUnbindDone.get(150, TimeUnit.MILLISECONDS));

      proceedCustomizer.countDown();

      assertTrue(
          customizerReturned.await(2, TimeUnit.SECONDS),
          "customizer unbindAsync() must not deadlock with an earlier shutdown waiting on the"
              + " bind");
      earlierUnbindDone.get(2, TimeUnit.SECONDS);
      nestedShutdownFuture.get().get(2, TimeUnit.SECONDS);
      assertThrows(CancellationException.class, () -> bindResult.get(2, TimeUnit.SECONDS));
    } finally {
      proceedCustomizer.countDown();
      bindThread.join(3_000);
      earlierUnbindThread.join(3_000);
    }
  }

  // A3 (probes-2): A cancelled listener close promise must be treated as a close failure that
  // still waits for every other participant (such as a held accepted child close) to settle before
  // off-loop unbind() throws, while retaining the listener for retry.
  @Test
  void cancelledListenerCloseStillWaitsForHeldChildCloseBeforeThrowing() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var cancelFirstListenerClose = new AtomicBoolean(true);
    var listenerChannel = new AtomicReference<Channel>();
    var childChannel = new CompletableFuture<Channel>();
    var releaseHeldChildClose = new CompletableFuture<Runnable>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelDuplexHandler() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannel.set(ctx.channel());
                          }

                          @Override
                          public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                            if (cancelFirstListenerClose.compareAndSet(true, false)) {
                              assertTrue(promise.cancel(false));
                            } else {
                              ctx.close(promise);
                            }
                          }
                        }))
            .setChannelPipelineCustomizer(
                pipeline -> {
                  pipeline.addFirst(
                      new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                          if (releaseHeldChildClose.isDone()) {
                            ctx.close(promise);
                          } else {
                            releaseHeldChildClose.complete(
                                () -> ctx.executor().execute(() -> ctx.close(promise)));
                          }
                        }
                      });
                  childChannel.complete(pipeline.channel());
                })
            .build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    var unbindDone = new CompletableFuture<Void>();
    Thread unbindThread =
        new Thread(
            () -> {
              try {
                transport.unbind();
                unbindDone.complete(null);
              } catch (Throwable t) {
                unbindDone.completeExceptionally(t);
              }
            },
            "unbind-cancelled-close");
    unbindThread.setDaemon(true);

    try (var peer = new Socket()) {
      transport.bind(newServerApplicationContext(), bindAddress);
      peer.connect(bindAddress, 3_000);
      Channel child = childChannel.get(3, TimeUnit.SECONDS);

      unbindThread.start();
      Runnable releaseChild = releaseHeldChildClose.get(3, TimeUnit.SECONDS);

      assertThrows(
          TimeoutException.class,
          () -> unbindDone.get(200, TimeUnit.MILLISECONDS),
          "cancelled listener close must not let unbind() exit while child close is still held");
      assertTrue(child.isOpen());

      releaseChild.run();
      assertThrows(CancellationException.class, () -> unbindDone.get(3, TimeUnit.SECONDS));
      assertFalse(child.isOpen(), "child channel must be closed before unbind() returns");
      assertTrue(listenerChannel.get().isOpen(), "cancelled listener must remain owned for retry");

      // Retry unbind closes the retained listener cleanly.
      transport.unbind();
      assertFalse(listenerChannel.get().isOpen());
    } finally {
      cancelFirstListenerClose.set(false);
      Runnable release = releaseHeldChildClose.getNow(null);
      if (release != null) {
        release.run();
      }
      unbindThread.join(3_000);
      transport.unbind();
    }
  }

  // A4 (probes-2): Requesting shutdown from the EventLoopGroup's register(Channel) on the
  // channel's event loop via unbindAsync() must revoke permission to bind before the registered
  // channel acquires its address, closing it instead.
  @Test
  void unbindAsyncFromEventLoopDuringGroupRegisterRevokesBindPermissionBeforeBind()
      throws Exception {
    var transportRef = new AtomicReference<OpcTcpServerTransport>();
    var registeredChannel = new AtomicReference<Channel>();
    var shutdownFuture = new AtomicReference<CompletableFuture<Void>>();
    var bindInvoked = new AtomicBoolean(false);

    eventLoop =
        new NioEventLoopGroup(1) {
          @Override
          public ChannelFuture register(Channel channel) {
            registeredChannel.set(channel);
            ChannelFuture regFuture = super.register(channel).syncUninterruptibly();
            // Request unbindAsync() on the channel's event loop during registration before Netty
            // returns.
            shutdownFuture.set(
                channel
                    .eventLoop()
                    .submit(() -> transportRef.get().unbindAsync())
                    .syncUninterruptibly()
                    .getNow());
            return regFuture;
          }
        };

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelOutboundHandlerAdapter() {
                          @Override
                          public void bind(
                              ChannelHandlerContext ctx,
                              SocketAddress localAddress,
                              ChannelPromise promise) {
                            bindInvoked.set(true);
                            ctx.bind(localAddress, promise);
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    transportRef.set(transport);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try {
      assertThrows(
          CancellationException.class,
          () -> transport.bind(newServerApplicationContext(), bindAddress));

      shutdownFuture.get().get(3, TimeUnit.SECONDS);
      assertFalse(
          bindInvoked.get(),
          "registered channel must not attempt to bind after shutdown was requested during"
              + " registration");
      assertTrue(registeredChannel.get() != null && !registeredChannel.get().isOpen());
    } finally {
      transport.unbind();
    }
  }

  // A4: Calling unbindAsync() directly on the bind thread from EventLoopGroup.register(Channel)
  // revokes permission to bind before the channel acquires its address and completes the returned
  // future once the channel closes.
  @Test
  void unbindAsyncFromGroupRegisterRevokesBindPermissionAndSettlesAfterClose() throws Exception {
    var transportRef = new AtomicReference<OpcTcpServerTransport>();
    var registeredChannel = new AtomicReference<Channel>();
    var shutdownFuture = new AtomicReference<CompletableFuture<Void>>();
    var bindInvoked = new AtomicBoolean(false);

    eventLoop =
        new NioEventLoopGroup(1) {
          @Override
          public ChannelFuture register(Channel channel) {
            registeredChannel.set(channel);
            ChannelFuture regFuture = super.register(channel).syncUninterruptibly();
            shutdownFuture.set(transportRef.get().unbindAsync());
            return regFuture;
          }
        };

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelOutboundHandlerAdapter() {
                          @Override
                          public void bind(
                              ChannelHandlerContext ctx,
                              SocketAddress localAddress,
                              ChannelPromise promise) {
                            bindInvoked.set(true);
                            ctx.bind(localAddress, promise);
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    transportRef.set(transport);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    try {
      assertThrows(
          CancellationException.class,
          () -> transport.bind(newServerApplicationContext(), bindAddress));

      shutdownFuture.get().get(3, TimeUnit.SECONDS);
      assertFalse(bindInvoked.get(), "registered channel must not bind after unbindAsync()");
      assertTrue(registeredChannel.get() != null && !registeredChannel.get().isOpen());
    } finally {
      transport.unbind();
    }
  }

  // Overlapping unbindAsync() calls with nothing new to retire or retry observe the same retiring
  // generation through distinct caller-owned dependent futures.
  @Test
  void overlappingUnbindAsyncCallsObserveSameGenerationThroughIndependentFutures()
      throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var gate = new CloseGate();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(b -> b.handler(gate))
            .build();

    var transport = new OpcTcpServerTransport(config);
    transport.bind(
        newServerApplicationContext(), new InetSocketAddress("127.0.0.1", allocatePort()));

    try {
      CompletableFuture<Void> first = transport.unbindAsync();
      gate.awaitHeldClose();

      CompletableFuture<Void> second = transport.unbindAsync();
      assertNotSame(
          first, second, "each unbindAsync() caller must receive its own dependent future");
      assertFalse(first.isDone());
      assertFalse(second.isDone());

      gate.releaseClose();
      first.get(3, TimeUnit.SECONDS);
      second.get(3, TimeUnit.SECONDS);
    } finally {
      gate.releaseClose();
      transport.unbind();
    }
  }

  // A3: One caller timing out or completing its own unbindAsync() future must not release another
  // unbindAsync() caller or an independent unbind() while the underlying Netty listener close is
  // still pending.
  @Test
  void callerTimeoutOnUnbindAsyncDoesNotReleaseOtherCallersOrIndependentUnbind() throws Exception {
    eventLoop = new NioEventLoopGroup(1);
    var gate = new CloseGate();
    var listenerChannel = new AtomicReference<Channel>();

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder()
            .setEventLoop(eventLoop)
            .setBootstrapCustomizer(
                b ->
                    b.handler(
                        new ChannelInboundHandlerAdapter() {
                          @Override
                          public void handlerAdded(ChannelHandlerContext ctx) {
                            listenerChannel.set(ctx.channel());
                            ctx.pipeline().addLast(gate);
                          }
                        }))
            .build();

    var transport = new OpcTcpServerTransport(config);
    transport.bind(
        newServerApplicationContext(), new InetSocketAddress("127.0.0.1", allocatePort()));

    var independentUnbindDone = new CompletableFuture<Void>();
    Thread independentThread =
        new Thread(
            () -> {
              try {
                transport.unbind();
                independentUnbindDone.complete(null);
              } catch (Throwable t) {
                independentUnbindDone.completeExceptionally(t);
              }
            },
            "independent-unbind-waiter");
    independentThread.setDaemon(true);

    try {
      CompletableFuture<Void> first = transport.unbindAsync();
      gate.awaitHeldClose();

      CompletableFuture<Void> second = transport.unbindAsync();
      independentThread.start();

      // Caller 1 applies completeOnTimeout to its own future.
      first.completeOnTimeout(null, 20, TimeUnit.MILLISECONDS).get(2, TimeUnit.SECONDS);
      assertTrue(first.isDone());

      // Caller 2 and the independent blocking unbind() must still wait on the real Netty close.
      assertThrows(
          TimeoutException.class,
          () -> second.get(150, TimeUnit.MILLISECONDS),
          "another unbindAsync() caller must not be released by a sibling caller's timeout");
      assertThrows(
          TimeoutException.class,
          () -> independentUnbindDone.get(150, TimeUnit.MILLISECONDS),
          "independent unbind() must not be released by a sibling caller's completeOnTimeout");
      assertTrue(listenerChannel.get().isOpen());

      gate.releaseClose();
      second.get(3, TimeUnit.SECONDS);
      independentUnbindDone.get(3, TimeUnit.SECONDS);
      assertFalse(listenerChannel.get().isOpen());
    } finally {
      gate.releaseClose();
      independentThread.join(3_000);
      transport.unbind();
    }
  }

  // When Netty rejects registration on an incompatible EventLoopGroup and force-closes the
  // unregistered server channel, bind() must surface the registration failure cleanly without
  // leaving a stuck retiring entry behind for later unbind() calls.
  @Test
  void bindOnIncompatibleEventLoopGroupFailsCleanlyWithoutLeavingRetiringListener()
      throws Exception {
    eventLoop = new DefaultEventLoopGroup(1);

    OpcTcpServerTransportConfig config =
        OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build();

    var transport = new OpcTcpServerTransport(config);
    var bindAddress = new InetSocketAddress("127.0.0.1", allocatePort());

    IllegalStateException bindFailure =
        assertThrows(
            IllegalStateException.class,
            () -> transport.bind(newServerApplicationContext(), bindAddress));
    for (Throwable suppressed : bindFailure.getSuppressed()) {
      assertFalse(
          suppressed instanceof IllegalStateException,
          "cleanup of an already force-closed unregistered channel must not attach a bogus close"
              + " failure: "
              + suppressed);
    }

    // Subsequent unbind() completes cleanly rather than retrying a dead unregistered channel.
    transport.unbind();
  }

  // unbind() guarantees Netty channel-close completion, not OS-level fd release after NIO selector
  // deregistration. Retry transient BindException briefly so same-address rebind assertions test
  // transport cleanup rather than NIO selector flush timing.
  private static void bindWithTransientRetry(
      OpcTcpServerTransport transport,
      ServerApplicationContext applicationContext,
      InetSocketAddress bindAddress)
      throws Exception {

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (true) {
      try {
        transport.bind(applicationContext, bindAddress);
        return;
      } catch (BindException e) {
        if (System.nanoTime() - deadline >= 0) {
          throw e;
        }
        Thread.sleep(10);
      }
    }
  }

  private static boolean probeTransportLockFree(OpcTcpServerTransport transport) {
    var parameters =
        OpcTcpServerReverseConnectParameters.fromAddress(
            newServerApplicationContext(),
            new InetSocketAddress("127.0.0.1", 4840),
            ENDPOINT_URL,
            SERVER_URI,
            1_000,
            event -> {});

    return runProbeOnDedicatedThread(
        () -> {
          synchronized (transport) {
            try {
              transport.connectReverse(parameters);
              return false;
            } catch (IllegalStateException expected) {
              return true;
            }
          }
        });
  }

  private static boolean runProbeOnDedicatedThread(BooleanSupplier probe) {
    var ready = new CountDownLatch(1);
    var start = new CountDownLatch(1);
    var result = new CompletableFuture<Boolean>();
    Thread worker =
        new Thread(
            () -> {
              ready.countDown();
              try {
                if (!start.await(1, TimeUnit.SECONDS)) {
                  result.complete(false);
                  return;
                }
                result.complete(probe.getAsBoolean());
              } catch (Throwable t) {
                result.complete(false);
              }
            },
            "transport-lock-probe");
    worker.setDaemon(true);
    worker.start();

    try {
      if (!ready.await(1, TimeUnit.SECONDS)) {
        return false;
      }
      start.countDown();
      return result.get(1, TimeUnit.SECONDS);
    } catch (Exception e) {
      return false;
    } finally {
      worker.interrupt();
    }
  }

  /**
   * Holds a listener's bind without blocking the event loop, and records whether the transport lock
   * was free while the listener closed.
   */
  private static final class BindGate extends ChannelOutboundHandlerAdapter {

    final CompletableFuture<Boolean> lockFreeDuringClose = new CompletableFuture<>();

    volatile @Nullable OpcTcpServerTransport transport;

    private final CompletableFuture<Void> heldBind = new CompletableFuture<>();
    private final AtomicReference<@Nullable Runnable> proceedBind = new AtomicReference<>();
    private volatile @Nullable ChannelPromise bindPromise;

    @Override
    public void bind(
        ChannelHandlerContext ctx, SocketAddress localAddress, ChannelPromise promise) {
      bindPromise = promise;
      proceedBind.set(() -> ctx.executor().execute(() -> ctx.bind(localAddress, promise)));
      heldBind.complete(null);
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
      OpcTcpServerTransport target = transport;
      lockFreeDuringClose.complete(target != null && probeTransportLockFree(target));
      ctx.close(promise);
    }

    void awaitHeldBind() throws Exception {
      heldBind.get(5, TimeUnit.SECONDS);
    }

    @Nullable ChannelPromise releaseBind() {
      Runnable next = proceedBind.getAndSet(null);
      if (next != null) {
        next.run();
      }
      return bindPromise;
    }
  }

  /** Holds a listener's close on the event loop until released by the test. */
  private static final class CloseGate extends ChannelOutboundHandlerAdapter {

    private final CompletableFuture<Void> heldClose = new CompletableFuture<>();
    private final AtomicReference<@Nullable Runnable> proceedClose = new AtomicReference<>();

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
      proceedClose.set(() -> ctx.executor().execute(() -> ctx.close(promise)));
      heldClose.complete(null);
    }

    void awaitHeldClose() throws Exception {
      heldClose.get(5, TimeUnit.SECONDS);
    }

    void releaseClose() {
      Runnable next = proceedClose.getAndSet(null);
      if (next != null) {
        next.run();
      }
    }
  }

  private static ServerApplicationContext newServerApplicationContext() {
    return new ServerApplicationContext() {

      @Override
      public List<EndpointDescription> getEndpointDescriptions() {
        return List.of();
      }

      @Override
      public CertificateManager getCertificateManager() {
        throw new UnsupportedOperationException();
      }

      @Override
      public EncodingContext getEncodingContext() {
        throw new UnsupportedOperationException();
      }

      @Override
      public Long getNextSecureChannelId() {
        throw new UnsupportedOperationException();
      }

      @Override
      public Long getNextSecureChannelTokenId() {
        throw new UnsupportedOperationException();
      }

      @Override
      public CompletableFuture<UaResponseMessageType> handleServiceRequest(
          ServiceRequestContext context, UaRequestMessageType requestMessage) {

        throw new UnsupportedOperationException();
      }
    };
  }
}
