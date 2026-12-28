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
import static java.util.Objects.requireNonNullElse;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.channel.Channel;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SessionListener;
import org.eclipse.milo.opcua.sdk.server.identity.Identity;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElement;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFieldList;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventNotificationList;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.NotificationMessage;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferResult;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport;
import org.junit.jupiter.api.Test;

/**
 * A NotificationMessage kept for Republish was built for the user and Session that received it. A
 * change of user discards it. After any other change of the channel or the Session behind its
 * Subscription, it stays available only if the Session may receive everything in it as it is now
 * (#2428). The Events an item has queued and not yet published follow the same rule.
 *
 * <p>Every user has the Observer Role until a test takes it away, and only an Observer may receive
 * Events from the guarded source. Every Session may read the guarded Variable until a test denies
 * one.
 */
public class RepublishAccessTest extends AbstractClientServerTest {

  private static final int VALUE = 42;

  private static final String USER_1 = "user1";
  private static final String ADMIN = "admin";

  /** Whether the users have the Observer Role, or the Operator Role in its place. */
  private volatile boolean observers = true;

  /** A Session the application denies the guarded Variable, whatever its user and channel. */
  private volatile NodeId deniedSessionId = NodeId.NULL_VALUE;

  private NodeId guardedVariable;
  private NodeId guardedSource;

  @Override
  protected TestServer createTestServer() throws Exception {
    return TestServer.create(b -> b.setRoleMapper(this::roleIds));
  }

  private List<NodeId> roleIds(Identity identity) {
    return List.of(observers ? NodeIds.WellKnownRole_Observer : NodeIds.WellKnownRole_Operator);
  }

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    guardedVariable = newNodeId("Republish.GuardedVariable");
    guardedSource = newNodeId("Republish.GuardedSource");

