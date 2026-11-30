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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.junit.jupiter.api.Test;

class ChannelBoundTransportTest {

  // A Session's requests are accepted only on the Session's SecureChannel (Part 4 §5.7.2.1), and
  // sendRequestMessageOn is how they stay there. Once that channel is gone, the request must fail
  // at once with Bad_ServerNotConnected, which tells the caller it was never sent. It must not wait
  // for the transport's next channel or go out on it, where the Server would reject it, or apply it
  // after the caller has given up.
  @Test
  void sendOnInactiveChannelFailsAtOnceAndNeverUsesTheNextChannel() throws Exception {
    var lost = new EmbeddedChannel();
    lost.close();

    var next = new EmbeddedChannel();
    var transport = new Transport(next);

    try {
      CompletableFuture<UaResponseMessageType> response =
          transport.sendRequestMessageOn(lost, readRequest());

      // Well within the request's 60 s timeout hint, so a parked request would not fail here.
      ExecutionException e =
          assertThrows(ExecutionException.class, () -> response.get(1, TimeUnit.SECONDS));

      UaException failure = assertInstanceOf(UaException.class, e.getCause());
      assertEquals(StatusCodes.Bad_ServerNotConnected, failure.getStatusCode().value());
      assertNull(next.readOutbound(), "the request must not go out on the transport's channel");
    } finally {
      lost.finishAndReleaseAll();
      next.finishAndReleaseAll();
    }
  }

  private static ReadRequest readRequest() {
    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(60_000), null);

    return new ReadRequest(header, 0.0, TimestampsToReturn.Neither, null);
  }

  /** A transport whose channel, active and ready, is always {@code channel}. */
  private static final class Transport extends AbstractUascClientTransport {

    private final Channel channel;

    Transport(Channel channel) {
      super(OpcTcpClientTransportConfig.newBuilder().build());

      this.channel = channel;
    }

    @Override
    protected CompletableFuture<Channel> getChannel() {
      return CompletableFuture.completedFuture(channel);
    }

    @Override
    protected Channel getChannelOrNull() {
      return channel;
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
