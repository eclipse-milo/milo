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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.HashedWheelTimer;
import io.netty.util.ReferenceCountUtil;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A request or response the client can't encode or decode fails alone. The channel stays open and
 * the other requests on it are unaffected.
 */
class UascClientMessageFailureTest {

  private final HashedWheelTimer wheelTimer = new HashedWheelTimer();

  @AfterEach
  void stopTimer() {
    wheelTimer.stop();
  }

  // Part 6 §7.1.2.4: the client aborts a request over the server's MaxChunkCount with
  // Bad_RequestTooLarge. Nothing has been sent, so only that request fails. The client used to
  // report Bad_EncodingLimitsExceeded and close the channel, failing every request on it.
  @Test
  void requestOverServerMaxChunkCountFailsAloneWithRequestTooLarge() throws Exception {
    var fixture = new Fixture(new ChannelParameters(65535, 65535, 8192, 0, 0, 65535, 8192, 1));
    try {
      fixture.channel.writeOutbound(new UascRequest(7, writeRequest(20_000)));

      assertEquals(new StatusCode(StatusCodes.Bad_RequestTooLarge), fixture.sendFailure(7));
      assertTrue(fixture.channel.isOpen(), "a request refused before it is sent fails alone");

      fixture.channel.writeOutbound(new UascRequest(8, writeRequest(100)));

      ByteBuf next = fixture.channel.readOutbound();
      assertNotNull(next, "the next request is sent on the same channel");
      next.release();
    } finally {
      fixture.close();
    }
  }

  private static WriteRequest writeRequest(int byteStringLength) {
    return new WriteRequest(
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(60_000), null),
        new WriteValue[] {
          new WriteValue(
              NodeId.parse("ns=2;s=Value"),
              uint(13),
              null,
              DataValue.valueOnly(new Variant(ByteString.of(new byte[byteStringLength]))))
        });
  }

  /**
   * A {@link UascClientMessageHandler} with an open SecureChannel that uses SecurityPolicy None,
   * and a handler after it that records the send failures it reports.
   */
  private final class Fixture {

    final EmbeddedChannel channel = new EmbeddedChannel();
    final List<UascResponse> sendFailures = new ArrayList<>();

    Fixture(ChannelParameters parameters) throws Exception {
      var handler =
          new UascClientMessageHandler(
              config(),
              application(),
              new AtomicLong(1)::getAndIncrement,
              new CompletableFuture<>(),
              new ArrayList<>(),
              parameters);

      channel.pipeline().addLast(handler);
      channel
          .pipeline()
          .addLast(
              new ChannelInboundHandlerAdapter() {
                @Override
                public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                  if (evt instanceof UascResponse response) {
                    sendFailures.add(response);
                  }
                }
              });
      channel.runPendingTasks();

      // Discard the OpenSecureChannel request, and install the SecureChannel it would have opened.
      Object outbound;
      while ((outbound = channel.readOutbound()) != null) {
        ReferenceCountUtil.release(outbound);
      }

      var secureChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
      secureChannel.setChannelId(1L);
      secureChannel.setChannelSecurity(
          new ChannelSecurity(
              null, new ChannelSecurityToken(uint(1), uint(1), DateTime.now(), uint(3_600_000))));
      secureChannel.setChannel(channel);

      Field field = UascClientMessageHandler.class.getDeclaredField("secureChannel");
      field.setAccessible(true);
      field.set(handler, secureChannel);
    }

    StatusCode sendFailure(long requestId) {
      return sendFailures.stream()
          .filter(response -> response.getRequestId() == requestId)
          .findFirst()
          .map(response -> response.getException().getStatusCode())
          .orElseThrow(() -> new AssertionError("no send failure for requestId=" + requestId));
    }

    void close() {
      channel.finishAndReleaseAll();
    }
  }

  private UascClientConfig config() {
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
