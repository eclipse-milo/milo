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
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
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
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventNotificationList;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsResponse;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Ownership changes during item creation, overlapping transfers and queued Event delivery. */
class CreateMonitoredItemsTransferRaceTest extends AbstractClientServerTest {

  private static final String USER = "user1";
  private static final String PASSWORD = "password";

  private static final ReadValueId START_TIME =
      new ReadValueId(
          NodeIds.Server_ServerStatus_StartTime,
          AttributeId.Value.uid(),
          null,
          QualifiedName.NULL_VALUE);

  /** The read check to hold next, if any. The test class shares one server for all its tests. */
  private final AtomicReference<Pause> armed = new AtomicReference<>();

  private volatile @Nullable NodeId restrictedSession;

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
    OpcUaClient otherClient = newClient();
    Pause pause = null;

    try {
      otherClient.connect();

      var subscription = new OpcUaSubscription(client);
      subscription.create();
      UInteger subscriptionId = subscription.getSubscriptionId().orElseThrow();
      long itemsBefore = server.getMonitoredItemCount().get();

      // Hold the creation after it has checked access for its item, before it adds the item.
      pause =
          arm(
              (session, readValueIds) ->
                  readValueIds.stream()
                      .anyMatch(r -> AttributeId.EventNotifier.uid().equals(r.getAttributeId())));
      CompletableFuture<CreateMonitoredItemsResponse> creation =
          client.createMonitoredItemsAsync(
              subscriptionId, TimestampsToReturn.Both, List.of(eventItemRequest()));
      assertTrue(pause.checking().await(10, SECONDS), "the creation checked access for its item");

      TransferSubscriptionsResponse transfer =
          otherClient.transferSubscriptions(List.of(subscriptionId), false);
      assertEquals(StatusCode.GOOD, requireNonNull(transfer.getResults())[0].getStatusCode());

      pause.release().countDown();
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
      release(pause);
      otherClient.disconnect();
    }
  }

  // Two transfers that both saw the original owner used to leave the Subscription in both
  // destination managers. The first destination could then create items for the wrong Session.
  @Test
  void anOvertakenTransferCannotMoveTheSubscriptionAgain() throws Exception {
    OpcUaClient second = newClient();
    OpcUaClient third = newClient();
    Pause pause = null;

    try {
      second.connect();
      third.connect();

      var subscription = new OpcUaSubscription(client);
      subscription.create();
      UInteger subscriptionId = subscription.getSubscriptionId().orElseThrow();
      client.createMonitoredItems(
          subscriptionId, TimestampsToReturn.Both, List.of(dataItemRequest()));

      // Hold the third client's transfer in the read check of the Subscription's data item, after
      // it found the Subscription on the first client's Session and before it takes the lock.
      NodeId thirdSessionId = third.getSession().getSessionId();
      pause =
          arm(
              (session, readValueIds) ->
                  session.getSessionId().equals(thirdSessionId)
                      && readValueIds.contains(START_TIME));
      CompletableFuture<TransferSubscriptionsResponse> thirdTransfer =
          third.transferSubscriptionsAsync(List.of(subscriptionId), false);
      assertTrue(pause.checking().await(10, SECONDS), "the third client's transfer is held");

      TransferSubscriptionsResponse secondTransfer =
          second.transferSubscriptions(List.of(subscriptionId), false);
      assertEquals(StatusCode.GOOD, requireNonNull(secondTransfer.getResults())[0].getStatusCode());

      pause.release().countDown();
      TransferSubscriptionsResponse thirdResponse = thirdTransfer.get(10, SECONDS);
      assertEquals(
          StatusCodes.Bad_SubscriptionIdInvalid,
          requireNonNull(thirdResponse.getResults())[0].getStatusCode().getValue());
      assertEquals(
          second.getSession().getSessionId(),
          server.getSubscriptions().get(subscriptionId).getSession().getSessionId());
    } finally {
      release(pause);
      second.disconnect();
      third.disconnect();
    }
  }

  // A transfer must release the Events the new Session can receive. Dropping or permanently
  // holding the whole queue would also hide the unauthorized Event.
  @Test
  void transferPublishesOnlyEventsAllowedForTheNewSession() throws Exception {
    OpcUaClient receiver = newClient();
    OpcUaClient sender = newClient();
    try {
      sender.connect();
      receiver.connect();
      restrictedSession = receiver.getSession().getSessionId();

      // Use the raw services so the client sends no Publish until after the transfer.
      UInteger id =
          sender
              .createSubscription(100, uint(100), uint(5), uint(0), true, ubyte(0))
              .getSubscriptionId();
      sender.createMonitoredItems(id, TimestampsToReturn.Both, List.of(eventItemRequest()));

      fire(NodeIds.Server, "old");
      fire(NodeIds.ObjectsFolder, "both");

      var transfer = receiver.transferSubscriptions(List.of(id), false);
      assertEquals(StatusCode.GOOD, requireNonNull(transfer.getResults())[0].getStatusCode());

      var message = receiver.publishAsync(List.of()).get(10, SECONDS).getNotificationMessage();
      var data = requireNonNull(message.getNotificationData());
      assertEquals(1, data.length);
      var events = (EventNotificationList) data[0].decode(receiver.getStaticEncodingContext());
      var fields = requireNonNull(events.getEvents());
      assertEquals(1, fields.length);
      assertEquals(
          LocalizedText.english("both"), requireNonNull(fields[0].getEventFields())[0].value());
    } finally {
      restrictedSession = null;
      receiver.disconnect();
      sender.disconnect();
    }
  }

  private void fire(NodeId source, String message) throws Exception {
    var event =
        server.getEventInstantiator().createEvent(newNodeId(message), NodeIds.BaseEventType);
    try {
      event.setEventType(NodeIds.BaseEventType);
      event.setSourceNode(source);
      event.setMessage(LocalizedText.english(message));
      server.getEventNotifier().fire(event);
    } finally {
      event.delete();
    }
  }

  private OpcUaClient newClient() throws Exception {
    return TestClient.create(
        server, cfg -> cfg.setIdentityProvider(new UsernameProvider(USER, PASSWORD)));
  }

  private Pause arm(BiPredicate<Session, List<ReadValueId>> matches) {
    var pause = new Pause(matches, new CountDownLatch(1), new CountDownLatch(1));
    armed.set(pause);
    return pause;
  }

  private void release(@Nullable Pause pause) {
    armed.set(null);

    if (pause != null) {
      pause.release().countDown();
    }
  }

  private MonitoredItemCreateRequest dataItemRequest() {
    return new MonitoredItemCreateRequest(
        START_TIME,
        MonitoringMode.Reporting,
        new MonitoringParameters(uint(2), 1000.0, null, uint(1), true));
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

  /**
   * A read check to hold: the first that {@code matches} accepts counts down {@code checking}, then
   * waits for {@code release}.
   */
  private record Pause(
      BiPredicate<Session, List<ReadValueId>> matches,
      CountDownLatch checking,
      CountDownLatch release) {}

  /** The default controller, holding the read check that the armed {@link Pause} matches. */
  private final class PausingAccessController extends DefaultAccessController {

    PausingAccessController(OpcUaServer server) {
      super(server);
    }

    @Override
    public AccessResult checkReceiveEventsAccess(
        Session session, @Nullable NodeId eventType, @Nullable NodeId sourceNode) {
      return session.getSessionId().equals(restrictedSession) && NodeIds.Server.equals(sourceNode)
          ? AccessResult.DENIED_USER_ACCESS
          : AccessResult.ALLOWED;
    }

    @Override
    public Map<ReadValueId, AccessResult> checkReadAccess(
        Session session, List<ReadValueId> readValueIds) {

      Map<ReadValueId, AccessResult> results = super.checkReadAccess(session, readValueIds);

      Pause pause = armed.get();

      if (pause != null
          && pause.matches().test(session, readValueIds)
          && armed.compareAndSet(pause, null)) {

        pause.checking().countDown();

        try {
          assertTrue(pause.release().await(10, SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
      }

      return results;
    }
  }
}
