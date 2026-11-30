/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaSession;
import org.eclipse.milo.opcua.sdk.client.ServiceFaultListener;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.UaSession;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.junit.jupiter.api.Test;

class StaleSessionFaultTest {

  private static final long TIMEOUT_SECONDS = 10;

  /**
   * A session fault answers the Session the request named (Part 4 §7.32, authenticationToken). When
   * that is an earlier Session, the fault says nothing about the current one, which must stay
   * Active instead of going through ReactivatingWait and a needless re-activation.
   */
  @Test
  void faultOnAnEarlierSessionsRequestLeavesTheCurrentSessionActive() throws Exception {
    TestServer testServer = TestServer.create();
    OpcUaServer server = testServer.getServer();
    server.startup().get();

    OpcUaClient client = TestClient.create(server, cfg -> {});

    try {
      client.connect();
      OpcUaSession earlier = client.getSession();

      client.disconnect();
      client.connect();
      OpcUaSession current = client.getSession();

      assertNotEquals(
          earlier.getAuthenticationToken(),
          current.getAuthenticationToken(),
          "precondition: reconnecting did not create a new Session");

      var inactive = new CopyOnWriteArrayList<UaSession>();
      client.addSessionActivityListener(
          new SessionActivityListener() {
            @Override
            public void onSessionInactive(UaSession session) {
              inactive.add(session);
            }
          });

      // Fault listeners run in registration order, so once this one sees the fault the Session
      // FSM's own listener has already handed it to the FSM.
      var faultDelivered = new CountDownLatch(1);
      client.addFaultListener(
          new ServiceFaultListener() {
            @Override
            public void onServiceFault(ServiceFault serviceFault) {
              faultDelivered.countDown();
            }
          });

      var staleRead =
          new ReadRequest(
              client.newRequestHeader(earlier.getAuthenticationToken()),
              0.0,
              TimestampsToReturn.Neither,
              new ReadValueId[] {
                new ReadValueId(
                    NodeIds.Server_ServerStatus_State, AttributeId.Value.uid(), null, null)
              });

      ExecutionException e =
          assertThrows(
              ExecutionException.class,
              () -> client.sendRequestAsync(staleRead).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      UaServiceFaultException fault = assertInstanceOf(UaServiceFaultException.class, e.getCause());
      assertEquals(
          StatusCodes.Bad_SessionIdInvalid,
          fault.getStatusCode().value(),
          "precondition: the Server did not reject the earlier Session's token");

      assertTrue(faultDelivered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

      // Events are handled in order, so this reports the state the fault left the FSM in.
      var stateAfterFault = new CompletableFuture<State>();
      client.getSessionFsm().getFsm().fireEvent(new Event.GetSession(), stateAfterFault::complete);

      assertEquals(State.Active, stateAfterFault.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
      assertTrue(inactive.isEmpty(), "onSessionInactive: " + inactive);
    } finally {
      client.disconnect();
      testServer.getServer().shutdown().get();
    }
  }
}
