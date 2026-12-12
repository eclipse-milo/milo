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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue.PendingPublish;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SubscriptionAcknowledgement;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.Test;

/**
 * What a publishing cycle owes when it fails, or when a value in it can't be encoded (#2333): the
 * timer restarts, every Publish request the cycle took is answered, and one value costs only its
 * own item.
 */
class SubscriptionPublishFailureTest {

  private static final EncodingContext ENCODING_CONTEXT = new TestEncodingContext();

  private final List<Long> scheduledDelaysNanos = new ArrayList<>();
  private final Subscription subscription = newSubscription(scheduledDelaysNanos, 0);

  /**
   * Part 4 §5.14.1.2 restarts the publishing timer whenever it expires. A cycle that threw after
   * the timer took a Publish request from the queue used to end the timer and leave the request
   * unanswered. Here it throws while it looks for the items that are ready to report.
   */
  @Test
  void publishRequestTheTimerTookIsAnsweredWhenTheCycleFails() {
    BaseMonitoredItem<?> item = newItem();
    when(item.hasNotifications()).thenReturn(true).thenThrow(new IllegalStateException("bug"));
    subscription.addMonitoredItems(List.of(item));

    PendingPublish publish = newPendingPublish();
    subscription.onPublish(publish);

    subscription.onPublishingTimer();

    assertAnsweredWith(StatusCodes.Bad_InternalError, publish);
    assertEquals(1, scheduledDelaysNanos.size(), "the publishing timer is started again");
  }

  /**
   * A Late Subscription owns the Publish request it is given from the moment it arrives, so a cycle
   * that fails on that path must answer it too.
   */
  @Test
  void publishRequestALateSubscriptionIsGivenIsAnsweredWhenTheCycleFails() {
    BaseMonitoredItem<?> item = newItem();
    when(item.hasNotifications()).thenReturn(true).thenThrow(new IllegalStateException("bug"));
    subscription.addMonitoredItems(List.of(item));

    // No Publish request is queued, so the timer leaves the Subscription Late.
    subscription.onPublishingTimer();

    PendingPublish publish = newPendingPublish();
    subscription.onPublish(publish);

    assertAnsweredWith(StatusCodes.Bad_InternalError, publish);
  }

  /**
   * A cycle's cleanup must not fail on its own. Causes can form a cycle, and following them without
   * end to find a status overflowed the stack: the Publish request went unanswered and the timer
   * stopped.
   */
  @Test
  void failureWithCyclicCausesStillAnswersItsPublishRequest() {
    var failure = new IllegalStateException("bug");
    var cause = new IllegalStateException("its cause");
    failure.initCause(cause);
    cause.initCause(failure);

    BaseMonitoredItem<?> item = newItem();
    when(item.hasNotifications()).thenReturn(true).thenThrow(failure);
    subscription.addMonitoredItems(List.of(item));

    PendingPublish publish = newPendingPublish();
    subscription.onPublish(publish);

    subscription.onPublishingTimer();

    assertAnsweredWith(StatusCodes.Bad_InternalError, publish);
    assertEquals(1, scheduledDelaysNanos.size(), "the publishing timer is started again");
  }

  /**
   * Answering a request runs its callbacks, and one can start a cycle of its own on the same
   * thread, as an executor that runs tasks on the calling thread does. That cycle must not break
   * the cleanup of the one it runs inside, or that cycle's timer never restarts.
   */
  @Test
  void cycleStartedWhileARequestIsAnsweredLeavesTheTimerRunning() {
    BaseMonitoredItem<?> item = newItem();
    when(item.hasNotifications()).thenReturn(true).thenThrow(new IllegalStateException("bug"));
    subscription.addMonitoredItems(List.of(item));

    PendingPublish publish = newPendingPublish();
    PendingPublish next = newPendingPublish();
    publish.responseFuture.whenComplete((response, failure) -> subscription.onPublish(next));
    subscription.onPublish(publish);

    subscription.onPublishingTimer();

    assertAnsweredWith(StatusCodes.Bad_InternalError, publish);
    assertEquals(1, scheduledDelaysNanos.size(), "the publishing timer is started again");
  }

