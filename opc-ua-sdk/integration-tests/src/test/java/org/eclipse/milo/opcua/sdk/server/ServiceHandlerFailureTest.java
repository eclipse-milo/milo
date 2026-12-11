/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaSession;
import org.eclipse.milo.opcua.sdk.server.servicesets.AttributeServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.SubscriptionServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultAttributeServiceSet;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.DelegatingSubscriptionServiceSet;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SubscriptionAcknowledgement;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A service set that fails without a StatusCode is a bug, but the server must still answer the
 * request. Otherwise the client waits until its request times out.
 */
class ServiceHandlerFailureTest extends AbstractClientServerTest {

  @Override
  protected TestServer createTestServer() throws Exception {
    TestServer testServer = TestServer.create();

    OpcUaServer server = testServer.getServer();

    for (EndpointConfig endpoint : server.getConfig().getEndpoints()) {
      server.addServiceSet(
          endpoint.getPath(), (AttributeServiceSet) new ThrowingAttributes(server));
      server.addServiceSet(
          endpoint.getPath(), (SubscriptionServiceSet) new ThrowingSubscriptions(server));
    }

    return testServer;
  }

  // The request task caught only UaException, so anything else escaped it and the request was
  // never answered. A Write that overflowed the stack while decoding its value (#2385) timed out
  // this way; the Error case keeps the catch from narrowing to Exception.
  @ParameterizedTest
  @ValueSource(strings = {"RuntimeException", "StackOverflowError"})
  void synchronousHandlerFailureIsAnsweredWithBadInternalError(String failure) throws Exception {
    UaServiceFaultException fault = fault(read(new NodeId(1, failure)));

    assertEquals(new StatusCode(StatusCodes.Bad_InternalError), fault.getStatusCode());
  }

  // Publish is handled asynchronously. A throw from the service set before it returns a future
  // escaped the request task the same way.
  @Test
  void asynchronousHandlerThrowIsAnsweredWithBadInternalError() throws Exception {
    UaServiceFaultException fault = fault(publish());

    assertEquals(new StatusCode(StatusCodes.Bad_InternalError), fault.getStatusCode());
  }

  private UaServiceFaultException fault(UaRequestMessageType request) {
    ExecutionException e =
        assertThrows(
            ExecutionException.class,
            () -> client.sendRequestAsync(request).get(10, TimeUnit.SECONDS));

    return assertInstanceOf(UaServiceFaultException.class, e.getCause());
  }

  private ReadRequest read(NodeId nodeId) throws Exception {
    return new ReadRequest(
        header(),
        0.0,
        TimestampsToReturn.Neither,
        new ReadValueId[] {
          new ReadValueId(nodeId, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE)
        });
  }

  private PublishRequest publish() throws Exception {
    return new PublishRequest(header(), new SubscriptionAcknowledgement[0]);
  }

  private RequestHeader header() throws Exception {
    OpcUaSession session = client.getSessionAsync().get(10, TimeUnit.SECONDS);

    return client.newRequestHeader(session.getAuthenticationToken());
  }

  /** Fails a Read whose first NodeId names the failure to throw. */
  private static final class ThrowingAttributes extends DefaultAttributeServiceSet {

    ThrowingAttributes(OpcUaServer server) {
      super(server);
    }

    @Override
    public ReadResponse onRead(ServiceRequestContext context, ReadRequest request)
        throws UaException {

      Object id = request.getNodesToRead()[0].getNodeId().getIdentifier();

      if ("RuntimeException".equals(id)) {
        throw new IllegalStateException("service set bug");
      } else if ("StackOverflowError".equals(id)) {
        throw new StackOverflowError();
      } else {
        return super.onRead(context, request);
      }
    }
  }

  /** Throws from every Publish before returning a future. */
  private static final class ThrowingSubscriptions extends DelegatingSubscriptionServiceSet {

    ThrowingSubscriptions(OpcUaServer server) {
      super(server);
    }

    @Override
    public CompletableFuture<PublishResponse> onPublish(
        ServiceRequestContext context, PublishRequest request) {

      throw new IllegalStateException("service set bug");
    }
  }
}
