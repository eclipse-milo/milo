/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.servicesets.impl;

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.DataItemListener;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SessionManager;
import org.eclipse.milo.opcua.sdk.server.access.AccessControlManager;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessScope;
import org.eclipse.milo.opcua.sdk.server.diagnostics.SessionDiagnostics;
import org.eclipse.milo.opcua.sdk.server.diagnostics.SubscriptionDiagnostics;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsResponse;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

/** How TransferSubscriptions reports transferred DataItems to the AddressSpace. */
class DefaultSubscriptionServiceSetTransferTest {

  private static final UInteger SUBSCRIPTION_ID = uint(7);

  private static final ReadValueId VARIABLE =
      new ReadValueId(new NodeId(2, "variable"), AttributeId.Value.uid(), null, null);

  private final Map<UInteger, BaseMonitoredItem<?>> monitoredItems = new LinkedHashMap<>();

  private final OpcUaServer server = mock(OpcUaServer.class);
  private final AccessControlManager accessControlManager = mock(AccessControlManager.class);
  private final AccessController accessController = mock(AccessController.class);
  private final AddressSpaceManager addressSpaceManager = mock(AddressSpaceManager.class);
  private final Session newSession = mock(Session.class);
  private final Session oldSession = mock(Session.class);
  private final Subscription subscription = mock(Subscription.class);
  private final ServiceRequestContext context = mock(ServiceRequestContext.class);

  private DefaultSubscriptionServiceSet serviceSet;

