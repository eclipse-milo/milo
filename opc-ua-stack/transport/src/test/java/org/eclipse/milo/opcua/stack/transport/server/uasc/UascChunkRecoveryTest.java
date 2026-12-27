/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.uasc;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ClosedChannelException;
import java.security.KeyPair;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.channel.ServerSecureChannel;
import org.eclipse.milo.opcua.stack.core.channel.headers.AsymmetricSecurityHeader;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.SecurityTokenRequestType;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.GetEndpointsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.core.util.BufferUtil;
import org.eclipse.milo.opcua.stack.core.util.DigestUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.transport.CoalescingFlushHandler;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Chunk failures must preserve the authenticated sequence stream for the next message. */
class UascChunkRecoveryTest {
  private static final EncodingContext ENCODING = DefaultEncodingContext.INSTANCE;
  private static final String ENDPOINT_URL = "opc.tcp://localhost:4840";
  private static final ChannelParameters PARAMETERS =
      new ChannelParameters(100_000, 8192, 8192, 20, 0, 8192, 8192, 1);
  private static final ChannelParameters ABORT_PARAMETERS =
      new ChannelParameters(100_000, 8192, 8192, 1, 0, 8192, 8192, 1);
  // A client MaxMessageSize too small for any response, an OpenSecureChannel response included.
  private static final ChannelParameters TINY_REMOTE_MESSAGE_PARAMETERS =
      new ChannelParameters(100_000, 8192, 8192, 20, 16, 8192, 8192, 0);
  // A 100-byte send buffer leaves an unsecured OpenSecureChannel response 21 bytes of body per
  // chunk, and the client accepts one chunk. A 79-byte one leaves no room for any body.
  private static final ChannelParameters ONE_REMOTE_CHUNK_PARAMETERS =
      new ChannelParameters(100_000, 8192, 100, 20, 0, 8192, 8192, 1);
  private static final ChannelParameters NO_BODY_ROOM_PARAMETERS =
      new ChannelParameters(100_000, 8192, 79, 20, 0, 8192, 8192, 1);

  // A client that stopped reading used to make the server encode and queue every response it asked
  // for, until direct memory ran out (#2503). Waiting responses must stay unencoded. The size of
  // the backlog must not close the connection, because a healthy client that asks for many large
  // values at once has a large one too. Only a socket that accepts nothing at all is stalled.
  @Test
  void stalledConnectionQueuesNoMoreResponsesAndClosesOnlyWithoutProgress() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    channel.pipeline().addFirst(new Socket());