  /**
   * Part 4 §5.14.1.3: until a Subscription has sent a message, the first tick that finds a Publish
   * request queued and nothing to report answers it with a keep-alive. A cycle that failed sent no
   * message, so it must not count as one; it held the first keep-alive back for the whole
   * keep-alive count.
   */
  @Test
  void failedCycleDoesNotDelayTheFirstKeepAlive() {
    BaseMonitoredItem<?> item = newItem();
    when(item.hasNotifications()).thenReturn(true, true, false);
    when(item.getNotifications(any(), anyInt())).thenThrow(new IllegalStateException("bug"));
    subscription.addMonitoredItems(List.of(item));

    PendingPublish failed = newPendingPublish();
    subscription.onPublish(failed);
    subscription.onPublishingTimer();

    assertAnsweredWith(StatusCodes.Bad_InternalError, failed);

    PendingPublish next = newPendingPublish();
    subscription.onPublish(next);
    subscription.onPublishingTimer();

    assertTrue(next.responseFuture.isDone(), "the keep-alive is sent at the next tick");
    assertEquals(
        0, next.responseFuture.join().getNotificationMessage().getNotificationData().length);
  }

  /**
   * A value can fail to encode inside the cycle's DataChangeNotification and encode alone, as one
   * nested just deep enough to overflow the stack only inside the larger message does. That must
   * not cost the other items their values: they were already taken from their queues, and a message
   * the server never numbered can't be recovered with Republish. This value's codec fails on every
   * other encode.
   */
  @Test
  void valueThatFailsOnlyInsideTheMessageCostsNoOtherItem() {
    BaseMonitoredItem<?> item =
        itemWith(
            new MonitoredItemNotification(uint(1), new DataValue(new Variant(new Intermittent()))),
            new MonitoredItemNotification(uint(2), new DataValue(new Variant(42))));

    subscription.addMonitoredItems(List.of(item));

    PendingPublish publish = newPendingPublish();
    subscription.onPublish(publish);

    subscription.onPublishingTimer();

    assertFalse(publish.responseFuture.isCompletedExceptionally(), "a NotificationMessage is sent");
    MonitoredItemNotification[] sent = dataChanges(publish.responseFuture.join());
    assertEquals(2, sent.length);
    assertEquals(uint(1), sent[0].getClientHandle());
    assertEquals(uint(2), sent[1].getClientHandle());
    assertEquals(42, sent[1].getValue().value().value());
  }

  /**
   * Part 4 §7.25.2: the Overflow bit of a value's status tells the client that its item's queue
   * discarded a value before it. A value sent as a status in its place keeps that bit.
   */
  @Test
  void valueSentAsAStatusKeepsTheOverflowBit() {
    BaseMonitoredItem<?> item =
        itemWith(
            new MonitoredItemNotification(
                uint(1),
                new DataValue(new Variant(new Unregistered()), StatusCode.GOOD.withOverflow())));

    subscription.addMonitoredItems(List.of(item));

    PendingPublish publish = newPendingPublish();
    subscription.onPublish(publish);

    subscription.onPublishingTimer();

    MonitoredItemNotification[] sent = dataChanges(publish.responseFuture.join());
    assertEquals(
        new StatusCode(StatusCodes.Bad_EncodingError).withOverflow(),
        sent[0].getValue().statusCode());
  }

  // A deleted item in the unfinished batch used to send its queued value to the next Session.
  // The surviving item must still precede new samples from the item that reported first.
  @Test
  void transferredSubscriptionResumesWithOnlyTheSurvivingItems() {
    Subscription limited = newSubscription(scheduledDelaysNanos, 1);
    OpcUaServer server = limited.getSubscriptionManager().getServer();
    Session original = limited.getSession();
    List<MonitoredDataItem> items =
        List.of(
            SamplingTestItems.item(server, original, "a"),
            SamplingTestItems.item(server, original, "b"),
            SamplingTestItems.item(server, original, "c"));
    limited.addMonitoredItems(List.copyOf(items));
    items.forEach(item -> item.setValue(new DataValue(new Variant(1))));

    PendingPublish first = newPendingPublish();
    limited.onPublish(first);
    limited.onPublishingTimer();

    assertTrue(first.responseFuture.isDone());
    PublishResponse response = first.responseFuture.join();
    assertTrue(response.getMoreNotifications());
    UInteger firstHandle = dataChanges(response)[0].getClientHandle();
    MonitoredDataItem reported = (MonitoredDataItem) limited.getMonitoredItems().get(firstHandle);
    List<MonitoredDataItem> waiting = items.stream().filter(item -> item != reported).toList();
    limited.removeMonitoredItems(List.of(waiting.get(0)));

    transfer(limited);
    reported.setValue(new DataValue(new Variant(2)));

    PendingPublish second = newPendingPublish();
    limited.onPublish(second);
    PendingPublish third = newPendingPublish();
    limited.onPublish(third);

    assertTrue(second.responseFuture.isDone());
    assertTrue(third.responseFuture.isDone());
    assertEquals(
        waiting.get(1).getId(), dataChanges(second.responseFuture.join())[0].getClientHandle());
    assertEquals(firstHandle, dataChanges(third.responseFuture.join())[0].getClientHandle());
    assertFalse(third.responseFuture.join().getMoreNotifications());
  }

