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
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfigBuilder;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.DefaultAccessController;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsResponse;
import org.junit.jupiter.api.Test;

/** A CreateMonitoredItems that a TransferSubscriptions of its Subscription overtakes. */
class CreateMonitoredItemsTransferRaceTest extends AbstractClientServerTest {

  private static final String USER = "user1";
  private static final String PASSWORD = "password";

  private final AtomicBoolean pauseNextEventItemCheck = new AtomicBoolean(false);
  private final CountDownLatch checking = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);

  @Override
  protected TestServer createTestServer() throws Exception {
    return TestServer.create(b -> b.setAccessControllerFactory(PausingAccessController::new));
  }

  @Override
  protected void customizeClientConfig(OpcUaClientConfigBuilder configBuilder) {
    configBuilder.setIdentityProvider(new UsernameProvider(USER, PASSWORD));
  }

  /**
   * CreateMonitoredItems checks and builds its items for the Session that sent it before it adds
   * them to the Subscription. A TransferSubscriptions can move the Subscription to another Session
   * in between. Items built for the first Session must not join it there: an event item would check
   * Events for the first Session and publish them to the other. The creation is answered as if it
   * had arrived after the transfer, and its items' quota is released.
   */
  @Test
  void aCreationOvertakenByATransferAddsNoItems() throws Exception {
    OpcUaClient otherClient =
        TestClient.create(
            server, cfg -> cfg.setIdentityProvider(new UsernameProvider(USER, PASSWORD)));

    try {
      otherClient.connect();

      var subscription = new OpcUaSubscription(client);
      subscription.create();
      UInteger subscriptionId = subscription.getSubscriptionId().orElseThrow();
      long itemsBefore = server.getMonitoredItemCount().get();

      // Hold the creation after it has checked access for its item, before it adds the item.
      pauseNextEventItemCheck.set(true);
      CompletableFuture<CreateMonitoredItemsResponse> creation =
          client.createMonitoredItemsAsync(
              subscriptionId, TimestampsToReturn.Both, List.of(eventItemRequest()));
      assertTrue(checking.await(10, SECONDS), "the creation checked access for its item");

      TransferSubscriptionsResponse transfer =
          otherClient.transferSubscriptions(List.of(subscriptionId), false);
      assertEquals(StatusCode.GOOD, requireNonNull(transfer.getResults())[0].getStatusCode());

      release.countDown();
      CreateMonitoredItemsResponse response = creation.get(10, SECONDS);

      assertEquals(
          StatusCodes.Bad_SubscriptionIdInvalid,
          requireNonNull(response.getResults())[0].getStatusCode().getValue(),
          "the creation is answered as if it came after the transfer");

      Subscription transferred = server.getSubscriptions().get(subscriptionId);
      assertNotNull(transferred);
      assertEquals(Map.of(), transferred.getMonitoredItems(), "no item joined the Subscription");
      assertEquals(itemsBefore, server.getMonitoredItemCount().get(), "the quota is released");
    } finally {
      release.countDown();
      otherClient.disconnect();
    }
  }

  private MonitoredItemCreateRequest eventItemRequest() {
    var message =
        new SimpleAttributeOperand(
            NodeIds.BaseEventType,
            new QualifiedName[] {new QualifiedName(0, "Message")},
            AttributeId.Value.uid(),
            null);

    var filter = new EventFilter(new SimpleAttributeOperand[] {message}, new ContentFilter(null));

    return new MonitoredItemCreateRequest(
        new ReadValueId(
            NodeIds.Server, AttributeId.EventNotifier.uid(), null, QualifiedName.NULL_VALUE),
        MonitoringMode.Reporting,
        new MonitoringParameters(
            uint(1),
            0.0,
            ExtensionObject.encode(client.getStaticEncodingContext(), filter),
            uint(10),
            true));
  }

  /** The default controller, pausing in the next read check of an event item once armed. */
  private final class PausingAccessController extends DefaultAccessController {

    PausingAccessController(OpcUaServer server) {
      super(server);
    }

    @Override
    public Map<ReadValueId, AccessResult> checkReadAccess(
        Session session, List<ReadValueId> readValueIds) {

      Map<ReadValueId, AccessResult> results = super.checkReadAccess(session, readValueIds);

      boolean eventItem =
          readValueIds.stream()
              .anyMatch(r -> AttributeId.EventNotifier.uid().equals(r.getAttributeId()));

      if (eventItem && pauseNextEventItemCheck.compareAndSet(true, false)) {
        checking.countDown();

        try {
          release.await(10, SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }

      return results;
    }
  }
}
