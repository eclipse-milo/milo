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
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.util.RingBuffer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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

  // A sampler that leaves denied items out of its own reads, or a component that refreshes
  // results on its own schedule, needs to see the result the item is enforcing.
  @Test
  void getReadAccessResultReflectsTheLastResultApplied() {
    assertEquals(
        AccessResult.ALLOWED, item.getReadAccessResult(), "allowed until a result is applied");

    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);
    assertEquals(AccessResult.DENIED_USER_ACCESS, item.getReadAccessResult());

    item.setReadAccessResult(AccessResult.ALLOWED);
    assertEquals(AccessResult.ALLOWED, item.getReadAccessResult());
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

  // A Session change that brings the same denial the item already enforced has nothing new to
  // report, and the denial still queued for the client must not be dropped with the values.
  @Test
  void aSessionChangeDenialTheItemAlreadyEnforcedKeepsTheQueuedDenial() {
    item.setReadAccessResult(AccessResult.DENIED_USER_ACCESS);

    item.setReadAccessResultAfterSessionChange(AccessResult.DENIED_USER_ACCESS);

    assertEquals(List.of(StatusCodes.Bad_UserAccessDenied), statusCodes(drain()));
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

  private static MonitoredDataItem newItem(UInteger queueSize) throws Exception {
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
            true);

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
          executor.submit(
              () -> {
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

  @Test
  void concurrentModifyResizesNeverHidePendingNotifications() throws Exception {
    item.setValue(new DataValue(new Variant(1)));
    item.setValue(new DataValue(new Variant(2)));

    var executor = Executors.newFixedThreadPool(2);
    var start = new CountDownLatch(1);
    var writerDone = new AtomicBoolean(false);
    try {
      Future<?> writer =
          executor.submit(
              () -> {
                start.await();
                try {
                  for (int i = 0; i < 1_000; i++) {
                    int nextSize = (i % 2 == 0) ? 2 : 1;
                    item.modify(
                        TimestampsToReturn.Both,
                        uint(10),
                        100.0,
                        MonitoredDataItem.DEFAULT_FILTER,
                        uint(nextSize),
                        true);
                  }
                } finally {
                  writerDone.set(true);
                }
                return null;
              });
      Future<?> reader =
          executor.submit(
              () -> {
                start.await();
                while (!writerDone.get()) {
                  assertTrue(
                      item.hasNotifications(),
                      "hasNotifications() returned false during concurrent queue resize");
                }
                return null;
              });

      start.countDown();
      writer.get(10, TimeUnit.SECONDS);
      reader.get(10, TimeUnit.SECONDS);
    } finally {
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

  private static List<Long> statusCodes(List<DataValue> values) {
    return values.stream().map(value -> value.statusCode().getValue()).toList();
  }

  private List<DataValue> drain() {
    var notifications = new ArrayList<UaStructuredType>();
    item.getNotifications(notifications, Integer.MAX_VALUE);

    return notifications.stream().map(n -> ((MonitoredItemNotification) n).getValue()).toList();
  }
}
