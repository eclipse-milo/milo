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
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedDataItemParameters;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.DataItemListener;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateResult;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** How CreateMonitoredItems treats a data item the Session is denied read access to. */
class SubscriptionManagerReadAccessTest {

  private static final UInteger SUBSCRIPTION_ID = uint(1);

  private final Map<UInteger, BaseMonitoredItem<?>> ownedMonitoredItems = new HashMap<>();

  private final OpcUaServer server = mock(OpcUaServer.class);
  private final AccessController accessController = mock(AccessController.class);
  private final AddressSpaceManager addressSpaceManager = mock(AddressSpaceManager.class);
  private final Session session = mock(Session.class);
  private final ServiceRequestContext context = mock(ServiceRequestContext.class);

  // What the Session reports as its access epoch and user epoch, and what a create does between
  // checking its items and adding them to the Subscription.
  private final AtomicLong sessionAccessEpoch = new AtomicLong();
  private final AtomicLong sessionUserEpoch = new AtomicLong();
  private Runnable beforeItemsJoin = () -> {};
  private Runnable afterItemsJoin = () -> {};

  // What the server has scheduled and not run yet.
  private final ArrayDeque<Runnable> scheduled = new ArrayDeque<>();

  private final ReadValueId itemToMonitor =
      new ReadValueId(
          new NodeId(2, "variable"), AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE);

  private SubscriptionManager manager;

