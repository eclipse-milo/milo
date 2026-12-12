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
import org.eclipse.milo.opcua.stack.core.UaRuntimeException;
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
 * A service set that fails without a Bad StatusCode is a bug, but the server must still answer the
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

  // Part 4 §5.3 and §7.34: a failed service returns a ServiceFault with a Bad service result. A
  // failure that carried a Good status was passed through, so the ServiceFault claimed success.
  @Test
  void handlerFailureWithGoodStatusIsAnsweredWithBadInternalError() throws Exception {
    UaServiceFaultException fault = fault(read(new NodeId(1, "GoodStatus")));

    assertEquals(new StatusCode(StatusCodes.Bad_InternalError), fault.getStatusCode());
  }

  // Logging a failure whose getMessage() throws makes the logger throw too. The server logged
  // before answering, so the request was never answered and the client got Bad_Timeout.
  @Test
  void handlerFailureWhoseMessageThrowsIsAnsweredWithBadInternalError() throws Exception {
    UaServiceFaultException fault = fault(read(new NodeId(1, "MessageThrows")));

    assertEquals(new StatusCode(StatusCodes.Bad_InternalError), fault.getStatusCode());
  }

  // Publish is handled asynchronously. A throw from the service set before it returns a future
  // escaped the request task the same way.
  @Test
  void asynchronousHandlerThrowIsAnsweredWithBadInternalError() throws Exception {
    UaServiceFaultException fault = fault(publish("Throw"));

    assertEquals(new StatusCode(StatusCodes.Bad_InternalError), fault.getStatusCode());
  }

  // A Publish future that failed without a StatusCode was answered by the transport's fallback,
  // Bad_UnexpectedError. It gets Bad_InternalError like a thrown failure, which only the handler
  // future's failure path decides; the catch around the handler call never sees it.
  @Test
  void asynchronousHandlerFailedFutureIsAnsweredWithBadInternalError() throws Exception {
    UaServiceFaultException fault = fault(publish("FailedFuture"));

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

  /** A Publish whose AuditEntryId names how the service set fails it. */
  private PublishRequest publish(String failure) throws Exception {
    RequestHeader header = header();

    var tagged =
        new RequestHeader(
            header.getAuthenticationToken(),
            header.getTimestamp(),
            header.getRequestHandle(),
            header.getReturnDiagnostics(),
            failure,
            header.getTimeoutHint(),
            header.getAdditionalHeader());

    return new PublishRequest(tagged, new SubscriptionAcknowledgement[0]);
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
      } else if ("GoodStatus".equals(id)) {
        throw new UaRuntimeException(StatusCodes.Good);
      } else if ("MessageThrows".equals(id)) {
        throw new IllegalStateException() {
          @Override
          public String getMessage() {
            throw new IllegalArgumentException("getMessage() failed");
          }
        };
      } else {
        return super.onRead(context, request);
      }
    }
  }

  /**
   * Fails every Publish: through the returned future if its AuditEntryId is "FailedFuture",
   * otherwise by throwing before it returns a future.
   */
  private static final class ThrowingSubscriptions extends DelegatingSubscriptionServiceSet {

    ThrowingSubscriptions(OpcUaServer server) {
      super(server);
    }

    @Override
    public CompletableFuture<PublishResponse> onPublish(
        ServiceRequestContext context, PublishRequest request) {

      var failure = new IllegalStateException("service set bug");

      if ("FailedFuture".equals(request.getRequestHeader().getAuditEntryId())) {
        return CompletableFuture.failedFuture(failure);
      } else {
        throw failure;
      }
    }
  }
}