  // Deleting the last partially drained item must not turn the next Publish into an empty
  // NotificationMessage that consumes a sequence number and enters the retransmission queue.
  @Test
  void deletingTheLastSavedItemLeavesTheNextRequestPending() {
    Subscription limited = newSubscription(scheduledDelaysNanos, 1);
    MonitoredDataItem item =
        SamplingTestItems.item(
            limited.getSubscriptionManager().getServer(), limited.getSession(), "a");
    item.setValue(new DataValue(new Variant(1)));
    item.setValue(new DataValue(new Variant(2)));
    limited.addMonitoredItems(List.of(item));

    PendingPublish first = newPendingPublish();
    limited.onPublish(first);
    limited.onPublishingTimer();
    assertTrue(first.responseFuture.isDone());
    assertTrue(first.responseFuture.join().getMoreNotifications());

    limited.removeMonitoredItems(List.of(item));
    transfer(limited);

    PendingPublish next = newPendingPublish();
    limited.onPublish(next);

    assertFalse(next.responseFuture.isDone());
    assertSame(next, limited.getSubscriptionManager().getPublishQueue().poll());
    assertEquals(uint(1), limited.getUnacknowledgeMessageCount());
  }

  // TransferSubscriptions changes the Session only on items still in the Subscription. A data
  // item holds its queue back from the move until the transfer applies the answer of its read
  // access check for the new Session, so the stand-in applies one too.
  private static void transfer(Subscription limited) {
    Session origin = limited.getSession();
    Session destination = mock(Session.class);
    SubscriptionManager manager = mock(SubscriptionManager.class);
    OpcUaServer server = limited.getSubscriptionManager().getServer();
    when(manager.getServer()).thenReturn(server);
    when(manager.getSession()).thenReturn(destination);
    when(manager.getPublishQueue()).thenReturn(new PublishQueue(mock(ExecutorService.class)));
    limited.setSubscriptionManager(manager);

    for (BaseMonitoredItem<?> item : limited.getMonitoredItems().values()) {
      if (item instanceof MonitoredDataItem dataItem) {
        dataItem.setSession(
            destination,
            origin.getUserEpoch(),
            destination.getUserEpoch(),
            false,
            AccessResult.ALLOWED);
        dataItem.setReadAccessResultAfterTransfer(
            AccessResult.ALLOWED, destination, destination.getAccessEpoch());
      } else {
        item.setSession(destination);
      }
    }
  }

  private static void assertAnsweredWith(long expectedStatus, PendingPublish publish) {
    assertTrue(
        publish.responseFuture.isCompletedExceptionally(), "the Publish request is answered");

    CompletionException failure =
        assertThrows(CompletionException.class, publish.responseFuture::join);
    assertEquals(expectedStatus, UaException.extractStatusCode(failure).orElseThrow().getValue());
  }

  private static MonitoredItemNotification[] dataChanges(PublishResponse response) {
    var dataChange =
        (DataChangeNotification)
            response.getNotificationMessage().getNotificationData()[0].decode(ENCODING_CONTEXT);

    return dataChange.getMonitoredItems();
  }

  private static BaseMonitoredItem<?> newItem() {
    BaseMonitoredItem<?> item = mock(BaseMonitoredItem.class);
    when(item.getId()).thenReturn(uint(1));
    return item;
  }

