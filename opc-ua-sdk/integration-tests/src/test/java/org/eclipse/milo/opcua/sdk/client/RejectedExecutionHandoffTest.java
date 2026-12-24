/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.EventLoop;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * When the application's executor rejects work, Milo hands it to a fallback thread of its own. It
 * never runs the work on the thread that submitted it, which is usually a Netty event loop, and
 * never loses it.
 *
 * <p>Each case gives a client a bounded {@link ThreadPoolExecutor} with the JDK's default {@link
 * ThreadPoolExecutor.AbortPolicy}, connects, then occupies every worker and fills the queue so the
 * next {@code execute} throws {@link RejectedExecutionException}.
 */
class RejectedExecutionHandoffTest {

  private static final String FALLBACK_THREAD = "milo-rejected-execution-fallback";

  // Clients in one JVM share Milo's event loop threads by default. A request completion the
  // executor rejected used to run on the event loop, so client A's slow continuation stalled
  // client B, whose executor was idle.
  @Test
  void blockedContinuationDoesNotStallAnotherClient() throws Exception {
    EventLoop sharedLoop = Stack.sharedEventLoop().next();

    try (var pool = new BoundedPool("app-pool", 2);
        var server = ServerFixture.start();
        var a = ClientFixture.start(server, pool, sharedLoop);
        var b = ClientFixture.start(server, null, sharedLoop)) {

      pool.saturate();

      var started = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var thread = new CompletableFuture<String>();

      holdUntilAttached(
          sharedLoop,
          () ->
              readCurrentTime(a.client)
                  .whenComplete(
                      (values, ex) -> {
                        thread.complete(Thread.currentThread().getName());
                        started.countDown();
                        BoundedPool.awaitQuietly(release);
                      }));

      try {
        assertTrue(started.await(10, TimeUnit.SECONDS), "client A's continuation did not run");

        readCurrentTime(b.client).get(2, TimeUnit.SECONDS);
      } finally {
        release.countDown();
      }

      assertOnFallbackThread(thread.get());
    }
  }

  // A continuation that makes a blocking call on its own client works on the application's
  // executor, and must still work where the executor rejected it. On an event loop it waited for
  // a response only that event loop could read, until the request timeout.
  @Test
  void blockingCallInContinuationFinishes() throws Exception {
    EventLoop loop = Stack.sharedEventLoop().next();

    try (var pool = new BoundedPool("app-pool", 2);
        var server = ServerFixture.start();
        var fixture = ClientFixture.start(server, pool, loop)) {

      pool.saturate();

      var thread = new CompletableFuture<String>();
      holdUntilAttached(
          loop,
          () ->
              readCurrentTime(fixture.client)
                  .whenComplete(
                      (values, ex) -> {
                        try {
                          fixture.client.readValues(
                              0.0,
                              TimestampsToReturn.Both,
                              List.of(NodeIds.Server_ServerStatus_CurrentTime));

                          thread.complete(Thread.currentThread().getName());
                        } catch (Throwable t) {
                          thread.completeExceptionally(t);
                        }
                      }));

      assertOnFallbackThread(thread.get(10, TimeUnit.SECONDS));
    }
  }

  // The channel and Session state machines run on the application's executor. A step the
  // executor rejected used to stay queued until the next event, so a client whose executor was
  // full when its server went away never reported the Session inactive.
  @Test
  void sessionInactiveReportedWhileExecutorRejects() throws Exception {
    try (var pool = new BoundedPool("app-pool", 2);
        var fixture = ClientFixture.start(pool)) {

      var inactive = new CompletableFuture<String>();
      fixture.client.addSessionActivityListener(
          new SessionActivityListener() {
            @Override
            public void onSessionInactive(UaSession session) {
              inactive.complete(Thread.currentThread().getName());
            }
          });

      pool.saturate();
      fixture.server.close();

      assertOnFallbackThread(inactive.get(10, TimeUnit.SECONDS));
    }
  }

  // Closing a Session completes its futures on the application's executor. A completion the
  // executor rejected was lost, so a client whose executor was full could not finish closing its
  // Session, and disconnect waited out its close timeout.
  @Test
  void disconnectClosesSessionWhileExecutorRejects() throws Exception {
    long closeTimeoutMillis = OpcUaClient.disconnectCloseSessionTimeoutMillis;
    OpcUaClient.disconnectCloseSessionTimeoutMillis = 60_000L;

    try (var pool = new BoundedPool("app-pool", 2);
        var fixture = ClientFixture.start(pool)) {

      pool.saturate();

      fixture.client.disconnectAsync().get(10, TimeUnit.SECONDS);

      assertEquals(uint(0), fixture.server.server.getSessionManager().getCurrentSessionCount());
    } finally {
      OpcUaClient.disconnectCloseSessionTimeoutMillis = closeTimeoutMillis;
    }
  }

