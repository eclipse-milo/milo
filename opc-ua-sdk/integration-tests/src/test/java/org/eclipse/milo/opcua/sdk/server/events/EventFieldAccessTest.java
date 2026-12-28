/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.events;

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.eventField;
import static org.eclipse.milo.opcua.sdk.test.EventTestSupport.localizedTextOf;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.server.conditions.AcknowledgeableCondition;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilters;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.EventTestSupport;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Part 4 §7.22.3: an Event field whose value "is not accessible to the user associated with the
 * Session" holds {@code Bad_UserAccessDenied}. Every Session gets the Observer Role.
 */
class EventFieldAccessTest extends AbstractClientServerTest {

  private static final NodeId OBSERVER = NodeIds.WellKnownRole_Observer;

  private static final Variant USER_ACCESS_DENIED =
      new Variant(new StatusCode(StatusCodes.Bad_UserAccessDenied));

  private static final int SEVERITY = 617;

  private static final String SOURCE_NAME = "not for the Observer Role";

  private AcknowledgeableCondition condition;
  private OpcUaSubscription subscription;

  @Override
  protected TestServer createTestServer() throws Exception {
    return TestServer.create(b -> b.setRoleMapper(identity -> List.of(OBSERVER)));
  }

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    namespace.configure((context, nodeManager) -> condition = addCondition(context));
  }

  private AcknowledgeableCondition addCondition(UaNodeContext context) {
    UaObjectNode source =
        UaObjectNode.builder(context)
            .setNodeId(newNodeId("EventFieldAccess.Source"))
            .setBrowseName(newQualifiedName("Source"))
            .setDisplayName(LocalizedText.english("Source"))
            .setTypeDefinition(NodeIds.BaseObjectType)
            .buildAndAdd();

    try {
      AcknowledgeableCondition added =
          AcknowledgeableCondition.create(
              context,
              b ->
                  b.nodeId(newNodeId("EventFieldAccess.Condition"))
                      .browseName(newQualifiedName("Condition"))
                      .conditionSource(source)
                      .severity(ushort(SEVERITY)));

      server.getConditionManager().register(added);

      return added;
    } catch (UaException e) {
      throw new IllegalStateException(e);
    }
  }

  @BeforeEach
  void createSubscription() throws UaException {
    subscription = EventTestSupport.newFastSubscription(client);
    subscription.create();
  }

  @AfterEach
  void deleteSubscription() throws UaException {
    subscription.delete();
  }

  // A Session that may receive an Event still needs Read on the Node each selected field comes
  // from. EventId is the exception: Part 4 §7.22.3 does not let it hold a StatusCode.
  @Test
  void aFieldTheSessionMayNotReadHoldsTheDenialAndTheOthersAreDelivered() throws Exception {
    List<Variant[]> events = monitorBaseEvents();

    ByteString eventId =
        fireEvent(event -> {
          event.getSourceNameNode().setRolePermissions(observer(PermissionType.Field.Browse));
          event.getEventIdNode().setRolePermissions(observer(PermissionType.Field.Browse));
        });

    Variant[] fields =
        EventTestSupport.awaitEvent(events, "Event", e -> eventId.equals(e[0].value()));

    assertEquals("for everyone", localizedTextOf(fields[1]));
    assertEquals(USER_ACCESS_DENIED, fields[2]);
  }

  // A client could otherwise find out a field it may not read by filtering on it and watching which
  // Events arrive. The second Event has the same SourceName and shows that the filter matches it.
  @ParameterizedTest
  @MethodSource("sourceNameDenials")
  void aWhereClauseDoesNotMatchAFieldTheSessionMayNotRead(Consumer<BaseEventTypeNode> denial)
      throws Exception {

    List<Variant[]> events =
        EventTestSupport.monitorEvents(
            subscription,
            NodeIds.Server,
            EventTestSupport.fieldFilter(
                eventField(NodeIds.BaseEventType, "SourceName"),
                new Variant(SOURCE_NAME),
                eventField(NodeIds.BaseEventType, "EventId")));

    ByteString denied = fireEvent(denial);
    ByteString allowed = fireEvent(event -> {});

    EventTestSupport.awaitEvent(events, "readable Event", e -> allowed.equals(e[0].value()));
    assertTrue(events.stream().noneMatch(e -> denied.equals(e[0].value())));
  }

  static Stream<Consumer<BaseEventTypeNode>> sourceNameDenials() {
    // The Node's own denial, with the value left next to the status.
    AttributeFilter denying =
        AttributeFilters.getValue(ctx -> {
          var value = (DataValue) ctx.getAttribute(AttributeId.Value);
          return value.withStatus(new StatusCode(StatusCodes.Bad_UserAccessDenied));
        });

    return Stream.of(
        event ->
            event.getSourceNameNode().setRolePermissions(observer(PermissionType.Field.Browse)),
        event -> event.getSourceNameNode().getFilterChain().addFirst(denying));
  }

  // The check of a field runs the application's attribute filters, RoleMapper, and
  // AccessController. If one of them throws, only that field is unavailable. An exception that got
  // as far as the item would cost the Session the whole Event.
  @Test
  void aFieldWhoseCheckThrowsDoesNotCostTheEventItsOtherFields() throws Exception {
    AttributeFilter failing =
        new AttributeFilter() {
          @Override
          public Object getAttribute(AttributeFilterContext ctx, AttributeId attributeId) {
            if (attributeId == AttributeId.UserAccessLevel) {
              throw new IllegalStateException("the user directory is not available");
            }
            return ctx.getAttribute(attributeId);
          }
        };

    Variant[] fields = fieldsOfEventWithSourceNameFilter(failing);

    assertEquals("for everyone", localizedTextOf(fields[1]));
    assertEquals(new Variant(new StatusCode(StatusCodes.Bad_InternalError)), fields[2]);
  }

  // An attribute filter can deny the read of a field itself, whatever the Node's Permissions say.
  // The field holds that denial. A null would say that the Event has no value for it.
  @Test
  void aFieldWhoseReadIsDeniedByItsNodeHoldsTheDenial() throws Exception {
    AttributeFilter denying =
        new AttributeFilter() {
          @Override
          public Object readAttribute(AttributeFilterContext ctx, AttributeId attributeId)
              throws UaException {

            if (attributeId == AttributeId.Value) {
              throw new UaException(StatusCodes.Bad_UserAccessDenied);
            }
            return ctx.readAttribute(attributeId);
          }
        };

    assertEquals(USER_ACCESS_DENIED, fieldsOfEventWithSourceNameFilter(denying)[2]);
  }

  // ConditionRefresh replays an Event from Nodes it instantiates from the Condition's type, which
  // have none of the RolePermissions the application put on the Condition. The replayed Event must
  // be checked against the Condition's own, as the live Event is.
  @Test
  void aConditionRefreshWithholdsTheFieldsTheLiveEventWithholds() throws Exception {
    condition.getNode().getCommentNode().setRolePermissions(observer(PermissionType.Field.Browse));

    List<Variant[]> events =
        EventTestSupport.monitorEvents(
            subscription,
            NodeIds.Server,
            EventTestSupport.severityEventFilter(
                SEVERITY,
                eventField(NodeIds.BaseEventType, "EventId"),
                eventField(NodeIds.ConditionType, "Comment"),
                eventField(NodeIds.ConditionType, "ConditionName")));

    condition.setAcked(false);
    ByteString eventId = condition.currentBranch().getLastEventId();

    Variant[] live =
        EventTestSupport.awaitEvent(events, "live Event", e -> eventId.equals(e[0].value()));
    assertEquals(USER_ACCESS_DENIED, live[1]);
    events.clear();

    var request =
        new CallMethodRequest(
            NodeIds.ConditionType,
            NodeIds.ConditionType_ConditionRefresh,
            new Variant[] {new Variant(subscription.getSubscriptionId().orElseThrow())});
    assertEquals(
        StatusCode.GOOD,
        requireNonNull(client.call(List.of(request)).getResults())[0].getStatusCode());

    Variant[] replayed =
        EventTestSupport.awaitEvent(events, "replayed Event", e -> eventId.equals(e[0].value()));
    assertEquals(USER_ACCESS_DENIED, replayed[1]);
    assertEquals(live[2], replayed[2]);
    assertEquals("Condition", replayed[2].value());
  }

  /** Monitor the EventId, Message, and SourceName of each Event. */
  private List<Variant[]> monitorBaseEvents() throws Exception {
    return EventTestSupport.monitorEvents(
        subscription,
        NodeIds.Server,
        EventTestSupport.severityEventFilter(
            SEVERITY,
            eventField(NodeIds.BaseEventType, "EventId"),
            eventField(NodeIds.BaseEventType, "Message"),
            eventField(NodeIds.BaseEventType, "SourceName")));
  }

  /** The EventId, Message, and SourceName of an Event with {@code filter} on its SourceName. */
  private Variant[] fieldsOfEventWithSourceNameFilter(AttributeFilter filter) throws Exception {
    List<Variant[]> events = monitorBaseEvents();

    ByteString eventId =
        fireEvent(event -> event.getSourceNameNode().getFilterChain().addFirst(filter));

    return EventTestSupport.awaitEvent(events, "Event", e -> eventId.equals(e[0].value()));
  }

  /** Fire an Event prepared by {@code customizer} and return its EventId. */
  private ByteString fireEvent(Consumer<BaseEventTypeNode> customizer) throws UaException {
    ByteString eventId = ByteString.of(UUID.randomUUID().toString().getBytes());
    BaseEventTypeNode event =
        server
            .getEventInstantiator()
            .createEvent(newNodeId("EventFieldAccess.Event"), NodeIds.BaseEventType);

    try {
      event.setEventId(eventId);
      event.setEventType(NodeIds.BaseEventType);
      event.setSourceNode(NodeIds.Server);
      event.setSourceName(SOURCE_NAME);
      event.setTime(DateTime.now());
      event.setReceiveTime(DateTime.NULL_VALUE);
      event.setMessage(LocalizedText.english("for everyone"));
      event.setSeverity(ushort(SEVERITY));

      customizer.accept(event);

      server.getEventNotifier().fire(event);
    } finally {
      event.delete();
    }

    return eventId;
  }

  private static RolePermissionType[] observer(PermissionType.Field... fields) {
    return new RolePermissionType[] {new RolePermissionType(OBSERVER, PermissionType.of(fields))};
  }
}
