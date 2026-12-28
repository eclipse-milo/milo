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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessControlManager;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessCache;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessScope;
import org.eclipse.milo.opcua.sdk.server.access.ReceiveEventsAccessCache;
import org.eclipse.milo.opcua.sdk.server.conditions.ConditionManager;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.objects.ConditionTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.EventInstantiator;
import org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager;
import org.eclipse.milo.opcua.sdk.server.util.RingBuffer;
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

  private static final NodeId FIRST = new NodeId(1, "First");
  private static final NodeId SECOND = new NodeId(1, "Second");
  private static final NodeId THIRD = new NodeId(1, "Third");
  private static final NodeId FOURTH = new NodeId(1, "Fourth");

  private MonitoredEventItem item;

  @BeforeEach
  void setUp() {
    when(server.getStaticEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getReferenceTypeTree()).thenReturn(mock(ReferenceTypeTree.class));

    AccessControlManager accessControlManager = mock(AccessControlManager.class);
    when(accessControlManager.getReceiveEventsAccessCache())
        .thenReturn(new ReceiveEventsAccessCache(accessController));
    when(accessControlManager.getReadAccessCache())
        .thenReturn(new ReadAccessCache(accessController));
    when(server.getAccessControlManager()).thenReturn(accessControlManager);
    when(server.getAccessController()).thenReturn(accessController);
    when(accessController.checkReceiveEventsAccess(any(), any(), any()))
        .thenReturn(AccessResult.ALLOWED);
    when(accessController.checkEventFieldAccess(any(), any(), any()))
        .thenReturn(AccessResult.ALLOWED);

    when(nodeContext.getServer()).thenReturn(server);
    when(eventNode.getNodeContext()).thenReturn(nodeContext);

    item = new TestEventItem(server);
  }

  /** An event item on a Session of its own, with room for ten Events. */
  private static class TestEventItem extends MonitoredEventItem {

    TestEventItem(OpcUaServer server) {
      super(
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
  }

  /** What an item reports of one gather: the SourceNode of each Event, in order. */
  private static class Origins implements MonitoredEventItem.OriginCollector {

    final List<NodeId> sourceNodes = new ArrayList<>();
    boolean unknown = false;

    @Override
    public void addOrigin(NodeId eventType, NodeId sourceNode) {
      sourceNodes.add(sourceNode);
    }

    @Override
    public void addUnknownOrigin() {
      unknown = true;
    }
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
     * The where clause is the client's and can be expensive, and it runs on the thread that fires
     * the Event. An Event the Session may not receive must not cost that.
     */
    @Test
    void whereClauseIsNotEvaluatedForAnEventTheSessionMayNotReceive() throws Exception {
      item.installFilter(
          eventFilter(
              where(
                  element(
                      FilterOperator.IsNull, selectClause(NodeIds.BaseEventType, "Severity")))));

      var evaluations = new AtomicInteger(0);
      when(eventNode.findNode(eq(new QualifiedName(0, "Severity")), any(), any()))
          .thenAnswer(invocation -> {
            evaluations.incrementAndGet();
            return Optional.empty();
          });

      when(accessController.checkReceiveEventsAccess(any(), any(), any()))
          .thenReturn(AccessResult.DENIED_USER_ACCESS);
      item.onEvent(eventNode);
      assertEquals(0, evaluations.get(), "evaluations for an Event that is held back");

      when(accessController.checkReceiveEventsAccess(any(), any(), any()))
          .thenReturn(AccessResult.ALLOWED);
      when(eventNode.getSourceNode()).thenReturn(RECEIVABLE);
      item.onEvent(eventNode);
      assertEquals(1, evaluations.get(), "control: evaluations for an Event that is delivered");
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
          .thenAnswer(invocation -> {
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
     * of the Session's MonitoredItems. Events queued before the change must not be published before
     * that, nor while it runs: the recheck checks the queue outside the item's lock, so a Publish
     * can reach the item in the middle of it. Once it ends, the Events the Session may still
     * receive are published, and only those.
     *
     * <p>The change here leaves the user the same: the same user activates the Session again and
     * its permissions have changed, so only the access epoch moves. Until #2428 this test stood for
     * a change to another user too. The Events queued for another user are now dropped whatever the
     * new user may receive, which {@link
     * #eventsQueuedForAnotherUserAreDroppedThoughTheUserMayReceiveThem} covers.
     */
    @Test
    void eventsQueuedBeforeAReactivationArePublishedOnlyAsTheRecheckDecides() throws Exception {
      Session session = item.getSession();
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "receivable"));
      item.onEvent(event(UNRECEIVABLE, "unreceivable"));

      // The Session may now receive Events from RECEIVABLE only. Hold their checks until the item
      // has been asked to publish.
      var checking = new CountDownLatch(1);
      var finish = new CountDownLatch(1);
      when(accessController.checkReceiveEventsAccess(any(), any(), any()))
          .thenAnswer(invocation -> {
            checking.countDown();
            assertTrue(finish.await(10, SECONDS), "the test let the check finish");

            return RECEIVABLE.equals(invocation.getArgument(2, NodeId.class))
                ? AccessResult.ALLOWED
                : AccessResult.DENIED_USER_ACCESS;
          });

      // ActivateSession moves the Session's access epoch, then drops the Session's decisions
      // and rechecks its items.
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

    /**
     * An Event is queued for the user its Session had when it arrived: the where clause and the
     * select clauses ran for that user. After a change of user the recheck released every queued
     * Event the new user may receive, so the new user got Events built for the previous one
     * (#2428). They are dropped now, though both users may receive them, and a switch back to the
     * first user does not bring them back, because the Session's user epoch has moved twice.
     *
     * <p>The drop is by Event and not by queue. A ConditionRefresh marker tells the client about
     * the item, so it stays (Part 9 §4.5), and so does an Event that arrived after the change and
     * joined the queue before the recheck: it was checked for the user the Session has now.
     */
    @Test
    void eventsQueuedForAnotherUserAreDroppedThoughTheUserMayReceiveThem() throws Exception {
      Session session = item.getSession();
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "for the first user"));
      item.onRefreshMarker(event(RECEIVABLE, "marker"));

      // The Session switches to another user and back.
      when(session.getAccessEpoch()).thenReturn(2L);
      when(session.getUserEpoch()).thenReturn(2L);
      item.onEvent(event(RECEIVABLE, "after the switch"));
      assertEquals(List.of(), drainMessages(), "held back before the recheck");

      item.recheckQueuedEvents(session);

      assertEquals(List.of("marker", "after the switch"), drainMessages());
    }

    /**
     * A dropped Event of a Condition leaves the client with a stale view of the Condition, as an
     * overflow does, so the item asks for a RefreshRequired marker (Part 9 §5.11.4). It asks during
     * the recheck: the drop can empty the queue, and an item with nothing queued is not drained, so
     * a request left for the next drain would wait for an unrelated Event.
     */
    @Test
    void aDroppedConditionEventAsksForARefreshRequiredMarker() throws Exception {
      BaseEventTypeNode refreshRequired = event(RECEIVABLE, "refresh required");
      ConditionManager conditionManager = mock(ConditionManager.class);
      doAnswer(
              invocation -> {
                item.onRefreshMarker(refreshRequired);
                return null;
              })
          .when(conditionManager)
          .onConditionEventOverflow(item);
      when(server.getConditionManager()).thenReturn(conditionManager);

      Session session = item.getSession();
      item.installFilter(eventFilter(where()));
      item.onEvent(event(ConditionTypeNode.class, RECEIVABLE, "condition"));

      when(session.getAccessEpoch()).thenReturn(1L);
      when(session.getUserEpoch()).thenReturn(1L);
      item.recheckQueuedEvents(session);

      assertEquals(List.of("refresh required"), drainMessages());
    }

    /**
     * The transfer compares the two users outside the Subscription's lock, so the Session the item
     * leaves can change its user before the move commits. The comparison was made for the user
     * before that change. Neither that user's Events nor those queued since for the next user are
     * the new Session's: taking the old Session's current user for the compared one handed the new
     * Session the Events of a user nobody compared it with.
     */
    @Test
    void aTransferDropsTheEventsOfASessionWhoseUserChangedAfterTheComparison() throws Exception {
      Session previous = item.getSession();
      Session current = mock(Session.class);
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "for the user compared"));

      when(previous.getAccessEpoch()).thenReturn(1L);
      when(previous.getUserEpoch()).thenReturn(1L);
      item.onEvent(event(RECEIVABLE, "for the user after the change"));

      item.setSession(current, 0L, 0L);
      item.recheckQueuedEvents(current);

      assertEquals(List.of(), drainMessages());
    }

    /**
     * The new Session can change its user after the transfer compared the two, even to another user
     * and back before the item is checked for it. Its Identity then equals the one the Events were
     * queued for, on the Session the item left, but it has had another user since. The item counts
     * the user as the new Session's from the epoch the transfer read, so the change shows.
     */
    @Test
    void aTransferDropsTheEventsForASessionWhoseUserChangedAfterTheComparison() throws Exception {
      Session current = mock(Session.class);
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "for the user compared"));

      when(current.getAccessEpoch()).thenReturn(2L);
      when(current.getUserEpoch()).thenReturn(2L);
      item.setSession(current, 0L, 0L);
      item.recheckQueuedEvents(current);

      assertEquals(List.of(), drainMessages());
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
          .thenAnswer(invocation -> {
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
     * A Subscription asks an event item where each Event it gathers came from, so the Event can be
     * checked again when the Session behind a NotificationMessage kept for Republish changes. The
     * item used to answer as it wrapped each Event, in a method a subclass can replace: such an
     * item reported nothing, and its Events were republished without a check. The item records an
     * Event as it takes the Event from the queue instead. A marker has no origin.
     */
    @Test
    void theOriginsOfGatheredEventsDoNotDependOnHowASubclassWrapsThem() throws Exception {
      item =
          new TestEventItem(server) {
            @Override
            protected EventFieldList wrapQueueValue(QueuedEvent value) {
              return new EventFieldList(uint(1), value.fields());
            }
          };
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "event"));
      item.onRefreshMarker(event(UNRECEIVABLE, "marker"));

      var notifications = new ArrayList<UaStructuredType>();
      var origins = new Origins();
      item.getNotifications(notifications, Integer.MAX_VALUE, origins);

      assertEquals(2, notifications.size());
      assertEquals(List.of(RECEIVABLE), origins.sourceNodes);
      assertFalse(origins.unknown);
    }

    /**
     * A client can have a Subscription take one notification per Publish from a queue of up to
     * 65,535 Events. The item used to find out what a gather took by copying the queue before and
     * after it, under its lock, so draining a queue cost the square of its length. A gather must
     * not read the Events it leaves, and it answers for the Events it took and no others.
     */
    @Test
    void aGatherReadsNoneOfTheEventsItLeavesInTheQueue() throws Exception {
      var reads = new AtomicInteger();
      item =
          new TestEventItem(server) {
            {
              queue =
                  new RingBuffer<QueuedEvent>(10) {
                    @Override
                    public QueuedEvent get(int index) {
                      reads.incrementAndGet();

                      return super.get(index);
                    }
                  };
            }
          };
      item.installFilter(eventFilter(where()));
      item.onEvent(event(FIRST, "first"));
      item.onEvent(event(SECOND, "second"));
      item.onEvent(event(THIRD, "third"));

      var first = new Origins();
      item.getNotifications(new ArrayList<>(), 1, first);
      var second = new Origins();
      item.getNotifications(new ArrayList<>(), 1, second);

      assertEquals(List.of(FIRST), first.sourceNodes);
      assertEquals(List.of(SECOND), second.sourceNodes);
      assertEquals(0, reads.get(), "reads of Events still in the queue");
    }

    /**
     * A subclass can gather from the item again, into another list, while it wraps an Event of a
     * gather in progress. Each gather answers for the Events that went to its own list. The item
     * used to answer from what had left the queue by the end of a gather, so the outer gather
     * answered for the Events the inner ones took: a NotificationMessage kept for Republish was
     * then checked for Events it does not hold. The item records each Event for the gather that
     * takes it, and an inner gather that asks for no origins adds nothing to the outer one.
     */
    @Test
    void aGatherStartedWhileAnotherWrapsAnEventAnswersForItsOwnEvents() throws Exception {
      var inner = new ArrayList<UaStructuredType>();
      var innerOrigins = new Origins();
      var innerWithoutOrigins = new ArrayList<UaStructuredType>();

      item =
          new TestEventItem(server) {
            private boolean nested = false;

            @Override
            protected EventFieldList wrapQueueValue(QueuedEvent value) {
              if (!nested) {
                nested = true;

                getNotifications(inner, 1, innerOrigins);
                getNotifications(innerWithoutOrigins, 1);
              }

              return super.wrapQueueValue(value);
            }
          };
      item.installFilter(eventFilter(where()));
      for (NodeId sourceNode : List.of(FIRST, SECOND, THIRD, FOURTH)) {
        item.onEvent(event(sourceNode, "event"));
      }

      var outer = new ArrayList<UaStructuredType>();
      var outerOrigins = new Origins();
      item.getNotifications(outer, 2, outerOrigins);

      assertEquals(
          List.of(2, 1, 1), List.of(outer.size(), inner.size(), innerWithoutOrigins.size()));
      assertEquals(List.of(FIRST, FOURTH), outerOrigins.sourceNodes);
      assertEquals(List.of(SECOND), innerOrigins.sourceNodes);
      assertFalse(outerOrigins.unknown);
    }

    /**
     * The EventQueueOverflow Event never passes through the queue: the item makes it during a
     * gather and adds it to the list itself. It is the item's own, like a marker, so the gather
     * still accounts for everything in its list. Were it taken for a notification of unknown
     * origin, the client would lose every kept NotificationMessage that reports an overflow the
     * next time its Session is activated.
     */
    @Test
    void theOverflowEventIsTheItemsOwnAndHasNoOrigin() throws Exception {
      overflowEventQueue();

      var notifications = new ArrayList<UaStructuredType>();
      var origins = new Origins();
      item.getNotifications(notifications, Integer.MAX_VALUE, origins);

      assertEquals(11, notifications.size(), "the ten queued Events and the overflow Event");
      assertEquals(10, origins.sourceNodes.size());
      assertFalse(origins.unknown);
    }

    // A user change can empty the queue. The overflow Event is generated at gather time, so
    // waiting for another queued Event can leave the client unaware of the loss indefinitely.
    @Test
    void overflowIsReportedEvenWhenTheUserChangeDiscardsEveryQueuedEvent() throws Exception {
      overflowEventQueue();
      Session session = item.getSession();
      when(session.getAccessEpoch()).thenReturn(1L);
      when(session.getUserEpoch()).thenReturn(1L);

      assertFalse(item.hasNotifications());
      item.recheckQueuedEvents(session);

      item.setMonitoringMode(MonitoringMode.Sampling);
      assertFalse(item.hasNotifications());
      item.setMonitoringMode(MonitoringMode.Reporting);
      assertTrue(item.hasNotifications());

      // A second activation can intervene between the readiness check and the gather.
      when(session.getAccessEpoch()).thenReturn(2L);
      assertTrue(drainMessages().isEmpty());
      item.recheckQueuedEvents(session);
      assertEquals(List.of("overflow"), drainMessages());
      assertFalse(item.hasNotifications());
    }

    private void overflowEventQueue() throws UaException {
      BaseEventTypeNode overflow = event(NodeIds.Server, "overflow");
      EventInstantiator eventInstantiator = mock(EventInstantiator.class);
      when(eventInstantiator.createEvent(any(), any())).thenReturn(overflow);
      when(server.getEventInstantiator()).thenReturn(eventInstantiator);
      when(item.getSession().getSubscriptionManager()).thenReturn(mock(SubscriptionManager.class));

      item.installFilter(eventFilter(where()));
      for (int i = 0; i < 11; i++) {
        item.onEvent(event(RECEIVABLE, "event"));
      }
    }

    /**
     * A transfer moves an item with the user epochs it compared the two Sessions at, through a
     * method of its own. A subclass that overrides the one-argument setter to learn of the item's
     * moves must still hear of a transfer, as it did when that setter was the only one. The move
     * goes through it, and the Events queued for the same user are still kept: the one-argument
     * setter alone would have them dropped.
     *
     * <p>The move is complete when the superclass returns, so an Event the subclass delivers right
     * then is queued for the user the item has on its new Session. The item used to settle that
     * user only after the subclass's setter had returned. An Event delivered inside it was queued
     * for a user the item never had, and the recheck dropped it from a transfer between two
     * Sessions of one user.
     */
    @Test
    void aTransferMovesTheItemThroughTheOneArgumentSetter() throws Exception {
      BaseEventTypeNode deliveredInTheSetter = event(RECEIVABLE, "delivered in the setter");
      var moves = new ArrayList<Session>();
      item =
          new TestEventItem(server) {
            @Override
            public synchronized void setSession(Session session) {
              moves.add(session);

              super.setSession(session);

              onEvent(deliveredInTheSetter);
            }
          };
      Session current = mock(Session.class);
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "queued before the transfer"));

      item.setSession(current, 0L, 0L);
      item.recheckQueuedEvents(current);

      assertEquals(List.of(current), moves);
      assertEquals(
          List.of("queued before the transfer", "delivered in the setter"), drainMessages());
    }

    /**
     * A subclass can run code of its own in the one-argument setter before it calls the superclass,
     * and the Session the item leaves can change its user meanwhile. The item reads that Session's
     * user epoch as it makes the move, not when the transfer asks for the move. Read at the start,
     * the epoch missed the change: an Event queued for the next user was counted one user ahead of
     * the item, a single change of user on the new Session brought the item level with it, and that
     * Session's next user got the Event.
     */
    @Test
    void aTransferReadsTheUserOfTheSessionTheItemLeavesAsItMoves() throws Exception {
      BaseEventTypeNode forTheNextUser = event(RECEIVABLE, "for the next user");
      item =
          new TestEventItem(server) {
            @Override
            public synchronized void setSession(Session session) {
              // The Session the item is leaving changes its user, and an Event arrives for it.
              Session previous = getSession();
              when(previous.getAccessEpoch()).thenReturn(1L);
              when(previous.getUserEpoch()).thenReturn(1L);
              onEvent(forTheNextUser);

              super.setSession(session);
            }
          };
      Session current = mock(Session.class);
      item.installFilter(eventFilter(where()));

      item.setSession(current, 0L, 0L);

      // The new Session changes its user once before the item is checked for it.
      when(current.getAccessEpoch()).thenReturn(1L);
      when(current.getUserEpoch()).thenReturn(1L);
      item.recheckQueuedEvents(current);

      assertEquals(List.of(), drainMessages());
    }

    /**
     * The transfer compared the user of the Session the item was on with the user of the Session it
     * asked for. A subclass that takes the item through a third Session on the way makes two moves
     * nobody compared any users for, and the transfer's comparison must not be taken for either:
     * the Events the item queued on the third Session are for that Session's user.
     */
    @Test
    void aComparisonOfUsersIsNotTakenForAMoveFromAnotherSession() throws Exception {
      Session third = mock(Session.class);
      BaseEventTypeNode queuedOnTheThird = event(RECEIVABLE, "queued on the third Session");
      item =
          new TestEventItem(server) {
            @Override
            public synchronized void setSession(Session session) {
              super.setSession(third);

              onEvent(queuedOnTheThird);

              super.setSession(session);
            }
          };
      Session current = mock(Session.class);
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "queued before the moves"));

      item.setSession(current, 0L, 0L);
      item.recheckQueuedEvents(current);

      assertEquals(List.of(), drainMessages());
    }

    /**
     * Setting the Session the item is already on moves nothing, so the Events it has queued are
     * still queued for the same user. Counting every call of the setter as a move to another user
     * dropped them at the next recheck.
     */
    @Test
    void settingTheSessionTheItemIsOnKeepsItsEvents() throws Exception {
      Session session = item.getSession();
      item.installFilter(eventFilter(where()));
      item.onEvent(event(RECEIVABLE, "queued"));

      item.setSession(session);
      item.recheckQueuedEvents(session);

      assertEquals(List.of("queued"), drainMessages());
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
    return event(BaseEventTypeNode.class, sourceNode, message);
  }

  /** An Event from {@code sourceNode} whose Message is {@code message}, of the given node class. */
  private BaseEventTypeNode event(
      Class<? extends BaseEventTypeNode> type, NodeId sourceNode, String message)
      throws UaException {

    UaVariableNode messageNode = mock(UaVariableNode.class);
    when(messageNode.getNodeClass()).thenReturn(NodeClass.Variable);
    when(messageNode.readAttribute(any(), eq(AttributeId.Value)))
        .thenReturn(new DataValue(new Variant(LocalizedText.english(message))));

    BaseEventTypeNode event = mock(type);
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