  // Each PublishResponse handled while the executor was full lost its pending-publish permit, so
  // a Subscription soon stopped sending Publish requests, and stayed stopped.
  @Test
  void subscriptionKeepsPublishingWhileExecutorRejects() throws Exception {
    try (var pool = new BoundedPool("app-pool", 2);
        var fixture = ClientFixture.start(pool)) {

      var subscription = new OpcUaSubscription(fixture.client, 50.0);
      subscription.create();

      var threads = new LinkedBlockingQueue<String>();
      OpcUaMonitoredItem item =
          OpcUaMonitoredItem.newDataItem(NodeIds.Server_ServerStatus_CurrentTime);
      item.setSamplingInterval(50.0);
      item.setDataValueListener((i, value) -> threads.add(Thread.currentThread().getName()));
      subscription.addMonitoredItem(item);
      subscription.synchronizeMonitoredItems();

      assertNotNull(threads.poll(10, TimeUnit.SECONDS), "no data change before saturation");

      pool.saturate();
      threads.clear();

      // One Subscription has two pending-publish permits; each data change takes a response.
      for (int i = 0; i < 5; i++) {
        String thread = threads.poll(10, TimeUnit.SECONDS);
        assertNotNull(thread, "publishing stopped after " + i + " data changes");
        assertOnFallbackThread(thread);
      }
    }
  }

  /**
   * Hold {@code loop} while {@code send} issues a request and attaches its continuation, so the
   * response cannot complete the request before then and run the continuation on this thread.
   */
  private static void holdUntilAttached(EventLoop loop, Runnable send) {
    var attached = new CountDownLatch(1);
    loop.execute(() -> BoundedPool.awaitQuietly(attached));
    try {
      send.run();
    } finally {
      attached.countDown();
    }
  }

  private static CompletableFuture<List<DataValue>> readCurrentTime(OpcUaClient client) {
    return client.readValuesAsync(
        0.0, TimestampsToReturn.Both, List.of(NodeIds.Server_ServerStatus_CurrentTime));
  }

  private static void assertOnFallbackThread(String thread) {
    assertTrue(thread.startsWith(FALLBACK_THREAD), "ran on " + thread);
  }

  /** A fixed pool with a bounded queue and the JDK's default abort policy. */
  private static final class BoundedPool implements AutoCloseable {

    final ThreadPoolExecutor executor;

    private final int threads;
    private final List<CountDownLatch> releases = new ArrayList<>();

    BoundedPool(String name, int threads) {
      this.threads = threads;

      var counter = new AtomicInteger();
      executor =
          new ThreadPoolExecutor(
              threads,
              threads,
              0L,
              TimeUnit.MILLISECONDS,
              new ArrayBlockingQueue<>(64),
              r -> {
                var thread = new Thread(r, name + "-" + counter.incrementAndGet());
                thread.setDaemon(true);
                return thread;
              });
    }

    /** Occupy every worker and fill the queue, so the next {@code execute} is rejected. */
    void saturate() throws InterruptedException {
      var release = new CountDownLatch(1);
      releases.add(release);

      var busy = new CountDownLatch(threads);
      for (int i = 0; i < threads; i++) {
        executor.execute(
            () -> {
              busy.countDown();
              awaitQuietly(release);
            });
      }
      assertTrue(busy.await(10, TimeUnit.SECONDS), "pool workers did not start");

      while (true) {
        try {
          executor.execute(() -> awaitQuietly(release));
        } catch (RejectedExecutionException e) {
          return;
        }
      }
    }

    /** Let every blocked filler task finish. */
    void release() {
      releases.forEach(CountDownLatch::countDown);
    }

    @Override
    public void close() {
      release();
      executor.shutdown();
    }

    static void awaitQuietly(CountDownLatch latch) {
      try {
        latch.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static final class ServerFixture implements AutoCloseable {

    final OpcUaServer server;

    private boolean closed = false;

    private ServerFixture(OpcUaServer server) {
      this.server = server;
    }

    static ServerFixture start() throws Exception {
      OpcUaServer server = TestServer.create().getServer();
      server.startup().get(10, TimeUnit.SECONDS);
      return new ServerFixture(server);
    }

    @Override
    public void close() throws Exception {
      if (!closed) {
        closed = true;
        server.shutdown().get(10, TimeUnit.SECONDS);
      }
    }
  }

  private static final class ClientFixture implements AutoCloseable {

    final OpcUaClient client;
    final ServerFixture server;

    private final @Nullable BoundedPool pool;
    private final boolean ownsServer;

    private ClientFixture(
        OpcUaClient client, ServerFixture server, @Nullable BoundedPool pool, boolean ownsServer) {

      this.client = client;
      this.server = server;
      this.pool = pool;
      this.ownsServer = ownsServer;
    }

    /** Start a client with its own server. */
    static ClientFixture start(BoundedPool pool) throws Exception {
      ServerFixture server = ServerFixture.start();
      try {
        return new ClientFixture(connect(server.server, pool, null), server, pool, true);
      } catch (Exception e) {
        server.close();
        throw e;
      }
    }

    /** Start a client of {@code server} on {@code loop}. */
    static ClientFixture start(ServerFixture server, @Nullable BoundedPool pool, EventLoop loop)
        throws Exception {

      return new ClientFixture(connect(server.server, pool, loop), server, pool, false);
    }

    private static OpcUaClient connect(
        OpcUaServer server, @Nullable BoundedPool pool, @Nullable EventLoop loop) throws Exception {

      OpcUaClient client =
          TestClient.create(
              server,
              transport -> {
                if (pool != null) {
                  transport.setExecutor(pool.executor);
                }
                if (loop != null) {
                  transport.setEventLoop(loop);
                }
              },
              config -> {});

      client.connectAsync().get(10, TimeUnit.SECONDS);
      return client;
    }

    @Override
    public void close() throws Exception {
      if (pool != null) {
        pool.release();
      }
      try {
        client.disconnectAsync().get(10, TimeUnit.SECONDS);
      } finally {
        if (ownsServer) {
          server.close();
        }
      }
    }
  }
}
