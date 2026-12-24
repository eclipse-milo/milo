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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.channel.ServerSecureChannel;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.GetEndpointsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.Test;

class UascServiceRequestHandlerTest {

  private static final String ENDPOINT_URL = "opc.tcp://localhost:4840";

  // A service handler that completes with neither a response nor a failure breaks its contract,
  // but the client must still be answered. Building the ServiceFault used to throw a
  // NullPointerException from UaException.extractStatusCode(null) inside a callback whose failure
  // nothing read, so no response was written and the client waited for its request timeout.
  @Test
  void requestCompletedWithoutAResponseIsAnsweredWithBadInternalError() {
    var response = new CompletableFuture<UaResponseMessageType>();
    var channel = new EmbeddedChannel(new UascServiceRequestHandler(application(response)));

    try {
      channel.writeInbound(request(channel, 42L, 7L));
      assertNull(channel.readOutbound(), "nothing is written before the handler completes");

      response.complete(null);

      UascServiceResponse answer = channel.readOutbound();
      assertNotNull(answer, "the request was answered");

      ServiceFault fault = assertInstanceOf(ServiceFault.class, answer.getResponseMessage());
      assertEquals(
          new StatusCode(StatusCodes.Bad_InternalError),
          fault.getResponseHeader().getServiceResult());
      assertEquals(uint(42), fault.getResponseHeader().getRequestHandle());
      assertEquals(7L, answer.getRequestId());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static UascServiceRequest request(
      EmbeddedChannel channel, long requestHandle, long requestId) {

    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(requestHandle), uint(0), null, uint(0), null);

    return new UascServiceRequest(
        ENDPOINT_URL,
        TransportProfile.TCP_UASC_UABINARY,
        channel,
        new ServerSecureChannel(),
        null,
        new GetEndpointsRequest(header, ENDPOINT_URL, null, null),
        requestId);
  }

  private static ServerApplicationContext application(
      CompletableFuture<UaResponseMessageType> response) {

    return new ServerApplicationContext() {
      @Override
      public List<EndpointDescription> getEndpointDescriptions() {
        return List.of();
      }

      @Override
      public CertificateManager getCertificateManager() {
        throw new AssertionError("not used by service dispatch");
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
        return 1L;
      }

      @Override
      public CompletableFuture<UaResponseMessageType> handleServiceRequest(
          ServiceRequestContext context, UaRequestMessageType request) {

        return response;
      }
    };
  }
}