    try {
      ByteBuf chunk = Unpooled.wrappedBuffer(new byte[1024 * 1024]);
      channel.writeAndFlush(chunk);
      long backlog = channel.bytesBeforeWritable();

      ChannelFuture response = channel.writeAndFlush(response(0));
      assertEquals(backlog, channel.bytesBeforeWritable(), "the response is not encoded yet");

      // One byte per interval is slow, not stalled. No whole chunk is ever written, so the number
      // of pending bytes doesn't change.
      ChannelOutboundBuffer outboundBuffer = channel.unsafe().outboundBuffer();
      outboundBuffer.addFlush();
      for (int i = 0; i < 3; i++) {
        outboundBuffer.progress(1);
        channel.advanceTimeBy(WriteStallTimeout.TIMEOUT_SECONDS, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertTrue(channel.isOpen(), "a slow client stays connected");
      }

      // Queuing more, such as an Error message, is not progress.
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[100]));
      channel.advanceTimeBy(WriteStallTimeout.TIMEOUT_SECONDS, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      assertFalse(channel.isOpen(), "a stalled client is disconnected");
      assertInstanceOf(ClosedChannelException.class, response.cause());
      assertEquals(0, chunk.refCnt(), "the timeout releases the chunk it was watching");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // While a client is slow, as much can be queued as is sent, which leaves the number of pending
  // bytes unchanged. That happens within one response too, because the timeout starts partway
  // through writing it. The chunk being written doesn't prove a stall either: Netty recycles its
  // buffers, so a later chunk can be the same object. The client must stay connected regardless.
  @Test
  void progressCountsEvenWhenTheQueueLooksTheSame() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    channel.pipeline().addFirst(new Socket());

    try {
      ChannelOutboundBuffer outboundBuffer = channel.unsafe().outboundBuffer();
      channel.write(recyclableChunk());
      outboundBuffer.addFlush();
      channel.write(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      long pendingBytes = outboundBuffer.totalPendingWriteBytes();

      // Send both, but not before queuing the same again.
      outboundBuffer.addFlush();
      outboundBuffer.remove();
      channel.write(BufferUtil.pooledBuffer(8192).writeZero(8192));
      channel.write(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      outboundBuffer.addFlush();
      outboundBuffer.remove();
      assertEquals(pendingBytes, outboundBuffer.totalPendingWriteBytes());

      channel.advanceTimeBy(WriteStallTimeout.TIMEOUT_SECONDS, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      assertTrue(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Netty only recycles some of its buffers, and none under paranoid leak detection. Find one that
  // comes straight back after its release.
  private static ByteBuf recyclableChunk() {
    ByteBuf previous = BufferUtil.pooledBuffer(8192);
    for (int i = 0; i < 1000; i++) {
      previous.release();
      ByteBuf next = BufferUtil.pooledBuffer(8192);
      if (next == previous) {
        return next.writeZero(8192);
      }
      previous = next;
    }
    previous.release();
    return abort("Netty recycled no buffer");
  }

  // The channel can be unwritable before the first SecurityToken is issued, for example because of
  // Netty's traffic shaping. Netty only reports changes, so nothing tells a handler added later.
  @Test
  void channelThatStartsUnwritableIsPausedAndTimedOut() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    var channel = new EmbeddedChannel(new Socket());

    try {
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      channel.unsafe().outboundBuffer().addFlush();
      channel
          .pipeline()
          .addLast(
              fixture.symmetricHandler(
                  new ChunkEncoder(PARAMETERS),
                  new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT),
                  PARAMETERS));
      assertFalse(channel.config().isAutoRead());

      channel.advanceTimeBy(WriteStallTimeout.TIMEOUT_SECONDS, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      assertFalse(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // After an error the channel closes once the Error message is written, but a stalled client never
  // lets that happen. The timeout has to keep running, or the connection keeps its queued data.
  @Test
  void stalledConnectionIsTimedOutEvenAfterAnError() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    channel.pipeline().addFirst(new Socket());
    channel
        .pipeline()
        .addLast(
            new ChannelInboundHandlerAdapter() {
              @Override
              public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {}
            });

    try {
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      channel.unsafe().outboundBuffer().addFlush();
      channel.pipeline().fireExceptionCaught(new Exception("test"));
      assertTrue(channel.isOpen());

      // The timeout started before anything was flushed, so the first interval saw progress.
      for (int i = 0; i < 2; i++) {
        channel.advanceTimeBy(WriteStallTimeout.TIMEOUT_SECONDS, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
      }
      assertFalse(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Netty never makes a channel with a low watermark of 0 writable again, so holding responses
  // until it does would hang the connection for good. Such a channel gets no backpressure at all.
  @Test
  void lowWatermarkOfZeroTurnsBackpressureOff() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(0, 8192));
    channel
        .pipeline()
        .addLast(
            fixture.symmetricHandler(
                new ChunkEncoder(PARAMETERS),
                new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT),
                PARAMETERS));

    try {
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[10_000]));
      channel.releaseOutbound();
      assertFalse(channel.isWritable(), "everything is sent, but the channel stays unwritable");

      assertTrue(channel.writeAndFlush(response(0)).isSuccess(), "the next response is sent");
      assertTrue(channel.config().isAutoRead(), "requests are still read");

      channel.advanceTimeBy(2 * WriteStallTimeout.TIMEOUT_SECONDS, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      assertTrue(channel.isOpen(), "a drained connection is not stalled");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Netty discards a write whose promise was cancelled. If the response were encoded first, its
  // sequence number would be used but never sent, and the client would reject everything after it.
  @Test
  void cancelledResponseLeavesNoGapInTheSequenceNumbers() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    var socket = new Socket();
    channel.pipeline().addFirst(socket);

    try {
      channel.write(response(0));
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      ChannelFuture cancelled = channel.writeAndFlush(response(0));
      channel.writeAndFlush(response(0));
      assertTrue(cancelled.cancel(false));

      socket.accepting = true;
      channel.flush();

      ByteBuf first = channel.readOutbound();
      ByteBuf filler = channel.readOutbound();
      ByteBuf second = channel.readOutbound();
      assertEquals(first.getIntLE(16) + 1, second.getIntLE(16));
      first.release();
      filler.release();
      second.release();
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Another handler can make the channel unwritable without anything waiting for the socket. One is
  // Netty's ChannelTrafficShapingHandler, for as long as it holds data back to limit the rate. That
  // is no reason to disconnect the client.
  @Test
  void unwritableChannelWithNothingToSendIsNotStalled() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));

    try {
      channel.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
      channel.runPendingTasks();

      channel.advanceTimeBy(2 * WriteStallTimeout.TIMEOUT_SECONDS, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      assertTrue(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Netty fails the promise of a write that throws, but a held response is sent long after its
  // write returned. If sending it throws, its promise must still fail, or its sender waits forever.
  @Test
  void heldResponseThatCannotBeSentFailsItsPromise() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    var socket = new Socket();
    channel.pipeline().addFirst(socket);

    try {
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      // Without a ResponseHeader, neither the response nor a ServiceFault in its place can be made.
      ChannelFuture malformed =
          channel.writeAndFlush(new UascServiceResponse(new ServiceFault(null), 1));

      socket.accepting = true;
      channel.flush();

      assertInstanceOf(NullPointerException.class, malformed.cause());
      assertFalse(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Netty's decoders ask for another read, even with autoRead off, when a read produced no message
  // for the next handler. An undecodable request looks like that to the symmetric handler, and an
  // OpenSecureChannel request to the asymmetric one. Without reading a single answer, a client
  // could send those forever and have an answer queued for each. That includes a server whose
  // customizer has turned autoRead off, where the decoders' own reads must also work again
  // afterwards: without them, a request that arrives in two parts is never completed.
  @ParameterizedTest(name = "autoRead={0}")
  @ValueSource(booleans = {true, false})
  void pausedConnectionDoesNotReadMoreRequests(boolean autoRead) throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    var requestEncoder = new ChunkEncoder(PARAMETERS);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    var socket = new Socket();
    channel.pipeline().addFirst(socket);
    channel.config().setAutoRead(autoRead);

    try {
      // The channel becomes unwritable during a read that did produce a request.
      channel.pipeline().fireChannelRead(encodeRequest(requestEncoder, fixture.client));
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      socket.reads = 0;
      channel.pipeline().fireChannelReadComplete();

      channel
          .pipeline()
          .fireChannelRead(encodeRequestBody(requestEncoder, fixture.client, new byte[16]))
          .fireChannelReadComplete();
      assertEquals(0, socket.reads, "read requested by the symmetric handler's decoder");

      // The asymmetric handler is after the symmetric handler, so its decoder's request to read
      // passes through the same handlers as this one does.
      channel.pipeline().read();
      assertEquals(0, socket.reads, "read requested by the asymmetric handler's decoder");

      socket.accepting = true;
      channel.flush();
      assertTrue(socket.reads > 0, "reading resumes once the client catches up");
      assertEquals(autoRead, channel.config().isAutoRead());

      if (!autoRead) {
        socket.reads = 0;
        ByteBuf request = encodeRequest(requestEncoder, fixture.client);
        channel.pipeline().fireChannelRead(request.readRetainedSlice(1)).fireChannelReadComplete();
        request.release();
        assertEquals(1, socket.reads, "the decoder asks for the rest of the request");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // A read request travels from the handler that makes it to the socket, so only a handler closer
  // to
  // the socket can withhold it. A customizer's handlers are all added before the SecureChannel
  // opens, and a server that turns autoRead off has one that asks for every read.
  @Test
  void pausedConnectionWithholdsTheReadsOfACustomizer() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    var channel = new EmbeddedChannel();
    channel.config().setAutoRead(false);
    channel
        .pipeline()
        .addLast(
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelReadComplete(ChannelHandlerContext ctx) {
                ctx.fireChannelReadComplete();
                ctx.read();
              }
            })
        .addLast(
            fixture.symmetricHandler(
                new ChunkEncoder(PARAMETERS),
                new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT),
                PARAMETERS));
    var socket = new Socket();
    channel.pipeline().addFirst(socket);

    try {
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      socket.reads = 0;
      channel.pipeline().fireChannelReadComplete();
      assertEquals(0, socket.reads);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Turning autoRead on starts a read, but not if it is already on. If a customizer's handler turns
  // it on while reads are paused, that read is withheld, and turning autoRead on again afterwards
  // wouldn't start another. The connection would never read again.
  @Test
  void autoReadTurnedOnDuringAPauseStillReadsAfterwards() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    var socket = new Socket();
    channel.pipeline().addFirst(socket);

    try {
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[1024 * 1024]));
      socket.reads = 0;
      channel.config().setAutoRead(true);
      assertEquals(0, socket.reads, "still paused");

      socket.accepting = true;
      channel.flush();
      assertTrue(socket.reads > 0);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Writing a chunk can make the channel unwritable, which makes CoalescingFlushHandler flush,
  // which makes the channel writable again, all while the rest of the response is still unwritten.
  // Sending the next held response at that point puts its chunks on the wire too early, with
  // sequence numbers the client doesn't expect yet.
  @Test
  void heldResponsesAreSentWholeAndInOrder() throws Exception {
    var parameters = new ChannelParameters(100_000, 8192, 8192, 20, 0, 8192, 8192, 0);
    var fixture = new Fixture(SecurityPolicy.None);
    var encoder = new ChunkEncoder(parameters);
    var decoder = new ChunkDecoder(parameters, EncodingLimits.DEFAULT);
    startAfterOpen(encoder, decoder, SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            encoder, new ChunkDecoder(parameters, EncodingLimits.DEFAULT), parameters);
    channel.pipeline().addFirst(new CoalescingFlushHandler());
    channel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1024, 8192));

    try {
      ChannelOutboundBuffer outboundBuffer = channel.unsafe().outboundBuffer();
      outboundBuffer.setUserDefinedWritability(1, false);

      // CoalescingFlushHandler puts off flushes during a read, so there is one left to do when the
      // first chunk of the large response makes the channel unwritable.
      channel.pipeline().fireChannelRead(Unpooled.EMPTY_BUFFER);
      channel.writeAndFlush(new UascServiceResponse(response(0).getResponseMessage(), 1));
      channel.writeAndFlush(new UascServiceResponse(response(40_000).getResponseMessage(), 2));
      channel.writeAndFlush(new UascServiceResponse(response(0).getResponseMessage(), 3));

      outboundBuffer.setUserDefinedWritability(1, true);
      channel.runPendingTasks();
      channel.pipeline().fireChannelReadComplete();

      var requestIds = new ArrayList<Long>();
      var chunks = new ArrayList<ByteBuf>();
      ByteBuf chunk;
      while ((chunk = channel.readOutbound()) != null) {
        chunks.add(chunk);
        if (chunk.getByte(3) == 'F') {
          // The decoder rejects a chunk whose sequence number is out of order.
          var decoded = decoder.decodeSymmetric(fixture.client, List.copyOf(chunks));
          decoded.getMessage().release();
          requestIds.add(decoded.getRequestId());
          chunks.clear();
        }
      }
      assertEquals(List.of(1L, 2L, 3L), requestIds);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // A peer may advertise unlimited message size but limit the number of chunks. The fallback
  // ServiceFault must use the next sequence number the peer expects, including its AEAD nonce.
  @ParameterizedTest
  @EnumSource(
      value = SecurityPolicy.class,
      names = {"None", "Basic256Sha256", "ECC_nistP256_AesGcm", "ECC_nistP256_ChaChaPoly"})
  void oversizedResponseStillDeliversItsServiceFault(SecurityPolicy policy) throws Exception {
    var fixture = new Fixture(policy);
    var encoder = new ChunkEncoder(PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    startAfterOpen(encoder, decoder, policy);
    EmbeddedChannel channel =
        fixture.symmetricChannel(encoder, new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    try {
      channel.writeOutbound(response(0));
      assertEquals(
          StatusCode.GOOD,
          decodeResponse(decoder, fixture.client, outbound(channel))
              .getResponseHeader()
              .getServiceResult());

      channel.writeOutbound(response(9000));
      UaResponseMessageType fault = decodeResponse(decoder, fixture.client, outbound(channel));
      assertInstanceOf(ServiceFault.class, fault);
      assertEquals(
          new StatusCode(StatusCodes.Bad_EncodingLimitsExceeded),
          fault.getResponseHeader().getServiceResult());
      assertTrue(channel.isOpen());

      channel.writeOutbound(response(0));
      assertEquals(
          StatusCode.GOOD,
          decodeResponse(decoder, fixture.client, outbound(channel))
              .getResponseHeader()
              .getServiceResult());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // A ServiceFault made too large by its diagnostics must still tell the client why its request
  // failed. Answering with the encoding failure instead would replace the original status.
  @Test
  void oversizedServiceFaultIsSentAgainWithItsOwnStatus() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    var encoder = new ChunkEncoder(PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    startAfterOpen(encoder, decoder, SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(encoder, new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    try {
      var unavailable = new StatusCode(StatusCodes.Bad_ResourceUnavailable);
      var fault =
          new ServiceFault(
              new ResponseHeader(
                  DateTime.now(),
                  uint(1),
                  unavailable,
                  new DiagnosticInfo(-1, -1, -1, 0, null, null, null),
                  new String[] {"x".repeat(9000)},
                  null));

      channel.writeOutbound(new UascServiceResponse(fault, 1));
      UaResponseMessageType sent = decodeResponse(decoder, fixture.client, outbound(channel));

      assertInstanceOf(ServiceFault.class, sent);
      assertEquals(unavailable, sent.getResponseHeader().getServiceResult());
      assertNull(sent.getResponseHeader().getStringTable(), "sent again without diagnostics");
      assertTrue(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Part 4 §5.3: a Server that can't parse a request "shall return a ServiceFault with result code
  // of Bad_DecodingError or Bad_EncodingLimitsExceeded". The request's chunks passed their checks,
  // so the channel stays open and the next request is decoded. The server used to send an Error and
  // close the channel, failing every request on it. The fault carries the RequestHandle when the
  // RequestHeader decodes on its own, and 0 when it doesn't.
  @ParameterizedTest(name = "{0}")
  @MethodSource("undecodableRequests")
  void requestThatCannotBeDecodedGetsAServiceFault(
      String name, byte[] body, long expectedStatus, long expectedRequestHandle) throws Exception {

    var fixture = new Fixture(SecurityPolicy.None);
    var requestEncoder = new ChunkEncoder(PARAMETERS);
    var responseDecoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    try {
      channel.writeInbound(encodeRequestBody(requestEncoder, fixture.client, body));

      UaResponseMessageType fault =
          decodeResponse(responseDecoder, fixture.client, outbound(channel));
      assertInstanceOf(ServiceFault.class, fault);
      assertEquals(new StatusCode(expectedStatus), fault.getResponseHeader().getServiceResult());
      assertEquals(uint(expectedRequestHandle), fault.getResponseHeader().getRequestHandle());
      assertTrue(channel.isOpen(), "a request that can't be decoded fails alone");

      channel.writeInbound(encodeRequest(requestEncoder, fixture.client));
      assertInstanceOf(
          UascServiceRequest.class, channel.readInbound(), "the next request is decoded");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Stream<Arguments> undecodableRequests() {
    byte[] body = getEndpointsRequestBody();

    // The body ends with the lengths of the null LocaleIds and ProfileUris arrays.
    byte[] tooLong = body.clone();
    ByteBuffer.wrap(tooLong).order(ByteOrder.LITTLE_ENDIAN).putInt(body.length - 4, 0x7FFFFFFF);

    return Stream.of(
        Arguments.of(
            "a body cut short inside its RequestHeader",
            Arrays.copyOf(body, 7),
            StatusCodes.Bad_DecodingError,
            0L),
        Arguments.of(
            "an array longer than the server's limits",
            tooLong,
            StatusCodes.Bad_EncodingLimitsExceeded,
            1L));
  }

  // Part 6 §7.1.2.3: an OpenSecureChannel response over the client's MaxMessageSize gets a
  // Bad_ResponseTooLarge Error. The failure used to be passed to the handlers after this one,
  // none of which answers the client, and the client heard nothing until its request timed out.
  // The Error also needs the status of a UaSerializationException, which isn't a UaException;
  // ExceptionHandler used to send Bad_UnexpectedError for one.
  @Test
  void openSecureChannelResponseOverMaxMessageSizeIsAnError() throws Exception {
    assertEquals(
        new StatusCode(StatusCodes.Bad_ResponseTooLarge),
        openSecureChannelError(TINY_REMOTE_MESSAGE_PARAMETERS).getError());
  }

  // Part 6 §7.1.2.3: an OpenSecureChannel response over the client's MaxChunkCount gets a
  // Bad_ResponseTooLarge Error too. ChunkEncoder refuses it, and the server's encoder has to name
  // the status, since the same check refuses a client's request with Bad_RequestTooLarge. A send
  // buffer with no room for any body is the server's own limit, not the client's.
  @Test
  void openSecureChannelResponseOverMaxChunkCountIsAnError() throws Exception {
    assertEquals(
        new StatusCode(StatusCodes.Bad_ResponseTooLarge),
        openSecureChannelError(ONE_REMOTE_CHUNK_PARAMETERS).getError());

    assertEquals(
        new StatusCode(StatusCodes.Bad_EncodingLimitsExceeded),
        openSecureChannelError(NO_BODY_ROOM_PARAMETERS).getError(),
        "a send buffer too small for any body is not the client's limit");
  }

  /** Send an OpenSecureChannel Issue request and return the Error the server answers with. */
  private ErrorMessage openSecureChannelError(ChannelParameters parameters) throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    var handler =
        new UascServerAsymmetricHandler(
            CONFIG, fixture.application(), TransportProfile.TCP_UASC_UABINARY, parameters);
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);
      channel.writeInbound(fixture.asymmetricChunk('F', 1, openRequestBody()));

      ByteBuf errorBuffer = outbound(channel);
      try {
        ErrorMessage error = TcpMessageDecoder.decodeError(errorBuffer);
        assertFalse(channel.isOpen(), "an Error closes the channel");
        return error;
      } finally {
        errorBuffer.release();
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // An Error ends the connection, but Netty still hands over input that arrived with the refused
  // request while the channel closes. The server used to handle a second request in it like the
  // first of a new connection: it opened a SecureChannel after the cleanup for the disconnect had
  // run, and the timer that closes an unused channel then held on to it for its whole lifetime.
  @Test
  void requestBehindARefusedOneIsDiscarded() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    var handler =
        new UascServerAsymmetricHandler(
            CONFIG, fixture.application(), TransportProfile.TCP_UASC_UABINARY, PARAMETERS);
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    channel.freezeTime();
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);

      ByteBuf refused = fixture.asymmetricChunk('F', 7, 1, openRequestBody());
      ByteBuf next = fixture.asymmetricChunk('F', 0, 2, openRequestBody());
      channel.writeInbound(Unpooled.wrappedBuffer(refused, next));

      ByteBuf errorBuffer = outbound(channel);
      try {
        assertEquals(
            new StatusCode(StatusCodes.Bad_TcpSecureChannelUnknown),
            TcpMessageDecoder.decodeError(errorBuffer).getError());
      } finally {
        errorBuffer.release();
      }
      assertFalse(channel.isOpen(), "an Error closes the channel");

      // The server closes the connection after 2 seconds even if the client doesn't read the Error.
      channel.advanceTimeBy(2, TimeUnit.SECONDS);
      assertEquals(
          -1, channel.runScheduledPendingTasks(), "a timer is left for a channel nobody uses");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // Some refusals leave the connection open for a while: up to 2 seconds after a ServiceFault, for
  // the client to read it, and up to a second after a message that cannot be verified. A valid
  // request that arrives in that time must not open a SecureChannel.
  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedRequestsThatDelayTheClose")
  void requestOnAConnectionThatIsToBeClosedIsDiscarded(
      String name, char firstChunkType, List<Integer> sequenceNumbers) throws Exception {

    var fixture = new Fixture(SecurityPolicy.None);
    var handler =
        new UascServerAsymmetricHandler(
            CONFIG, fixture.application(), TransportProfile.TCP_UASC_UABINARY, PARAMETERS);
    EmbeddedChannel channel = new EmbeddedChannel(new Socket(), handler);
    channel.freezeTime();
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);

      // Renew needs the id of an open channel, so this one is refused.
      byte[] renew = openRequestBody(SecurityTokenRequestType.Renew, MessageSecurityMode.None);

      var input = new ArrayList<ByteBuf>();
      for (int sequenceNumber : sequenceNumbers) {
        char chunkType = input.isEmpty() ? firstChunkType : 'F';
        input.add(fixture.asymmetricChunk(chunkType, 0, sequenceNumber, renew));
      }
      input.add(fixture.asymmetricChunk('F', 0, 2, openRequestBody()));

      // One call, because the timer that closes the connection can run at the end of each.
      channel.writeInbound(input.toArray());

      assertNull(
          channel.pipeline().get(UascServerSymmetricHandler.class), "a SecureChannel was opened");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Stream<Arguments> refusedRequestsThatDelayTheClose() {
    return Stream.of(
        Arguments.of("answered with a ServiceFault", 'F', List.of(1)),
        Arguments.of("with a repeated sequence number", 'C', List.of(1, 1)));
  }

  // Part 6 §6.7.4: "If an error occurs after the Server has verified Message security it shall
  // return a ServiceFault instead of a OpenSecureChannel response." The server used to close the
  // socket without a reply, and the client could only report Bad_ConnectionClosed.
  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedOpenSecureChannelRequests")
  void refusedOpenSecureChannelRequestIsAnsweredWithAServiceFault(
      String name, List<OpenRequest> requests, long expectedStatus) throws Exception {

    var fixture = new Fixture(SecurityPolicy.None);
    var handler =
        new UascServerAsymmetricHandler(
            CONFIG, fixture.application(), TransportProfile.TCP_UASC_UABINARY, PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);

      for (int i = 0; i < requests.size(); i++) {
        OpenRequest request = requests.get(i);
        channel.writeInbound(
            fixture.asymmetricChunk('F', request.secureChannelId(), i + 1, request.body()));

        UaResponseMessageType response =
            decodeOpenResponse(decoder, fixture.client, outbound(channel), null);

        if (i < requests.size() - 1) {
          assertInstanceOf(OpenSecureChannelResponse.class, response);
        } else {
          assertInstanceOf(ServiceFault.class, response);
          assertEquals(
              new StatusCode(expectedStatus), response.getResponseHeader().getServiceResult());
        }
      }

      assertFalse(channel.isOpen(), "the channel closes after the ServiceFault");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Stream<Arguments> refusedOpenSecureChannelRequests() {
    byte[] issue = openRequestBody(SecurityTokenRequestType.Issue, MessageSecurityMode.None);
    byte[] renewSign = openRequestBody(SecurityTokenRequestType.Renew, MessageSecurityMode.Sign);
    byte[] renewNone = openRequestBody(SecurityTokenRequestType.Renew, MessageSecurityMode.None);

    return Stream.of(
        Arguments.of(
            "an Issue whose body is cut short",
            List.of(new OpenRequest(0, Arrays.copyOf(issue, 10))),
            StatusCodes.Bad_DecodingError),
        Arguments.of(
            "a Renew with SecureChannelId 0",
            List.of(new OpenRequest(0, renewNone)),
            StatusCodes.Bad_SecurityChecksFailed),
        Arguments.of(
            "a Renew that asks for another SecurityMode",
            List.of(new OpenRequest(0, issue), new OpenRequest(1, renewSign)),
            StatusCodes.Bad_SecurityChecksFailed));
  }

  private record OpenRequest(long secureChannelId, byte[] body) {}

  // Part 6 §6.7.5: the signature of the first OpenSecureChannel response also covers the
  // signature of the first request, and a ServiceFault that answers the first request is that
  // response. Signed without it, the client can't verify the fault, and it reports
  // Bad_SecurityChecksFailed instead of the fault's status.
  @Test
  void firstOpenSecureChannelFaultIsSignedOverTheRequestSignature() throws Exception {
    var fixture = new Fixture(SecurityPolicy.ECC_nistP256_AesGcm);
    fixture.server.setChannelSecurity(null);

    var handler =
        new UascServerAsymmetricHandler(
            CONFIG, fixture.application(), TransportProfile.TCP_UASC_UABINARY, PARAMETERS);
    Field field = UascServerAsymmetricHandler.class.getDeclaredField("secureChannel");
    field.setAccessible(true);
    field.set(handler, fixture.server);

    EmbeddedChannel channel = new EmbeddedChannel(handler);
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);

      ByteBuf request = fixture.asymmetricChunk('F', 0, Arrays.copyOf(openRequestBody(), 10));
      byte[] requestSignature = new byte[64];
      request.getBytes(request.writerIndex() - requestSignature.length, requestSignature);

      channel.writeInbound(request);

      UaResponseMessageType response =
          decodeOpenResponse(
              new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT),
              fixture.client,
              outbound(channel),
              requestSignature);

      assertInstanceOf(ServiceFault.class, response);
      assertEquals(
          new StatusCode(StatusCodes.Bad_DecodingError),
          response.getResponseHeader().getServiceResult());
      assertFalse(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static UaResponseMessageType decodeOpenResponse(
      ChunkDecoder decoder,
      ClientSecureChannel client,
      ByteBuf chunk,
      byte @Nullable [] requestSignature)
      throws Exception {

    var decoded = decoder.decodeAsymmetric(client, List.of(chunk), requestSignature);
    try {
      return (UaResponseMessageType)
          new OpcUaBinaryDecoder(ENCODING).setBuffer(decoded.getMessage()).decodeMessage(null);
    } finally {
      decoded.getMessage().release();
    }
  }

  // The peer may discover overflow after sending the permitted C chunks. Abort must still pass
  // security checks, discard those chunks and leave the SecureChannel open (Part 6 §6.7.3).
  @ParameterizedTest
  @EnumSource(
      value = SecurityPolicy.class,
      names = {"None", "ECC_nistP256_AesGcm"})
  void authenticatedSymmetricAbortPreservesTheFollowingRequest(SecurityPolicy policy)
      throws Exception {
    var fixture = new Fixture(policy);
    var encoder = new ChunkEncoder(PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    startAfterOpen(encoder, decoder, policy);
    EmbeddedChannel channel =
        fixture.symmetricChannel(new ChunkEncoder(PARAMETERS), decoder, ABORT_PARAMETERS);
    try {
      channel.writeInbound(encodeRequest(encoder, fixture.client));
      assertInstanceOf(UascServiceRequest.class, channel.readInbound());
      ByteBuf partial = symmetricChunk(policy, 'C', 2, 1, new byte[] {1, 2, 3});
      ByteBuf abort = symmetricChunk(policy, 'A', 3, 2, abortBody());
      channel.writeInbound(partial);
      assertEquals(1, partial.refCnt());
      channel.writeInbound(abort);
      assertEquals(0, partial.refCnt());
      assertEquals(0, abort.refCnt());
      assertTrue(channel.isOpen());

      if (policy == SecurityPolicy.None) {
        encodeRequest(encoder, fixture.client).release();
        encodeRequest(encoder, fixture.client).release();
      } else {
        setLong(encoder, "nonLegacyNextSequenceNumber", 4);
        setLong(encoder, "nonLegacyLastSequenceNumber", 3);
      }
      channel.writeInbound(encodeRequest(encoder, fixture.client));
      assertInstanceOf(UascServiceRequest.class, channel.readInbound());
      assertTrue(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  @Test
  void tamperedSymmetricAbortFailsAuthentication() throws Exception {
    var fixture = new Fixture(SecurityPolicy.ECC_nistP256_AesGcm);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    setLong(decoder, "lastSequenceNumber", 1);
    EmbeddedChannel channel =
        fixture.symmetricChannel(new ChunkEncoder(PARAMETERS), decoder, ABORT_PARAMETERS);
    try {
      ByteBuf partial = symmetricChunk(fixture.policy, 'C', 2, 1, new byte[] {1, 2, 3});
      ByteBuf abort = symmetricChunk(fixture.policy, 'A', 3, 2, abortBody());
      abort.setByte(abort.writerIndex() - 1, abort.getByte(abort.writerIndex() - 1) ^ 1);
      channel.writeInbound(partial);
      channel.writeInbound(abort);
      assertFalse(channel.isOpen(), "an invalid tag must not be accepted as an Abort");
      assertEquals(0, partial.refCnt());
      assertEquals(0, abort.refCnt());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  @Test
  void headerOnlySymmetricAbortCannotDiscardAnAccumulatingMessage() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    EmbeddedChannel channel =
        fixture.symmetricChannel(
            new ChunkEncoder(PARAMETERS), new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT));
    try {
      channel
          .pipeline()
          .addLast(
              new ChannelInboundHandlerAdapter() {
                @Override
                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                  ctx.close();
                }
              });
      ByteBuf partial = symmetricChunk(SecurityPolicy.None, 'C', 1, 0, new byte[] {1});
      ByteBuf abort =
          Unpooled.buffer()
              .writeBytes(new byte[] {'M', 'S', 'G', 'A'})
              .writeIntLE(12)
              .writeIntLE(1);
      channel.writeInbound(partial);
      channel.writeInbound(abort);
      assertFalse(channel.isOpen(), "a header without security or sequence fields is not an Abort");
      assertEquals(0, partial.refCnt());
      assertEquals(0, abort.refCnt());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  @Test
  void asymmetricAbortPreservesTheFollowingOpenRequest() throws Exception {
    var fixture = new Fixture(SecurityPolicy.None);
    var handler =
        new UascServerAsymmetricHandler(
            CONFIG, fixture.application(), TransportProfile.TCP_UASC_UABINARY, ABORT_PARAMETERS);
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);
      ByteBuf partial = fixture.asymmetricChunk('C', 1, new byte[] {1, 2, 3});
      ByteBuf abort = fixture.asymmetricChunk('A', 2, abortBody());
      channel.writeInbound(partial);
      channel.writeInbound(abort);
      assertEquals(0, partial.refCnt());
      assertEquals(0, abort.refCnt());
      assertTrue(channel.isOpen());

      channel.writeInbound(fixture.asymmetricChunk('F', 3, openRequestBody()));
      ByteBuf response = outbound(channel);
      try {
        var decoded =
            new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT)
                .decodeAsymmetric(fixture.client, List.of(response));
        try {
          assertInstanceOf(
              OpenSecureChannelResponse.class,
              new OpcUaBinaryDecoder(ENCODING).setBuffer(decoded.getMessage()).decodeMessage(null));
        } finally {
          decoded.getMessage().release();
        }
      } finally {
        if (response.refCnt() > 0) {
          response.release();
        }
      }
      assertTrue(channel.isOpen());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  @Test
  void asymmetricAbortMustHaveAValidSignature() throws Exception {
    assertAsymmetricAbortAuthentication(true);
  }

  @Test
  void authenticatedAsymmetricAbortsKeepTheChannelOpen() throws Exception {
    assertAsymmetricAbortAuthentication(false);
  }

  private void assertAsymmetricAbortAuthentication(boolean tamper) throws Exception {
    var fixture = new Fixture(SecurityPolicy.ECC_nistP256_AesGcm);
    var handler =
        new UascServerAsymmetricHandler(
            CONFIG, fixture.application(), TransportProfile.TCP_UASC_UABINARY, ABORT_PARAMETERS);
    Field field = UascServerAsymmetricHandler.class.getDeclaredField("secureChannel");
    field.setAccessible(true);
    field.set(handler, fixture.server);
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);
      ByteBuf partial = fixture.asymmetricChunk('C', 0, new byte[] {1, 2, 3});
      ByteBuf abort = fixture.asymmetricChunk('A', 1, abortBody());
      if (tamper) {
        abort.setByte(abort.writerIndex() - 1, abort.getByte(abort.writerIndex() - 1) ^ 1);
      }
      channel.writeInbound(partial);
      assertEquals(1, partial.refCnt());
      channel.writeInbound(abort);
      channel.advanceTimeBy(1, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      assertEquals(
          !tamper, channel.isOpen(), "only an authenticated OPN Abort may leave the channel open");
      assertEquals(0, partial.refCnt());
      assertEquals(0, abort.refCnt());
      if (!tamper) {
        channel.writeInbound(fixture.asymmetricChunk('A', 2, abortBody()));
        assertTrue(channel.isOpen());
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** Stands in for a socket: takes data only while accepting, and counts the reads asked of it. */
  private static class Socket extends ChannelOutboundHandlerAdapter {
    boolean accepting = false;
    int reads = 0;

    @Override
    public void flush(ChannelHandlerContext ctx) {
      if (accepting) {
        ctx.flush();
      }
    }

    @Override
    public void read(ChannelHandlerContext ctx) {
      reads++;
      ctx.read();
    }
  }

  private static UascServiceResponse response(int textLength) {
    return new UascServiceResponse(
        new ServiceFault(
            new ResponseHeader(
                DateTime.now(),
                uint(1),
                StatusCode.GOOD,
                null,
                textLength == 0 ? null : new String[] {"x".repeat(textLength)},
                null)),
        1);
  }

  private static UaResponseMessageType decodeResponse(
      ChunkDecoder decoder, ClientSecureChannel client, ByteBuf chunk) throws Exception {
    var decoded = decoder.decodeSymmetric(client, List.of(chunk));
    try {
      return (UaResponseMessageType)
          new OpcUaBinaryDecoder(ENCODING).setBuffer(decoded.getMessage()).decodeMessage(null);
    } finally {
      decoded.getMessage().release();
    }
  }

  private static byte[] getEndpointsRequestBody() {
    ByteBuf body = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(ENCODING)
          .setBuffer(body)
          .encodeMessage(null, new GetEndpointsRequest(requestHeader(), ENDPOINT_URL, null, null));
      byte[] bytes = new byte[body.readableBytes()];
      body.readBytes(bytes);
      return bytes;
    } finally {
      body.release();
    }
  }

  /** Frame an encoded request body, valid or not, as the client would send it. */
  private static ByteBuf encodeRequestBody(
      ChunkEncoder encoder, ClientSecureChannel channel, byte[] body) throws Exception {

    ByteBuf buffer = Unpooled.wrappedBuffer(body);
    try {
      return encoder
          .encodeSymmetric(channel, 1, buffer, MessageType.SecureMessage)
          .getMessageChunks()
          .get(0);
    } finally {
      buffer.release();
    }
  }

  private static ByteBuf outbound(EmbeddedChannel channel) {
    ByteBuf buffer;
    while ((buffer = channel.readOutbound()) != null) {
      if (buffer.isReadable()) {
        return buffer;
      }
      buffer.release();
    }
    throw new AssertionError("no response was sent");
  }

  private static RequestHeader requestHeader() {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(1000), null);
  }

  private static byte[] openRequestBody() {
    return openRequestBody(SecurityTokenRequestType.Issue, MessageSecurityMode.None);
  }

  private static byte[] openRequestBody(
      SecurityTokenRequestType requestType, MessageSecurityMode securityMode) {

    ByteBuf body = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(ENCODING)
          .setBuffer(body)
          .encodeMessage(
              null,
              new OpenSecureChannelRequest(
                  requestHeader(),
                  uint(0),
                  requestType,
                  securityMode,
                  ByteString.NULL_VALUE,
                  uint(60_000)));
      byte[] bytes = new byte[body.readableBytes()];
      body.readBytes(bytes);
      return bytes;
    } finally {
      body.release();
    }
  }

  private static ByteBuf encodeRequest(ChunkEncoder encoder, ClientSecureChannel channel)
      throws Exception {
    ByteBuf body = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(ENCODING)
          .setBuffer(body)
          .encodeMessage(null, new GetEndpointsRequest(requestHeader(), ENDPOINT_URL, null, null));
      return encoder
          .encodeSymmetric(channel, 1, body, MessageType.SecureMessage)
          .getMessageChunks()
          .get(0);
    } finally {
      body.release();
    }
  }

  private static byte[] abortBody() {
    return ByteBuffer.allocate(8)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt((int) StatusCodes.Bad_EncodingLimitsExceeded)
        .putInt(-1)
        .array();
  }

  // Assemble independently because production encoders only emit C/F chunks. With a zero IV base,
  // the GCM nonce is token id, previous sequence number, zero, all UInt32 little endian (Part 6).
  private static ByteBuf symmetricChunk(
      SecurityPolicy policy, char type, int sequence, int last, byte[] body) throws Exception {
    boolean encrypted = policy != SecurityPolicy.None;
    ByteBuf chunk = Unpooled.buffer();
    chunk.writeBytes(new byte[] {'M', 'S', 'G', (byte) type});
    chunk.writeIntLE(24 + body.length + (encrypted ? 16 : 0)).writeIntLE(1).writeIntLE(1);
    byte[] plaintext =
        ByteBuffer.allocate(8 + body.length)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(sequence)
            .putInt(1)
            .put(body)
            .array();
    if (encrypted) {
      byte[] nonce =
          ByteBuffer.allocate(12)
              .order(ByteOrder.LITTLE_ENDIAN)
              .putInt(1)
              .putInt(last)
              .putInt(0)
              .array();
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.ENCRYPT_MODE,
          new SecretKeySpec(new byte[16], "AES"),
          new GCMParameterSpec(128, nonce));
      byte[] aad = new byte[16];
      chunk.getBytes(0, aad);
      cipher.updateAAD(aad);
      chunk.writeBytes(cipher.doFinal(plaintext));
    } else {
      chunk.writeBytes(plaintext);
    }
    return chunk;
  }

  private static void startAfterOpen(
      ChunkEncoder encoder, ChunkDecoder decoder, SecurityPolicy policy) throws Exception {
    if (policy.getProfile().secureChannelEnhancements()) {
      setLong(encoder, "nonLegacyNextSequenceNumber", 1);
      setLong(encoder, "nonLegacyLastSequenceNumber", 0);
      setLong(decoder, "lastSequenceNumber", 0);
    }
  }

  private static void setLong(Object target, String name, long value) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.setLong(target, value);
  }

  private static final UascServerConfig CONFIG =
      new UascServerConfig() {
        @Override
        public UInteger getHelloDeadline() {
          return uint(60_000);
        }

        @Override
        public UInteger getMinimumSecureChannelLifetime() {
          return uint(1000);
        }

        @Override
        public UInteger getMaximumSecureChannelLifetime() {
          return uint(60_000);
        }
      };

  private static class Fixture {
    private static final KeyPair SHARED_KEY_PAIR;
    private static final X509Certificate SHARED_CERTIFICATE;
    private static final byte[] SHARED_CERTIFICATE_BYTES;

    static {
      try {
        SHARED_KEY_PAIR = SelfSignedCertificateGenerator.generateNistP256KeyPair();
        SHARED_CERTIFICATE =
            new SelfSignedCertificateBuilder(SHARED_KEY_PAIR)
                .setCommonName("chunk-test")
                .setApplicationUri("urn:test:server")
                .build();
        SHARED_CERTIFICATE_BYTES = SHARED_CERTIFICATE.getEncoded();
      } catch (Exception e) {
        throw new ExceptionInInitializerError(e);
      }
    }

    final SecurityPolicy policy;
    final KeyPair keyPair = SHARED_KEY_PAIR;
    final X509Certificate certificate = SHARED_CERTIFICATE;
    final ServerSecureChannel server = new ServerSecureChannel();
    final ClientSecureChannel client;

    Fixture(SecurityPolicy policy) throws Exception {
      this.policy = policy;
      MessageSecurityMode mode =
          policy == SecurityPolicy.None
              ? MessageSecurityMode.None
              : MessageSecurityMode.SignAndEncrypt;
      server.setChannelId(1);
      server.setSecurityPolicy(policy);
      server.setMessageSecurityMode(mode);
      if (policy != SecurityPolicy.None) {
        server.setKeyPair(keyPair);
        server.setLocalCertificate(certificate);
        server.setRemoteCertificate(SHARED_CERTIFICATE_BYTES);
        client =
            new ClientSecureChannel(
                keyPair,
                certificate,
                List.of(certificate),
                certificate,
                List.of(certificate),
                policy,
                mode);
      } else {
        client = new ClientSecureChannel(policy, mode);
      }
      client.setChannelId(1);
      server.setChannelSecurity(security());
      client.setChannelSecurity(security());
    }

    private ChannelSecurity security() {
      ChannelSecurity.SecurityKeys keys = null;
      if (policy.getProfile().secureChannelEnhancements()) {
        int keySize = policy == SecurityPolicy.ECC_nistP256_ChaChaPoly ? 32 : 16;
        keys =
            ChannelSecurity.createAeadKeyPair(
                new byte[keySize], new byte[12], new byte[keySize], new byte[12]);
      } else if (policy != SecurityPolicy.None) {
        keys =
            ChannelSecurity.generateKeyPair(
                server, ByteString.of(new byte[32]), ByteString.of(new byte[32]));
      }
      return new ChannelSecurity(
          keys, new ChannelSecurityToken(uint(1), uint(1), DateTime.now(), uint(60_000)));
    }

    EmbeddedChannel symmetricChannel(ChunkEncoder encoder, ChunkDecoder decoder) {
      return symmetricChannel(encoder, decoder, PARAMETERS);
    }

    EmbeddedChannel symmetricChannel(
        ChunkEncoder encoder, ChunkDecoder decoder, ChannelParameters parameters) {
      var channel = new EmbeddedChannel(symmetricHandler(encoder, decoder, parameters));
      channel.pipeline().remove(UascServiceRequestHandler.class);
      return channel;
    }

    UascServerSymmetricHandler symmetricHandler(
        ChunkEncoder encoder, ChunkDecoder decoder, ChannelParameters parameters) {
      return new UascServerSymmetricHandler(
          CONFIG,
          application(),
          TransportProfile.TCP_UASC_UABINARY,
          parameters,
          encoder,
          decoder,
          server,
          new SecurityTokenDeadlines());
    }

    ByteBuf asymmetricChunk(char type, int sequence, byte[] body) throws Exception {
      return asymmetricChunk(type, policy == SecurityPolicy.None ? 0 : 1, sequence, body);
    }

    ByteBuf asymmetricChunk(char type, long secureChannelId, int sequence, byte[] body)
        throws Exception {

      ByteBuf chunk = Unpooled.buffer();
      chunk
          .writeBytes(new byte[] {'O', 'P', 'N', (byte) type})
          .writeIntLE(0)
          .writeIntLE((int) secureChannelId);
      AsymmetricSecurityHeader.encode(
          new AsymmetricSecurityHeader(
              policy.getUri(),
              policy == SecurityPolicy.None
                  ? ByteString.NULL_VALUE
                  : ByteString.of(certificate.getEncoded()),
              policy == SecurityPolicy.None
                  ? ByteString.NULL_VALUE
                  : ByteString.of(DigestUtil.sha1(certificate.getEncoded()))),
          chunk);
      chunk.writeIntLE(sequence).writeIntLE(1).writeBytes(body);
      chunk.setIntLE(4, chunk.writerIndex() + (policy == SecurityPolicy.None ? 0 : 64));
      if (policy != SecurityPolicy.None) {
        Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
        signature.initSign(keyPair.getPrivate());
        signature.update(chunk.nioBuffer());
        chunk.writeBytes(signature.sign());
      }
      return chunk;
    }

    ServerApplicationContext application() {
      return new ServerApplicationContext() {
        @Override
        public List<EndpointDescription> getEndpointDescriptions() {
          try {
            return List.of(
                new EndpointDescription(
                    ENDPOINT_URL,
                    null,
                    ByteString.of(certificate.getEncoded()),
                    server.getMessageSecurityMode(),
                    policy.getUri(),
                    null,
                    TransportProfile.TCP_UASC_UABINARY.getUri(),
                    ubyte(0)));
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        }

        @Override
        public CertificateManager getCertificateManager() {
          throw new AssertionError("identity already installed");
        }

        @Override
        public EncodingContext getEncodingContext() {
          return ENCODING;
        }

        @Override
        public Long getNextSecureChannelId() {
          return 1L;
        }

        @Override
        public Long getNextSecureChannelTokenId() {
          return 1L;
        }

        @Override
        public CompletableFuture<UaResponseMessageType> handleServiceRequest(
            ServiceRequestContext context, UaRequestMessageType request) {
          throw new AssertionError(request);
        }
      };
    }
  }
}
