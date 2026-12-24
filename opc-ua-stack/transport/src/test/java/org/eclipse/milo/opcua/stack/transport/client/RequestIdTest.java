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
import static org.junit.jupiter.api.Assertions.assertSame;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.eclipse.milo.opcua.stack.core.channel.headers.SequenceHeader;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascRequest;
import org.junit.jupiter.api.Test;

class RequestIdTest {

  // Part 6 6.7.2.4: RequestId is a UInt32 and the Server echoes back only those 32 bits. The
  // transport kept counting past UInt32.MaxValue, so from then on no response matched its request
  // and every request timed out.
  @Test
  void requestAfterUInt32MaxValueStillGetsItsResponse() throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    var channel = new EmbeddedChannel();
    var transport =
        new Transport(
            OpcTcpClientTransportConfig.newBuilder().setExecutor(executor).build(), channel);

    try {
      transport.requestId.set(UInteger.MAX_VALUE);

      CompletableFuture<UaResponseMessageType> last = transport.sendRequestMessage(readRequest());
      CompletableFuture<UaResponseMessageType> next = transport.sendRequestMessage(readRequest());

      var response = new ReadResponse(null, null, null);
      transport.handleResponse(echoedRequestId(channel.readOutbound()), response);
      transport.handleResponse(echoedRequestId(channel.readOutbound()), response);

      assertSame(response, last.get(5, SECONDS));
      assertSame(response, next.get(5, SECONDS));
    } finally {
      channel.finishAndReleaseAll();
      executor.shutdownNow();
    }
  }

  /** The RequestId as the Server reads it from the request's SequenceHeader and echoes it back. */
  private static long echoedRequestId(UascRequest request) {
    ByteBuf buffer = Unpooled.buffer();
    try {
      SequenceHeader.encode(new SequenceHeader(1L, request.getRequestId()), buffer);
      return SequenceHeader.decode(buffer).getRequestId();
    } finally {
      buffer.release();
    }
  }

  private static ReadRequest readRequest() {
    var header =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(0), null);

    return new ReadRequest(header, 0.0, null, null);
  }

  private static final class Transport extends AbstractUascClientTransport {
    private final Channel channel;

    Transport(OpcClientTransportConfig config, Channel channel) {
      super(config);
      this.channel = channel;
    }

    @Override
    protected CompletableFuture<Channel> getChannel() {
      return CompletableFuture.completedFuture(channel);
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
