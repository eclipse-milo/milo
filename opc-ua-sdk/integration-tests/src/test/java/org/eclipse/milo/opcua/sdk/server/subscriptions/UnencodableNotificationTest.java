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

import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.awaitEvent;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.eventField;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.localizedTextOf;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.monitorEvents;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.severityEventFilter;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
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
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateResult;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemModifyRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.NotificationMessage;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * What a Subscription sends when the server can't encode a value one of its items holds.
 *
 * <p>Such a value used to end the Subscription's publishing timer: no more values from any item, no
 * keep-alives, and a lifetime that never ran out (#2333).
 */
class UnencodableNotificationTest extends AbstractClientServerTest {

  /** One byte over the server's MaxMessageSize, the encoder's limit for a single String. */
  private static final int OVER_MAX_MESSAGE_SIZE = EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE + 1;

  private static final int EVENT_SEVERITY = 642;

  private final Map<String, NodeId> variables = new HashMap<>();

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    server
        .getStaticDataTypeManager()
        .registerType(
            newNodeId(FaultyStructure.TYPE),
            new FaultyStructure.Codec(),
            newNodeId(FaultyStructure.ENCODING),
            null,
            null);

    namespace.configure(
        (context, nodeManager) -> {
          Map<String, Variant> values =
              Map.of(
                  "Int32", new Variant(1),
                  "LongString", new Variant("a".repeat(OVER_MAX_MESSAGE_SIZE)),
                  "DeepVariant", nested(20_000),
                  "FaultyCodec", new Variant(new FaultyStructure()));

          values.forEach(
              (name, value) -> {
                NodeId nodeId = newNodeId("UnencodableNotification." + name);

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

                nodeManager.addNode(variable);
                variables.put(name, nodeId);
              });
        });
  }

  static Stream<Arguments> unencodableValueIsSentAsTheStatusOfItsItem() {
    return Stream.of(
        Arguments.of("LongString", StatusCodes.Bad_EncodingLimitsExceeded),
        Arguments.of("DeepVariant", StatusCodes.Bad_EncodingLimitsExceeded),
        Arguments.of("FaultyCodec", StatusCodes.Bad_EncodingError));
  }

  /**
   * Part 4 §7.25.2 gives each item's value a status of its own. A value the server can't encode is
   * sent as a status in its place: Bad_EncodingLimitsExceeded when it is too large or too deep for
   * the encoder, Bad_EncodingError when its codec fails. The other items' values still arrive.
   */
  @ParameterizedTest
  @MethodSource
  void unencodableValueIsSentAsTheStatusOfItsItem(String variable, long expectedStatus)
      throws Exception {

    OpcUaSubscription subscription = new OpcUaSubscription(client, 100.0);
    subscription.create();

    try {
      CompletableFuture<DataValue> unencodable = monitor(subscription, variables.get(variable));
      CompletableFuture<DataValue> healthy = monitor(subscription, variables.get("Int32"));
      subscription.synchronizeMonitoredItems();

      DataValue sent = unencodable.get(5, TimeUnit.SECONDS);
      assertEquals(new StatusCode(expectedStatus), sent.statusCode());
      assertTrue(sent.value().isNull(), "a bad status carries no value");

      assertEquals(1, healthy.get(5, TimeUnit.SECONDS).value().value());
    } finally {
      subscription.delete();
    }
  }

  /**
   * An event field the encoder refuses, here a Message longer than the server's MaxMessageSize, is
   * sent as Bad_EncodingLimitsExceeded, as Part 4 §7.22.3 asks for a field too large to send. The
   * event's other fields are sent as they are.
   */
  @Test
  void eventFieldTooLargeToEncodeIsSentAsBadEncodingLimitsExceeded() throws Exception {
    OpcUaSubscription subscription = new OpcUaSubscription(client, 100.0);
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

      fireEvent("a".repeat(OVER_MAX_MESSAGE_SIZE), NodeIds.BaseEventType);

      Variant[] fields = awaitEvent(events, "the event with an oversized Message", e -> true);
      assertEquals(new Variant(new StatusCode(StatusCodes.Bad_EncodingLimitsExceeded)), fields[0]);
      assertEquals(ushort(EVENT_SEVERITY), fields[1].value());
    } finally {
      subscription.delete();
    }
  }

  /**
   * Part 4 §7.22.3: an event's EventId, EventType and ReceiveTime can't hold a StatusCode, so an
   * event whose EventType the server can't encode can't be sent. It must cost nothing else: no
   * empty notification goes out in its place, and it takes no sequence number.
   */
  @Test
  void eventThatCantBeSentTakesNoSequenceNumber() throws Exception {
    OpcUaClient raw = TestClient.create(server, b -> {});
    raw.connect();

    try {
      UInteger subscriptionId = createSubscription(raw, true);
      createEventItem(raw, subscriptionId, "EventType", "Message");

      fireEvent("dropped", newNodeId("a".repeat(OVER_MAX_MESSAGE_SIZE)));
      NotificationMessage first = publish(raw);

      fireEvent("sent", NodeIds.BaseEventType);
      NotificationMessage second = publish(raw);

      assertEquals(0, first.getNotificationData().length, "a keep-alive, not an empty list");
      assertEquals(uint(1), second.getSequenceNumber());

      EventFieldList[] events = events(raw, second);
      assertEquals(1, events.length);
      assertEquals("sent", localizedTextOf(events[0].getEventFields()[1]));
    } finally {
      raw.disconnect();
    }
  }

  /**
   * An event is judged by the select clauses it was selected with. Here the filter changes while
   * the events wait in the item's queue, which moves EventType to another position. The event whose
   * EventType the server can't encode must still not be sent with a StatusCode in its place.
   */
  @Test
  void eventThatCantBeSentIsDroppedWhenTheFilterChangesWhileItIsQueued() throws Exception {
    OpcUaClient raw = TestClient.create(server, b -> {});
    raw.connect();

    try {
      UInteger subscriptionId = createSubscription(raw, false);
      UInteger itemId = createEventItem(raw, subscriptionId, "EventType", "Message");

      fireEvent("dropped", newNodeId("a".repeat(OVER_MAX_MESSAGE_SIZE)));
      fireEvent("sent", NodeIds.BaseEventType);

      raw.modifyMonitoredItems(
          subscriptionId,
          TimestampsToReturn.Both,
          List.of(
              new MonitoredItemModifyRequest(
                  itemId, eventItemParameters(raw, "Message", "EventType"))));
      raw.setPublishingMode(true, List.of(subscriptionId));

      EventFieldList[] events = events(raw, publish(raw));

      assertEquals(1, events.length, "only the event that can be sent");
      assertEquals("sent", localizedTextOf(events[0].getEventFields()[1]));
    } finally {
      raw.disconnect();
    }
  }

  private static UInteger createSubscription(OpcUaClient raw, boolean publishingEnabled)
      throws UaException {

    return raw.createSubscription(100.0, uint(30), uint(5), uint(0), publishingEnabled, ubyte(0))
        .getSubscriptionId();
  }

  /** Create an event item on the Server object that selects {@code fields} of BaseEventType. */
  private static UInteger createEventItem(
      OpcUaClient raw, UInteger subscriptionId, String... fields) throws UaException {

    var request =
        new MonitoredItemCreateRequest(
            new ReadValueId(
                NodeIds.Server, AttributeId.EventNotifier.uid(), null, QualifiedName.NULL_VALUE),
            MonitoringMode.Reporting,
            eventItemParameters(raw, fields));

    MonitoredItemCreateResult result =
        raw.createMonitoredItems(subscriptionId, TimestampsToReturn.Both, List.of(request))
            .getResults()[0];

    assertTrue(result.getStatusCode().isGood());

    return result.getMonitoredItemId();
  }

  private static MonitoringParameters eventItemParameters(OpcUaClient raw, String... fields) {
    SimpleAttributeOperand[] selectClauses =
        Stream.of(fields)
            .map(field -> eventField(NodeIds.BaseEventType, field))
            .toArray(SimpleAttributeOperand[]::new);

    ExtensionObject filter =
        ExtensionObject.encode(
            raw.getStaticEncodingContext(), severityEventFilter(EVENT_SEVERITY, selectClauses));

    return new MonitoringParameters(uint(1), 0.0, filter, uint(10), true);
  }

  private static NotificationMessage publish(OpcUaClient raw) throws Exception {
    return raw.publishAsync(List.of()).get(5, TimeUnit.SECONDS).getNotificationMessage();
  }

  private static EventFieldList[] events(OpcUaClient raw, NotificationMessage message) {
    var events =
        (EventNotificationList)
            message.getNotificationData()[0].decode(raw.getStaticEncodingContext());

    return events.getEvents();
  }

  private static CompletableFuture<DataValue> monitor(
      OpcUaSubscription subscription, NodeId nodeId) {

    var received = new CompletableFuture<DataValue>();

    OpcUaMonitoredItem item = OpcUaMonitoredItem.newDataItem(nodeId);
    item.setDataValueListener((i, value) -> received.complete(value));
    subscription.addMonitoredItem(item);

    return received;
  }

  private void fireEvent(String message, NodeId eventType) throws Exception {
    UUID eventId = UUID.randomUUID();

    BaseEventTypeNode event =
        server
            .getEventInstantiator()
            .createEvent(newNodeId("UnencodableNotification/" + eventId), NodeIds.BaseEventType);

    try {
      event.setBrowseName(newQualifiedName("UnencodableNotification"));
      event.setDisplayName(LocalizedText.english("UnencodableNotification"));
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

  /** A Variant nested {@code depth} deep, deeper than the encoder's stack can follow. */
  private static Variant nested(int depth) {
    var variant = new Variant(1);
    for (int i = 0; i < depth; i++) {
      variant = new Variant(new Variant[] {variant});
    }
    return variant;
  }

  /** A structure whose registered codec throws when it encodes. */
  private static final class FaultyStructure implements UaStructuredType {

    static final String TYPE = "DataType.FaultyStructure";
    static final String ENCODING = "DataType.FaultyStructure.BinaryEncoding";

    @Override
    public ExpandedNodeId getTypeId() {
      return ExpandedNodeId.parse("nsu=" + TestNamespace.NAMESPACE_URI + ";s=" + TYPE);
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return ExpandedNodeId.parse("nsu=" + TestNamespace.NAMESPACE_URI + ";s=" + ENCODING);
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    static final class Codec extends GenericDataTypeCodec<FaultyStructure> {

      @Override
      public Class<FaultyStructure> getType() {
        return FaultyStructure.class;
      }

      @Override
      public FaultyStructure decodeType(EncodingContext context, UaDecoder decoder) {
        return new FaultyStructure();
      }

      @Override
      public void encodeType(EncodingContext context, UaEncoder encoder, FaultyStructure value) {
        throw new IllegalStateException("codec bug");
      }
    }
  }
}
