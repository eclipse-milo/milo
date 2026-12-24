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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder.EncodedMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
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
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.SecurityTokenRequestType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.Test;

/**
 * The server closes a SecureChannel that isn't renewed. These tests run the channel's handlers on
 * an {@link EmbeddedChannel} whose clock is frozen and moved by hand, so the close can be pinned to
 * the millisecond.
 */
class UascServerSecureChannelLifetimeTest {

  private static final String ENDPOINT_URL = "opc.tcp://localhost:4840";

  private static final long LIFETIME = 10_000L;

  // Part 4 5.6.2.1: the overlap is a quarter of the lifetime.
  private static final long CLOSE_AFTER = LIFETIME + LIFETIME / 4;

  private static final ChannelParameters CHANNEL_PARAMETERS =
      new ChannelParameters(8192, 8192, 8192, 16, 8192, 8192, 8192, 16);

  // Part 4 5.6.2.1: "Each SecureChannel exists until it is explicitly closed or until the last
  // token has expired and the overlap period has elapsed." A close a little early or late, or one
  // run off the channel's event loop, fails here.
  @Test
  void secureChannelClosesOnceLastTokenAndOverlapHaveExpired() throws Exception {
    var client = new Client();

    client.openSecureChannel(SecurityTokenRequestType.Issue);

    client.advanceTimeBy(CLOSE_AFTER - 1);
    assertTrue(client.isOpen(), "server closed the SecureChannel before the overlap elapsed");

    client.advanceTimeBy(1);
    assertFalse(client.isOpen(), "server kept the SecureChannel open after the overlap elapsed");
  }

  // A Renew in the last millisecond of the overlap renews the channel, and the next close counts
  // from the renewed token.
  @Test
  void renewAtEndOfOverlapRestartsLifetime() throws Exception {
    var client = new Client();

    ChannelSecurityToken issued = client.openSecureChannel(SecurityTokenRequestType.Issue);

    client.advanceTimeBy(CLOSE_AFTER - 1);
    ChannelSecurityToken renewed = client.openSecureChannel(SecurityTokenRequestType.Renew);

    assertEquals(issued.getChannelId(), renewed.getChannelId());

    client.advanceTimeBy(CLOSE_AFTER - 1);
    assertTrue(client.isOpen(), "server closed the SecureChannel before the overlap elapsed");

    client.advanceTimeBy(1);
    assertFalse(client.isOpen(), "server kept the SecureChannel open after the overlap elapsed");
  }

  /** An unsecured client of a server's asymmetric handler, on an {@link EmbeddedChannel}. */
  private static final class Client {

    private final EmbeddedChannel channel;

    private final ClientSecureChannel secureChannel =
        new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);

    private final ChunkEncoder chunkEncoder = new ChunkEncoder(CHANNEL_PARAMETERS);

    private long lastRequestId = 0L;

    Client() {
      channel =
          new EmbeddedChannel(
              new UascServerAsymmetricHandler(
                  config(), application(), TransportProfile.TCP_UASC_UABINARY, CHANNEL_PARAMETERS));
      channel.attr(UascServerHelloHandler.ENDPOINT_URL_KEY).set(ENDPOINT_URL);
      channel.freezeTime();
    }

    ChannelSecurityToken openSecureChannel(SecurityTokenRequestType requestType) throws Exception {

      long requestId = ++lastRequestId;

      var request =
          new OpenSecureChannelRequest(
              new RequestHeader(
                  NodeId.NULL_VALUE,
                  DateTime.now(),
                  uint(requestId),
                  uint(0),
                  null,
                  uint(5_000),
                  null),
              uint(0),
              requestType,
              MessageSecurityMode.None,
              ByteString.NULL_VALUE,
              uint(LIFETIME));

      ByteBuf messageBuffer = Unpooled.buffer();
      try {
        var binaryEncoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);
        binaryEncoder.setBuffer(messageBuffer);
        binaryEncoder.encodeMessage(null, request);

        EncodedMessage encodedMessage =
            chunkEncoder.encodeAsymmetric(
                secureChannel, requestId, messageBuffer, MessageType.OpenSecureChannel);

        for (ByteBuf chunk : encodedMessage.getMessageChunks()) {
          channel.writeInbound(chunk);
        }
      } finally {
        messageBuffer.release();
      }

      ByteBuf response = channel.readOutbound();
      assertEquals(
          MessageType.OpenSecureChannel,
          MessageType.fromMediumInt(response.getMediumLE(response.readerIndex())),
          "server did not answer the OpenSecureChannel request");

      var chunkDecoder =
          new ChunkDecoder(CHANNEL_PARAMETERS, DefaultEncodingContext.INSTANCE.getEncodingLimits());
      ByteBuf message =
          chunkDecoder.decodeAsymmetric(secureChannel, List.of(response)).getMessage();

      try {
        var binaryDecoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
        var decoded =
            (OpenSecureChannelResponse) binaryDecoder.setBuffer(message).decodeMessage(null);

        ChannelSecurityToken token = decoded.getSecurityToken();
        secureChannel.setChannelId(token.getChannelId().longValue());
        return token;
      } finally {
        message.release();
      }
    }

    /** Moves the channel's clock forward and runs the tasks that came due. */
    void advanceTimeBy(long millis) {
      channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
      channel.runPendingTasks();
    }

    boolean isOpen() {
      return channel.isOpen();
    }
  }

  private static UascServerConfig config() {
    return new UascServerConfig() {
      @Override
      public UInteger getHelloDeadline() {
        return uint(0);
      }

      @Override
      public UInteger getMinimumSecureChannelLifetime() {
        return uint(LIFETIME);
      }

      @Override
      public UInteger getMaximumSecureChannelLifetime() {
        return uint(LIFETIME);
      }
    };
  }

  private static ServerApplicationContext application() {
    var tokenIds = new AtomicLong(1L);

    return new ServerApplicationContext() {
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
        return 1L;
      }

      @Override
      public Long getNextSecureChannelTokenId() {
        return tokenIds.getAndIncrement();
      }

      @Override
      public CompletableFuture<UaResponseMessageType> handleServiceRequest(
          ServiceRequestContext context, UaRequestMessageType requestMessage) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException());
      }
    };
  }
}