  @BeforeEach
  void setUp() throws Exception {
    when(server.getAccessControlManager()).thenReturn(accessControlManager);
    when(server.getAccessController()).thenReturn(accessController);

    // A transfer moves nothing until the AccessController has answered for every data item, so
    // the tests that are not about read access need an answer too.
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenReturn(Map.of(VARIABLE, AccessResult.ALLOWED));

    SessionManager sessionManager = mock(SessionManager.class);
    when(sessionManager.getSession(eq(context), any())).thenReturn(newSession);

    when(server.getSessionManager()).thenReturn(sessionManager);
    when(server.getAddressSpaceManager()).thenReturn(addressSpaceManager);
    when(server.getDataItemListener()).thenReturn(new DataItemListener() {});
    when(server.getSubscriptions()).thenReturn(Map.of(SUBSCRIPTION_ID, subscription));

    for (Session session : List.of(newSession, oldSession)) {
      when(session.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
      SubscriptionManager manager = mock(SubscriptionManager.class);
      when(manager.transferSubscription(any(), anyLong(), anyLong())).thenReturn(true);
      when(session.getSubscriptionManager()).thenReturn(manager);
      when(session.getSessionDiagnostics())
          .thenReturn(mock(SessionDiagnostics.class, RETURNS_DEEP_STUBS));
    }

    when(subscription.getSession()).thenReturn(oldSession);
    when(subscription.getMonitoredItems()).thenReturn(monitoredItems);
    when(subscription.getSubscriptionDiagnostics())
        .thenReturn(mock(SubscriptionDiagnostics.class, RETURNS_DEEP_STUBS));

    serviceSet = new DefaultSubscriptionServiceSet(server);
  }

  /**
   * A component that refreshes read access results from transfer events needs the items to carry
   * the new Session by the time it hears about the transfer, and must hear about it exactly once.
   * Event items have no read access result to refresh and are left out.
   */
  @Test
  void transferReportsTheDataItemsOnceWithTheNewSessionOnThem() throws Exception {
    MonitoredDataItem dataItem = dataItem(uint(1));
    MonitoredEventItem eventItem = eventItem(uint(2));
    monitoredItems.put(dataItem.getId(), dataItem);
    monitoredItems.put(eventItem.getId(), eventItem);

    var deliveries = new ArrayList<List<DataItem>>();
    var sessionsAtDelivery = new ArrayList<Session>();
    doAnswer(
            invocation -> {
              List<DataItem> items = invocation.getArgument(0);
              deliveries.add(List.copyOf(items));
              items.forEach(item -> sessionsAtDelivery.add(item.getSession()));
              return null;
            })
        .when(addressSpaceManager)
        .onDataItemsTransferred(anyList());

    TransferSubscriptionsResponse response =
        serviceSet.onTransferSubscriptions(context, transferRequest());

    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0].getStatusCode());
    assertEquals(1, deliveries.size(), "the AddressSpace hears about a transfer once");
    assertEquals(List.of(dataItem), deliveries.get(0), "only data items are reported");
    assertEquals(
        List.of(newSession),
        sessionsAtDelivery,
        "the items carry the new Session when the AddressSpace hears about the transfer");
  }

  /**
   * The server's DataItemListeners hear about the transfer with both Sessions, before the owning
   * AddressSpace does, so a server-level refresher can re-check the items for the new Session
   * without a hook on the AddressSpace.
   */
  @Test
  void transferNotifiesDataItemListenersWithBothSessionsBeforeTheAddressSpace() throws Exception {
    MonitoredDataItem dataItem = dataItem(uint(1));
    monitoredItems.put(dataItem.getId(), dataItem);
    monitoredItems.put(uint(2), eventItem(uint(2)));

    DataItemListener listener = mock(DataItemListener.class);
    when(server.getDataItemListener()).thenReturn(listener);

    serviceSet.onTransferSubscriptions(context, transferRequest());

    InOrder inOrder = inOrder(listener, addressSpaceManager);
    inOrder.verify(listener).onDataItemsTransferred(List.of(dataItem), oldSession, newSession);
    inOrder.verify(addressSpaceManager).onDataItemsTransferred(List.of(dataItem));
  }

  // The transferred items were checked for the old Session. The cache is keyed by Session, so
  // nothing stale can be read for the new one, but a refresher listening for invalidations has
  // to hear that these Nodes' answers under the new Session are open again.
  @Test
  void transferInvalidatesTheTransferredNodesForTheNewSession() throws Exception {
    MonitoredDataItem dataItem = dataItem(uint(1));
    monitoredItems.put(dataItem.getId(), dataItem);

    serviceSet.onTransferSubscriptions(context, transferRequest());

    ArgumentCaptor<ReadAccessScope> scope = ArgumentCaptor.forClass(ReadAccessScope.class);
    verify(accessControlManager).invalidateReadAccess(scope.capture());
    assertEquals(Optional.of(newSession), scope.getValue().session());
    assertEquals(
        Optional.of(Set.of(dataItem.getReadValueId().getNodeId())), scope.getValue().nodeIds());
  }

  /**
   * Part 4 §5.13.2.1: the last value a transfer re-sends as an initial value was sampled for the
   * old Session. The items are checked for the new Session first, so an item the new Session may
   * not read reports the denial instead of that value.
   */
  @Test
  void transferChecksTheItemsForTheNewSessionBeforeResendingTheLastValue() throws Exception {
    MonitoredDataItem dataItem = publishedDataItem(uint(1), 42);
    monitoredItems.put(dataItem.getId(), dataItem);
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.DENIED_SECURITY_MODE));

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_SecurityModeInsufficient)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList());
  }

  // The control for the test above: a new Session that may read the item gets the last value.
  @Test
  void transferResendsTheLastValueWhenTheNewSessionMayReadIt() throws Exception {
    MonitoredDataItem dataItem = publishedDataItem(uint(1), 42);
    monitoredItems.put(dataItem.getId(), dataItem);
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED));

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    List<DataValue> sent = SamplingTestItems.drain(dataItem);
    assertEquals(1, sent.size());
    assertEquals(42, sent.get(0).value().value());
    verify(accessController, times(1)).checkReadAccess(eq(newSession), anyList());
  }

  // A client that reconnects with a new Session transfers its Subscriptions to it. The transfer's
  // check then meets the same device that is not ready as an ActivateSession's does, and the item
  // kept that denial for good, because the transfer asked for no other check.
  @Test
  void transferWhoseCheckCouldNotReadTheNodeHasTheItemCheckedAgain() throws Exception {
    MonitoredDataItem dataItem = publishedDataItem(uint(1), 42);
    monitoredItems.put(dataItem.getId(), dataItem);
    var notReady = new AccessResult.Denied(StatusCodes.Bad_OutOfService);
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenReturn(Map.of(dataItem.getReadValueId(), notReady));

    // Asked for before the item has its answer, the manager would find nothing to check again.
    var resultsWhenAsked = new ArrayList<AccessResult>();
    SubscriptionManager newManager = newSession.getSubscriptionManager();
    doAnswer(
            invocation -> {
              resultsWhenAsked.add(dataItem.getReadAccessResult());
              return null;
            })
        .when(newManager)
        .scheduleReadAccessRetry();

    serviceSet.onTransferSubscriptions(context, transferRequest());

    assertEquals(List.of(notReady), resultsWhenAsked);
  }

  /**
   * An identity or endpoint change of the new Session that commits while the transfer checks its
   * items may refresh the new Session before the Subscription is added to it, and the transfer's
   * answers are for the Session as it was. The transfer checks the items again after the move, and
   * the initial values wait for those answers.
   */
  @Test
  void transferOvertakenByAChangeOfTheNewSessionChecksAgainBeforeSendingInitialValues()
      throws Exception {
    MonitoredDataItem dataItem = publishedDataItem(uint(1), 42);
    monitoredItems.put(dataItem.getId(), dataItem);
    // After the change, the access epoch must differ from the item's single move. Otherwise
    // swapping the two arguments when applying the second check passes this test.
    var accessEpoch = new AtomicLong(7);
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          // The change commits during the check, which answers for the Session as it was.
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.DENIED_USER_ACCESS));

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(AccessResult.DENIED_USER_ACCESS, dataItem.getReadAccessResult());
    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_UserAccessDenied)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList(),
        "the last value checked for the Session as it was is not sent");
  }

  // The answer an item holds when the second check throws is for the Session as it was, so it must
  // not decide for the Session as it is. The item reports that the check could not be made, sends
  // neither the initial value nor a new sample, and is checked again, as after an ActivateSession
  // whose check throws.
  @Test
  void transferOvertakenByAChangeWhoseSecondCheckThrowsWithholdsValuesUntilACheckSucceeds()
      throws Exception {
    MonitoredDataItem dataItem = publishedDataItem(uint(1), 42);
    monitoredItems.put(dataItem.getId(), dataItem);
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenThrow(new IllegalStateException("controller failed"));

    // Asked for before the item has its answer, the manager would find nothing to check again.
    var resultsWhenAsked = new ArrayList<AccessResult>();
    SubscriptionManager newManager = newSession.getSubscriptionManager();
    doAnswer(
            invocation -> {
              resultsWhenAsked.add(dataItem.getReadAccessResult());
              return null;
            })
        .when(newManager)
        .scheduleReadAccessRetry();

    TransferSubscriptionsResponse response =
        serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0].getStatusCode());
    assertEquals(List.of(new AccessResult.Denied(StatusCodes.Bad_InternalError)), resultsWhenAsked);

    dataItem.setValue(new DataValue(new Variant(43)));
    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_InternalError)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList());

    assertTrue(dataItem.setReadAccessResult(AccessResult.ALLOWED, newSession, accessEpoch.get()));
    assertEquals(List.of(44), valuesOfTheNextSample(dataItem, 44));
  }

  // The transfer's first answers are for the new Session as it was before the change. Until the
  // second check answers for the Session as it is, a Publish on the new Session must not get the
  // values the item queued for the old one.
  @Test
  void transferOvertakenByAChangeHoldsTheQueuedValuesUntilTheSecondCheckAnswers() throws Exception {
    MonitoredDataItem dataItem = queuedDataItem(uint(1), 1, 2);
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());

    var gatheredDuringTheSecondCheck = new ArrayList<DataValue>();
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenAnswer(invocation -> {
          gatheredDuringTheSecondCheck.addAll(SamplingTestItems.drain(dataItem));
          return Map.of(dataItem.getReadValueId(), AccessResult.DENIED_SECURITY_MODE);
        });

    serviceSet.onTransferSubscriptions(context, transferRequest(false));

    assertTrue(gatheredDuringTheSecondCheck.isEmpty(), "nothing is sent on the first answer");
    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_SecurityModeInsufficient)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList());
  }

  // The transfer's first answers release nothing once a change of the new Session has overtaken
  // them, but a denial among them is the only answer the item has for that Session. It used to be
  // skipped with the rest, so when the second check left the item out it went on under the grant
  // it carried from the old Session and reported new samples to a Session nothing had allowed to
  // read them. The denial is enforced and reported instead, no value or initial value is sent,
  // and a later answer for the Session as it is lifts it.
  @Test
  void transferOvertakenByAChangeEnforcesTheFirstChecksDenialWhenTheSecondCheckLeavesTheItemOut()
      throws Exception {
    MonitoredDataItem dataItem = queuedDataItem(uint(1), 1, 2);
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.DENIED_USER_ACCESS);
        })
        .thenReturn(Map.of());

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_UserAccessDenied)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList(),
        "the denial is reported in place of the values queued for the old Session");

    dataItem.setValue(new DataValue(new Variant(3)));
    assertTrue(
        SamplingTestItems.drain(dataItem).isEmpty(),
        "a new sample is not reported under the old Session's grant");

    assertTrue(dataItem.setReadAccessResult(AccessResult.ALLOWED, newSession, accessEpoch.get()));
    assertEquals(List.of(3), valuesOfTheNextSample(dataItem, 3), "a later answer lifts the denial");
  }

  // The control for the test above: only a denial among the overtaken answers is enforced. A
  // grant is an answer for the Session as it was, so it must not lift the denial the item
  // carries. When the second check leaves the item out it stays denied and says so, instead of
  // reporting samples under an answer no check made for the Session as it is.
  @Test
  void transferOvertakenByAChangeKeepsADenialWhenTheSecondCheckLeavesTheItemOut() throws Exception {
    MonitoredDataItem dataItem = queuedDataItem(uint(1));
    dataItem.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenReturn(Map.of());

    serviceSet.onTransferSubscriptions(context, transferRequest(true));
    dataItem.setValue(new DataValue(new Variant(3)));

    assertEquals(AccessResult.DENIED_USER_ACCESS, dataItem.getReadAccessResult());
    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_UserAccessDenied)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList(),
        "the sample is withheld and the item reports the denial it still enforces");
  }

  // The denial of an overtaken first check is only what the item falls back on if the second
  // check decides nothing. It used to be applied at once, which replaced the values queued for
  // the same user with its report. When the second check then allowed the Session as it is, the
  // client got a denial no check for that Session had made, and lost values it may read. A grant
  // from the second check now finds the queue as the same user's old Session left it.
  @Test
  void transferOvertakenByAChangeReportsNoDenialFromTheFirstCheckWhenTheSecondCheckAllows()
      throws Exception {
    MonitoredDataItem dataItem = queuedDataItem(uint(1), 1, 2);
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.DENIED_USER_ACCESS);
        })
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED));

    serviceSet.onTransferSubscriptions(context, transferRequest(false));

    assertEquals(AccessResult.ALLOWED, dataItem.getReadAccessResult());

    List<DataValue> queued = SamplingTestItems.drain(dataItem);
    assertEquals(List.of(1, 2), queued.stream().map(value -> value.value().value()).toList());
    assertTrue(queued.stream().allMatch(value -> value.statusCode().isGood()));
  }

  // The denial of an overtaken first check has to be with the item from the moment it moves. The
  // transfer used to hand it over after the move, with its answers, and only to an item whose
  // queue was still held back. A check that began after the move, such as the delayed second
  // check of a create, could decide nothing in between. It released the queue with nothing to
  // fall back on, the transfer then kept its denial to itself, and when the second check decided
  // nothing too the item went on under the grant it carried from the old Session, with no denial
  // reported. The denial now moves with the item, so the first answer to release the queue falls
  // back on it. A check that left the item out reports the denial, and one that found the Node
  // unknown reports that in its place (Part 4 §5.13.1.6). Either way the item enforces the denial,
  // reports one status, sends neither the queued values nor an initial value, withholds new
  // samples, and recovers when a later check allows it.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aCheckThatDecidesNothingRightAfterTheMoveFallsBackOnTheOvertakenDenial(boolean nodeUnknown)
      throws Exception {
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());

    MonitoredDataItem dataItem =
        new MonitoredDataItem(
            server,
            oldSession,
            uint(1),
            SUBSCRIPTION_ID,
            VARIABLE,
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(1),
            100.0,
            uint(10),
            true) {
          @Override
          public synchronized void setSession(Session session) {
            super.setSession(session);

            // A check that began after the move decides nothing, before the transfer's answer.
            setReadAccessResultAfterSessionChange(
                nodeUnknown ? AccessResult.NODE_UNKNOWN : null,
                session,
                getMoves(),
                accessEpoch.get(),
                beginReadAccessCheck());
          }
        };
    dataItem.installFilter(MonitoredDataItem.DEFAULT_FILTER);
    dataItem.setValue(new DataValue(new Variant(1)));
    dataItem.setValue(new DataValue(new Variant(2)));
    monitoredItems.put(dataItem.getId(), dataItem);

    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          // The transfer's check, overtaken by a change of the new Session.
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.DENIED_USER_ACCESS);
        })
        .thenReturn(Map.of());

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(AccessResult.DENIED_USER_ACCESS, dataItem.getReadAccessResult());
    assertEquals(
        List.of(
            new StatusCode(
                nodeUnknown ? StatusCodes.Bad_NodeIdUnknown : StatusCodes.Bad_UserAccessDenied)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList(),
        "one status, in place of the values queued for the old Session and of an initial value");

    dataItem.setValue(new DataValue(new Variant(3)));
    assertTrue(
        SamplingTestItems.drain(dataItem).isEmpty(),
        "a new sample is not reported under the old Session's grant");

    assertTrue(dataItem.setReadAccessResult(AccessResult.ALLOWED, newSession, accessEpoch.get()));
    assertEquals(List.of(3), valuesOfTheNextSample(dataItem, 3), "a later answer lifts the denial");
  }

  // A second check runs outside the Subscription's lock, so two more transfers can move the
  // Subscription to the old Session and back before it answers. The item is then on the Session,
  // at the access epoch, the second check was made for, and the transfer that brought it back has
  // applied its own answer. The second check began on the earlier stay, so its answer used to
  // replace that one. It is not applied, and neither is anything else for the earlier stay.
  @Test
  void aSecondCheckFromAnEarlierStayIsNotAppliedOnceTheItemIsBackOnTheSameSession()
      throws Exception {
    MonitoredDataItem dataItem = queuedDataItem(uint(1), 1, 2);
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());

    // The Session the Subscription is on, and the Session that asks for it.
    var owner = new AtomicReference<>(oldSession);
    var requester = new AtomicReference<>(newSession);
    when(subscription.getSession()).thenAnswer(invocation -> owner.get());
    when(server.getSessionManager().getSession(eq(context), any()))
        .thenAnswer(invocation -> requester.get());

    when(accessController.checkReadAccess(eq(oldSession), anyList()))
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED));
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          // The first transfer's check, overtaken by a change of the new Session.
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenAnswer(invocation -> {
          // Its second check. Before it answers, the Subscription goes back to the old
          // Session and returns, and the return's own check, the third answer, denies.
          owner.set(newSession);
          requester.set(oldSession);
          serviceSet.onTransferSubscriptions(context, transferRequest(false));

          owner.set(oldSession);
          requester.set(newSession);
          serviceSet.onTransferSubscriptions(context, transferRequest(false));

          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.DENIED_USER_ACCESS));

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(newSession, dataItem.getSession());
    assertEquals(AccessResult.DENIED_USER_ACCESS, dataItem.getReadAccessResult());
    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_UserAccessDenied)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList(),
        "the return's denial stands, and no initial value is sent for the earlier stay");
  }

  // The transfer's second check can overlap another check of the item for the Session as it is,
  // at the same access epoch: the refresh of the change that overtook the transfer runs beside
  // it. Here that check began later, allowed the item, and released the queue, which a Publish
  // then sent. The second check's older denial used to replace the grant. It is not applied, and
  // no initial value is sent for it either: that would repeat the last value just published.
  @Test
  void aSecondCheckThatALaterCheckSupersededIsNotAppliedAndSendsNoInitialValue() throws Exception {
    MonitoredDataItem dataItem = queuedDataItem(uint(1), 1, 2);
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());

    var publishedMeanwhile = new ArrayList<Object>();
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          // The transfer's check, overtaken by a change of the new Session.
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenAnswer(invocation -> {
          // Its second check. Before it answers, a check that began after it allows the
          // item, and a Publish sends the queue that answer released.
          long laterCheck = dataItem.beginReadAccessCheck();
          dataItem.setReadAccessResultAfterSessionChange(
              AccessResult.ALLOWED, newSession, dataItem.getMoves(), accessEpoch.get(), laterCheck);

          SamplingTestItems.drain(dataItem).stream()
              .map(value -> value.value().value())
              .forEach(publishedMeanwhile::add);

          return Map.of(dataItem.getReadValueId(), AccessResult.DENIED_USER_ACCESS);
        });

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(List.of(1, 2), publishedMeanwhile);
    assertEquals(AccessResult.ALLOWED, dataItem.getReadAccessResult());
    assertTrue(
        SamplingTestItems.drain(dataItem).isEmpty(),
        "neither the older denial nor the last value again");
    assertEquals(List.of(3), valuesOfTheNextSample(dataItem, 3));
  }

  // The other outcome of that overlap: the check that began later allows the item first, and the
  // second check's own grant is superseded and left out. The initial value the transfer was asked
  // for used to be sent only with the second check's answer, so an item whose last value was
  // already published, with nothing queued, sent none, and the client was left without a value
  // until the Node next changed. The request stays with the item from its move, and the check
  // that releases the queue sends the value, once.
  @Test
  void aLaterCheckThatReleasesTheQueueBeforeTheSecondCheckSendsTheInitialValueOnce()
      throws Exception {
    MonitoredDataItem dataItem = publishedDataItem(uint(1), 42);
    monitoredItems.put(dataItem.getId(), dataItem);
    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());

    var publishedMeanwhile = new ArrayList<Object>();
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          // The transfer's check, overtaken by a change of the new Session.
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenAnswer(invocation -> {
          // Its second check. Before it answers, a check that began after it allows the
          // item, and a Publish sends what that answer released.
          long laterCheck = dataItem.beginReadAccessCheck();
          dataItem.setReadAccessResultAfterSessionChange(
              AccessResult.ALLOWED, newSession, dataItem.getMoves(), accessEpoch.get(), laterCheck);

          SamplingTestItems.drain(dataItem).stream()
              .map(value -> value.value().value())
              .forEach(publishedMeanwhile::add);

          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        });

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(List.of(42), publishedMeanwhile, "sent by the check that released the queue");
    assertTrue(
        SamplingTestItems.drain(dataItem).isEmpty(),
        "and not again with the second check's answer");
  }

  // The answer that releases an item's queue and the initial value sent with it are one step.
  // The second check used to apply its answer and then send the initial value in a separate
  // call. It runs outside the Subscription's lock, so a Publish could run between the two: it
  // sent the queued values, and the initial value then repeated the last of them.
  @Test
  void aPublishRightAfterTheSecondChecksAnswerIsNotFollowedByAnInitialValue() throws Exception {
    var published = new ArrayList<Object>();

    MonitoredDataItem dataItem =
        new MonitoredDataItem(
            server,
            oldSession,
            uint(1),
            SUBSCRIPTION_ID,
            VARIABLE,
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(1),
            100.0,
            uint(10),
            true) {
          @Override
          public boolean setReadAccessResultAfterSessionChange(
              AccessResult accessResult,
              Session session,
              long moves,
              long accessEpoch,
              long check) {

            boolean applied =
                super.setReadAccessResultAfterSessionChange(
                    accessResult, session, moves, accessEpoch, check);

            // A Publish, as soon as the answer has released the queue.
            SamplingTestItems.drain(this).stream()
                .map(value -> value.value().value())
                .forEach(published::add);

            return applied;
          }
        };
    dataItem.installFilter(MonitoredDataItem.DEFAULT_FILTER);
    dataItem.setValue(new DataValue(new Variant(1)));
    dataItem.setValue(new DataValue(new Variant(2)));
    monitoredItems.put(dataItem.getId(), dataItem);

    var accessEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          // The transfer's check, overtaken by a change of the new Session.
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED));

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(List.of(1, 2), published);
    assertTrue(SamplingTestItems.drain(dataItem).isEmpty(), "the last value is not sent again");
  }

  // A transfer moves a Subscription only between Sessions of the same user. Here another user
  // takes the new Session over after the transfer compared the two users and before it read the
  // access epoch its check is made for. The check then answers for the new user and nothing looks
  // overtaken, so only the user epoch read before the comparison shows that the queued values and
  // the last value are another user's. They are discarded though the new user may read the Node,
  // no initial value is sent from them, and the new user's first sample is reported.
  @Test
  void aChangeOfUserAfterTheTransferComparedTheUsersDiscardsTheQueuedValues() throws Exception {
    MonitoredDataItem dataItem = queuedDataItem(uint(1), 1, 2);
    var accessEpoch = new AtomicLong();
    var userEpoch = new AtomicLong();
    var changed = new AtomicBoolean();
    when(newSession.getUserEpoch()).thenAnswer(invocation -> userEpoch.get());
    when(newSession.getAccessEpoch())
        .thenAnswer(invocation -> {
          if (changed.compareAndSet(false, true)) {
            userEpoch.incrementAndGet();
            accessEpoch.incrementAndGet();
          }
          return accessEpoch.get();
        });

    serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertTrue(SamplingTestItems.drain(dataItem).isEmpty(), "sampled for the previous user");
    assertEquals(List.of(2), valuesOfTheNextSample(dataItem, 2), "discarded, not still held back");
  }

  // The user of the queued values has to stay the same along the item's whole way, not only at
  // each transfer. Here the item leaves for the new Session, whose user changes and changes back
  // before its checks have answered, and then returns. Both transfers compare equal users, and
  // the Session the item returns to never changed, yet the item passed through another user's
  // Session with its queue unchecked, so the values must not survive.
  @Test
  void aChangeOfUserOnTheSessionAnItemPassedThroughDiscardsItsQueuedValuesOnTheWayBack()
      throws Exception {
    MonitoredDataItem dataItem = queuedDataItem(uint(1), 1, 2);
    var accessEpoch = new AtomicLong();
    var userEpoch = new AtomicLong();
    when(newSession.getAccessEpoch()).thenAnswer(invocation -> accessEpoch.get());
    when(newSession.getUserEpoch()).thenAnswer(invocation -> userEpoch.get());

    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenAnswer(invocation -> {
          // Another user takes the new Session over, and the first user takes it back.
          userEpoch.addAndGet(2);
          accessEpoch.addAndGet(2);
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        })
        .thenAnswer(invocation -> {
          // The second check is overtaken too, so nothing is applied on the new Session.
          accessEpoch.incrementAndGet();
          return Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED);
        });

    serviceSet.onTransferSubscriptions(context, transferRequest(false));
    transferBackToTheOldSession(dataItem);

    assertTrue(SamplingTestItems.drain(dataItem).isEmpty(), "passed through another user");
    assertEquals(List.of(2), valuesOfTheNextSample(dataItem, 2), "discarded, not still held back");
  }

  // Values still queued at transfer time were sampled and checked for the old Session. An item the
  // new Session may not read, for example over a channel that does not meet the Node's
  // AccessRestrictions, drops them, and the client gets the denial in their place.
  @Test
  void transferToASessionThatMayNotReadTheItemDropsItsQueuedValues() throws Exception {
    MonitoredDataItem dataItem = dataItem(uint(1), uint(10));
    dataItem.installFilter(MonitoredDataItem.DEFAULT_FILTER);
    dataItem.setValue(new DataValue(new Variant(1)));
    dataItem.setValue(new DataValue(new Variant(2)));
    monitoredItems.put(dataItem.getId(), dataItem);
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.DENIED_SECURITY_MODE));

    serviceSet.onTransferSubscriptions(context, transferRequest(false));

    assertEquals(
        List.of(new StatusCode(StatusCodes.Bad_SecurityModeInsufficient)),
        SamplingTestItems.drain(dataItem).stream().map(DataValue::statusCode).toList());
  }

  // A check that throws leaves the items with answers for the old Session only. The transfer is
  // refused before anything moves, so the new Session gets nothing that was checked for the old
  // one, and the Subscription and its queued values stay with the old Session.
  @Test
  void transferWhoseReadAccessCheckThrowsIsRefusedAndMovesNothing() throws Exception {
    MonitoredDataItem dataItem = dataItem(uint(1), uint(10));
    dataItem.installFilter(MonitoredDataItem.DEFAULT_FILTER);
    dataItem.setValue(new DataValue(new Variant(1)));
    monitoredItems.put(dataItem.getId(), dataItem);
    when(accessController.checkReadAccess(eq(newSession), anyList()))
        .thenThrow(new IllegalStateException("controller failed"));

    TransferSubscriptionsResponse response =
        serviceSet.onTransferSubscriptions(context, transferRequest(true));

    assertEquals(
        new StatusCode(StatusCodes.Bad_InternalError),
        requireNonNull(response.getResults())[0].getStatusCode());
    assertEquals(oldSession, dataItem.getSession());
    verify(newSession.getSubscriptionManager(), never())
        .transferSubscription(any(), anyLong(), anyLong());
    verify(subscription, never()).setSubscriptionManager(any(), anyLong(), anyLong());
    verify(oldSession.getSubscriptionManager(), never()).removeSubscription(any());
    verify(newSession.getSubscriptionManager(), never()).addSubscription(any());
    verify(addressSpaceManager, never()).onDataItemsTransferred(anyList());
    assertEquals(
        List.of(1),
        SamplingTestItems.drain(dataItem).stream().map(value -> value.value().value()).toList());
  }

  // A transfer the server refuses moves nothing, so there is nothing to report.
  @Test
  void refusedTransferReportsNothing() throws Exception {
    when(oldSession.getIdentity()).thenReturn(new DefaultUsernameIdentity("someone-else"));
    monitoredItems.put(uint(1), dataItem(uint(1)));

    TransferSubscriptionsResponse response =
        serviceSet.onTransferSubscriptions(context, transferRequest());

    assertEquals(
        new StatusCode(StatusCodes.Bad_UserAccessDenied),
        requireNonNull(response.getResults())[0].getStatusCode());
    verify(addressSpaceManager, never()).onDataItemsTransferred(anyList());
    verify(server, never()).getDataItemListener();
    verify(accessControlManager, never()).invalidateReadAccess(any(ReadAccessScope.class));
  }

  // Like the other data item callbacks, this one is never delivered with an empty list.
  @Test
  void transferOfOnlyEventItemsReportsNothing() throws Exception {
    monitoredItems.put(uint(2), eventItem(uint(2)));

    TransferSubscriptionsResponse response =
        serviceSet.onTransferSubscriptions(context, transferRequest());

    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0].getStatusCode());
    verify(addressSpaceManager, never()).onDataItemsTransferred(anyList());
  }

  private MonitoredDataItem dataItem(UInteger id) {
    return dataItem(id, uint(1));
  }

  private MonitoredDataItem dataItem(UInteger id, UInteger queueSize) {
    return new MonitoredDataItem(
        server,
        oldSession,
        id,
        SUBSCRIPTION_ID,
        VARIABLE,
        MonitoringMode.Reporting,
        TimestampsToReturn.Both,
        id,
        100.0,
        queueSize,
        true);
  }

  /** Transfer the Subscription, now on the new Session, back to the old one, which may read. */
  private void transferBackToTheOldSession(MonitoredDataItem dataItem) throws Exception {
    when(subscription.getSession()).thenReturn(newSession);
    when(server.getSessionManager().getSession(eq(context), any())).thenReturn(oldSession);
    when(accessController.checkReadAccess(eq(oldSession), anyList()))
        .thenReturn(Map.of(dataItem.getReadValueId(), AccessResult.ALLOWED));

    serviceSet.onTransferSubscriptions(context, transferRequest(false));

    assertEquals(oldSession, dataItem.getSession());
  }

  /**
   * Give {@code dataItem} a sample of {@code value} and gather what it then reports. A sample equal
   * to the last queued value is reported only by an item that discarded its queue and last value:
   * one that kept them filters it, and one still holding its queue back reports nothing.
   */
  private static List<Object> valuesOfTheNextSample(MonitoredDataItem dataItem, int value) {
    dataItem.setValue(new DataValue(new Variant(value)));

    return SamplingTestItems.drain(dataItem).stream().map(v -> v.value().value()).toList();
  }

  /** A data item of the Subscription with {@code values} queued for the old Session. */
  private MonitoredDataItem queuedDataItem(UInteger id, int... values) throws Exception {
    MonitoredDataItem item = dataItem(id, uint(10));
    item.installFilter(MonitoredDataItem.DEFAULT_FILTER);

    for (int value : values) {
      item.setValue(new DataValue(new Variant(value)));
    }

    monitoredItems.put(item.getId(), item);

    return item;
  }

  /** A data item whose last value, {@code value}, was already published to the old Session. */
  private MonitoredDataItem publishedDataItem(UInteger id, int value) throws Exception {
    MonitoredDataItem item = dataItem(id);
    item.installFilter(MonitoredDataItem.DEFAULT_FILTER);
    item.setValue(new DataValue(new Variant(value)));
    SamplingTestItems.drain(item);
    return item;
  }

  private MonitoredEventItem eventItem(UInteger id) {
    return new MonitoredEventItem(
        server,
        oldSession,
        id,
        SUBSCRIPTION_ID,
        new ReadValueId(new NodeId(2, "object"), AttributeId.EventNotifier.uid(), null, null),
        MonitoringMode.Reporting,
        TimestampsToReturn.Both,
        id,
        0.0,
        uint(1),
        true);
  }

  private static TransferSubscriptionsRequest transferRequest() {
    return transferRequest(false);
  }

  private static TransferSubscriptionsRequest transferRequest(boolean sendInitialValues) {
    RequestHeader header =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);

    return new TransferSubscriptionsRequest(
        header, new UInteger[] {SUBSCRIPTION_ID}, sendInitialValues);
  }
}
