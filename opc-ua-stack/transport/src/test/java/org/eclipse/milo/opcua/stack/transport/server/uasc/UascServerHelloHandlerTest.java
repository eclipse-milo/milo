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
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.Test;

class UascServerHelloHandlerTest {

  // A server transport may install the handler on a channel that is already active, as a WebSocket
  // server does after the HTTP upgrade. channelActive() has fired by then and never reaches the
  // handler, so the Hello deadline must still be armed, or a peer that never sends Hello holds the
  // channel open for ever.
  @Test
  void helloDeadlineClosesChannelWhenHandlerIsAddedToActiveChannel() {
    var channel = new EmbeddedChannel();

    try {
      channel
          .pipeline()
          .addLast(
              new UascServerHelloHandler(
                  config(1), application(), TransportProfile.WSS_UASC_UABINARY));

      channel.advanceTimeBy(1, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();

      assertFalse(channel.isOpen(), "no Hello within the deadline must close the channel");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static UascServerConfig config(long helloDeadlineMs) {
    return new UascServerConfig() {
      @Override
      public UInteger getHelloDeadline() {
        return uint(helloDeadlineMs);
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
  }

  private static ServerApplicationContext application() {
    return new ServerApplicationContext() {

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
        throw new UnsupportedOperationException();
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
}
