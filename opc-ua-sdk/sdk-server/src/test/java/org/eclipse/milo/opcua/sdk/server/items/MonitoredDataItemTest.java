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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager;
import org.eclipse.milo.opcua.sdk.server.util.RingBuffer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DataChangeTrigger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class MonitoredDataItemTest {

  private MonitoredDataItem item;

  @BeforeEach
  void setUp() throws Exception {
    item = newItem(uint(10));
  }

  /**
   * Part 4 §5.13.2.1: an item the Session may not read reports the denial in the Publish response.
   * The denial is queued as soon as it is known, so it reaches the client even if nothing samples
   * the item.
   */
  @Test
  void transitionToDeniedQueuesTheDenialStatus() {
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);

    List<DataValue> queued = drain();
    assertEquals(1, queued.size());
    assertEquals(StatusCodes.Bad_UserAccessDenied, queued.get(0).statusCode().getValue());
  }

  // A sampler that keeps pushing values while access is denied must not leak them, and the
  // unchanged denial must not be queued again.
  @Test
  void valuesSetWhileDeniedAreNotReported() {
    item.setReadAccessResult(AccessResult.DENIED_NOT_READABLE);
    drain();

    item.setValue(new DataValue(new Variant(1)));
    item.setValue(new DataValue(new Variant(2)));
    item.setReadAccessResult(AccessResult.DENIED_NOT_READABLE);

    assertTrue(drain().isEmpty(), "values set while read access is denied must not be queued");
  }

  // Part 4 §5.13.2.1: "If the access rights change to read rights, the Server shall start sending
  // data for the MonitoredItem."
  @Test
  void nextValueAfterAccessIsAllowedAgainIsReported() {
    item.setValue(new DataValue(new Variant(1)));
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    drain();

    item.setReadAccessResult(AccessResult.ALLOWED);
    item.setValue(new DataValue(new Variant(2)));

    List<DataValue> queued = drain();
    assertEquals(1, queued.size());
    assertEquals(StatusCode.GOOD, queued.get(0).statusCode());
    assertEquals(2, queued.get(0).value().value());
  }

  // After a transfer with sendInitialValues, the last value is re-sent. Once access is allowed
  // again the denial must not be what gets re-sent.
  @Test
  void denialIsNotTheLastValueOnceAccessIsAllowedAgain() {
    item.setValue(new DataValue(new Variant(1)));
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    drain();

    item.setReadAccessResult(AccessResult.ALLOWED);
    item.maybeSendLastValue();

    assertTrue(drain().isEmpty(), "the denial must not be re-sent as the last value");
  }

  // Part 4 §7.23: a Disabled item generates and queues no Notifications, so an access change
  // that arrives while Disabled must not leave a stale denial behind for when monitoring resumes.
  @Test
  void accessChangesWhileDisabledQueueNothing() {
    item.setMonitoringMode(MonitoringMode.Disabled);

    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    item.setReadAccessResult(AccessResult.ALLOWED);
    item.setMonitoringMode(MonitoringMode.Reporting);

    assertTrue(drain().isEmpty(), "nothing may be queued for an access change while Disabled");
  }

  // A denial that arrived while Disabled is reported by the first refresh after monitoring
  // resumes, even though the refresh carries the same result as before.
  @Test
  void denialThatArrivedWhileDisabledIsReportedByTheFirstRefreshAfterResume() {
    item.setMonitoringMode(MonitoringMode.Disabled);
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    item.setMonitoringMode(MonitoringMode.Reporting);

    assertTrue(drain().isEmpty(), "resuming must not queue a result cached while Disabled");

    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);

    List<DataValue> queued = drain();
    assertEquals(1, queued.size());
    assertEquals(StatusCodes.Bad_UserAccessDenied, queued.get(0).statusCode().getValue());
  }

  // Access granted while Disabled must not surface the denial cached before it on resume.
  @Test
  void accessGrantedWhileDisabledQueuesNoStaleDenialOnResume() {
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    drain();
    item.setMonitoringMode(MonitoringMode.Disabled);
    item.setMonitoringMode(MonitoringMode.Reporting);

    item.setReadAccessResult(AccessResult.ALLOWED);
    item.setValue(new DataValue(new Variant(7)));

    List<DataValue> queued = drain();
    assertEquals(1, queued.size(), "only the value may be queued, not the stale denial");
    assertEquals(StatusCode.GOOD, queued.get(0).statusCode());
    assertEquals(7, queued.get(0).value().value());
  }

  // The result is tracked while Disabled even though nothing is queued, so a refresher reading
  // it back sees the denial it applied rather than the last reported state.
  @Test
  void getReadAccessResultTracksResultsAppliedWhileDisabled() {
    item.setMonitoringMode(MonitoringMode.Disabled);

    item.setReadAccessResult(AccessResult.DENIED_NOT_READABLE);

    assertEquals(AccessResult.DENIED_NOT_READABLE, item.getReadAccessResult());
    assertTrue(drain().isEmpty(), "nothing may be queued while Disabled");
  }

  // A refresher passes the Session and access epoch it read before its check. While both still
  // describe the item, the result is applied like any other.
  @Test
  void aResultCheckedForTheItemsSessionAtItsCurrentEpochIsApplied() {
    Session session = item.getSession();

    assertTrue(item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS, session, 0L));

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain()));
  }

  // An identity or endpoint change since the check bumps the epoch and applies its own answer, so
  // the result checked for the Session as it was must not replace it.
  @Test
  void aResultCheckedBeforeTheSessionsIdentityOrEndpointChangedIsNotApplied() {
    Session session = item.getSession();
    when(session.getAccessEpoch()).thenReturn(1L);

    assertFalse(item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS, session, 0L));

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
    assertTrue(drain().isEmpty());
  }

  // A TransferSubscriptions since the check moved the item and applied the answer for its new
  // Session, so the result checked for the old Session must not replace it.
  @Test
  void aResultCheckedForTheSessionTheItemWasTransferredFromIsNotApplied() {
    Session oldSession = item.getSession();
    item.setSession(mock(Session.class));

    assertFalse(item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS, oldSession, 0L));

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
  }

  // A sampler can queue a denial behind a readable value. The next user must only receive
  // the pending denial, even when the access check returns the same result.
  @Test
  void aSessionChangeDenialTheItemAlreadyEnforcedKeepsTheQueuedDenial() {
    item.setValue(new DataValue(new Variant(42)));
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);

    item.setReadAccessResultAfterSessionChange(AccessResult.DENIED_USER_ACCESS);

    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain()));

    item.setReadAccessResultAfterSessionChange(AccessResult.DENIED_USER_ACCESS);
    assertTrue(drain().isEmpty(), "the client already received the denial");
  }

  // A Status filter can suppress a denial when a sample already had that status. A transfer
  // with sendInitialValues must never replay the sample's payload to the new user.
  @Test
  void aStatusFilterCannotPreserveThePreviousUsersValueForTransfer() throws Exception {
    item.installFilter(new DataChangeFilter(DataChangeTrigger.Status, uint(0), 0.0));
    item.setValue(new DataValue(new Variant(42), new StatusCode(StatusCodes.Bad_UserAccessDenied)));
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    drain();

    item.setReadAccessResultAfterSessionChange(AccessResult.DENIED_USER_ACCESS);
    item.maybeSendLastValue();

    List<DataValue> queued = drain();
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(queued));
    assertTrue(queued.get(0).value().isNull(), "the denial must carry no data");
  }

  // An identity or endpoint change advances the Session's access epoch, and the item holds its
  // queue back from then on. Only the check the SDK makes for the change releases it. A sampler's
  // refresh can run in the gap too, and on the cached policy it can still be answered from the
  // previous user's entries, so its result is applied but releases nothing. Neither does a result
  // that comes without the Session and access epoch it was checked for.
  @Test
  void aResultFromOutsideTheChangesOwnCheckDoesNotReleaseTheHeldQueue() {
    Session session = item.getSession();
    item.setValue(new DataValue(new Variant(42)));

    when(session.getAccessEpoch()).thenReturn(1L);

    assertTrue(item.setReadAccessResult(AccessResult.ALLOWED, session, 1L));
    assertTrue(drain().isEmpty(), "a sampler's refresh must not release the queue");

    item.setReadAccessResult(AccessResult.ALLOWED);
    assertTrue(drain().isEmpty(), "a result of unknown origin must not release the queue");

    item.setReadAccessResultAfterSessionChange(AccessResult.ALLOWED);
    assertTrue(drain().isEmpty(), "a result without its access epoch must not release the queue");
  }

  // A Subscription gathers from a triggered item whether or not the item reports notifications
  // (Part 4 §5.12.1.6), so the hold is enforced where the queue is read. The trigger stays set
  // for the cycle that follows the release.
  @Test
  void aTriggeredSamplingItemGathersNothingWhileItsQueueIsHeld() {
    Session session = item.getSession();
    item.setMonitoringMode(MonitoringMode.Sampling);
    item.setValue(new DataValue(new Variant(42)));
    item.triggered = true;

    when(session.getAccessEpoch()).thenReturn(1L);

    var notifications = new ArrayList<UaStructuredType>();
    assertTrue(item.getNotifications(notifications, 10), "a held item is done for the cycle");
    assertTrue(notifications.isEmpty());
    assertTrue(item.isTriggered());
  }

  // TransferSubscriptions moves the item before the answer for its new Session is applied. An
  // answer from an earlier stay on a Session must not release the queue when the item returns to
  // it: the values queued meanwhile were never checked for that Session. That holds for the
  // answer the item already had and for one that arrives late. A check that began on the earlier
  // stay can finish once the item is back on the same Session at the same access epoch, and it
  // used to be applied there, over the answer of the transfer that brought the item back. Only a
  // check that began on this stay releases the queue.
  @Test
  void aMoveToAnotherSessionHoldsTheQueueEvenAfterTheItemReturns() {
    Session first = item.getSession();
    item.setValue(new DataValue(new Variant(42)));

    long earlierStay = item.getMoves();
    long accessEpoch = first.getAccessEpoch();

    // Each move is a transfer between Sessions of the same user, so the value stays that user's.
    item.setSession(mock(Session.class), 0L, 0L, false, AccessResult.ALLOWED);
    assertTrue(drain().isEmpty(), "nothing was checked for the Session the item moved to");

    item.setSession(first, 0L, 0L, false, AccessResult.ALLOWED);
    assertTrue(drain().isEmpty(), "the answer from the earlier stay is not for this one");

    assertFalse(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, first, earlierStay, accessEpoch),
        "a check that began on the earlier stay is not applied");
    assertTrue(drain().isEmpty(), "so it releases nothing");

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, first, item.getMoves(), accessEpoch));
    assertEquals(List.of(42), values(drain()), "a check that began on this stay does");
  }

  // The denial kept from a transfer check that a change overtook is a fallback for when nothing
  // else answers for the new Session. A decision applied meanwhile, such as a sampler's for the
  // Session as it is, is the newer answer and must drop it. Otherwise a failed check for the
  // change would put the older denial back over that decision and withhold values the Session
  // may read.
  @Test
  void aDecisionAppliedAfterAnOvertakenTransferDenialReplacesIt() {
    Session destination = mock(Session.class);
    when(destination.getAccessEpoch()).thenReturn(1L);

    // The transfer's check was made at access epoch 0, which the new Session has left.
    item.setSession(destination, 0L, 0L, false, AccessResult.DENIED_USER_ACCESS);
    assertFalse(
        item.setReadAccessResultAfterTransfer(AccessResult.DENIED_USER_ACCESS, destination, 0L));

    // A sampler's decision for the Session as it is, then the failed check for the change.
    assertTrue(item.setReadAccessResult(AccessResult.ALLOWED, destination, item.getMoves(), 1L));
    assertTrue(item.setReadAccessResultAfterSessionChange(null, destination, item.getMoves(), 1L));

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
    assertTrue(drain().isEmpty(), "the dropped denial is not reported");

    item.setValue(new DataValue(new Variant(7)));
    assertEquals(List.of(7), values(drain()), "and withholds nothing");
  }

  // The seed binds a new item's queue to the Session as the create-time check saw it, which can
  // only hold the queue back. It must never do the opposite: a seed that names the Session's
  // current access epoch would otherwise release a queue the item holds back for a change no
  // check has answered for.
  @Test
  void aCreationSeedDoesNotReleaseAQueueTheItemHoldsBack() {
    Session session = item.getSession();
    item.setValue(new DataValue(new Variant(42)));

    when(session.getAccessEpoch()).thenReturn(1L);

    item.setReadAccessResultAtCreation(AccessResult.ALLOWED, 1L, session.getUserEpoch());

    assertTrue(drain().isEmpty(), "the queue is still held back for the change");
  }

  // An answer is applied only while the Session's access epoch is the one its check began at,
  // and the item records the user the answer was for. The user epoch used to be read after that
  // comparison. An ActivateSession that gave the Session to another user between the two reads
  // had the previous user's denial recorded for the new user, so the check for the change saw
  // the same user and kept the denial queued: the new user received Bad_UserAccessDenied after
  // being allowed. Read before the comparison, the user epoch is the one the check was made for.
  @Test
  void anAnswerAppliedWhileTheUserChangesIsNotRecordedForTheNewUser() {
    Session session = item.getSession();
    var accessEpoch = new AtomicLong();
    var userEpoch = new AtomicLong();
    var userChangesAfterTheNextRead = new AtomicBoolean();

    when(session.getUserEpoch()).thenAnswer(invocation -> userEpoch.get());
    when(session.getAccessEpoch())
        .thenAnswer(invocation -> {
          long epoch = accessEpoch.get();

          if (userChangesAfterTheNextRead.compareAndSet(true, false)) {
            userEpoch.incrementAndGet();
            accessEpoch.incrementAndGet();
          }

          return epoch;
        });

    // The previous user's denial passes the access epoch comparison, then the user changes.
    userChangesAfterTheNextRead.set(true);
    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.DENIED_USER_ACCESS, session, item.getMoves(), 0L));
    assertTrue(drain().isEmpty(), "held back for the change of user");

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, session, item.getMoves(), 1L));
    assertTrue(drain().isEmpty(), "the previous user's denial is not reported to the new user");

    item.setValue(new DataValue(new Variant(1)));
    assertEquals(List.of(1), values(drain()), "the new user's first sample is reported");
  }

  // The sampler grants access after the item moves but before the transfer applies its older
  // denial. A failed refresh used to bring that denial back and block samples. The sampler's
  // newer grant must stand.
  @Test
  void anOvertakenTransfersAnswerDoesNotBringBackADenialANewerDecisionDropped() {
    Session destination = mock(Session.class);
    when(destination.getAccessEpoch()).thenReturn(1L);

    // The transfer's check was made at access epoch 0, which the new Session has left.
    item.setSession(destination, 0L, 0L, false, AccessResult.DENIED_USER_ACCESS);

    // A sampler's decision for the Session as it is, then the transfer's answer.
    assertTrue(item.setReadAccessResult(AccessResult.ALLOWED, destination, item.getMoves(), 1L));
    assertFalse(
        item.setReadAccessResultAfterTransfer(AccessResult.DENIED_USER_ACCESS, destination, 0L));

    // The failed check for the change.
    assertTrue(item.setReadAccessResultAfterSessionChange(null, destination, item.getMoves(), 1L));

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
    assertTrue(drain().isEmpty(), "the dropped denial is not reported");

    item.setValue(new DataValue(new Variant(7)));
    assertEquals(List.of(7), values(drain()), "and withholds nothing");
  }

  // The denial is an answer for the Session the move took the item to. When the item moves again
  // before a check has answered for that stay, the denial is dropped: a transfer gives the item
  // the answer of its own check, and a move made with the one-argument setter gives it none.
  // Carried over, the denial would be enforced on a Session no check denied the item for.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aLaterMoveDropsTheDenialAnEarlierTransferGaveTheItem(boolean laterMoveIsATransfer) {
    Session origin = item.getSession();

    item.setSession(mock(Session.class), 0L, 0L, false, AccessResult.DENIED_USER_ACCESS);

    if (laterMoveIsATransfer) {
      item.setSession(origin, 0L, 0L, false, AccessResult.ALLOWED);
    } else {
      item.setSession(origin);
    }

    // The check for the stay the later move began decides nothing.
    assertTrue(item.setReadAccessResultAfterSessionChange(null, origin, item.getMoves(), 0L));

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
    assertTrue(drain().isEmpty(), "no denial is reported");
  }

  // setSession with the Session the item is already on is not a move. Counted as one, it held
  // the queue back with no check to follow that would release it, so the item published nothing
  // until its Session next changed.
  @Test
  void settingTheSessionTheItemIsOnLeavesTheQueueReleased() {
    item.setValue(new DataValue(new Variant(42)));

    item.setSession(item.getSession());

    assertEquals(List.of(42), values(drain()));
  }

  // The same call on an item that holds its queue back must leave the stay and the denial kept
  // from an overtaken transfer check alone. Counted as a move, it made the check in flight for
  // this stay look overtaken and dropped the denial, so a failed check for the change left the
  // item reporting under the grant it carried from its old Session.
  @Test
  void settingTheSessionTheItemIsOnKeepsTheStayAndTheDenialOfAnOvertakenTransfer() {
    Session destination = mock(Session.class);
    when(destination.getAccessEpoch()).thenReturn(1L);

    // The transfer's check was made at access epoch 0, which the new Session has left.
    item.setSession(destination, 0L, 0L, false, AccessResult.DENIED_USER_ACCESS);
    assertFalse(
        item.setReadAccessResultAfterTransfer(AccessResult.DENIED_USER_ACCESS, destination, 0L));
    long stay = item.getMoves();

    item.setSession(destination);

    assertTrue(
        item.setReadAccessResultAfterSessionChange(null, destination, stay, 1L),
        "the failed check for the change began on this stay");
    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain()));
  }

  // A check that finds the Node unknown reports Bad_NodeIdUnknown in place of the denial an
  // item enforces (Part 4 §5.13.1.6). An item that falls back on the denial of an overtaken
  // transfer check used to report that denial too, ahead of Bad_NodeIdUnknown, when its queue
  // had room for both. The item enforces the denial, through the setter a subclass may override,
  // and reports Bad_NodeIdUnknown alone.
  @Test
  void aNodeFoundUnknownAfterAnOvertakenTransferDenialIsReportedInPlaceOfTheDenial()
      throws Exception {

    Session origin = mock(Session.class);
    Session destination = mock(Session.class);
    when(destination.getAccessEpoch()).thenReturn(1L);
    var applied = new ArrayList<AccessResult>();

    item =
        new MonitoredDataItem(
            mock(OpcUaServer.class),
            origin,
            uint(1),
            uint(1),
            new ReadValueId(new NodeId(2, "v"), AttributeId.Value.uid(), null, null),
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(1),
            100.0,
            uint(10),
            true) {
          @Override
          public synchronized void setReadAccessResult(AccessResult accessResult) {
            applied.add(accessResult);
            super.setReadAccessResult(accessResult);
          }
        };
    item.installFilter(MonitoredDataItem.DEFAULT_FILTER);

    // The transfer's check was made at access epoch 0, which the new Session has left.
    item.setSession(destination, 0L, 0L, false, AccessResult.DENIED_USER_ACCESS);
    assertFalse(
        item.setReadAccessResultAfterTransfer(AccessResult.DENIED_USER_ACCESS, destination, 0L));

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.NODE_UNKNOWN, destination, item.getMoves(), 1L));

    assertEquals(List.of(AccessResult.DENIED_USER_ACCESS, AccessResult.NODE_UNKNOWN), applied);
    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_NodeIdUnknown), statusCodes(drain()));

    item.setValue(new DataValue(new Variant(1)));
    assertTrue(drain().isEmpty(), "the denial withholds the sample");
  }

  /**
   * Part 4 §7.23: a Disabled item queues no Notifications. A sample that was in flight when
   * monitoring was disabled can still be delivered; here it lands while the item is denied and
   * would be replaced by the denial, which access restored before resuming would leave stale.
   */
  @Test
  void aSampleDeliveredWhileDisabledQueuesNothing() {
    item.setMonitoringMode(MonitoringMode.Disabled);
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);

    item.setValue(new DataValue(new Variant(1)));

    item.setReadAccessResult(AccessResult.ALLOWED);
    item.setMonitoringMode(MonitoringMode.Reporting);

    assertTrue(drain().isEmpty(), "nothing generated while Disabled reaches the client");
  }

  // A Node the AddressSpace no longer knows is no decision about access. An allowed item keeps the
  // result it had and reports what its sampler delivers, typically the AddressSpace's own
  // Bad_NodeIdUnknown.
  @Test
  void unknownNodeLeavesAnAllowedItemReportingWhatItsSamplerDelivers() {
    item.setReadAccessResult(AccessResult.NODE_UNKNOWN);
    item.setValue(new DataValue(new StatusCode(StatusCodes.Bad_NodeIdUnknown)));

    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_NodeIdUnknown), statusCodes(drain()));
  }

  /**
   * Part 4 §5.13.1.6: a MonitoredItem whose Node is deleted reports Bad_NodeIdUnknown. A denied
   * item is not sampled, so it reports that itself, once, in place of the denial, and still
   * withholds values, since no decision has allowed them.
   */
  @Test
  void deniedItemWhoseNodeIsUnknownReportsNodeIdUnknownOnceAndWithholdsValues() {
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    drain();

    item.setReadAccessResult(AccessResult.NODE_UNKNOWN);
    item.setValue(new DataValue(new Variant(1)));
    item.setReadAccessResult(AccessResult.NODE_UNKNOWN);

    assertEquals(
        AccessResult.DENIED_USER_ACCESS,
        item.getReadAccessResult(),
        "no decision leaves the decision in place");
    assertEquals(
        List.of(StatusCodes.Bad_NodeIdUnknown),
        statusCodes(drain()),
        "reported once, and the value is withheld");
  }

  // The client was last told the Node was unknown, so when it comes back the next decision is
  // reported even if it is the same denial as before.
  @Test
  void theDenialIsReportedAgainWhenTheNodeComesBack() {
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    item.setReadAccessResult(AccessResult.NODE_UNKNOWN);
    drain();

    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);

    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain()));
  }

  // A check that fails after a change of the Session says nothing about the Node, so an item
  // that goes on enforcing a denial reports that denial. If a check before the change had found
  // the Node unknown, the item still put Bad_NodeIdUnknown in place of everything it was given
  // while denied, the report of the denial included: the client was told the Node was unknown by
  // a check that never answered. The denial is reported, once, and a later sample does not
  // bring Bad_NodeIdUnknown back.
  @Test
  void aFailedCheckAfterAChangeReportsTheEnforcedDenialThoughTheNodeWasUnknownBeforeIt() {
    Session session = item.getSession();
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    item.setReadAccessResult(AccessResult.NODE_UNKNOWN);
    drain();

    when(session.getAccessEpoch()).thenReturn(1L);
    assertTrue(item.setReadAccessResultAfterSessionChange(null, session, item.getMoves(), 1L));

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain()));

    item.setValue(new DataValue(new Variant(1)));
    assertTrue(drain().isEmpty(), "the sample is withheld, and reports nothing in its place");
  }

  // A result is left out as superseded only while the queue is released, so that leaving it out
  // can never leave the queue held back with no check left to release it. A caller that began its
  // check before it read the Session's access epoch can hold an older place than the deciding
  // check and still be the only one to answer for the Session as it is.
  @Test
  void aResultIsNotLeftOutAsSupersededWhileTheQueueIsHeldBack() {
    Session session = item.getSession();
    long earlier = item.beginReadAccessCheck();
    long later = item.beginReadAccessCheck();

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, session, item.getMoves(), 0L, later));
    item.setValue(new DataValue(new Variant(42)));

    when(session.getAccessEpoch()).thenReturn(1L);
    assertTrue(drain().isEmpty(), "held back for the change");

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, session, item.getMoves(), 1L, earlier));
    assertEquals(List.of(42), values(drain()));
  }

  // Only a decision takes a place among the checks. A check that failed, left the item out, or
  // does not know the Node decided nothing, so the decision of a check that began before it is
  // still the newest decision when it arrives. Left out, it would leave the item under whatever
  // it enforced before both checks: a failed check would undo a denial.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLaterCheckThatDecidedNothingDoesNotSupersedeAnEarlierChecksDenial(boolean nodeUnknown) {
    Session session = item.getSession();
    long earlier = item.beginReadAccessCheck();
    long later = item.beginReadAccessCheck();

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            nodeUnknown ? AccessResult.NODE_UNKNOWN : null, session, item.getMoves(), 0L, later));
    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.DENIED_USER_ACCESS, session, item.getMoves(), 0L, earlier));

    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());
    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain()));
  }

  // A transfer checks an item before it moves it, and applies its answer after the move. A check
  // begun after the move, for the stay the move began, was made later, and its decision can land
  // between the move and the transfer's answer: a create's second check, or a refresh that
  // collected the item on an earlier stay on the same Session, reads the item outside the
  // Subscription's lock. Two things must hold for that decision.
  //
  // The move itself hands the queue on to the user of the new Session. The transfer's answer used
  // to, so a decision that landed before it found the values queued for a Session the item had
  // left, and discarded them and the last value though the user was the same.
  //
  // The transfer's answer must not replace that decision either, and must leave the queue's user
  // as the later check recorded it, or the next check would discard the samples queued under it.
  @Test
  void aTransfersAnswerDoesNotReplaceTheDecisionOfACheckBegunSinceTheMove() {
    Session destination = mock(Session.class);
    item.setValue(new DataValue(new Variant(1)));
    item.setValue(new DataValue(new Variant(2)));

    item.setSession(destination, 0L, 0L, false, AccessResult.DENIED_USER_ACCESS);

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, destination, item.getMoves(), 0L, item.beginReadAccessCheck()));
    assertEquals(List.of(1, 2), values(drain()), "queued before the move, for the same user");

    item.setValue(new DataValue(new Variant(42)));

    assertTrue(
        item.setReadAccessResultAfterTransfer(AccessResult.DENIED_USER_ACCESS, destination, 0L),
        "the item has its answer, so the transfer need not check it again");
    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, destination, item.getMoves(), 0L, item.beginReadAccessCheck()));
    assertEquals(List.of(42), values(drain()), "the sample queued under the later decision");
  }

  // The initial value a transfer asks for (Part 4 §5.14.7.2) is owed to the item from its move.
  // The first check to release the queue sends it, as it releases the queue. The transfer used to
  // send it after applying its own answer. A check that began after the move could answer first
  // and release the queue with nothing sent, and the transfer, its answer superseded, sent
  // nothing either: the client was left without a value until the Node next changed. Once sent,
  // the request is spent. A later answer must not repeat the last value after a Publish sent it.
  @Test
  void theInitialValueATransferAskedForIsSentOnceByTheCheckThatReleasesTheQueue() {
    Session destination = mock(Session.class);
    item.setValue(new DataValue(new Variant(42)));
    drain();

    item.setSession(destination, 0L, 0L, true, AccessResult.ALLOWED);

    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, destination, item.getMoves(), 0L, item.beginReadAccessCheck()));
    assertEquals(List.of(42), values(drain()), "sent by the check that released the queue");

    assertTrue(item.setReadAccessResultAfterTransfer(AccessResult.ALLOWED, destination, 0L));
    assertTrue(
        item.setReadAccessResultAfterSessionChange(
            AccessResult.ALLOWED, destination, item.getMoves(), 0L, item.beginReadAccessCheck()));
    assertTrue(drain().isEmpty(), "the request is spent");
  }

  // The request belongs to the move that made it. When the item moves again before a check has
  // answered for that stay, the request is dropped: the transfer that makes the later move says
  // whether it wants initial values. Kept, the request would repeat the last value on a transfer
  // that asked for none.
  @Test
  void aLaterMoveDropsTheInitialValueAnEarlierTransferAskedFor() {
    Session origin = item.getSession();
    item.setValue(new DataValue(new Variant(42)));
    drain();

    item.setSession(mock(Session.class), 0L, 0L, true, AccessResult.ALLOWED);
    item.setSession(origin, 0L, 0L, false, AccessResult.ALLOWED);

    assertTrue(item.setReadAccessResultAfterTransfer(AccessResult.ALLOWED, origin, 0L));
    assertTrue(drain().isEmpty(), "the transfer that brought the item back asked for none");
  }

  // A subclass that overrides the one-argument setter learns of the item's moves there. A
  // transfer moves the item through that setter, and the queue is handed on to the user of the
  // new Session by the time the subclass's call up returns: a decision applied from there on
  // keeps the values queued for that user.
  @Test
  void aTransferMovesTheItemThroughTheOneArgumentSetterASubclassOverrides() throws Exception {
    Session origin = mock(Session.class);
    Session destination = mock(Session.class);
    var movedTo = new ArrayList<Session>();
    var queuedAsTheMoveReturned = new ArrayList<Object>();

    item =
        new MonitoredDataItem(
            mock(OpcUaServer.class),
            origin,
            uint(1),
            uint(1),
            new ReadValueId(new NodeId(2, "v"), AttributeId.Value.uid(), null, null),
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(1),
            100.0,
            uint(10),
            true) {
          @Override
          public synchronized void setSession(Session session) {
            super.setSession(session);
            movedTo.add(getSession());

            setReadAccessResultAfterSessionChange(
                AccessResult.ALLOWED, session, getMoves(), 0L, beginReadAccessCheck());
            queuedAsTheMoveReturned.addAll(values(drain()));
          }
        };
    item.installFilter(MonitoredDataItem.DEFAULT_FILTER);
    item.setValue(new DataValue(new Variant(42)));

    item.setSession(destination, 0L, 0L, false, AccessResult.ALLOWED);

    assertEquals(List.of(destination), movedTo);
    assertEquals(List.of(42), queuedAsTheMoveReturned);
  }

  @Test
  void changedDenialReasonIsReported() {
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    drain();

    item.setReadAccessResult(AccessResult.DENIED_NOT_READABLE);

    List<DataValue> queued = drain();
    assertEquals(1, queued.size());
    assertEquals(StatusCodes.Bad_NotReadable, queued.get(0).statusCode().getValue());
  }

  /**
   * Part 4 §7.21: a requested queueSize outside the Server's bounds is revised to the bounding
   * value. Requesting the same out-of-bounds size again revises to the size the item already has,
   * so the queue must be kept rather than reallocated and refilled on every modify.
   */
  @ParameterizedTest
  @ValueSource(longs = {0L, 100_000L, 4_294_967_295L})
  void modifyKeepsTheQueueWhenTheRevisedQueueSizeIsUnchanged(long requestedQueueSize)
      throws Exception {

    item = newItem(uint(requestedQueueSize));
    item.setValue(new DataValue(new Variant(1)));

    int revisedQueueSize = item.getQueueSize();
    RingBuffer<DataValue> queue = item.queue;

    modifyQueueSize(uint(requestedQueueSize));

    assertSame(queue, item.queue, "an unchanged revised queue size must not rebuild the queue");
    assertEquals(revisedQueueSize, item.getQueueSize());
    assertEquals(List.of(1), values(drain()));
  }

  // Control for the test above: a modify that does change the revised size still replaces the
  // queue, sized to the bounding value, and carries the queued values over.
  @Test
  void modifyRebuildsTheQueueAndKeepsItsValuesWhenTheRevisedQueueSizeChanges() throws Exception {
    item.setValue(new DataValue(new Variant(1)));
    item.setValue(new DataValue(new Variant(2)));

    RingBuffer<DataValue> queue = item.queue;

    modifyQueueSize(uint(100_000));

    assertNotSame(queue, item.queue, "a changed revised queue size must rebuild the queue");
    assertEquals(65_535, item.getQueueSize());
    assertEquals(65_535, item.queue.maxSize());
    assertEquals(List.of(1, 2), values(drain()));
  }

  /**
   * Part 4 §5.13.1.5: the Overflow bit goes on the value that follows the lost ones, so that a
   * client can tell where the gap is. Which value that is depends on the discard policy: the new
   * oldest value if the oldest was discarded, or the incoming value if it replaced the last one.
   * The incoming value used to be marked under both policies.
   */
  @ParameterizedTest
  @CsvSource({"true, 4* 5 6 7 8", "false, 1 2 3 4 8*"})
  void overflowMarksTheValueThatFollowsTheGap(boolean discardOldest, String expected)
      throws Exception {

    item = newItem(uint(5), discardOldest);
    when(item.getSession().getSubscriptionManager()).thenReturn(mock(SubscriptionManager.class));

    for (int i = 1; i <= 8; i++) {
      item.setValue(new DataValue(new Variant(i)));
    }

    assertEquals(expected, withOverflowMarks(drain()));
  }

  private static MonitoredDataItem newItem(UInteger queueSize) throws Exception {
    return newItem(queueSize, true);
  }

  private static MonitoredDataItem newItem(UInteger queueSize, boolean discardOldest)
      throws Exception {

    var item =
        new MonitoredDataItem(
            mock(OpcUaServer.class),
            mock(Session.class),
            uint(1),
            uint(1),
            new ReadValueId(new NodeId(2, "v"), AttributeId.Value.uid(), null, null),
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(1),
            100.0,
            queueSize,
            discardOldest);

    item.installFilter(MonitoredDataItem.DEFAULT_FILTER);

    return item;
  }

  @Test
  void subclassOverrideOfGetClientHandleAndEnqueueArePreserved() throws Exception {
    OpcUaServer mockServer = mock(OpcUaServer.class);
    Session mockSession = mock(Session.class);
    var enqueueCalls = new ArrayList<DataValue>();

    var custom =
        new MonitoredDataItem(
            mockServer,
            mockSession,
            uint(1),
            uint(1),
            new ReadValueId(new NodeId(1, "custom"), AttributeId.Value.uid(), null, null),
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(10),
            100.0,
            uint(1),
            true) {
          @Override
          public long getClientHandle() {
            return 99L;
          }

          @Override
          protected synchronized void enqueue(DataValue value) {
            enqueueCalls.add(value);
            super.enqueue(value);
          }
        };
    custom.installFilter(MonitoredDataItem.DEFAULT_FILTER);

    custom.setValue(new DataValue(new Variant(42)));
    assertEquals(1, enqueueCalls.size());
    assertTrue(custom.hasNotifications());

    var notifications = new ArrayList<UaStructuredType>();
    assertTrue(custom.getNotifications(notifications, 10));
    assertEquals(1, notifications.size());
    var notification = (MonitoredItemNotification) notifications.get(0);
    assertEquals(uint(99), notification.getClientHandle());
  }

  @Test
  void modifyQueueResizePreservesQueuedValuesAndVisibility() throws Exception {
    item.setValue(new DataValue(new Variant(1)));
    item.setValue(new DataValue(new Variant(2)));
    assertTrue(item.hasNotifications());

    item.modify(
        TimestampsToReturn.Both, uint(77), 100.0, MonitoredDataItem.DEFAULT_FILTER, uint(1), true);

    assertTrue(item.hasNotifications());
    var notifications = new ArrayList<UaStructuredType>();
    assertTrue(item.getNotifications(notifications, 10));
    assertEquals(1, notifications.size());
    var notification = (MonitoredItemNotification) notifications.get(0);
    assertEquals(uint(77), notification.getClientHandle());
    assertEquals(2, notification.getValue().value().value());
  }

  @Test
  void hasNotificationsDoesNotReturnFalseWhileModifyIsResizingQueue() throws Exception {
    OpcUaServer mockServer = mock(OpcUaServer.class);
    Session mockSession = mock(Session.class);
    var pauseDuringResize = new AtomicBoolean(false);
    var enteredResizeEnqueue = new CountDownLatch(1);
    var releaseResizeEnqueue = new CountDownLatch(1);

    var monitored =
        new MonitoredDataItem(
            mockServer,
            mockSession,
            uint(1),
            uint(1),
            new ReadValueId(new NodeId(1, "resize"), AttributeId.Value.uid(), null, null),
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(10),
            100.0,
            uint(4),
            true) {
          @Override
          protected synchronized void enqueue(DataValue value) {
            if (pauseDuringResize.get()) {
              enteredResizeEnqueue.countDown();
              try {
                assertTrue(releaseResizeEnqueue.await(5, TimeUnit.SECONDS));
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
              }
            }
            super.enqueue(value);
          }
        };
    monitored.installFilter(MonitoredDataItem.DEFAULT_FILTER);
    monitored.setValue(new DataValue(new Variant(1)));
    monitored.setValue(new DataValue(new Variant(2)));

    var executor = Executors.newFixedThreadPool(2);
    try {
      pauseDuringResize.set(true);
      Future<?> modifier =
          executor.submit(() -> {
            monitored.modify(
                TimestampsToReturn.Both,
                uint(10),
                100.0,
                MonitoredDataItem.DEFAULT_FILTER,
                uint(2),
                true);
            return null;
          });

      // Wait until modify() has installed the empty replacement RingBuffer and paused before
      // re-enqueuing the preserved values.
      assertTrue(enteredResizeEnqueue.await(5, TimeUnit.SECONDS));

      Future<Boolean> reader = executor.submit(monitored::hasNotifications);
      // While the resize is in flight, hasNotifications() must wait on the monitor rather than
      // returning false on the empty replacement queue.
      assertFalse(reader.isDone());

      releaseResizeEnqueue.countDown();
      modifier.get(5, TimeUnit.SECONDS);
      assertTrue(reader.get(5, TimeUnit.SECONDS));
    } finally {
      releaseResizeEnqueue.countDown();
      executor.shutdownNow();
    }
  }

  private void modifyQueueSize(UInteger queueSize) throws Exception {
    item.modify(
        TimestampsToReturn.Both, uint(1), 100.0, MonitoredDataItem.DEFAULT_FILTER, queueSize, true);
  }

  private static List<Object> values(List<DataValue> values) {
    return values.stream().map(value -> value.value().value()).toList();
  }

  /**
   * The values in order, separated by spaces, with a {@code *} after each that has Overflow set.
   */
  private static String withOverflowMarks(List<DataValue> values) {
    return values.stream()
        .map(value -> value.value().value() + (value.statusCode().isOverflowSet() ? "*" : ""))
        .collect(Collectors.joining(" "));
  }

  private static List<Long> statusCodes(List<DataValue> values) {
    return values.stream().map(value -> value.statusCode().getValue()).toList();
  }

  private List<DataValue> drain() {
    var notifications = new ArrayList<UaStructuredType>();
    item.getNotifications(notifications, Integer.MAX_VALUE);

    return notifications.stream().map(n -> ((MonitoredItemNotification) n).getValue()).toList();
  }
}