    namespace.configure((context, nodeManager) -> {
      UaVariableNode variable =
          UaVariableNode.build(
              context,
              b -> {
                b.setNodeId(guardedVariable);
                b.setBrowseName(newQualifiedName("GuardedVariable"));
                b.setDisplayName(LocalizedText.english("GuardedVariable"));
                b.setDataType(NodeIds.Int32);
                b.setValue(new DataValue(new Variant(VALUE)));
                b.setAccessLevel(AccessLevel.READ_WRITE);
                b.setUserAccessLevel(AccessLevel.READ_WRITE);
                return b.buildAndAdd();
              });

      variable
          .getFilterChain()
          .addLast(
              new AttributeFilter() {
                @Override
                public Object readAttribute(AttributeFilterContext ctx, AttributeId attributeId)
                    throws UaException {

                  boolean denied =
                      ctx.getSession()
                          .filter(session -> deniedSessionId.equals(session.getSessionId()))
                          .isPresent();

                  if (attributeId == AttributeId.UserAccessLevel && denied) {
                    return AccessLevel.toValue(AccessLevel.NONE);
                  }

                  return ctx.readAttribute(attributeId);
                }
              });

      UaObjectNode.builder(context)
          .setNodeId(guardedSource)
          .setBrowseName(newQualifiedName("GuardedSource"))
          .setDisplayName(LocalizedText.english("GuardedSource"))
          .setTypeDefinition(NodeIds.BaseObjectType)
          .buildAndAdd()
          .setRolePermissions(
              new RolePermissionType[] {
                new RolePermissionType(
                    NodeIds.WellKnownRole_Observer,
                    PermissionType.of(
                        PermissionType.Field.Browse, PermissionType.Field.ReceiveEvents))
              });
    });
  }

  // Issue #2428: Republish returned a kept message unchanged after ActivateSession changed the
  // Session's user. A kept message is the previous user's history, so the new user gets none
  // of it, even when it may read the same Nodes: checking access alone would hand "admin" what
  // was sent to "user1". Publish must agree with Republish about what is available, and
  // switching back must not bring the message back.
  @Test
  void aUserSwitchDiscardsTheKeptMessages() throws Exception {
    OpcUaClient client = createClient();
    try {
      client.connect();
      Retained retained = retainValue(client);

      client.changeIdentity(new UsernameProvider(ADMIN, "password"));

      assertEquals(
          VALUE,
          client.readValue(0, TimestampsToReturn.Both, guardedVariable).value().value(),
          "control: the new user may read the Variable");
      assertRepublishRefused(client, retained);
      assertFalse(
          List.of(client.publish(List.of()).getAvailableSequenceNumbers())
              .contains(retained.sequenceNumber()),
          "Publish still reports the refused sequence number as available");

      client.changeIdentity(new UsernameProvider(USER_1, "password"));

      assertRepublishRefused(client, retained);
    } finally {
      client.disconnect();
    }
  }

  // The same user can activate its Session again, and that is no change of user: the kept
  // messages are checked for the Session as it is now, not discarded. The Event fields of a
  // kept message were selected for the Roles the user had when the Event arrived, so once the
  // user has lost ReceiveEvents on the Event's SourceNode (OPC 10000-3 §8.55), the next
  // activation must drop the message. The check goes by the EventType and SourceNode each
  // Event had when it left its item's queue.
  @Test
  void aSameUserActivationChecksTheEventsOfAKeptMessageAgain() throws Exception {
    OpcUaClient client = createClient();
    try {
      client.connect();
      Retained retained = retainEvent(client, guardedSource);

      client.changeIdentity(new UsernameProvider(USER_1, "password"));

      assertEquals(
          retained.message(),
          client
              .republish(retained.subscriptionId(), retained.sequenceNumber())
              .getNotificationMessage(),
          "the same user, with the same Role, recovers the Event");

      observers = false;
      client.changeIdentity(new UsernameProvider(USER_1, "password"));

      assertRepublishRefused(client, retained);
    } finally {
      observers = true;
      client.disconnect();
    }
  }

  // The other thing a Session needs to receive an Event is access to the notifier its item
  // monitors. An item drops the Events it has queued when the user has lost that, so a kept message
  // records the notifier of each of its Events and is checked in the same way.
  @Test
  void aSameUserActivationChecksTheNotifierOfAKeptMessagesEventsAgain() throws Exception {
    UaNode notifier = server.getAddressSpaceManager().getManagedNode(NodeIds.Server).orElseThrow();

    OpcUaClient client = createClient();
    try {
      client.connect();
      Retained retained = retainEvent(client, guardedSource);

      notifier.setRolePermissions(
          new RolePermissionType[] {
            new RolePermissionType(
                NodeIds.WellKnownRole_ConfigureAdmin,
                PermissionType.of(PermissionType.Field.Browse))
          });
      client.changeIdentity(new UsernameProvider(USER_1, "password"));

      assertRepublishRefused(client, retained);
    } finally {
      notifier.setRolePermissions(null);
      client.disconnect();
    }
  }

  // Issue #2428: TransferSubscriptions reported, and Republish returned, messages built for the
  // old Session. An AccessController can decide per Session, so the same user on an equal
  // channel is not proof that the new Session may read what the old one could: the kept
  // messages are checked for the Session that receives the Subscription, never skipped because
  // the two Sessions look alike.
  @Test
  void transferToASessionTheApplicationDeniesLeavesNothingToRepublish() throws Exception {
    OpcUaClient source = createClient();
    OpcUaClient target = createClient();
    try {
      source.connect();
      target.connect();
      Retained retained = retainValue(source);
      deniedSessionId = target.getSession().getSessionId();

      TransferResult result = transfer(target, retained);

      assertEquals(StatusCode.GOOD, result.getStatusCode());
      assertArrayEquals(new UInteger[0], result.getAvailableSequenceNumbers());
      assertRepublishRefused(target, retained);
    } finally {
      deniedSessionId = NodeId.NULL_VALUE;
      target.disconnect();
      source.disconnect();
    }
  }

  // Part 4 §5.14.7 and §6.7: a client that lost its Session transfers its Subscriptions to a new
  // one and republishes what it missed. The kept messages are held back when the Subscription
  // moves, so the transfer must check them and make them available again for a Session with the
  // same access, in its own result and to Republish.
  @Test
  void transferToASessionWithTheSameAccessKeepsTheRetainedMessages() throws Exception {
    OpcUaClient source = createClient();
    OpcUaClient target = createClient();
    try {
      source.connect();
      target.connect();
      Retained retained = retainValue(source);

      TransferResult result = transfer(target, retained);

      assertEquals(StatusCode.GOOD, result.getStatusCode());
      assertArrayEquals(
          new UInteger[] {retained.sequenceNumber()}, result.getAvailableSequenceNumbers());
      assertEquals(
          retained.message(),
          target
              .republish(retained.subscriptionId(), retained.sequenceNumber())
              .getNotificationMessage());
    } finally {
      target.disconnect();
      source.disconnect();
    }
  }

  // Part 4 §6.7: after a broken connection the client reactivates its Session on a new
  // SecureChannel and republishes the messages it missed. This is what Republish is for. Every
  // reactivation advances the Session's access epoch, which holds the kept messages back, so
  // refusing or dropping whatever predates the change would break it: the messages must be
  // checked for the Session as it is now and made available again.
  @Test
  void reactivationOnAReplacementChannelKeepsTheRetainedMessages() throws Exception {
    OpcUaClient client = createClient();
    try {
      client.connect();
      Retained retained = retainValue(client);

      Session session = server.getSubscriptions().get(retained.subscriptionId()).getSession();
      long previousChannelId = session.getSecureChannelId();
      long previousAccessEpoch = session.getAccessEpoch();

      var reactivated = new CompletableFuture<Session>();
      var listener =
          new SessionListener() {
            @Override
            public void onSessionEndpointChanged(Session changed) {
              if (changed == session) {
                reactivated.complete(changed);
              }
            }
          };

      server.getSessionManager().addSessionListener(listener);
      try {
        dropConnection(client);
        reactivated.get(30, TimeUnit.SECONDS);

        assertNotEquals(previousChannelId, session.getSecureChannelId());
        assertNotEquals(
            previousAccessEpoch,
            session.getAccessEpoch(),
            "the reactivation is a change the kept messages are checked for");
        assertEquals(
            retained.message(),
            client
                .republish(retained.subscriptionId(), retained.sequenceNumber())
                .getNotificationMessage());
      } finally {
        server.getSessionManager().removeSessionListener(listener);
      }
    } finally {
      client.disconnect();
    }
  }

  // Part 4 §5.14.7: a transfer moves a Subscription between two Sessions of one user, so the
  // move alone must not cost the client the Events its items have queued. The transfer hands
  // each event item the user epochs it read before it compared the two users. Without them
  // the item takes the new Session for another user and drops its queue.
  @Test
  void transferKeepsTheEventsNotYetPublished() throws Exception {
    OpcUaClient source = createClient();
    OpcUaClient target = createClient();
    try {
      source.connect();
      target.connect();
      UInteger subscriptionId = subscribeToEvents(source);

      // No Publish request is outstanding, so the Event waits in its item's queue.
      fireEvent(guardedSource, "queued before the transfer");

      assertEquals(
          StatusCode.GOOD,
          requireNonNull(target.transferSubscriptions(List.of(subscriptionId), false).getResults())[
              0]
              .getStatusCode());

      assertEquals(
          List.of("queued before the transfer"),
          eventMessages(target, awaitNotification(target, subscriptionId)));
    } finally {
      target.disconnect();
      source.disconnect();
    }
  }

  /** A message the server keeps for Republish, as the Session it was sent to received it. */
  private record Retained(
      UInteger subscriptionId, UInteger sequenceNumber, NotificationMessage message) {}

  /**
   * Subscribe {@code client} to the guarded Variable and take the message with its initial value
   * without acknowledging it.
   */
  private Retained retainValue(OpcUaClient client) throws Exception {
    UInteger subscriptionId = createSubscription(client);

    var item =
        new MonitoredItemCreateRequest(
            new ReadValueId(
                guardedVariable, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE),
            MonitoringMode.Reporting,
            new MonitoringParameters(uint(1), 100.0, null, uint(2), true));

    assertEquals(
        StatusCode.GOOD,
        requireNonNull(
            client
                .createMonitoredItems(subscriptionId, TimestampsToReturn.Both, List.of(item))
                .getResults())[0]
            .getStatusCode());

    Retained retained = awaitNotification(client, subscriptionId);

    assertEquals(
        List.of(VALUE),
        decode(client, retained.message(), DataChangeNotification.class).stream()
            .flatMap(dataChange -> List.of(dataChange.getMonitoredItems()).stream())
            .map(notification -> notification.getValue().value().value())
            .toList());

    return retained;
  }

  /**
   * Subscribe {@code client} to the Server's Events and take the message with an Event from {@code
   * sourceNode} without acknowledging it.
   */
  private Retained retainEvent(OpcUaClient client, NodeId sourceNode) throws Exception {
    UInteger subscriptionId = subscribeToEvents(client);

    String text = "event " + UUID.randomUUID();
    fireEvent(sourceNode, text);

    Retained retained = awaitNotification(client, subscriptionId);

    assertEquals(List.of(text), eventMessages(client, retained));

    return retained;
  }

  /** Subscribe {@code client} to the Message of the Server's Events. */
  private UInteger subscribeToEvents(OpcUaClient client) throws Exception {
    UInteger subscriptionId = createSubscription(client);

    var message =
        new SimpleAttributeOperand(
            NodeIds.BaseEventType,
            new QualifiedName[] {new QualifiedName(0, "Message")},
            AttributeId.Value.uid(),
            null);
    var filter =
        new EventFilter(
            new SimpleAttributeOperand[] {message}, new ContentFilter(new ContentFilterElement[0]));

    var item =
        new MonitoredItemCreateRequest(
            new ReadValueId(
                NodeIds.Server, AttributeId.EventNotifier.uid(), null, QualifiedName.NULL_VALUE),
            MonitoringMode.Reporting,
            new MonitoringParameters(
                uint(1),
                0.0,
                ExtensionObject.encode(client.getStaticEncodingContext(), filter),
                uint(10),
                true));

    assertEquals(
        StatusCode.GOOD,
        requireNonNull(
            client
                .createMonitoredItems(subscriptionId, TimestampsToReturn.Both, List.of(item))
                .getResults())[0]
            .getStatusCode());

    return subscriptionId;
  }

  /** The Message of each Event in {@code retained}, in order. */
  private static List<String> eventMessages(OpcUaClient client, Retained retained) {
    return decode(client, retained.message(), EventNotificationList.class).stream()
        .flatMap(events -> List.of(events.getEvents()).stream())
        .map(EventFieldList::getEventFields)
        .map(fields -> ((LocalizedText) fields[0].value()).text())
        .toList();
  }

  private static UInteger createSubscription(OpcUaClient client) throws UaException {
    return client
        .createSubscription(100.0, uint(300), uint(3), uint(0), true, ubyte(0))
        .getSubscriptionId();
  }

  /**
   * Publish, acknowledging nothing, until a message with notifications arrives, and check that the
   * Session it was sent to can republish it.
   */
  private static Retained awaitNotification(OpcUaClient client, UInteger subscriptionId)
      throws UaException {

    for (int publishes = 0; publishes < 10; publishes++) {
      PublishResponse response = client.publish(List.of());
      NotificationMessage message = response.getNotificationMessage();

      if (requireNonNullElse(message.getNotificationData(), new ExtensionObject[0]).length > 0) {
        UInteger sequenceNumber = message.getSequenceNumber();

        assertEquals(subscriptionId, response.getSubscriptionId());
        assertArrayEquals(
            new UInteger[] {sequenceNumber},
            response.getAvailableSequenceNumbers(),
            "control: the message is kept for Republish");
        assertEquals(
            message,
            client.republish(subscriptionId, sequenceNumber).getNotificationMessage(),
            "control: the Session the message was sent to can republish it");

        return new Retained(subscriptionId, sequenceNumber, message);
      }
    }

    throw new AssertionError("no notification arrived");
  }

  private static TransferResult transfer(OpcUaClient target, Retained retained) throws UaException {

    return requireNonNull(
        target.transferSubscriptions(List.of(retained.subscriptionId()), false).getResults())[0];
  }

  private static void assertRepublishRefused(OpcUaClient client, Retained retained) {
    UaException refusal =
        assertThrows(
            UaException.class,
            () -> client.republish(retained.subscriptionId(), retained.sequenceNumber()),
            "Republish returned a message built for the previous user, channel, or Session");

    assertEquals(StatusCodes.Bad_MessageNotAvailable, refusal.getStatusCode().getValue());
  }

  private static <T> List<T> decode(
      OpcUaClient client, NotificationMessage message, Class<T> type) {
    var decoded = new ArrayList<T>();

    for (ExtensionObject xo :
        requireNonNullElse(message.getNotificationData(), new ExtensionObject[0])) {
      Object data = xo.decode(client.getStaticEncodingContext());

      if (type.isInstance(data)) {
        decoded.add(type.cast(data));
      }
    }

    return decoded;
  }

  private void fireEvent(NodeId sourceNode, String message) throws Exception {
    UUID eventId = UUID.randomUUID();
    BaseEventTypeNode eventNode =
        server
            .getEventInstantiator()
            .createEvent(newNodeId("Republish/" + eventId), NodeIds.BaseEventType);

    try {
      eventNode.setBrowseName(newQualifiedName("RepublishEvent"));
      eventNode.setDisplayName(LocalizedText.english("RepublishEvent"));
      eventNode.setEventId(ByteString.of(eventId.toString().getBytes()));
      eventNode.setEventType(NodeIds.BaseEventType);
      eventNode.setSourceNode(sourceNode);
      eventNode.setSourceName(sourceNode.getIdentifier().toString());
      eventNode.setTime(DateTime.now());
      eventNode.setReceiveTime(DateTime.NULL_VALUE);
      eventNode.setMessage(LocalizedText.english(message));

      server.getEventNotifier().fire(eventNode);
    } finally {
      eventNode.delete();
    }
  }

  private static void dropConnection(OpcUaClient client) throws Exception {
    var transport = (OpcTcpClientTransport) client.getTransport();
    Channel channel = transport.getChannelFsm().getChannel().get(5, TimeUnit.SECONDS);

    channel.close().sync();
  }

  /** A client for "user1". */
  private OpcUaClient createClient() throws UaException {
    return TestClient.create(
        server, cfg -> cfg.setIdentityProvider(new UsernameProvider(USER_1, "password")));
  }
}