  /** An item whose queue holds {@code notifications}. */
  private static BaseMonitoredItem<?> itemWith(MonitoredItemNotification... notifications) {
    BaseMonitoredItem<?> item = newItem();
    when(item.hasNotifications()).thenReturn(true);
    doAnswer(
            invocation -> {
              List<UaStructuredType> gathered = invocation.getArgument(0);
              gathered.addAll(List.of(notifications));
              return true;
            })
        .when(item)
        .getNotifications(any(), anyInt());
    return item;
  }

  private static Subscription newSubscription(
      List<Long> scheduledDelaysNanos, int maxNotifications) {
    OpcUaServerConfigLimits limits = new OpcUaServerConfigLimits() {};

    OpcUaServerConfig config = mock(OpcUaServerConfig.class);
    when(config.getLimits()).thenReturn(limits);

    ScheduledExecutorService scheduledExecutor = mock(ScheduledExecutorService.class);
    ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
    doAnswer(
            invocation -> {
              long delay = invocation.getArgument(1);
              TimeUnit unit = invocation.getArgument(2);
              scheduledDelaysNanos.add(unit.toNanos(delay));
              return scheduledFuture;
            })
        .when(scheduledExecutor)
        .schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));

    OpcUaServer server = mock(OpcUaServer.class);
    when(server.getConfig()).thenReturn(config);
    when(server.getScheduledExecutorService()).thenReturn(scheduledExecutor);
    when(server.getEncodingContext()).thenReturn(ENCODING_CONTEXT);

    PublishQueue publishQueue = new PublishQueue(mock(ExecutorService.class));

    SubscriptionManager subscriptionManager = mock(SubscriptionManager.class);
    when(subscriptionManager.getServer()).thenReturn(server);
    when(subscriptionManager.getSession()).thenReturn(mock(Session.class));
    when(subscriptionManager.getPublishQueue()).thenReturn(publishQueue);

    return new Subscription(
        subscriptionManager, uint(1), 1_000.0, 3, 60, maxNotifications, true, 0);
  }

  private static PendingPublish newPendingPublish() {
    ServiceRequestContext context = mock(ServiceRequestContext.class);
    when(context.receivedAtNanos()).thenReturn(System.nanoTime());

    var requestHeader =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);

    var request = new PublishRequest(requestHeader, new SubscriptionAcknowledgement[0]);

    return new PendingPublish(context, request, new StatusCode[0]);
  }

  /** The built-in codecs, and one for {@link Intermittent}. */
  private static final class TestEncodingContext extends DefaultEncodingContext {

    private final DataTypeManager dataTypeManager =
        DefaultDataTypeManager.createAndInitialize(getNamespaceTable());

    TestEncodingContext() {
      dataTypeManager.registerType(
          new NodeId(0, Intermittent.TYPE),
          new Intermittent.Codec(),
          new NodeId(0, Intermittent.ENCODING),
          null,
          null);
    }

    @Override
    public DataTypeManager getDataTypeManager() {
      return dataTypeManager;
    }
  }

  /** A structure whose codec fails on its first encode, and on every other one after it. */
  private static final class Intermittent implements UaStructuredType {

    static final String TYPE = "Test.Intermittent";
    static final String ENCODING = "Test.Intermittent.BinaryEncoding";

    private int encodes = 0;

    @Override
    public ExpandedNodeId getTypeId() {
      return ExpandedNodeId.of(TYPE);
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return ExpandedNodeId.of(ENCODING);
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    static final class Codec extends GenericDataTypeCodec<Intermittent> {

      @Override
      public Class<Intermittent> getType() {
        return Intermittent.class;
      }

      @Override
      public Intermittent decodeType(EncodingContext context, UaDecoder decoder) {
        decoder.decodeInt32("Encodes");
        return new Intermittent();
      }

      @Override
      public void encodeType(EncodingContext context, UaEncoder encoder, Intermittent value) {
        if (value.encodes++ % 2 == 0) {
          throw new IllegalStateException("intermittent codec failure");
        }

        encoder.encodeInt32("Encodes", value.encodes);
      }
    }
  }

  /** A structure the server has no codec for. */
  private static final class Unregistered implements UaStructuredType {

    @Override
    public ExpandedNodeId getTypeId() {
      return ExpandedNodeId.of("Test.Unregistered");
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return ExpandedNodeId.of("Test.Unregistered.BinaryEncoding");
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }
  }
}
