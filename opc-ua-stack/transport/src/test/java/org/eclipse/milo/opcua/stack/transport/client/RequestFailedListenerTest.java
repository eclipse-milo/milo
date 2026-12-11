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
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascMessageListener;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascRequest;
import org.junit.jupiter.api.Test;

/** What the transport reports to {@link UascMessageListener#onRequestFailed}. */
class RequestFailedListenerTest {

  // The message handler has already reported a ServiceFault, or a response with a Bad
  // ServiceResult, to onResponseRead. The UaServiceFaultException the transport fails the request
  // with must not report the same response again as a failure.
  @Test
  void requestAnsweredWithServiceFaultIsNotReportedFailed() throws Exception {
    try (var fixture = new Fixture()) {
      Transport transport = fixture.newTransport();
      fixture.channelReady.complete(fixture.channel);

      CompletableFuture<UaResponseMessageType> faulted = transport.sendRequestMessage(read(0));
      CompletableFuture<UaResponseMessageType> undecodable = transport.sendRequestMessage(read(0));
      fixture.drainEventLoop();

      long faultedId = fixture.written.get(0).getRequestId();
      long undecodableId = fixture.written.get(1).getRequestId();

      transport.handleReceiveFailure(faultedId, new UaServiceFaultException(serviceFault()));
      transport.handleReceiveFailure(
          undecodableId, new UaException(StatusCodes.Bad_DecodingError, "undecodable"));

      awaitFailure(faulted);
      awaitFailure(undecodable);

      assertEquals(
          List.of(undecodableId),
          fixture.failed,
          "only the request without a response read is reported failed");
    }
  }

  // A request its caller withdraws before it is written is never sent and has no one waiting on
  // it. It is not reported, even when its timeout fails it before the transport gets to drop it.
  @Test
  void withdrawnRequestThatTimesOutIsNotReportedFailed() throws Exception {
    try (var fixture = new Fixture()) {
      Transport transport = fixture.newTransport();

      // The withdrawn request times out first, and the executor runs one task at a time, so its
      // failure has run by the time the kept request's future fails.
      CompletableFuture<UaResponseMessageType> withdrawn = transport.sendRequestMessage(read(50));
      CompletableFuture<UaResponseMessageType> kept = transport.sendRequestMessage(read(500));
      withdrawn.cancel(false);

      awaitFailure(kept);

      assertEquals(List.of(2L), fixture.failed, "only the request still wanted is reported");
    }
  }

  private static void awaitFailure(CompletableFuture<UaResponseMessageType> future) {
    assertThrows(ExecutionException.class, () -> future.get(5, SECONDS));
  }

  private static ReadRequest read(long timeoutHint) {
    return new ReadRequest(
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(timeoutHint), null),
        0.0,
        null,
        null);
  }

  private static ServiceFault serviceFault() {
    return new ServiceFault(
        new ResponseHeader(
            DateTime.now(),
            uint(0),
            new StatusCode(StatusCodes.Bad_ServiceUnsupported),
            null,
            null,
            null));
  }

  /**
   * A channel on a real event loop that records the requests written to it, a transport config with
   * a single-threaded executor and a message listener that records the RequestIds of failed
   * requests, and the future a transport waits on for that channel.
   */
  private static final class Fixture implements AutoCloseable {

    final List<Long> failed = new CopyOnWriteArrayList<>();
    final List<UascRequest> written = new CopyOnWriteArrayList<>();
    final CompletableFuture<Channel> channelReady = new CompletableFuture<>();
    final ExecutorService executor = Executors.newSingleThreadExecutor();

    final OpcClientTransportConfig config =
        OpcTcpClientTransportConfig.newBuilder()
            .setExecutor(executor)
            .setMessageListener(
                new UascMessageListener() {
                  @Override
                  public void onRequestFailed(
                      long requestId, UaRequestMessageType request, Throwable failure) {
                    failed.add(requestId);
                  }
                })
            .build();

    final DefaultEventLoopGroup eventLoopGroup = new DefaultEventLoopGroup(1);
    final Channel channel = new LocalChannel();

    Fixture() throws InterruptedException {
      channel
          .pipeline()
          .addLast(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                  written.add((UascRequest) msg);
                  promise.setSuccess();
                }
              });

      eventLoopGroup.register(channel).sync();
    }

    Transport newTransport() {
      return new Transport(config, channelReady);
    }

    /** Wait until the channel's event loop has run every task queued so far. */
    void drainEventLoop() throws Exception {
      channel.eventLoop().submit(() -> {}).get(5, SECONDS);
    }

    @Override
    public void close() throws Exception {
      channel.close().sync();
      eventLoopGroup.shutdownGracefully(0, 5, SECONDS).sync();
      executor.shutdownNow();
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
