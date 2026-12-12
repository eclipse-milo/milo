/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.subscriptions;

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfigBuilder;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateResult;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsResponse;
import org.junit.jupiter.api.Test;

class MonitoredItemTransferQuotaTest extends AbstractClientServerTest {

  @Override
  protected TestServer createTestServer() throws Exception {
    return TestServer.create(
        new OpcUaServerConfigLimits() {
          @Override
          public UInteger getMaxMonitoredItemsPerSession() {
            return uint(3);
          }
        });
  }

  @Override
  protected void customizeClientConfig(OpcUaClientConfigBuilder builder) {
    builder.setIdentityProvider(new UsernameProvider("user1", "password"));
  }

  // Transfer used to leave the items out of the receiving Session's count. Deleting one then
  // freed a slot that the Session had never charged against its limit.
  @Test
  void transferredItemsCountAgainstTheReceivingSessionUntilDeleted() throws UaException {
    OpcUaClient receiver = TestClient.create(server, this::customizeClientConfig);
    try {
      receiver.connect();

      UInteger transferred = createSubscription(client);
      MonitoredItemCreateResult first = createItem(client, transferred);
      assertEquals(StatusCode.GOOD, first.getStatusCode());
      assertEquals(StatusCode.GOOD, createItem(client, transferred).getStatusCode());

      UInteger existing = createSubscription(receiver);
      assertEquals(StatusCode.GOOD, createItem(receiver, existing).getStatusCode());

      TransferSubscriptionsResponse transfer =
          receiver.transferSubscriptions(List.of(transferred), false);
      assertEquals(StatusCode.GOOD, requireNonNull(transfer.getResults())[0].getStatusCode());
      assertEquals(3, server.getMonitoredItemCount().get());

      var limit = new StatusCode(StatusCodes.Bad_TooManyMonitoredItems);
      assertEquals(limit, createItem(receiver, existing).getStatusCode());

      DeleteMonitoredItemsResponse deletion =
          receiver.deleteMonitoredItems(transferred, List.of(first.getMonitoredItemId()));
      assertEquals(StatusCode.GOOD, requireNonNull(deletion.getResults())[0]);
      assertEquals(StatusCode.GOOD, createItem(receiver, existing).getStatusCode());
      assertEquals(limit, createItem(receiver, existing).getStatusCode());
    } finally {
      receiver.disconnect();
    }
  }

  private static UInteger createSubscription(OpcUaClient client) throws UaException {
    return client
        .createSubscription(1000.0, uint(300), uint(10), uint(0), true, ubyte(0))
        .getSubscriptionId();
  }

  private static MonitoredItemCreateResult createItem(OpcUaClient client, UInteger subscriptionId)
      throws UaException {
    var readValueId =
        new ReadValueId(
            NodeIds.Server_ServerStatus_CurrentTime,
            AttributeId.Value.uid(),
            null,
            QualifiedName.NULL_VALUE);
    var request =
        new MonitoredItemCreateRequest(
            readValueId,
            MonitoringMode.Disabled,
            new MonitoringParameters(uint(1), 0.0, null, uint(1), true));

    return requireNonNull(
        client
            .createMonitoredItems(subscriptionId, TimestampsToReturn.Both, List.of(request))
            .getResults())[0];
  }
}
