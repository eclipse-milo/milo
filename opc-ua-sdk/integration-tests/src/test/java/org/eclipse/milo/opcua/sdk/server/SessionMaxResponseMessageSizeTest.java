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

import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.awaitEvent;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.eventField;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.localizedTextOf;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.monitorEvents;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.severityEventFilter;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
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
import org.eclipse.milo.opcua.stack.core.types.structured.EventFieldList;
import org.eclipse.milo.opcua.stack.core.types.structured.EventNotificationList;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.NotificationMessage;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A client limits the body of every response to its Session with the MaxResponseMessageSize it
 * sends in CreateSession (Part 4 §5.7.2.2). Each value here fits the server's own encoding limits
 * and the channel's, so only the Session's limit can refuse it.
 */
class SessionMaxResponseMessageSizeTest extends AbstractClientServerTest {

  private static final int SESSION_LIMIT = 100_000;

  private static final int OVER_SESSION_LIMIT = 500_000;

  private static final int EVENT_SEVERITY = 643;

  private NodeId smallId;
  private NodeId largeId;

  private OpcUaClient limited;

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    smallId = newNodeId("SessionLimit.Small");
    largeId = newNodeId("SessionLimit.Large");

    namespace.configure(
        (context, nodeManager) -> {
          var large = new Variant(ByteString.of(new byte[OVER_SESSION_LIMIT]));

          nodeManager.addNode(variable(context, smallId, "Small", new Variant(1)));
          nodeManager.addNode(variable(context, largeId, "Large", large));
        });
  }

  @BeforeEach
  void connectLimitedClient() throws Exception {
    limited =
        TestClient.create(server, config -> config.setMaxResponseMessageSize(uint(SESSION_LIMIT)));
    limited.connect();
  }

  @AfterEach
  void disconnectLimitedClient() throws Exception {
    limited.disconnect();
  }

  /**
   * Part 4 §5.3: a response over the Session's MaxResponseMessageSize is answered with a
   * Bad_ResponseTooLarge ServiceFault. The Session and channel stay usable.
   */
  @Test
  void readOverSessionLimitIsResponseTooLarge() throws Exception {
    UaException e =
        assertThrows(
            UaException.class,
            () -> limited.readValues(0.0, TimestampsToReturn.Both, List.of(smallId, largeId)));

    assertEquals(StatusCodes.Bad_ResponseTooLarge, e.getStatusCode().value());

    List<DataValue> values = limited.readValues(0.0, TimestampsToReturn.Both, List.of(smallId));
    assertEquals(1, values.get(0).value().value());
  }

  /**
   * Part 4 §7.22.3: an event field over the Session's MaxResponseMessageSize is sent as
   * Bad_EncodingLimitsExceeded, and the event's other fields are sent as they are.
   */
  @Test
  void eventFieldOverSessionLimitIsSentAsBadEncodingLimitsExceeded() throws Exception {
    OpcUaSubscription subscription = new OpcUaSubscription(limited, 100.0);
    subscription.create();

    try {
      List<Variant[]> events =
          monitorEvents(
              subscription,
              NodeIds.Server,
              severityEventFilter(
                  EVENT_SEVERITY,
                  eventField(NodeIds.BaseEventType, "Message"),
                  eventField(NodeIds.BaseEventType, "Severity")));

      fireEvent("a".repeat(OVER_SESSION_LIMIT), NodeIds.BaseEventType);

      Variant[] fields = awaitEvent(events, "the event with an oversized Message", e -> true);
      assertEquals(new Variant(new StatusCode(StatusCodes.Bad_EncodingLimitsExceeded)), fields[0]);
      assertEquals(ushort(EVENT_SEVERITY), fields[1].value());
    } finally {
      subscription.delete();
    }
  }

  /**
   * Part 4 §7.22.3: EventType can't hold a StatusCode, so an event whose EventType is over the
   * Session's limit can't be sent. It takes no sequence number, as with an EventType the server
   * can't encode at all.
   */
  @Test
  void eventWithEventTypeOverSessionLimitIsDropped() throws Exception {
    UInteger subscriptionId = createSubscription(limited);
    createEventItem(limited, subscriptionId, "EventType", "Message");

    fireEvent("dropped", newNodeId("a".repeat(OVER_SESSION_LIMIT)));
    NotificationMessage first = publish(limited);

    fireEvent("sent", NodeIds.BaseEventType);
    NotificationMessage second = publish(limited);

    assertEquals(0, first.getNotificationData().length, "a keep-alive, not an empty list");
    assertEquals(uint(1), second.getSequenceNumber());

    var list =
        (EventNotificationList)
            second.getNotificationData()[0].decode(limited.getStaticEncodingContext());
    EventFieldList[] events = list.getEvents();
    assertEquals(1, events.length);
    assertEquals("sent", localizedTextOf(events[0].getEventFields()[1]));
  }

  private static UInteger createSubscription(OpcUaClient client) throws UaException {
    return client
        .createSubscription(100.0, uint(30), uint(5), uint(0), true, ubyte(0))
        .getSubscriptionId();
  }

  private static void createEventItem(OpcUaClient client, UInteger subscriptionId, String... fields)
      throws UaException {

    SimpleAttributeOperand[] selectClauses =
        Stream.of(fields)
            .map(field -> eventField(NodeIds.BaseEventType, field))
            .toArray(SimpleAttributeOperand[]::new);

    ExtensionObject filter =
        ExtensionObject.encode(
            client.getStaticEncodingContext(), severityEventFilter(EVENT_SEVERITY, selectClauses));

    var request =
        new MonitoredItemCreateRequest(
            new ReadValueId(
                NodeIds.Server, AttributeId.EventNotifier.uid(), null, QualifiedName.NULL_VALUE),
            MonitoringMode.Reporting,
            new MonitoringParameters(uint(1), 0.0, filter, uint(10), true));

    StatusCode status =
        client
            .createMonitoredItems(subscriptionId, TimestampsToReturn.Both, List.of(request))
            .getResults()[0]
            .getStatusCode();

    assertTrue(status.isGood());
  }

  private static NotificationMessage publish(OpcUaClient client) throws Exception {
    return client.publishAsync(List.of()).get(5, TimeUnit.SECONDS).getNotificationMessage();
  }

  private void fireEvent(String message, NodeId eventType) throws Exception {
    UUID eventId = UUID.randomUUID();

    BaseEventTypeNode event =
        server
            .getEventInstantiator()
            .createEvent(newNodeId("SessionLimit/" + eventId), NodeIds.BaseEventType);

    try {
      event.setBrowseName(newQualifiedName("SessionLimit"));
      event.setDisplayName(LocalizedText.english("SessionLimit"));
      event.setEventId(ByteString.of(eventId.toString().getBytes(StandardCharsets.UTF_8)));
      event.setEventType(eventType);
      event.setSourceNode(NodeIds.Server);
      event.setSourceName("Server");
      event.setTime(DateTime.now());
      event.setReceiveTime(DateTime.NULL_VALUE);
      event.setMessage(LocalizedText.english(message));
      event.setSeverity(ushort(EVENT_SEVERITY));

      server.getEventNotifier().fire(event);
    } finally {
      event.delete();
    }
  }

  private UaVariableNode variable(
      UaNodeContext context, NodeId nodeId, String name, Variant value) {
    UaVariableNode variable =
        new UaVariableNode.UaVariableNodeBuilder(context)
            .setNodeId(nodeId)
            .setBrowseName(newQualifiedName(name))
            .setDisplayName(LocalizedText.english(name))
            .setDataType(NodeIds.BaseDataType)
            .setValueRank(ValueRanks.Any)
            .setAccessLevel(AccessLevel.READ_ONLY)
            .setUserAccessLevel(AccessLevel.READ_ONLY)
            .build();
    variable.setValue(new DataValue(value));

    return variable;
  }
}
