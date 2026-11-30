/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascRequest;
import org.junit.jupiter.api.Test;

/**
 * A caller that completes or cancels a request's response future before the transport writes the
 * request keeps it off the wire. The Session state machine relies on this to withdraw the requests
 * of attempts it abandons.
 */
class RequestWithdrawalTest {

  // #2328: an identity change sent just after the channel dropped parks for the next channel. Once
  // the Session state machine has aborted the change, the request must not go out on that channel.
  @Test
  void parkedRequestCancelledBeforeTheChannelArrivesIsNotWritten() throws Exception {
    try (var fixture = new Fixture()) {
      Transport transport = fixture.newTransport();

      ReadRequest withdrawnRequest = readRequest(1);
      ReadRequest keptRequest = readRequest(2);
      CompletableFuture<UaResponseMessageType> withdrawn =
          transport.sendRequestMessage(withdrawnRequest);
      transport.sendRequestMessage(keptRequest);

      withdrawn.cancel(false);
      fixture.channelReady.complete(fixture.channel);
      fixture.drainEventLoop();

      assertEquals(List.of(keptRequest), fixture.written);
    }
  }

  // The transport checks the caller's future in the event-loop task that writes the request, not
  // when it queues that task, so a cancel that lands while the write waits behind other event-loop
  // work still withdraws the request.
  @Test
  void requestCancelledWhileItsWriteIsQueuedOnTheEventLoopIsNotWritten() throws Exception {
    try (var fixture = new Fixture()) {
      Transport transport = fixture.newTransport();
      fixture.channelReady.complete(fixture.channel);

      ReadRequest withdrawnRequest = readRequest(1);
      ReadRequest keptRequest = readRequest(2);

      CountDownLatch eventLoopHeld = fixture.holdEventLoop();
      CompletableFuture<UaResponseMessageType> withdrawn =
          transport.sendRequestMessage(withdrawnRequest);
      transport.sendRequestMessage(keptRequest);

      withdrawn.cancel(false);
      eventLoopHeld.countDown();
      fixture.drainEventLoop();

      assertEquals(List.of(keptRequest), fixture.written);
    }
  }

  // #2328: the caller's future reaches the write as a parameter, so a subclass that hands the send
  // to another thread before calling super still sees the caller give up. Carrying it in a
  // ThreadLocal instead loses it on that hop.
  @Test
  void supplierSendCancelledWhileAnOverrideDefersItIsNotWritten() throws Exception {
    ExecutorService hop = Executors.newSingleThreadExecutor();

    try (var fixture = new Fixture()) {
      var deferred = new CountDownLatch(1);
      var proceed = new CountDownLatch(1);
      var sentToSuper = new CountDownLatch(2);

      Transport transport =
          new Transport(fixture.config, fixture.channelReady) {
            @Override
            protected void sendRequestMessage(
                UaRequestMessageType requestMessage,
                Channel channel,
                CompletableFuture<UaResponseMessageType> result) {

              hop.execute(
                  () -> {
                    deferred.countDown();
                    await(proceed);

                    super.sendRequestMessage(requestMessage, channel, result);
                    sentToSuper.countDown();
                  });
            }
          };

      fixture.channelReady.complete(fixture.channel);

      ReadRequest withdrawnRequest = readRequest(1);
      ReadRequest keptRequest = readRequest(2);

      CompletableFuture<UaResponseMessageType> withdrawn =
          transport.sendRequestMessage(() -> withdrawnRequest, 0);
      assertTrue(deferred.await(5, SECONDS), "the override should defer the send");

      withdrawn.cancel(false);
      proceed.countDown();
      transport.sendRequestMessage(() -> keptRequest, 0);

      assertTrue(sentToSuper.await(5, SECONDS), "both sends should reach super");
      fixture.drainEventLoop();

      assertEquals(List.of(keptRequest), fixture.written);
    } finally {
      hop.shutdownNow();
    }
  }

  private static ReadRequest readRequest(int requestHandle) {
    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(requestHandle), uint(0), null, uint(0), null);

    return new ReadRequest(header, 0.0, null, null);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, SECONDS)) {
        throw new AssertionError("timed out waiting for the test");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  /**
   * A channel on a real event loop that records the requests written to it, and the future a
   * transport waits on for that channel.
   */
  private static final class Fixture implements AutoCloseable {

    final OpcClientTransportConfig config = OpcTcpClientTransportConfig.newBuilder().build();
    final CompletableFuture<Channel> channelReady = new CompletableFuture<>();
    final List<UaRequestMessageType> written = new CopyOnWriteArrayList<>();

    final DefaultEventLoopGroup eventLoopGroup = new DefaultEventLoopGroup(1);
    final Channel channel = new LocalChannel();

    Fixture() throws InterruptedException {
      channel
          .pipeline()
          .addLast(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                  written.add(((UascRequest) msg).getRequestMessage());
                  promise.setSuccess();
                }
              });

      eventLoopGroup.register(channel).sync();
    }

    Transport newTransport() {
      return new Transport(config, channelReady);
    }

    /** Hold the channel's event loop until the returned latch counts down. */
    CountDownLatch holdEventLoop() {
      var release = new CountDownLatch(1);
      channel.eventLoop().execute(() -> await(release));
      return release;
    }

    /** Wait until the channel's event loop has run every task queued so far. */
    void drainEventLoop() throws Exception {
      channel.eventLoop().submit(() -> {}).get(5, SECONDS);
    }

    @Override
    public void close() throws Exception {
      channel.close().sync();
      eventLoopGroup.shutdownGracefully(0, 5, SECONDS).sync();
    }
  }

  private static class Transport extends AbstractUascClientTransport {

    private final CompletableFuture<Channel> channelReady;

    Transport(OpcClientTransportConfig config, CompletableFuture<Channel> channelReady) {
      super(config);
      this.channelReady = channelReady;
    }

    @Override
    protected CompletableFuture<Channel> getChannel() {
      return channelReady;
    }

    @Override
    public OpcClientTransportConfig getConfig() {
      return config;
    }

    @Override
    public CompletableFuture<Unit> connect(ClientApplicationContext context) {
      return CompletableFuture.completedFuture(Unit.VALUE);
    }

    @Override
    public CompletableFuture<Unit> disconnect() {
      return CompletableFuture.completedFuture(Unit.VALUE);
    }
  }
}
