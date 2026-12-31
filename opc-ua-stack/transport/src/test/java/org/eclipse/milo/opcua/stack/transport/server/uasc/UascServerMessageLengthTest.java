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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.channel.ServerSecureChannel;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Part 6 §7.1.2.2: MessageSize includes the 8 bytes of the message header. Each server handler that
 * splits its input into messages must enforce that lower bound.
 *
 * <p>The tests send an Acknowledge, which no server handler accepts. A handler that accepts its
 * length reports {@code Bad_TcpMessageTypeInvalid}, so {@code Bad_DecodingError} can only come from
 * the length check.
 */
class UascServerMessageLengthTest {

  private static final ChannelParameters CHANNEL_PARAMETERS =
      new ChannelParameters(8192, 8192, 8192, 16, 8192, 8192, 8192, 16);

  // Without the check the symmetric handler passes the short message on and the channel stays open.
  @ParameterizedTest(name = "{0}, length {1}")
  @MethodSource("lengthsShorterThanHeader")
  void lengthShorterThanHeaderClosesChannelWithDecodingError(Pipeline pipeline, int messageLength)
      throws Exception {

    assertEquals(StatusCodes.Bad_DecodingError, errorFor(pipeline, messageLength));
  }

  static Stream<Arguments> lengthsShorterThanHeader() {
    return Stream.of(Pipeline.values())
        .flatMap(
            pipeline -> IntStream.range(0, 8).mapToObj(length -> Arguments.of(pipeline, length)));
  }

  // The lower bound is inclusive, so a message that is only a header gets as far as its type.
  @ParameterizedTest
  @EnumSource(Pipeline.class)
  void lengthEqualToHeaderPassesLengthCheck(Pipeline pipeline) throws Exception {
    assertEquals(StatusCodes.Bad_TcpMessageTypeInvalid, errorFor(pipeline, 8));
  }

  /**
   * Send an Acknowledge header that declares {@code messageLength}, check that the server closes
   * the channel, and return the status code of the Error it sent first.
   */
  private static long errorFor(Pipeline pipeline, int messageLength) throws UaException {
    var channel = new EmbeddedChannel(pipeline.newHandlers());

    try {
      channel.writeInbound(
          Unpooled.buffer(8).writeBytes(new byte[] {'A', 'C', 'K', 'F'}).writeIntLE(messageLength));
      channel.runPendingTasks();

      assertFalse(channel.isOpen(), "the server must close the channel");

      ByteBuf error = channel.readOutbound();
      assertNotNull(error, "the server must send an Error before it closes the channel");

      try {
        return TcpMessageDecoder.decodeError(error).getError().value();
      } finally {
        error.release();
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** The handlers that decode messages in each phase of a server connection. */
  private enum Pipeline {
    HELLO {
      @Override
      ChannelHandler[] newHandlers() {
        return new ChannelHandler[] {
          new UascServerHelloHandler(CONFIG, APPLICATION, TransportProfile.TCP_UASC_UABINARY)
        };
      }
    },

    ASYMMETRIC {
      @Override
      ChannelHandler[] newHandlers() {
        return new ChannelHandler[] {newAsymmetricHandler()};
      }
    },

    // The asymmetric handler stays behind the symmetric handler and sends its errors.
    SYMMETRIC {
      @Override
      ChannelHandler[] newHandlers() {
        var symmetricHandler =
            new UascServerSymmetricHandler(
                CONFIG,
                APPLICATION,
                TransportProfile.TCP_UASC_UABINARY,
                CHANNEL_PARAMETERS,
                new ChunkEncoder(CHANNEL_PARAMETERS),
                new ChunkDecoder(CHANNEL_PARAMETERS, EncodingLimits.DEFAULT),
                new ServerSecureChannel(),
                new SecurityTokenDeadlines());

        return new ChannelHandler[] {symmetricHandler, newAsymmetricHandler()};
      }
    };

    abstract ChannelHandler[] newHandlers();

    private static UascServerAsymmetricHandler newAsymmetricHandler() {
      return new UascServerAsymmetricHandler(
          CONFIG, APPLICATION, TransportProfile.TCP_UASC_UABINARY, CHANNEL_PARAMETERS);
    }
  }

  private static final UascServerConfig CONFIG =
      new UascServerConfig() {
        @Override
        public UInteger getHelloDeadline() {
          return uint(60_000);
        }

        @Override
        public UInteger getMinimumSecureChannelLifetime() {
          return uint(60_000);
        }

        @Override
        public UInteger getMaximumSecureChannelLifetime() {
          return uint(3_600_000);
        }
      };

  private static final ServerApplicationContext APPLICATION =
      new ServerApplicationContext() {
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
          return DefaultEncodingContext.INSTANCE;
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
