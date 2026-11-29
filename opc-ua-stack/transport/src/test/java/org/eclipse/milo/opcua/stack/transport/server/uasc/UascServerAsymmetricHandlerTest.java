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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.headers.AsymmetricSecurityHeader;
import org.eclipse.milo.opcua.stack.core.channel.headers.SequenceHeader;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.SecurityTokenRequestType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.Test;

class UascServerAsymmetricHandlerTest {

  private static final String ENDPOINT_URL = "opc.tcp://localhost:4840";
  private static final ChannelParameters CHANNEL_PARAMETERS =
      new ChannelParameters(8192, 8192, 8192, 16, 8192, 8192, 8192, 16);

  // OpenSecureChannelResponse must not be written on a voidPromise: write failures must close the
  // channel and must not fire SecureChannelOpenedEvent.
  @Test
  void openSecureChannelResponseWriteFailureClosesChannelWithoutFiringOpenedEvent()
      throws Exception {
    var sawVoidPromise = new AtomicBoolean(false);
    var capturedPromise = new AtomicReference<ChannelPromise>();
    List<SecureChannelOpenedEvent> openedEvents = new ArrayList<>();

    var writeFailer =
        new ChannelOutboundHandlerAdapter() {
          @Override
          public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            sawVoidPromise.set(promise.isVoid());
            capturedPromise.set(promise);
            ReferenceCountUtil.release(msg);
            if (!promise.isVoid()) {
              promise.setFailure(new IOException("simulated write failure"));
            }
          }
        };

    var eventRecorder = new OpenedEventRecorder(openedEvents);
    var handler =
        new UascServerAsymmetricHandler(
            newConfig(10_000, 50),
            newApplicationContext(),
            TransportProfile.TCP_UASC_UABINARY,
            CHANNEL_PARAMETERS);