  @BeforeEach
  void setUp() throws Exception {
    OpcUaServerConfig config = mock(OpcUaServerConfig.class);
    ExecutorService executor = mock(ExecutorService.class);
    doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(0).run();
              return null;
            })
        .when(executor)
        .execute(any());
    when(config.getExecutor()).thenReturn(executor);
    when(config.getLimits()).thenReturn(new OpcUaServerConfigLimits() {});

    when(server.getConfig()).thenReturn(config);
    when(server.getAccessController()).thenReturn(accessController);
    when(server.getAddressSpaceManager()).thenReturn(addressSpaceManager);
    when(server.getDataItemListener()).thenReturn(new DataItemListener() {});
    when(server.getStaticEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getMonitoredItemCount()).thenReturn(new AtomicLong());

    ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    when(scheduler.schedule(any(Runnable.class), anyLong(), any()))
        .thenAnswer(invocation -> {
          scheduled.add(invocation.getArgument(0));
          return null;
        });
    when(server.getScheduledExecutorService()).thenReturn(scheduler);

    when(session.getAccessEpoch()).thenAnswer(invocation -> sessionAccessEpoch.get());
    when(session.getUserEpoch()).thenAnswer(invocation -> sessionUserEpoch.get());

    manager = new SubscriptionManager(session, server);

    Subscription subscription = mock(Subscription.class);
    when(subscription.getId()).thenReturn(SUBSCRIPTION_ID);
    when(subscription.getSubscriptionManager()).thenReturn(manager);
    when(subscription.getMonitoredItems()).thenReturn(ownedMonitoredItems);
    when(subscription.nextItemId()).thenReturn(1L);
    doAnswer(
            invocation -> {
              beforeItemsJoin.run();

              List<BaseMonitoredItem<?>> items = invocation.getArgument(0);
              items.forEach(item -> ownedMonitoredItems.put(item.getId(), item));

              afterItemsJoin.run();
              return null;
            })
        .when(subscription)
        .addMonitoredItems(anyList());
    subscriptions(manager).put(SUBSCRIPTION_ID, subscription);

    // NodeClass, EventNotifier, DataType, MinimumSamplingInterval of an Int32 Variable.
    when(addressSpaceManager.read(any(), eq(0.0), eq(TimestampsToReturn.Neither), anyList()))
        .thenReturn(
            List.of(
                new DataValue(new Variant(NodeClass.Variable)),
                new DataValue(Variant.NULL_VALUE),
                new DataValue(new Variant(NodeIds.Int32)),
                new DataValue(new Variant(0.0))));
    when(addressSpaceManager.onCreateDataItem(eq(itemToMonitor), any(), any()))
        .thenReturn(new RevisedDataItemParameters(100.0, uint(1)));
  }

  /**
   * Part 4 §5.13.2.1: the create succeeds and the denial goes to the Publish response. The denial
   * is queued on the item at create time, before the AddressSpace has sampled it.
   */
  @Test
  void readAccessDenialCreatesTheItemWithTheDenialQueued() throws Exception {
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS));

    CreateMonitoredItemsResponse response =
        manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredItemCreateResult[] results = requireNonNull(response.getResults());
    assertEquals(1, results.length);
    assertEquals(StatusCode.GOOD, results[0].getStatusCode());

    assertEquals(1, ownedMonitoredItems.size());
    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());

    List<DataValue> queued = drain(item);
    assertEquals(1, queued.size());
    assertEquals(StatusCodes.Bad_UserAccessDenied, queued.get(0).statusCode().getValue());
    assertEquals(
        AccessResult.DENIED_USER_ACCESS,
        item.getReadAccessResult(),
        "the create-time result is the result the item reports");
  }

  // Only read-access denials are deferred; an AccessRestriction the channel does not satisfy
  // still fails the item in CreateMonitoredItems.
  @Test
  void securityModeDenialStillFailsTheItem() throws Exception {
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.DENIED_SECURITY_MODE));

    CreateMonitoredItemsResponse response =
        manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredItemCreateResult[] results = requireNonNull(response.getResults());
    assertEquals(1, results.length);
    assertEquals(
        new StatusCode(StatusCodes.Bad_SecurityModeInsufficient), results[0].getStatusCode());

    assertTrue(ownedMonitoredItems.isEmpty());
  }

  // An event item has no sampled value to carry a denial, so a read-access denial from the
  // AccessController still fails it in CreateMonitoredItems.
  @Test
  void readAccessDenialStillFailsAnEventItem() throws Exception {
    var eventItemToMonitor =
        new ReadValueId(
            new NodeId(2, "object"),
            AttributeId.EventNotifier.uid(),
            null,
            QualifiedName.NULL_VALUE);

    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(eventItemToMonitor, AccessResult.DENIED_USER_ACCESS));

    var request =
        new MonitoredItemCreateRequest(
            eventItemToMonitor,
            MonitoringMode.Reporting,
            new MonitoringParameters(uint(1), 0.0, null, uint(1), true));

    CreateMonitoredItemsResponse response =
        manager.createMonitoredItems(context, createRequest(request));

    MonitoredItemCreateResult[] results = requireNonNull(response.getResults());
    assertEquals(1, results.length);
    assertEquals(new StatusCode(StatusCodes.Bad_UserAccessDenied), results[0].getStatusCode());

    assertTrue(ownedMonitoredItems.isEmpty());
  }

  // A custom AccessController that answers nothing for an item must not fail the create. The item
  // is created allowed, as before the create-time check was seeded, and is refreshed from there.
  @Test
  void aMissingAccessResultCreatesTheItemAllowed() throws Exception {
    when(accessController.checkReadAccess(eq(session), anyList())).thenReturn(Map.of());

    CreateMonitoredItemsResponse response =
        manager.createMonitoredItems(context, createRequest(createItem()));

    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0].getStatusCode());
    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());
    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
  }

  /**
   * Part 4 §5.13.2.1: an identity or endpoint change can revoke read access to every item of the
   * Session at once. Values queued before the change were sampled and checked for the previous user
   * or channel, so an item the Session may no longer read applies the new denial, drops those
   * queued values, and queues the denial in their place without waiting for a sample.
   */
  @Test
  void refreshReadAccessWithANewDenialDropsTheValuesQueuedBeforeTheChange() throws Exception {
    MonitoredDataItem item = createAllowedItemWithQueuedValues(1, 2);
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS));

    manager.refreshReadAccess();

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(
        List.of(StatusCodes.Bad_UserAccessDenied),
        drain(item).stream().map(value -> value.statusCode().getValue()).toList());
  }

  // The control for the test above: a client reactivating on a new channel keeps the values it
  // may still read. Only a new denial drops them.
  @Test
  void refreshReadAccessThatStillAllowsKeepsTheQueuedValues() throws Exception {
    MonitoredDataItem item = createAllowedItemWithQueuedValues(1, 2);

    manager.refreshReadAccess();

    assertEquals(List.of(1, 2), drain(item).stream().map(value -> value.value().value()).toList());
  }

  // ActivateSession calls the refresh after committing the change, so a check that throws must not
  // fail the service. Part 4 §5.7.3.1 has the Server evaluate the Permissions again after a change
  // of user, so the answer an item had does not carry over. The item is denied until the check that
  // is scheduled in its place succeeds.
  @Test
  void refreshReadAccessWhoseCheckThrowsWithholdsValuesUntilACheckSucceeds() throws Exception {
    MonitoredDataItem item = createAllowedItemWithQueuedValues(1, 2);
    changeUser();
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenThrow(new IllegalStateException("role mapper failed"))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));

    assertDoesNotThrow(() -> manager.refreshReadAccess());

    assertEquals(List.of(StatusCodes.Bad_InternalError), statusCodes(drain(item)));

    item.setValue(new DataValue(new Variant(3)));
    assertTrue(drain(item).isEmpty(), "nothing was decided for the new user");

    runScheduled();

    assertEquals(List.of(3), values(drain(item)), "the new user may read the Node");
  }

  // Two identity changes in quick succession each run a refresh. One whose check straddles the
  // second change answers for the previous user, so it applies nothing and leaves the item to the
  // refresh of the later change.
  @Test
  void refreshReadAccessOvertakenByAnotherChangeAppliesNothing() throws Exception {
    MonitoredDataItem item = createAllowedItem();
    var accessEpoch = new AtomicLong();
    when(session.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenAnswer(invocation -> {
          accessEpoch.incrementAndGet();
          return Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS);
        });

    manager.refreshReadAccess();

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
  }

  // Two ActivateSession requests can overlap. When the later one changes the identity and applies
  // its answer while this refresh is still applying its own, this refresh's answer is for the
  // previous identity, so it must neither replace the later answer nor drop the value queued under
  // it.
  @Test
  void refreshReadAccessOvertakenWhileApplyingKeepsTheLaterAnswerAndItsValues() throws Exception {
    MonitoredDataItem item = createAllowedItemWithQueuedValues();
    var accessEpoch = new AtomicLong();
    when(session.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());

    // Looking up this refresh's answer stands in for the moment the later ActivateSession commits
    // its identity and applies its own answer, under which a value is then queued. The later
    // answer is applied with the Session and access epoch it was checked for, as the SDK applies
    // it: the queue is held back from the change until then.
    var staleAnswers =
        new HashMap<ReadValueId, AccessResult>(
            Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS)) {
          @Override
          public AccessResult get(Object key) {
            long laterEpoch = accessEpoch.incrementAndGet();
            item.setReadAccessResultAfterSessionChange(
                AccessResult.ALLOWED, session, item.getMoves(), laterEpoch);
            item.setValue(new DataValue(new Variant(42)));
            return super.get(key);
          }
        };
    when(accessController.checkReadAccess(eq(session), anyList())).thenReturn(staleAnswers);

    manager.refreshReadAccess();

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
    assertEquals(List.of(42), drain(item).stream().map(value -> value.value().value()).toList());
  }

  // ActivateSession commits the change, which advances the Session's access epoch, before this
  // refresh has an answer for it. A Publish that arrived while the check ran used to send the
  // values queued for the previous user or channel. They are held back until the check answers.
  // The same user, activated again or on another channel, then gets the values it may still read,
  // in order, and the last value stays what the filter compares against.
  @Test
  void aChangeThatKeepsTheUserReleasesTheQueuedValuesOnceTheCheckAllowsThem() throws Exception {
    MonitoredDataItem item = createAllowedItemWithQueuedValues(1, 2);
    changeChannel();

    var gatheredDuringTheCheck = new ArrayList<DataValue>();
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenAnswer(invocation -> {
          gatheredDuringTheCheck.addAll(drain(item));
          return Map.of(itemToMonitor, AccessResult.ALLOWED);
        });

    manager.refreshReadAccess();

    assertTrue(gatheredDuringTheCheck.isEmpty(), "nothing is sent before the check answers");
    assertEquals(List.of(1, 2), values(drain(item)));

    item.setValue(new DataValue(new Variant(2)));
    assertTrue(drain(item).isEmpty(), "an unchanged value is still filtered");
  }

  // A change of user discards what the item queued and remembers, even when both users may read
  // the Node: the values were sampled for the previous user. Nothing brings them back, neither a
  // sampler's result checked before the change nor the replay of the last value a transfer with
  // sendInitialValues asks for, and the first sample for the new user is reported even though it
  // equals the previous user's last one.
  @Test
  void aChangeOfUserDiscardsTheQueuedValuesAndTheLastValueThoughBothUsersMayRead()
      throws Exception {
    MonitoredDataItem item = createAllowedItemWithQueuedValues(1, 2);
    long accessEpochBeforeTheChange = session.getAccessEpoch();
    changeUser();

    manager.refreshReadAccess();

    assertTrue(drain(item).isEmpty(), "the queued values were sampled for the previous user");

    assertFalse(
        item.setReadAccessResult(AccessResult.ALLOWED, session, accessEpochBeforeTheChange));
    item.maybeSendLastValue();
    assertTrue(drain(item).isEmpty(), "the previous user's last value is not replayed");

    item.setValue(new DataValue(new Variant(2)));
    assertEquals(List.of(2), values(drain(item)), "the new user's first sample is reported");
  }

  // A controller that leaves an item out decides nothing for the changed Session, so the values
  // queued before the change are never sent. The item is released all the same: held, it would
  // publish nothing until the Session changed again.
  @Test
  void refreshReadAccessThatLeavesAnItemOutAfterAChangeDropsTheQueuedValuesAndResumes()
      throws Exception {
    MonitoredDataItem item = createAllowedItemWithQueuedValues(1, 2);
    changeChannel();
    when(accessController.checkReadAccess(eq(session), anyList())).thenReturn(Map.of());

    manager.refreshReadAccess();

    assertTrue(drain(item).isEmpty(), "nothing was decided for the Session as it is now");

    item.setValue(new DataValue(new Variant(2)));
    assertEquals(List.of(2), values(drain(item)), "the item reports its next sample");
  }

  // An ActivateSession can change the Session between a create's check and the moment its items
  // join the Subscription, and refresh the Session's items before they do. The new items were
  // checked for the Session as it was. Without a check of their own for the Session as it is, they
  // would enforce the previous user's answer, and hold their queues until the next change.
  @Test
  void itemsCreatedWhileTheSessionChangesAreCheckedAgainForTheSessionAsItIs() throws Exception {
    beforeItemsJoin = this::changeUser;
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED))
        .thenReturn(Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS));

    manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain(item)));
  }

  // A create's check answers for the Session as it was when the check began. An ActivateSession
  // can change the Session's user or endpoint before the item is constructed. The item then
  // read the changed Session's epochs, so its queue looked checked for the Session as it is: the
  // denial could be published before the item's own check. That check discarded it with a change
  // of user, but a change that kept the user left it queued, so the client received
  // Bad_UserAccessDenied for an item the Session as it is may read. The item was never on the
  // Session the denial answered for. It enforces the denial from the start but reports it only
  // once it has joined its Subscription, on a Session that is still as the create's check saw
  // it, so the second check's grant replaces the denial unreported.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aDenialFromACreateCheckTheSessionLeftBeforeTheItemWasMadeIsNotReportedOnceAllowed(
      boolean changeOfUser) throws Exception {

    var publishableDuringTheSecondCheck = new AtomicBoolean();
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenAnswer(invocation -> {
          if (changeOfUser) {
            changeUser();
          } else {
            changeChannel();
          }
          return Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS);
        })
        .thenAnswer(invocation -> {
          BaseMonitoredItem<?> created = ownedMonitoredItems.values().iterator().next();
          publishableDuringTheSecondCheck.set(created.hasNotifications());
          return Map.of(itemToMonitor, AccessResult.ALLOWED);
        });

    manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());

    assertFalse(publishableDuringTheSecondCheck.get(), "nothing to publish before that check");
    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
    assertTrue(drain(item).isEmpty(), "the overtaken denial is not reported");

    item.setValue(new DataValue(new Variant(1)));
    assertEquals(List.of(1), values(drain(item)), "the first sample is reported");
  }

  // The same change can commit after the item was seeded with the create check's denial and
  // before the item joins its Subscription. A seed that left the report out only when the
  // Session had already changed by then would still queue the denial here.
  @Test
  void aDenialFromACreateCheckTheSessionLeftBeforeTheItemJoinedIsNotReportedOnceAllowed()
      throws Exception {

    beforeItemsJoin = this::changeChannel;
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));

    manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
    assertTrue(drain(item).isEmpty(), "the overtaken denial is not reported");

    item.setValue(new DataValue(new Variant(1)));
    assertEquals(List.of(1), values(drain(item)), "the first sample is reported");
  }

  // The denial of an overtaken create check is the only answer a new item has. If the check for
  // the Session as it is fails, the item must stay denied, and report that the check could not be
  // made. Dropped with the overtaken check, the denial would leave the item reporting values under
  // the grant every item starts with.
  @Test
  void aNewItemDeniedByAnOvertakenCheckStaysDeniedWhenTheSecondCheckFails() throws Exception {
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenAnswer(invocation -> {
          changeChannel();
          return Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS);
        })
        .thenThrow(new IllegalStateException("attribute filter failed"));

    manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());

    assertTrue(item.getReadAccessResult().isDenied());
    assertEquals(List.of(StatusCodes.Bad_InternalError), statusCodes(drain(item)));

    item.setValue(new DataValue(new Variant(1)));
    assertTrue(drain(item).isEmpty(), "the denial withholds the sample");
  }

  // A new item must enforce the denial its create check answered from the moment it is seeded,
  // whatever happens to it before the create has finished. The denial used to be kept aside,
  // not enforced, until the item had joined its Subscription, and a move dropped it. A
  // TransferSubscriptions that moved the item while the check for an overtaking change was in
  // flight, and whose own check did not know the Node, left the item under the grant every item
  // starts with: the only decision ever made for it was lost. The denial stays enforced across
  // the move, and Bad_NodeIdUnknown is reported in its place (Part 4 §5.13.1.6).
  @Test
  void aCreateDenialStaysEnforcedWhenATransferDuringTheSecondCheckFindsTheNodeUnknown()
      throws Exception {

    when(addressSpaceManager.onCreateDataItem(eq(itemToMonitor), any(), any()))
        .thenReturn(new RevisedDataItemParameters(100.0, uint(10)));

    Session destination = mock(Session.class);
    beforeItemsJoin = this::changeChannel;
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS))
        .thenAnswer(invocation -> {
          var created = (MonitoredDataItem) ownedMonitoredItems.values().iterator().next();
          created.setSession(
              destination, sessionUserEpoch.get(), 0L, false, AccessResult.NODE_UNKNOWN);
          created.setReadAccessResultAfterTransfer(AccessResult.NODE_UNKNOWN, destination, 0L);

          return Map.of(itemToMonitor, AccessResult.ALLOWED);
        });

    manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_NodeIdUnknown), statusCodes(drain(item)));

    item.setValue(new DataValue(new Variant(1)));
    assertTrue(drain(item).isEmpty(), "the denial withholds the sample");

    item.setReadAccessResult(AccessResult.ALLOWED);
    item.setValue(new DataValue(new Variant(2)));
    assertEquals(List.of(2), values(drain(item)), "until the item is allowed");
  }

  // The create check's answer is what a new item starts with, and any decision applied to the
  // item afterwards is the newer answer. A refresh can reach the item as soon as it has joined
  // its Subscription, at the same access epoch. The create used to apply its own answer after
  // the join, so a grant from before the item existed replaced a denial applied since, and the
  // item reported values the Session may not read.
  @Test
  void aDenialAppliedAfterTheItemJoinedIsNotReplacedByTheCreateChecksGrant() throws Exception {
    afterItemsJoin = () -> manager.refreshReadAccess();
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED))
        .thenReturn(Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS));

    manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain(item)));

    item.setValue(new DataValue(new Variant(1)));
    assertTrue(drain(item).isEmpty(), "the denial withholds the sample");
  }

  // The checks the SDK makes for one item can overlap on the same stay and at the same access
  // epoch. Here they are the second check of a create that an ActivateSession overtook and that
  // ActivateSession's own refresh, which reaches the item once it has joined its Subscription.
  // The refresh began later and answered first. The create's check then applied its older grant
  // over the refresh's denial, and the item reported values the Session may not read. An item
  // keeps the decision of the check that began last.
  @Test
  void aGrantFromACheckThatBeganBeforeAnotherChecksDenialDoesNotReplaceIt() throws Exception {
    beforeItemsJoin = this::changeChannel;
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED))
        .thenAnswer(invocation -> {
          // The create's second check is in flight. The refresh begins, and applies its
          // answer, the third, before this one returns.
          manager.refreshReadAccess();

          return Map.of(itemToMonitor, AccessResult.ALLOWED);
        })
        .thenReturn(Map.of(itemToMonitor, AccessResult.DENIED_USER_ACCESS));

    manager.createMonitoredItems(context, createRequest(createItem()));

    MonitoredDataItem item =
        assertInstanceOf(MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain(item)));

    item.setValue(new DataValue(new Variant(1)));
    assertTrue(drain(item).isEmpty(), "the denial withholds the sample");
  }

  // Two transfers can move an item to another Session and back while a refresh's check is in
  // flight. The item is then on the Session, at the access epoch, the check was made for, but the
  // transfer that brought it back has applied the answer for that stay. The refresh read the
  // item's count of moves before its check, so its older answer is not applied over that one.
  @Test
  void refreshReadAccessOvertakenByTransfersAwayAndBackKeepsTheLaterAnswer() throws Exception {
    MonitoredDataItem item = createAllowedItemWithQueuedValues(1, 2);

    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenAnswer(invocation -> {
          item.setSession(mock(Session.class));
          item.setSession(session);
          item.setReadAccessResultAfterSessionChange(
              AccessResult.DENIED_USER_ACCESS, session, item.getMoves(), session.getAccessEpoch());

          return Map.of(itemToMonitor, AccessResult.ALLOWED);
        });

    manager.refreshReadAccess();

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain(item)));
  }

  /**
   * A client that reconnected while a device was not ready kept the device's status forever. The
   * refresh for the new channel could not read the Node's AccessLevel, and the item enforced that
   * failure as a denial after the device was back, because only the sampling framework checks an
   * item again and this source samples its own. The source here reports only changes, so the value
   * it reported while the item was denied is the only one it has to give.
   */
  @Test
  void anItemWhoseCheckCouldNotReadTheNodeIsCheckedAgainUntilItCan() throws Exception {
    MonitoredDataItem item = createAllowedItem();
    var notReady = new AccessResult.Denied(StatusCodes.Bad_OutOfService);
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, notReady));
    changeChannel();

    manager.refreshReadAccess();
    assertEquals(List.of(StatusCodes.Bad_OutOfService), statusCodes(drain(item)));

    runScheduled();
    assertTrue(drain(item).isEmpty(), "the status the client has is not sent again");

    item.setValue(new DataValue(new Variant(42)));
    assertTrue(drain(item).isEmpty(), "no value is sent before a check allows it");

    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));
    runScheduled();

    assertEquals(List.of(42), values(drain(item)));
    assertTrue(scheduled.isEmpty(), "nothing is left to check again");
  }

  // A value held back while a check could not be made was reported for the user of that moment.
  // When another user takes the Session over, a check that allows that user must not release it.
  @Test
  void aValueHeldBackForAUserIsNotReleasedToTheNext() throws Exception {
    MonitoredDataItem item = createAllowedItem();
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, new AccessResult.Denied(StatusCodes.Bad_OutOfService)));
    changeChannel();
    manager.refreshReadAccess();
    drain(item);
    item.setValue(new DataValue(new Variant(42)));

    changeUser();
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));
    manager.refreshReadAccess();

    assertTrue(drain(item).isEmpty());
  }

  // An AddressSpace that reloads after a reconnect does not know the Node for a moment. A check
  // that lands then must not lose the value held back, or a source that reports only changes
  // leaves the client with Bad_NodeIdUnknown after the Node is back.
  @Test
  void aValueHeldBackSurvivesACheckThatDoesNotKnowTheNode() throws Exception {
    MonitoredDataItem item = createAllowedItem();
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, new AccessResult.Denied(StatusCodes.Bad_OutOfService)))
        .thenReturn(Map.of(itemToMonitor, AccessResult.NODE_UNKNOWN))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));
    changeChannel();
    manager.refreshReadAccess();
    drain(item);
    item.setValue(new DataValue(new Variant(42)));

    runScheduled();
    assertEquals(List.of(StatusCodes.Bad_NodeIdUnknown), statusCodes(drain(item)));

    runScheduled();
    assertEquals(List.of(42), values(drain(item)));
  }

  // The value the client had when the check failed is the current one if the device comes back with
  // the same value, and a source that reports only changes then has nothing to report. The denial
  // had taken the value's place, so the client was left with the device's status.
  @Test
  void aValueReportedBeforeACheckFailedIsReportedAgainOnceItCanBeMade() throws Exception {
    MonitoredDataItem item = createAllowedItem();
    item.setValue(new DataValue(new Variant(42)));
    drain(item);
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, new AccessResult.Denied(StatusCodes.Bad_OutOfService)))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));
    changeChannel();
    manager.refreshReadAccess();
    assertEquals(List.of(StatusCodes.Bad_OutOfService), statusCodes(drain(item)));

    runScheduled();

    assertEquals(List.of(42), values(drain(item)));
  }

  // The sampling framework checks its items itself, so its answer can land while the answer of
  // this check, which began before the device was ready, is being applied. The denial discarded the
  // value the sampler had just queued when the item was compared outside the lock it is updated
  // under. The sampler here holds that lock until the other thread waits for it.
  @Test
  void aLateFailureToCheckAgainDoesNotDiscardWhatTheSamplerHasQueued() throws Exception {
    MonitoredDataItem item = createAllowedItem();
    var notReady = new AccessResult.Denied(StatusCodes.Bad_OutOfService);
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, notReady));
    changeChannel();
    manager.refreshReadAccess();
    drain(item);

    var checked = new CountDownLatch(1);
    var samplerHasTheItem = new CountDownLatch(1);
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenAnswer(invocation -> {
          checked.countDown();
          assertTrue(samplerHasTheItem.await(10, TimeUnit.SECONDS));
          return Map.of(itemToMonitor, notReady);
        });

    var retry = new Thread(this::runScheduled);
    retry.start();
    assertTrue(checked.await(10, TimeUnit.SECONDS));

    synchronized (item) {
      samplerHasTheItem.countDown();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (retry.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertEquals(Thread.State.BLOCKED, retry.getState());

      item.setReadAccessResult(AccessResult.ALLOWED);
      item.setValue(new DataValue(new Variant(42)));
    }

    retry.join(TimeUnit.SECONDS.toMillis(10));
    assertFalse(retry.isAlive());

    assertEquals(List.of(42), values(drain(item)));
  }

  /** Run what was scheduled before this call, and leave what that schedules in turn. */
  private void runScheduled() {
    var due = new ArrayList<>(scheduled);
    scheduled.clear();
    assertEquals(1, due.size(), "one check is scheduled, however many items wait for it");
    due.forEach(Runnable::run);
  }

  /** What ActivateSession commits before it refreshes when another user takes the Session over. */
  private void changeUser() {
    sessionUserEpoch.incrementAndGet();
    sessionAccessEpoch.incrementAndGet();
  }

  /**
   * What ActivateSession commits before it refreshes when the same user activates the Session
   * again, on its channel or on another.
   */
  private void changeChannel() {
    sessionAccessEpoch.incrementAndGet();
  }

  private MonitoredDataItem createAllowedItem() throws Exception {
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));
    manager.createMonitoredItems(context, createRequest(createItem()));

    return assertInstanceOf(
        MonitoredDataItem.class, ownedMonitoredItems.values().iterator().next());
  }

  private MonitoredDataItem createAllowedItemWithQueuedValues(int... values) throws Exception {
    when(addressSpaceManager.onCreateDataItem(eq(itemToMonitor), any(), any()))
        .thenReturn(new RevisedDataItemParameters(100.0, uint(10)));
    MonitoredDataItem item = createAllowedItem();

    for (int value : values) {
      item.setValue(new DataValue(new Variant(value)));
    }

    return item;
  }

  private static List<DataValue> drain(MonitoredDataItem item) {
    var notifications = new ArrayList<UaStructuredType>();
    item.getNotifications(notifications, Integer.MAX_VALUE);

    return notifications.stream().map(n -> ((MonitoredItemNotification) n).getValue()).toList();
  }

  private static List<Object> values(List<DataValue> values) {
    return values.stream().map(value -> value.value().value()).toList();
  }

  private static List<Long> statusCodes(List<DataValue> values) {
    return values.stream().map(value -> value.statusCode().getValue()).toList();
  }

  private MonitoredItemCreateRequest createItem() {
    return new MonitoredItemCreateRequest(
        itemToMonitor,
        MonitoringMode.Reporting,
        new MonitoringParameters(uint(1), 100.0, null, uint(1), true));
  }

  private static CreateMonitoredItemsRequest createRequest(
      MonitoredItemCreateRequest... itemsToCreate) {

    RequestHeader header =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);

    return new CreateMonitoredItemsRequest(
        header, SUBSCRIPTION_ID, TimestampsToReturn.Both, itemsToCreate);
  }

  @SuppressWarnings("unchecked")
  private static Map<UInteger, Subscription> subscriptions(SubscriptionManager manager)
      throws ReflectiveOperationException {

    Field field = SubscriptionManager.class.getDeclaredField("subscriptions");
    field.setAccessible(true);
    return (Map<UInteger, Subscription>) field.get(manager);
  }
}
