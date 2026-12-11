/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client.uasc;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.HashedWheelTimer;
import io.netty.util.ReferenceCountUtil;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteResponse;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** What the client message handler reports to a {@link UascMessageListener}. */
class UascClientMessageListenerTest {

  private static final long CHANNEL_ID = 1;
  private static final long PREVIOUS_TOKEN_ID = 1;
  private static final long CURRENT_TOKEN_ID = 2;

  private final HashedWheelTimer wheelTimer = new HashedWheelTimer();

  @AfterEach
  void stopTimer() {
    wheelTimer.stop();
  }

  // The TokenId comes from the response's chunk headers, not the channel's current token: after a
  // renewal the server may still answer with the previous token. The stats are read from the chunks
  // before the decoder takes them, so they cover every chunk of a multi-chunk response.
  @Test
  void multiChunkResponseIsReportedWithTheTokenInItsChunkHeaders() throws Exception {
    List<MessageStats> read = new ArrayList<>();
    EmbeddedChannel channel = newChannel(read);
    try {
      byte[] body = writeResponseBody();
      ByteBuf first = secureMessage('C', 1, Arrays.copyOfRange(body, 0, 10));
      ByteBuf last = secureMessage('F', 2, Arrays.copyOfRange(body, 10, body.length));
      int wireBytes = first.readableBytes() + last.readableBytes();

      channel.writeInbound(first);
      channel.writeInbound(last);

      UascResponse response = channel.readInbound();
      assertTrue(response.isSuccess());

      MessageStats stats = read.get(0);
      assertEquals(CHANNEL_ID, stats.secureChannelId());
      assertEquals(PREVIOUS_TOKEN_ID, stats.tokenId());
      assertEquals(2, stats.chunkCount());
      assertEquals(wireBytes, stats.wireBytes());
      assertEquals(body.length, stats.bodyBytes());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /**
   * A SecureMessage chunk for request 7 on SecureChannel 1 and the previous token, as
   * SecurityPolicy None frames it.
   */
  private static ByteBuf secureMessage(char chunkType, int sequenceNumber, byte[] body) {
    ByteBuf chunk = Unpooled.buffer();
    chunk.writeBytes(new byte[] {'M', 'S', 'G', (byte) chunkType});
    chunk.writeIntLE(24 + body.length);
    chunk.writeIntLE((int) CHANNEL_ID).writeIntLE((int) PREVIOUS_TOKEN_ID);
    chunk.writeIntLE(sequenceNumber).writeIntLE(7).writeBytes(body);
    return chunk;
  }

  private static byte[] writeResponseBody() {
    var response =
        new WriteResponse(
            new ResponseHeader(DateTime.now(), uint(1), StatusCode.GOOD, null, null, null),
            null,
            null);

    ByteBuf buffer = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE)
          .setBuffer(buffer)
          .encodeMessage(null, response);
      byte[] bytes = new byte[buffer.readableBytes()];
      buffer.readBytes(bytes);
      return bytes;
    } finally {
      buffer.release();
    }
  }

  /**
   * A {@link UascClientMessageHandler} whose listener records the stats of each response it reads,
   * with an open SecureChannel that uses SecurityPolicy None and has renewed its token once.
   */
  private EmbeddedChannel newChannel(List<MessageStats> read) throws Exception {
    var listener =
        new UascMessageListener() {
          @Override
          public void onResponseRead(
              long requestId, UaResponseMessageType response, MessageStats stats) {
            read.add(stats);
          }
        };

    var handler =
        new UascClientMessageHandler(
            config(listener),
            application(),
            new AtomicLong(1)::getAndIncrement,
            new CompletableFuture<>(),
            new ArrayList<>(),
            new ChannelParameters(65535, 65535, 8192, 0, 0, 65535, 8192, 0));

    var channel = new EmbeddedChannel(handler);
    channel.runPendingTasks();

    // Discard the OpenSecureChannel request, and install the SecureChannel it would have opened.
    Object outbound;
    while ((outbound = channel.readOutbound()) != null) {
      ReferenceCountUtil.release(outbound);
    }

    var secureChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
    secureChannel.setChannelId(CHANNEL_ID);
    secureChannel.setChannelSecurity(
        new ChannelSecurity(null, token(CURRENT_TOKEN_ID), null, token(PREVIOUS_TOKEN_ID)));
    secureChannel.setChannel(channel);

    Field field = UascClientMessageHandler.class.getDeclaredField("secureChannel");
    field.setAccessible(true);
    field.set(handler, secureChannel);

    return channel;
  }

  private static ChannelSecurityToken token(long tokenId) {
    return new ChannelSecurityToken(
        uint(CHANNEL_ID), uint(tokenId), DateTime.now(), uint(3_600_000));
  }

  private UascClientConfig config(UascMessageListener listener) {
    return new UascClientConfig() {
      @Override
      public UInteger getAcknowledgeTimeout() {
        return uint(60_000);
      }

      @Override
      public UInteger getChannelLifetime() {
        return uint(3_600_000);
      }

      @Override
      public HashedWheelTimer getWheelTimer() {
        return wheelTimer;
      }

      @Override
      public UascMessageListener getMessageListener() {
        return listener;
      }
    };
  }

  private static ClientApplicationContext application() {
    var endpoint =
        new EndpointDescription(
            "opc.tcp://localhost:0/test",
            new ApplicationDescription(
                "urn:eclipse:milo:test",
                "urn:eclipse:milo:test",
                LocalizedText.english("test"),
                ApplicationType.Client,
                null,
                null,
                null),
            ByteString.NULL_VALUE,
            MessageSecurityMode.None,
            SecurityPolicy.None.getUri(),
            null,
            null,
            ubyte(0));

    return new ClientApplicationContext() {
      @Override
      public EndpointDescription getEndpoint() {
        return endpoint;
      }

      @Override
      public Optional<CertificateIdentity> getCertificateIdentity(SecurityPolicyProfile profile) {
        return Optional.empty();
      }

      @Override
      public CertificateValidator getCertificateValidator() {
        return new CertificateValidator.InsecureCertificateValidator();
      }

      @Override
      public EncodingContext getEncodingContext() {
        return DefaultEncodingContext.INSTANCE;
      }

      @Override
      public UInteger getRequestTimeout() {
        return uint(60_000);
      }
    };
  }
}
