/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.items;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessControlManager;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessScope;
import org.eclipse.milo.opcua.sdk.server.access.ReceiveEventsAccessCache;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.FilterOperator;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElement;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElementResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ElementOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFieldList;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilterResult;
import org.eclipse.milo.opcua.stack.core.types.structured.FilterOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.LiteralOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class MonitoredEventItemTest {

  private final OpcUaServer server = mock(OpcUaServer.class);
  private final BaseEventTypeNode eventNode = mock(BaseEventTypeNode.class);
  private final UaNodeContext nodeContext = mock(UaNodeContext.class);
  private final AccessController accessController = mock(AccessController.class);

  private static final NodeId RECEIVABLE = new NodeId(1, "Receivable");
  private static final NodeId UNRECEIVABLE = new NodeId(1, "Unreceivable");

  private MonitoredEventItem item;

  @BeforeEach
  void setUp() {
    when(server.getStaticEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getReferenceTypeTree()).thenReturn(mock(ReferenceTypeTree.class));

    AccessControlManager accessControlManager = mock(AccessControlManager.class);
    when(accessControlManager.getReceiveEventsAccessCache())
        .thenReturn(new ReceiveEventsAccessCache(accessController));
    when(server.getAccessControlManager()).thenReturn(accessControlManager);
    when(accessController.checkReceiveEventsAccess(any(), any(), any()))
        .thenReturn(AccessResult.ALLOWED);

    when(nodeContext.getServer()).thenReturn(server);
    when(eventNode.getNodeContext()).thenReturn(nodeContext);

    item =
        new MonitoredEventItem(
            server,
            mock(Session.class),
            uint(1),
            uint(1),
            new ReadValueId(NodeIds.Server, AttributeId.EventNotifier.uid(), null, null),
            MonitoringMode.Reporting,
            TimestampsToReturn.Neither,
            uint(1),
            0.0,
            uint(10),
            true);
  }

  @Nested
  class FilterArming {

    /**
     * Element 1's operand is a structure that is not a FilterOperand, so validation reports the
     * element as Good but its operand as Bad_FilterOperandInvalid. Element 0 is Or(true, Element
     * 1), which never resolves element 1, so the where clause evaluates to true if it is armed.
     */
    private final ContentFilter badOperandWhereClause =
        where(
            element(FilterOperator.Or, literal(true), elementOperand(1)),
            element(FilterOperator.IsNull, notAFilterOperand()));

    @Test
    void filterWithBadOperandStatusIsNotArmed() throws Exception {
      item.installFilter(eventFilter(badOperandWhereClause));

      EventFilterResult filterResult = decodeFilterResult();
      ContentFilterElementResult elementResult =
          filterResult.getWhereClauseResult().getElementResults()[1];
      assertTrue(elementResult.getStatusCode().isGood(), "element status");
      assertEquals(
          StatusCodes.Bad_FilterOperandInvalid,
          elementResult.getOperandStatusCodes()[0].value(),
          "operand status");

      item.onEvent(eventNode);

      assertEquals(
          0, drainNotifications().size(), "event delivered by a filter with a bad operand");
    }

    // Control for the test above: the same where clause shape with a valid operand is armed.
    @Test
    void filterWithGoodOperandStatusIsArmed() throws Exception {
      item.installFilter(
          eventFilter(
              where(
                  element(FilterOperator.Or, literal(true), elementOperand(1)),
                  element(FilterOperator.IsNull, literal(null)))));

      item.onEvent(eventNode);

      assertEquals(1, drainNotifications().size());
    }

    @Test
    void refreshMarkerIsNotDeliveredByAFilterThatIsNotArmed() throws Exception {
      item.installFilter(eventFilter(badOperandWhereClause));

      item.onRefreshMarker(eventNode);

      assertEquals(0, drainNotifications().size());
    }
  }

  @Nested
  class ReceiveEvents {

    /**
     * Part 9 §4.5: a client brackets ConditionRefresh with RefreshStart and RefreshEnd, and acts on
     * RefreshEnd to drop the Conditions the refresh did not return. The markers describe the item,
     * not a Node, so they skip the ReceiveEvents check as they skip the where clause; held back
     * with the Events they bracket, they would leave the client waiting.
     */
    @Test
    void refreshMarkerIsDeliveredWhenTheSessionMayNotReceiveIt() throws Exception {
      when(accessController.checkReceiveEventsAccess(any(), any(), any()))
          .thenReturn(AccessResult.DENIED_USER_ACCESS);
      item.installFilter(eventFilter(where()));

      item.onEvent(eventNode);
      assertEquals(0, drainNotifications().size(), "the Event itself is held back");

      item.onRefreshMarker(eventNode);
      assertEquals(1, drainNotifications().size(), "the marker is delivered");
    }

    /**
     * The server rechecks an item's queue after a change that can deny its Session Events it was
     * allowed, such as a new user. An Event whose check passed before the change, but that was
     * still on its way into the queue when the recheck read it, must be checked again before it is
     * queued. Queued as it was, it would go out on the previous user's decision.
     */
    @Test
    void anEventCheckedBeforeARecheckIsCheckedAgainBeforeItIsQueued() throws Exception {
      item.installFilter(eventFilter(where()));

      // The first Event leaves the Session's decision cached as allowed.
      item.onEvent(eventNode);
      assertEquals(1, drainNotifications().size());

      // Hold the next delivery between its check, a cache hit, and its queueing.
      var paused = new AtomicBoolean(false);
      var selecting = new CountDownLatch(1);
      var proceed = new CountDownLatch(1);
      when(eventNode.getNodeContext())
          .thenAnswer(
              invocation -> {
                if (paused.compareAndSet(false, true)) {
                  selecting.countDown();
                  assertTrue(proceed.await(10, SECONDS));
                }
                return nodeContext;
              });

      CompletableFuture<Void> delivery = CompletableFuture.runAsync(() -> item.onEvent(eventNode));
      assertTrue(selecting.await(10, SECONDS), "the delivery passed its check");

      // The Session's user changes to one who may not receive the Event, which moves its access
      // epoch, and ActivateSession drops its decisions and rechecks its items.
      when(accessController.checkReceiveEventsAccess(any(), any(), any()))
          .thenReturn(AccessResult.DENIED_USER_ACCESS);
      Session session = item.getSession();
      when(session.getAccessEpoch()).thenReturn(1L);
      server
          .getAccessControlManager()
          .getReceiveEventsAccessCache()
          .invalidate(ReadAccessScope.session(session));
      item.recheckQueuedEvents(session);

      proceed.countDown();
      delivery.get(10, SECONDS);

      assertEquals(0, drainNotifications().size(), "the Event was checked again and held back");
    }

    /**
     * OPC 10000-4 §5.7.3.1: after a user identity change, the server re-evaluates the permissions
     * of the Session's MonitoredItems. Events queued for the previous user must not be published
     * before that, nor while it runs: the recheck checks the queue outside the item's lock, so a
     * Publish can reach the item in the middle of it. Once it ends, the Events the new user may
     * receive are published, and only those.
     */
    @Test
    void eventsQueuedForThePreviousUserArePublishedOnlyAsTheRecheckDecides() throws Exception {
      Session session = item.getSession();
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "receivable"));
      item.onEvent(event(UNRECEIVABLE, "unreceivable"));

      // The new user may receive Events from RECEIVABLE only. Hold their checks until the item has
      // been asked to publish.
      var checking = new CountDownLatch(1);
      var finish = new CountDownLatch(1);
      when(accessController.checkReceiveEventsAccess(any(), any(), any()))
          .thenAnswer(
              invocation -> {
                checking.countDown();
                assertTrue(finish.await(10, SECONDS), "the test let the check finish");

                return RECEIVABLE.equals(invocation.getArgument(2, NodeId.class))
                    ? AccessResult.ALLOWED
                    : AccessResult.DENIED_USER_ACCESS;
              });

      // ActivateSession changes the user, which moves the Session's access epoch, then drops the
      // Session's decisions and rechecks its items.
      when(session.getAccessEpoch()).thenReturn(1L);
      assertEquals(List.of(), drainMessages(), "held back before the recheck");

      server
          .getAccessControlManager()
          .getReceiveEventsAccessCache()
          .invalidate(ReadAccessScope.session(session));

      CompletableFuture<Void> recheck =
          CompletableFuture.runAsync(() -> item.recheckQueuedEvents(session));
      assertTrue(checking.await(10, SECONDS), "the recheck is checking the queue");

      assertFalse(item.hasNotifications(), "nothing to publish while the recheck runs");
      assertEquals(List.of(), drainMessages(), "held back while the recheck runs");

      finish.countDown();
      recheck.get(10, SECONDS);

      assertEquals(List.of("receivable"), drainMessages(), "released as the recheck decided");
    }

    // A timeout used to discard even a newer Event from the same origin that had already
    // passed a fresh check while the recheck was in flight.
    @Test
    void aRecheckDropsOnlyTheEventsItRead() throws Exception {
      Session session = item.getSession();
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "before"));

      // The new user's first check times out, held until an Event checked after it is queued.
      // Every later check grants.
      var firstCheck = new AtomicBoolean(true);
      var checking = new CountDownLatch(1);
      var finish = new CountDownLatch(1);
      when(accessController.checkReceiveEventsAccess(any(), any(), any()))
          .thenAnswer(
              invocation -> {
                if (firstCheck.compareAndSet(true, false)) {
                  checking.countDown();
                  assertTrue(finish.await(10, SECONDS), "the test let the check finish");

                  return new AccessResult.Denied(StatusCodes.Bad_Timeout);
                }

                return AccessResult.ALLOWED;
              });

      when(session.getAccessEpoch()).thenReturn(1L);

      CompletableFuture<Void> recheck =
          CompletableFuture.runAsync(() -> item.recheckQueuedEvents(session));
      assertTrue(checking.await(10, SECONDS), "the recheck is checking the queue");

      item.onEvent(event(RECEIVABLE, "during"));

      finish.countDown();
      recheck.get(10, SECONDS);

      assertEquals(List.of("during"), drainMessages(), "the Event the recheck did not read stays");
    }

    /**
     * A Session's refresh can reach an event item just after a TransferSubscriptions moved it to
     * another Session. Its recheck must leave the item alone: the Events queued on it are now for
     * the other Session, and the refreshed Session's decisions say nothing about whether they may
     * be delivered there.
     */
    @Test
    void aRecheckForASessionTheItemHasLeftDropsNothing() throws Exception {
      Session previous = item.getSession();
      Session current = mock(Session.class);
      when(accessController.checkReceiveEventsAccess(eq(previous), any(), any()))
          .thenReturn(AccessResult.DENIED_USER_ACCESS);
      item.installFilter(eventFilter(where()));

      item.setSession(current);
      item.onEvent(eventNode);
      item.recheckQueuedEvents(previous);

      assertEquals(
          1, drainNotifications().size(), "the Event queued for the current Session stays");
    }
  }

  @Nested
  class FilterEvaluation {

    // Event delivery loops call onEvent for every registered item; an unexpected exception from
    // evaluating one item's filter must be contained in that item.
    @Test
    void unexpectedExceptionDuringEvaluationDoesNotPropagate() throws Exception {
      item.installFilter(
          eventFilter(
              where(
                  element(
                      FilterOperator.Equals,
                      new SimpleAttributeOperand(
                          NodeIds.BaseEventType,
                          new QualifiedName[] {new QualifiedName(0, "Severity")},
                          AttributeId.Value.uid(),
                          null),
                      literal(1)))));

      when(eventNode.findNode(any(QualifiedName.class), any(), any()))
          .thenThrow(new IllegalStateException("event node lookup failure"));

      assertDoesNotThrow(() -> item.onEvent(eventNode));
      assertEquals(0, drainNotifications().size());
    }
  }

  @Nested
  class SelectClauseErrors {

    private final NodeId customEventTypeId = new NodeId(1, "CustomEventType");

    /**
     * Two select clauses: "Message" on BaseEventType, which resolves on the event, and
     * "DoesNotExist" on a custom event type, which validation reports as Bad_NodeIdUnknown because
     * the type has no such component.
     */
    private final EventFilter filterWithUnresolvableSelectClause =
        new EventFilter(
            new SimpleAttributeOperand[] {
              selectClause(NodeIds.BaseEventType, "Message"),
              selectClause(customEventTypeId, "DoesNotExist")
            },
            where());

    @BeforeEach
    void setUp() throws Exception {
      UaObjectTypeNode customEventType = mock(UaObjectTypeNode.class);
      when(customEventType.getNodeId()).thenReturn(customEventTypeId);
      when(customEventType.getNodeClass()).thenReturn(NodeClass.ObjectType);
      when(customEventType.getNodeContext()).thenReturn(nodeContext);

      AddressSpaceManager addressSpaceManager = mock(AddressSpaceManager.class);
      when(addressSpaceManager.getManagedNode(customEventTypeId))
          .thenReturn(Optional.of(customEventType));
      when(server.getAddressSpaceManager()).thenReturn(addressSpaceManager);

      UaVariableNode messageNode = mock(UaVariableNode.class);
      when(messageNode.getNodeClass()).thenReturn(NodeClass.Variable);
      when(messageNode.readAttribute(any(), eq(AttributeId.Value)))
          .thenReturn(new DataValue(new Variant(LocalizedText.english("hello"))));

      when(eventNode.getTypeDefinitionNode()).thenReturn(customEventType);
      when(eventNode.findNode(eq(new QualifiedName(0, "Message")), any(), any()))
          .thenReturn(Optional.of(messageNode));
    }

    /**
     * Part 4 §7.22.3: a select clause that fails validation yields a null value in the
     * corresponding event field. The error is reported in the EventFilterResult; it does not stop
     * delivery of the event or of the fields that did resolve.
     */
    @Test
    void eventIsDeliveredWithNullFieldForSelectClauseThatFailedValidation() throws Exception {
      item.installFilter(filterWithUnresolvableSelectClause);

      StatusCode[] selectClauseResults = decodeFilterResult().getSelectClauseResults();
      assertEquals(StatusCode.GOOD, selectClauseResults[0]);
      assertEquals(StatusCodes.Bad_NodeIdUnknown, selectClauseResults[1].value());

      item.onEvent(eventNode);

      List<UaStructuredType> notifications = drainNotifications();
      assertEquals(1, notifications.size(), "event delivered");

      Variant[] eventFields = ((EventFieldList) notifications.get(0)).getEventFields();
      assertEquals(LocalizedText.english("hello"), eventFields[0].value(), "resolved field");
      assertEquals(Variant.NULL_VALUE, eventFields[1], "unresolvable field");
    }

    @Test
    void refreshMarkerIsDeliveredWhenASelectClauseFailedValidation() throws Exception {
      item.installFilter(filterWithUnresolvableSelectClause);

      item.onRefreshMarker(eventNode);

      assertEquals(1, drainNotifications().size());
    }
  }

  /** An Event of BaseEventType from {@code sourceNode} whose Message is {@code message}. */
  private BaseEventTypeNode event(NodeId sourceNode, String message) throws UaException {
    UaVariableNode messageNode = mock(UaVariableNode.class);
    when(messageNode.getNodeClass()).thenReturn(NodeClass.Variable);
    when(messageNode.readAttribute(any(), eq(AttributeId.Value)))
        .thenReturn(new DataValue(new Variant(LocalizedText.english(message))));

    BaseEventTypeNode event = mock(BaseEventTypeNode.class);
    when(event.getNodeContext()).thenReturn(nodeContext);
    when(event.getEventType()).thenReturn(NodeIds.BaseEventType);
    when(event.getSourceNode()).thenReturn(sourceNode);
    when(event.findNode(eq(new QualifiedName(0, "Message")), any(), any()))
        .thenReturn(Optional.of(messageNode));

    return event;
  }

  /** Publish the item's queue, if it is not held back, and return each Event's Message. */
  private List<String> drainMessages() {
    return drainNotifications().stream()
        .map(n -> ((LocalizedText) ((EventFieldList) n).getEventFields()[0].value()).text())
        .toList();
  }

  private EventFilterResult decodeFilterResult() {
    return (EventFilterResult) item.getFilterResult().decode(DefaultEncodingContext.INSTANCE);
  }

  private List<UaStructuredType> drainNotifications() {
    var notifications = new ArrayList<UaStructuredType>();
    item.getNotifications(notifications, Integer.MAX_VALUE);
    return notifications;
  }

  private static EventFilter eventFilter(ContentFilter whereClause) {
    return new EventFilter(
        new SimpleAttributeOperand[] {selectClause(NodeIds.BaseEventType, "Message")}, whereClause);
  }

  private static SimpleAttributeOperand selectClause(NodeId typeDefinitionId, String browseName) {
    return new SimpleAttributeOperand(
        typeDefinitionId,
        new QualifiedName[] {new QualifiedName(0, browseName)},
        AttributeId.Value.uid(),
        null);
  }

  private static ContentFilter where(ContentFilterElement... elements) {
    return new ContentFilter(elements);
  }

  private static ContentFilterElement element(FilterOperator operator, Object... operands) {
    var encodedOperands = new ExtensionObject[operands.length];

    for (int i = 0; i < operands.length; i++) {
      encodedOperands[i] =
          operands[i] instanceof ExtensionObject xo
              ? xo
              : ExtensionObject.encode(
                  DefaultEncodingContext.INSTANCE, (FilterOperand) operands[i]);
    }

    return new ContentFilterElement(operator, encodedOperands);
  }

  private static ExtensionObject notAFilterOperand() {
    return ExtensionObject.encode(
        DefaultEncodingContext.INSTANCE,
        new ReadValueId(NodeIds.Server, AttributeId.Value.uid(), null, null));
  }

  private static LiteralOperand literal(Object value) {
    return new LiteralOperand(new Variant(value));
  }

  private static ElementOperand elementOperand(int index) {
    return new ElementOperand(uint(index));
  }
}