    var channel = new EmbeddedChannel(eventRecorder, writeFailer, handler);
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);

      channel.writeInbound(
          encodeOpenSecureChannelRequest(
              new ChunkEncoder(CHANNEL_PARAMETERS), SecurityTokenRequestType.Issue, 0L, 1L));
      channel.runPendingTasks();

      assertNotNull(capturedPromise.get(), "expected OpenSecureChannelResponse write");
      assertFalse(
          sawVoidPromise.get(), "OpenSecureChannelResponse must not be written on a voidPromise");
      assertFalse(
          channel.isOpen(), "channel must close when OpenSecureChannelResponse write fails");
      assertTrue(
          openedEvents.isEmpty(),
          "SecureChannelOpenedEvent must not fire when OpenSecureChannelResponse write fails");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // SecureChannelOpenedEvent must fire only after the initial OpenSecureChannelResponse write
  // completes successfully (disarming the reverse negotiation deadline), and must not fire again
  // on subsequent OpenSecureChannel renewals.
  @Test
  void secureChannelOpenedEventFiresOnceAfterInitialResponseWriteSucceeds() throws Exception {
    List<SecureChannelOpenedEvent> openedEvents = new ArrayList<>();
    var heldPromise = new AtomicReference<ChannelPromise>();

    var writeGate =
        new ChannelOutboundHandlerAdapter() {
          @Override
          public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            ReferenceCountUtil.release(msg);
            heldPromise.set(promise);
          }
        };

    var handler =
        new UascServerAsymmetricHandler(
            newConfig(10_000, 10_000),
            newApplicationContext(),
            TransportProfile.TCP_UASC_UABINARY,
            CHANNEL_PARAMETERS);

    var channel = new EmbeddedChannel();
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);
      channel.attr(UascServerHelloHandler.REVERSE_CONNECT_KEY).set(Boolean.TRUE);
      channel.pipeline().addLast(new OpenedEventRecorder(openedEvents));
      channel.pipeline().addLast(writeGate);
      channel.pipeline().addLast(handler);

      var clientEncoder = new ChunkEncoder(CHANNEL_PARAMETERS);

      channel.writeInbound(
          encodeOpenSecureChannelRequest(clientEncoder, SecurityTokenRequestType.Issue, 0L, 1L));
      channel.runPendingTasks();

      ChannelPromise issuePromise = heldPromise.getAndSet(null);
      assertNotNull(issuePromise, "expected held OpenSecureChannelResponse write promise");
      assertTrue(
          openedEvents.isEmpty(),
          "SecureChannelOpenedEvent must not fire before the response write succeeds");

      issuePromise.setSuccess();
      channel.runPendingTasks();

      assertEquals(List.of(new SecureChannelOpenedEvent(42L)), openedEvents);

      // Initial SecureChannel completion must cancel the reverse negotiation deadline.
      channel.advanceTimeBy(15_000, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      assertTrue(
          channel.isOpen(),
          "reverse negotiation deadline must be cancelled once SecureChannel opens");

      // Renewing the SecureChannel must not emit a second SecureChannelOpenedEvent.
      channel.writeInbound(
          encodeOpenSecureChannelRequest(clientEncoder, SecurityTokenRequestType.Renew, 42L, 2L));
      channel.runPendingTasks();

      ChannelPromise renewPromise = heldPromise.getAndSet(null);
      assertNotNull(renewPromise, "expected held renewal OpenSecureChannelResponse write promise");
      renewPromise.setSuccess();
      channel.runPendingTasks();

      assertTrue(channel.isOpen());
      assertEquals(
          1, openedEvents.size(), "SecureChannelOpenedEvent must not fire on SecureChannel Renew");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // An aborted initial OpenSecureChannel message leaves the channel open; the reverse negotiation
  // deadline must remain armed so a peer cannot stall the target by repeatedly sending aborts.
  @Test
  void abortedOpenSecureChannelDoesNotDisarmReverseNegotiationDeadline() throws Exception {
    var handler =
        new UascServerAsymmetricHandler(
            newConfig(10_000, 10_000),
            newApplicationContext(),
            TransportProfile.TCP_UASC_UABINARY,
            CHANNEL_PARAMETERS);

    var channel = new EmbeddedChannel();
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);
      channel.attr(UascServerHelloHandler.REVERSE_CONNECT_KEY).set(Boolean.TRUE);
      channel.pipeline().addLast(handler);

      channel.writeInbound(encodeAsymmetricAbortChunk(1L));
      channel.runPendingTasks();
      assertTrue(channel.isOpen());

      channel.advanceTimeBy(10_000, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();

      assertFalse(
          channel.isOpen(),
          "reverse negotiation deadline must still close channel after an aborted OPN");
      assertEquals(
          Boolean.TRUE,
          channel.attr(UascServerAsymmetricHandler.OPEN_SECURE_CHANNEL_TIMED_OUT_KEY).get());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  // A6: Once the reverse negotiation deadline commits TIMED_OUT and starts closing the channel,
  // an outbound handler flushing the buffered OpenSecureChannelResponse during close (making its
  // write promise succeed) must not fire SecureChannelOpenedEvent.
  @Test
  void flushOnCloseAfterDeadlineDoesNotFireSecureChannelOpenedEvent() throws Exception {
    List<SecureChannelOpenedEvent> openedEvents = new ArrayList<>();

    var holdUntilClose =
        new ChannelOutboundHandlerAdapter() {
          private Object heldMessage;
          private ChannelPromise heldPromise;

          @Override
          public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            heldMessage = msg;
            heldPromise = promise;
          }

          @Override
          public void flush(ChannelHandlerContext ctx) {
            // Defer flush until close(), mimicking CoalescingFlushHandler.close().
          }

          @Override
          public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
            if (heldMessage != null) {
              Object msg = heldMessage;
              ChannelPromise writePromise = heldPromise;
              heldMessage = null;
              heldPromise = null;
              ctx.writeAndFlush(msg, writePromise);
            }
            ctx.close(promise);
          }
        };

    var handler =
        new UascServerAsymmetricHandler(
            newConfig(10_000, 10_000),
            newApplicationContext(),
            TransportProfile.TCP_UASC_UABINARY,
            CHANNEL_PARAMETERS);

    var channel = new EmbeddedChannel();
    try {
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);
      channel.attr(UascServerHelloHandler.REVERSE_CONNECT_KEY).set(Boolean.TRUE);
      channel.pipeline().addLast(new OpenedEventRecorder(openedEvents));
      channel.pipeline().addLast(holdUntilClose);
      channel.pipeline().addLast(handler);

      channel.writeInbound(
          encodeOpenSecureChannelRequest(
              new ChunkEncoder(CHANNEL_PARAMETERS), SecurityTokenRequestType.Issue, 0L, 1L));
      channel.runPendingTasks();

      assertTrue(openedEvents.isEmpty());

      channel.advanceTimeBy(10_000, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();

      assertFalse(channel.isOpen());
      assertEquals(
          Boolean.TRUE,
          channel.attr(UascServerAsymmetricHandler.OPEN_SECURE_CHANNEL_TIMED_OUT_KEY).get());
      assertTrue(
          openedEvents.isEmpty(),
          "SecureChannelOpenedEvent must not fire after negotiation already timed out");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static ByteBuf encodeOpenSecureChannelRequest(
      ChunkEncoder chunkEncoder,
      SecurityTokenRequestType requestType,
      long channelId,
      long requestId)
      throws Exception {

    var clientChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
    clientChannel.setChannelId(channelId);

    var request =
        new OpenSecureChannelRequest(
            new RequestHeader(
                NodeId.NULL_VALUE,
                DateTime.now(),
                uint(requestId),
                uint(0),
                null,
                uint(10_000),
                null),
            uint(0),
            requestType,
            MessageSecurityMode.None,
            ByteString.NULL_VALUE,
            uint(60_000));

    ByteBuf body = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE)
          .setBuffer(body)
          .encodeMessage(null, request);

      ChunkEncoder.EncodedMessage encoded =
          chunkEncoder.encodeAsymmetric(
              clientChannel, requestId, body, MessageType.OpenSecureChannel);

      return encoded.getMessageChunks().get(0);
    } finally {
      body.release();
    }
  }

  private static ByteBuf encodeAsymmetricAbortChunk(long sequenceNumber) {
    ByteBuf buffer = Unpooled.buffer();
    buffer.writeMediumLE(MessageType.toMediumInt(MessageType.OpenSecureChannel));
    buffer.writeByte('A');
    int sizeIndex = buffer.writerIndex();
    buffer.writeIntLE(0);
    buffer.writeIntLE(0);
    AsymmetricSecurityHeader.encode(
        new AsymmetricSecurityHeader(
            SecurityPolicy.None.getUri(), ByteString.NULL_VALUE, ByteString.NULL_VALUE),
        buffer);
    SequenceHeader.encode(new SequenceHeader(sequenceNumber, 1L), buffer);
    buffer.writeIntLE((int) StatusCodes.Bad_RequestCancelledByClient);
    buffer.writeIntLE(-1); // null reason string
    buffer.setIntLE(sizeIndex, buffer.readableBytes());
    return buffer;
  }

  private static UascServerConfig newConfig(int helloDeadlineMs, int openSecureChannelDeadlineMs) {
    return new UascServerConfig() {
      @Override
      public UInteger getHelloDeadline() {
        return uint(helloDeadlineMs);
      }

      @Override
      public UInteger getOpenSecureChannelDeadline() {
        return uint(openSecureChannelDeadlineMs);
      }

      @Override
      public UInteger getMinimumSecureChannelLifetime() {
        return uint(60_000);
      }

      @Override
      public UInteger getMaximumSecureChannelLifetime() {
        return uint(60_000 * 60 * 24);
      }
    };
  }

  private static ServerApplicationContext newApplicationContext() {
    return new ServerApplicationContext() {
      private long nextChannelId = 42L;
      private long nextTokenId = 1L;

      @Override
      public List<EndpointDescription> getEndpointDescriptions() {
        return List.of(
            new EndpointDescription(
                ENDPOINT_URL,
                new ApplicationDescription(
                    "urn:test:server",
                    "urn:test:product",
                    LocalizedText.NULL_VALUE,
                    ApplicationType.Server,
                    null,
                    null,
                    new String[] {ENDPOINT_URL}),
                ByteString.NULL_VALUE,
                MessageSecurityMode.None,
                SecurityPolicy.None.getUri(),
                null,
                TransportProfile.TCP_UASC_UABINARY.getUri(),
                ubyte(0)));
      }

      @Override
      public CertificateManager getCertificateManager() {
        throw new UnsupportedOperationException();
      }

      @Override
      public EncodingContext getEncodingContext() {
        return DefaultEncodingContext.INSTANCE;
      }

      @Override
      public Long getNextSecureChannelId() {
        return nextChannelId++;
      }

      @Override
      public Long getNextSecureChannelTokenId() {
        return nextTokenId++;
      }

      @Override
      public CompletableFuture<UaResponseMessageType> handleServiceRequest(
          ServiceRequestContext context, UaRequestMessageType requestMessage) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException());
      }
    };
  }

  private static final class OpenedEventRecorder extends ChannelInboundHandlerAdapter {

    private final List<SecureChannelOpenedEvent> events;

    private OpenedEventRecorder(List<SecureChannelOpenedEvent> events) {
      this.events = events;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
      if (evt instanceof SecureChannelOpenedEvent opened) {
        events.add(opened);
      }
      super.userEventTriggered(ctx, evt);
    }
  }
}
