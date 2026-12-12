/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.subscriptions;

import static org.eclipse.milo.opcua.sdk.server.servicesets.AbstractServiceSet.createResponseHeader;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.google.common.collect.Iterators;
import com.google.common.collect.PeekingIterator;
import com.google.common.math.DoubleMath;
import com.google.common.primitives.Ints;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.diagnostics.SubscriptionDiagnostics;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue.PendingPublish;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaExceptionStatus;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFieldList;
import org.eclipse.milo.opcua.stack.core.types.structured.EventNotificationList;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifySubscriptionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.NotificationMessage;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SetPublishingModeRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.StatusChangeNotification;
import org.eclipse.milo.opcua.stack.core.util.BufferUtil;
import org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class Subscription {

  /** Maximum number of NotificationMessages to store for republishing. */
  private static final int MAX_AVAILABLE_MESSAGES = 1024;

  /** Maximum number of notifications that can be returned in a single PublishResponse. */
  private static final int MAX_NOTIFICATIONS_PER_PUBLISH = 65535;

  private static final Logger LOGGER = LoggerFactory.getLogger(Subscription.class);

  private static final DiagnosticInfo[] EMPTY_DIAGNOSTIC_INFOS = new DiagnosticInfo[0];

  private volatile Iterator<BaseMonitoredItem<?>> lastIterator = Collections.emptyIterator();
  private int lastReadyItemCount = 16;

  private final AtomicLong itemIds = new AtomicLong(1L);
  private final Map<UInteger, BaseMonitoredItem<?>> itemsById = new ConcurrentHashMap<>();

  private final AtomicReference<State> state = new AtomicReference<>(State.Normal);
  private final AtomicReference<StateListener> stateListener = new AtomicReference<>();

  private final AtomicLong sequenceNumber = new AtomicLong(1L);

  private final ConcurrentSkipListMap<UInteger, NotificationMessage> availableMessages =
      new ConcurrentSkipListMap<>(UInteger::compareTo);

  private final PublishHandler publishHandler = new PublishHandler();
  private final TimerHandler timerHandler = new TimerHandler();

  /**
   * The Publish requests the running cycle owns: the one {@link #onPublish} was given, and each the
   * cycle took from the queue. Each is answered before the cycle ends, with a ServiceFault if the
   * cycle failed before it responded. A cycle can run inside another when the server's executor
   * runs a task on the calling thread, so each cycle answers only the requests it added.
   */
  private final List<PendingPublish> ownedRequests = new ArrayList<>();

  private int publishingLockDepth;
  private @Nullable List<Runnable> deferredActions;

  private volatile ScheduledFuture<?> publishingTimer;
  private boolean hasNextPublishTarget = false;
  private long nextPublishTargetNanos = 0L;

  private volatile boolean messageSent = false;
  private volatile boolean moreNotifications = false;
  private volatile long keepAliveCounter;
  private volatile long lifetimeCounter;

  private volatile double publishingInterval;
  private volatile long lifetimeCount;
  private volatile long maxKeepAliveCount;
  private volatile int maxNotificationsPerPublish;
  private volatile boolean publishingEnabled;
  private volatile int priority;

  private volatile SubscriptionManager subscriptionManager;

  private final SubscriptionDiagnostics subscriptionDiagnostics;

  private final EncodingContext encodingContext;
  private final UInteger subscriptionId;

  public Subscription(
      SubscriptionManager subscriptionManager,
      UInteger subscriptionId,
      double publishingInterval,
      long maxKeepAliveCount,
      long lifetimeCount,
      long maxNotificationsPerPublish,
      boolean publishingEnabled,
      int priority) {

    this.subscriptionManager = subscriptionManager;
    this.subscriptionId = subscriptionId;

    subscriptionDiagnostics = new SubscriptionDiagnostics(this);

    encodingContext = subscriptionManager.getServer().getEncodingContext();

    setPublishingInterval(publishingInterval);
    setMaxKeepAliveCount(maxKeepAliveCount);
    setLifetimeCount(lifetimeCount);
    setMaxNotificationsPerPublish(maxNotificationsPerPublish);

    this.publishingEnabled = publishingEnabled;
    this.priority = priority;

    resetKeepAliveCounter();
    resetLifetimeCounter();

    LOGGER.debug(
        "[id={}] subscription created, interval={}, keep-alive={}, lifetime={}",
        subscriptionId,
        publishingInterval,
        maxKeepAliveCount,
        lifetimeCount);
  }

  public synchronized void modifySubscription(ModifySubscriptionRequest request) {
    setPublishingInterval(request.getRequestedPublishingInterval());
    hasNextPublishTarget = false;
    setMaxKeepAliveCount(request.getRequestedMaxKeepAliveCount().longValue());
    setLifetimeCount(request.getRequestedLifetimeCount().longValue());
    setMaxNotificationsPerPublish(request.getMaxNotificationsPerPublish().longValue());

    this.priority = request.getPriority().intValue();

    resetLifetimeCounter();

    subscriptionDiagnostics.getModifyCount().increment();

    LOGGER.debug(
        "[id={}] subscription modified, interval={}, keep-alive={}, lifetime={}",
        subscriptionId,
        publishingInterval,
        maxKeepAliveCount,
        lifetimeCount);
  }

  public synchronized List<BaseMonitoredItem<?>> deleteSubscription() {
    setState(State.Closed);

    ScheduledFuture<?> sf = publishingTimer;
    if (sf != null) sf.cancel(false);
    publishingTimer = null;
    hasNextPublishTarget = false;

    LOGGER.debug("[id={}] subscription deleted.", subscriptionId);

    return List.copyOf(itemsById.values());
  }

  public synchronized void setPublishingMode(SetPublishingModeRequest request) {
    boolean previouslyEnabled = publishingEnabled;
    publishingEnabled = request.getPublishingEnabled();

    resetLifetimeCounter();

    if (previouslyEnabled != publishingEnabled) {
      if (publishingEnabled) {
        subscriptionDiagnostics.getEnableCount().increment();
      } else {
        subscriptionDiagnostics.getDisableCount().increment();
      }
    }

    LOGGER.debug(
        "[id={}] {}.",
        subscriptionId,
        publishingEnabled ? "publishing enabled." : "publishing disabled.");
  }

  public synchronized void addMonitoredItems(List<BaseMonitoredItem<?>> createdItems) {
    for (BaseMonitoredItem<?> item : createdItems) {
      itemsById.put(item.getId(), item);
    }

    resetLifetimeCounter();

    LOGGER.debug("[id={}] created {} MonitoredItems.", subscriptionId, createdItems.size());
  }

  public synchronized void removeMonitoredItems(List<BaseMonitoredItem<?>> deletedItems) {
    for (BaseMonitoredItem<?> item : deletedItems) {
      itemsById.remove(item.getId());
    }

    // If every remaining item was deleted, the next Publish request must wait. Stop at the
    // first survivor so that individual deletes don't repeatedly scan the entire batch.
    if (lastIterator.hasNext()) {
      PeekingIterator<BaseMonitoredItem<?>> remaining = Iterators.peekingIterator(lastIterator);
      while (remaining.hasNext() && !isCurrent(remaining.peek())) {
        remaining.next();
      }

      moreNotifications = remaining.hasNext();
      lastIterator = moreNotifications ? remaining : Collections.emptyIterator();
    }

    resetLifetimeCounter();

    LOGGER.debug("[id={}] deleted {} MonitoredItems.", subscriptionId, deletedItems.size());
  }

  private boolean isCurrent(BaseMonitoredItem<?> item) {
    return itemsById.get(item.getId()) == item;
  }

  public synchronized Map<UInteger, BaseMonitoredItem<?>> getMonitoredItems() {
    return itemsById;
  }

  /**
   * Given the requested publishing interval, set it to something reasonable.
   *
   * @param requestedPublishingInterval the requested publishing interval.
   */
  private void setPublishingInterval(double requestedPublishingInterval) {
    OpcUaServerConfigLimits limits = subscriptionManager.getServer().getConfig().getLimits();

    double minPublishingInterval = limits.getMinPublishingInterval();
    double maxPublishingInterval = limits.getMaxPublishingInterval();

    if (requestedPublishingInterval < minPublishingInterval
        || Double.isNaN(requestedPublishingInterval)
        || Double.isInfinite(requestedPublishingInterval)) {

      requestedPublishingInterval = limits.getDefaultPublishingInterval();
    }

    if (requestedPublishingInterval > maxPublishingInterval) {
      requestedPublishingInterval = maxPublishingInterval;
    }

    this.publishingInterval = requestedPublishingInterval;
  }

  private void setMaxKeepAliveCount(long maxKeepAliveCount) {
    OpcUaServerConfigLimits limits = subscriptionManager.getServer().getConfig().getLimits();

    if (maxKeepAliveCount == 0) maxKeepAliveCount = 3;

    double keepAliveInterval = maxKeepAliveCount * publishingInterval;

    // keep alive interval cannot be longer than the max subscription lifetime.
    double maxSubscriptionLifetime = limits.getMaxSubscriptionLifetime();

    if (keepAliveInterval > maxSubscriptionLifetime) {
      maxKeepAliveCount = (long) (maxSubscriptionLifetime / publishingInterval);

      if (maxKeepAliveCount < UInteger.MAX_VALUE) {
        if (maxSubscriptionLifetime % publishingInterval != 0) {
          maxKeepAliveCount++;
        }
      }

      keepAliveInterval = maxKeepAliveCount * publishingInterval;
    }

    // the time between publishes cannot exceed the max publishing interval.
    double maxPublishingInterval = limits.getMaxPublishingInterval();

    if (keepAliveInterval > maxPublishingInterval) {
      maxKeepAliveCount = (long) (maxPublishingInterval / publishingInterval);

      if (maxKeepAliveCount < UInteger.MAX_VALUE) {
        if (maxPublishingInterval % publishingInterval != 0) {
          maxKeepAliveCount++;
        }
      }
    }

    this.maxKeepAliveCount = maxKeepAliveCount;
  }

  private void setLifetimeCount(long lifetimeCount) {
    OpcUaServerConfigLimits limits = subscriptionManager.getServer().getConfig().getLimits();

    double lifetimeInterval = lifetimeCount * publishingInterval;

    // lifetime cannot be longer than the max subscription lifetime.
    double maxSubscriptionLifetime = limits.getMaxSubscriptionLifetime();

    if (lifetimeInterval > maxSubscriptionLifetime) {
      lifetimeCount = (long) (maxSubscriptionLifetime / publishingInterval);

      if (lifetimeCount < UInteger.MAX_VALUE) {
        if (maxSubscriptionLifetime % publishingInterval != 0) {
          lifetimeCount++;
        }
      }
    }

    // the lifetime must be greater than the keepalive.
    if (maxKeepAliveCount < UInteger.MAX_VALUE / 3) {
      if (maxKeepAliveCount * 3 > lifetimeCount) {
        lifetimeCount = maxKeepAliveCount * 3;
      }

      lifetimeInterval = lifetimeCount * publishingInterval;
    } else {
      lifetimeCount = UInteger.MAX_VALUE;
      lifetimeInterval = Double.MAX_VALUE;
    }

    // apply the minimum.
    double minSubscriptionLifetime = limits.getMinSubscriptionLifetime();

    if (minSubscriptionLifetime > publishingInterval
        && minSubscriptionLifetime > lifetimeInterval) {
      lifetimeCount = (long) (minSubscriptionLifetime / publishingInterval);

      if (lifetimeCount < UInteger.MAX_VALUE) {
        if (minSubscriptionLifetime % publishingInterval != 0) {
          lifetimeCount++;
        }
      }
    }

    this.lifetimeCount = lifetimeCount;
  }

  private void setMaxNotificationsPerPublish(long maxNotificationsPerPublish) {
    if (maxNotificationsPerPublish <= 0
        || maxNotificationsPerPublish > MAX_NOTIFICATIONS_PER_PUBLISH) {
      maxNotificationsPerPublish = MAX_NOTIFICATIONS_PER_PUBLISH;
    }
    this.maxNotificationsPerPublish = Ints.saturatedCast(maxNotificationsPerPublish);
  }

  private synchronized PublishQueue publishQueue() {
    return subscriptionManager.getPublishQueue();
  }

  /**
   * Check whether this Subscription still accepts requests from {@code queue}. An expired
   * Subscription leaves its final status with the queue and no longer accepts deliveries.
   *
   * @param queue the PublishQueue to check.
   * @return {@code true} if this Subscription takes its Publish requests from {@code queue}.
   */
  synchronized boolean takesRequestsFrom(PublishQueue queue) {
    State current = state.get();
    return current != State.Closed && current != State.Closing && publishQueue() == queue;
  }

  synchronized boolean needsPublishFrom(PublishQueue queue) {
    State current = state.get();
    return publishQueue() == queue
        && (current == State.Late
            || (current == State.Normal && publishingEnabled && moreNotifications));
  }

  private long currentSequenceNumber() {
    return sequenceNumber.get();
  }

  private long nextSequenceNumber() {
    return sequenceNumber.getAndIncrement();
  }

  /**
   * Renew this Subscription's lifetime after a service request that references it, including a
   * transfer to its current Session or a successful transfer to another Session (Part 4 §5.14.1.2,
   * rows 22 and 23).
   */
  public synchronized void resetLifetimeCounter() {
    lifetimeCounter = lifetimeCount;

    LOGGER.debug("[id={}] lifetime counter reset to {}", subscriptionId, lifetimeCounter);
  }

  private void resetKeepAliveCounter() {
    keepAliveCounter = maxKeepAliveCount;

    LOGGER.debug("[id={}] keep-alive counter reset to {}", subscriptionId, maxKeepAliveCount);
  }

  private void returnKeepAlive(PendingPublish pending) {
    ResponseHeader header = createResponseHeader(pending.request);

    UInteger sequenceNumber = uint(currentSequenceNumber());

    NotificationMessage notificationMessage =
        new NotificationMessage(sequenceNumber, DateTime.now(), new ExtensionObject[0]);

    UInteger[] available = getAvailableSequenceNumbers();

    StatusCode[] acknowledgeResults = pending.acknowledgeResults;

    PublishResponse response =
        new PublishResponse(
            header,
            subscriptionId,
            available,
            moreNotifications,
            notificationMessage,
            acknowledgeResults,
            new DiagnosticInfo[0]);

    if (pending.complete(response)) {
      messageSent = true;
    }

    LOGGER.debug(
        "[id={}] returned keep-alive NotificationMessage sequenceNumber={}.",
        subscriptionId,
        sequenceNumber);
  }

  boolean publishStatusChangeNotification(PendingPublish pending, StatusCode status) {
    if (status.value() == StatusCodes.Bad_Timeout) {
      subscriptionDiagnostics.getPublishRequestCount().increment();
    }

    var statusChange = new StatusChangeNotification(status, null);
    ExtensionObject encoded = ExtensionObject.encode(encodingContext, statusChange);

    // A failed encoding leaves the notification for another request. Only the message
    // we can send consumes a sequence number (Part 4 §5.14.1.1).
    UInteger sequenceNumber = uint(nextSequenceNumber());
    NotificationMessage notificationMessage =
        new NotificationMessage(sequenceNumber, DateTime.now(), new ExtensionObject[] {encoded});

    ResponseHeader header = createResponseHeader(pending.request);

    PublishResponse response =
        new PublishResponse(
            header,
            subscriptionId,
            new UInteger[0],
            false,
            notificationMessage,
            pending.acknowledgeResults,
            new DiagnosticInfo[0]);

    if (!pending.complete(response)) {
      return false;
    }

    LOGGER.debug(
        "[id={}] returned StatusChangeNotification ({}) sequenceNumber={}.",
        subscriptionId,
        status,
        sequenceNumber);

    return true;
  }

  /** Return false if no item supplied a notification and the caller still owns the request. */
  private boolean returnNotifications(PendingPublish pending) {
    int estimatedReady = Math.min(itemsById.size(), Math.max(16, lastReadyItemCount));

    if (!lastIterator.hasNext()) {
      var readyItems = new ArrayList<BaseMonitoredItem<?>>(estimatedReady);

      for (BaseMonitoredItem<?> item : itemsById.values()) {
        if (item.hasNotifications() || item.isTriggered()) {
          readyItems.add(item);
        }
      }

      int readyCount = readyItems.size();
      lastReadyItemCount = readyCount;

      PeekingIterator<BaseMonitoredItem<?>> iterator =
          Iterators.peekingIterator(readyItems.iterator());

      boolean sent = gatherAndSend(iterator, pending, readyCount);

      lastIterator = iterator.hasNext() ? iterator : Collections.emptyIterator();
      return sent;
    }

    int capacity = Math.max(16, (int) (estimatedReady / 0.75f) + 1);
    LinkedHashSet<BaseMonitoredItem<?>> items = new LinkedHashSet<>(capacity);

    while (lastIterator.hasNext()) {
      BaseMonitoredItem<?> item = lastIterator.next();
      if (isCurrent(item)) {
        items.add(item);
      }
    }

    for (BaseMonitoredItem<?> item : itemsById.values()) {
      if (item.hasNotifications() || item.isTriggered()) {
        items.add(item);
      }
    }

    int readyCount = items.size();
    lastReadyItemCount = readyCount;

    PeekingIterator<BaseMonitoredItem<?>> iterator = Iterators.peekingIterator(items.iterator());

    boolean sent = gatherAndSend(iterator, pending, readyCount);

    lastIterator = iterator.hasNext() ? iterator : Collections.emptyIterator();
    return sent;
  }

  /** Return whether this request was answered, continuing with queued requests if needed. */
  private boolean gatherAndSend(
      PeekingIterator<BaseMonitoredItem<?>> iterator, PendingPublish pending, int expectedItems) {
    var notifications =
        new ArrayList<UaStructuredType>(
            Math.min(maxNotificationsPerPublish, Math.max(16, expectedItems)));

    while (notifications.size() < maxNotificationsPerPublish && iterator.hasNext()) {
      BaseMonitoredItem<?> item = iterator.peek();

      boolean gatheredAllForItem = gather(item, notifications, maxNotificationsPerPublish);

      if (gatheredAllForItem) {
        iterator.next();
      } else {
        // Not being able to gather all notifications for an item implies that
        // notifications.size() is no longer < maxNotificationsPerPublish, but
        // force a break from the loop just in case...
        break;
      }
    }

    moreNotifications = iterator.hasNext();

    // An item can become unavailable after the readiness check. An empty message would look
    // like a keep-alive but consume its sequence number and enter the retransmission queue.
    if (notifications.isEmpty()) {
      return false;
    }

    if (state.get() != State.Normal) {
      setState(State.Normal);
    }
    subscriptionDiagnostics.getPublishRequestCount().increment();
    resetLifetimeCounter();
    resetKeepAliveCounter();
    sendNotifications(pending, notifications);

    if (moreNotifications) {
      PendingPublish next = takeRequest();

      if (next != null) {
        if (!gatherAndSend(iterator, next, expectedItems)) {
          requeue(next);
        }
      } else {
        publishQueue().addSubscription(this);
      }
    }

    return true;
  }

  private boolean gather(
      BaseMonitoredItem<?> item, List<UaStructuredType> notifications, int maxNotifications) {
    int max = maxNotifications - notifications.size();

    return item.getNotifications(notifications, max);
  }

  private void sendNotifications(PendingPublish pending, List<UaStructuredType> notifications) {
    int total = notifications.size();
    int dataCount = 0;
    int eventCount = 0;

    for (int i = 0; i < total; i++) {
      UaStructuredType notification = notifications.get(i);
      if (notification instanceof MonitoredItemNotification) {
        dataCount++;
      } else if (notification instanceof EventFieldList) {
        eventCount++;
      }
    }

    MonitoredItemNotification[] dataNotifications =
        dataCount > 0 ? new MonitoredItemNotification[dataCount] : null;
    EventFieldList[] eventNotifications = eventCount > 0 ? new EventFieldList[eventCount] : null;

    int di = 0;
    int ei = 0;
    for (int i = 0; i < total; i++) {
      UaStructuredType notification = notifications.get(i);
      if (notification instanceof MonitoredItemNotification dataNotification) {
        dataNotifications[di++] = dataNotification;
      } else if (notification instanceof EventFieldList eventNotification) {
        eventNotifications[ei++] = eventNotification;
      }
    }

    int extensionCount = (dataCount > 0 ? 1 : 0) + (eventCount > 0 ? 1 : 0);
    ExtensionObject[] notificationData = new ExtensionObject[extensionCount];
    int ni = 0;

    if (dataNotifications != null) {
      notificationData[ni++] = encodeDataChanges(dataNotifications);

      subscriptionDiagnostics.getDataChangeNotificationsCount().add(dataCount);
    }

    if (eventNotifications != null) {
      notificationData[ni] = encodeEvents(eventNotifications);

      subscriptionDiagnostics.getEventNotificationsCount().add(eventCount);
    }

    subscriptionDiagnostics.getNotificationsCount().add(extensionCount);

    UInteger sequenceNumber = uint(nextSequenceNumber());

    NotificationMessage notificationMessage =
        new NotificationMessage(sequenceNumber, DateTime.now(), notificationData);

    availableMessages.put(notificationMessage.getSequenceNumber(), notificationMessage);

    while (availableMessages.size() > MAX_AVAILABLE_MESSAGES) {
      Map.Entry<UInteger, NotificationMessage> entry = availableMessages.pollFirstEntry();
      if (entry != null) {
        subscriptionDiagnostics.getDiscardedMessageCount().increment();
        LOGGER.debug("Discarded cached NotificationMessage with sequenceNumber={}", entry.getKey());
      }
    }

    UInteger[] available = getAvailableSequenceNumbers();
    StatusCode[] acknowledgeResults = pending.acknowledgeResults;

    ResponseHeader header = createResponseHeader(pending.request);

    PublishResponse response =
        new PublishResponse(
            header,
            subscriptionId,
            available,
            moreNotifications,
            notificationMessage,
            acknowledgeResults,
            EMPTY_DIAGNOSTIC_INFOS);

    if (pending.complete(response)) {
      messageSent = true;
    }

    if (LOGGER.isDebugEnabled()) {
      LOGGER.debug(
          "[id={}] returning {} DataChangeNotification(s) and "
              + "{} EventNotificationList(s) sequenceNumber={} moreNotifications={}.",
          subscriptionId,
          dataCount,
          eventCount,
          sequenceNumber,
          moreNotifications);
    }
  }

  /**
   * Encode a cycle's data changes as one DataChangeNotification.
   *
   * <p>If the server can't encode them, the notification is written again one value at a time, and
   * each value that fails is sent as a status in its place, with no value and its own timestamps
   * (Part 4 §7.25.2). One such value costs only its own item.
   */
  private ExtensionObject encodeDataChanges(MonitoredItemNotification[] notifications) {
    try {
      return ExtensionObject.encode(
          encodingContext, new DataChangeNotification(notifications, EMPTY_DIAGNOSTIC_INFOS));
    } catch (RuntimeException | StackOverflowError e) {
      try (var writer = new ValueByValueWriter(0L)) {
        // A DataChangeNotification (Part 4 §7.25.2) in the Default Binary encoding (Part 6 §5.2.5,
        // §5.2.6): its MonitoredItems, each a ClientHandle and a Value, then its DiagnosticInfos,
        // of
        // which there are none.
        writer.encoder.encodeInt32(notifications.length);

        for (MonitoredItemNotification notification : notifications) {
          DataValue value = notification.getValue();

          writer.encoder.encodeUInt32(notification.getClientHandle());

          Throwable failure = writer.write(encoder -> encoder.encodeDataValue(value));

          if (failure != null) {
            StatusCode status = encodingFailureStatus(failure);

            LOGGER.warn(
                "[id={}] clientHandle={}: value can't be encoded, sending {} in its place: {}",
                subscriptionId,
                notification.getClientHandle(),
                status,
                failure.toString());

            writer.encoder.encodeDataValue(statusInPlaceOf(value, status));
          }
        }

        writer.encoder.encodeInt32(0);

        return writer.toExtensionObject(DataChangeNotification.BINARY_ENCODING_ID);
      }
    }
  }

  /**
   * Encode a cycle's events as one EventNotificationList.
   *
   * <p>If the server can't encode them, or the list is larger than the Session's
   * MaxResponseMessageSize, the list is written again one event field at a time. Each field that
   * fails to encode, or is itself larger than that limit, is sent as a StatusCode in its place
   * (Part 4 §7.22.3). One such field costs only itself. An event whose EventId, EventType or
   * ReceiveTime can't be sent never gets here: its item drops it when it selects its fields, since
   * those can't hold a StatusCode.
   */
  private ExtensionObject encodeEvents(EventFieldList[] events) {
    long maxFieldSize = maxResponseMessageSize();

    try {
      ExtensionObject list =
          ExtensionObject.encode(encodingContext, new EventNotificationList(events));

      // No field can be larger than the Session's limit when the whole list isn't.
      if (maxFieldSize == 0 || ((ByteString) list.getBody()).length() <= maxFieldSize) {
        return list;
      }
    } catch (RuntimeException | StackOverflowError e) {
      // Written again below, one field at a time.
    }

    try (var writer = new ValueByValueWriter(maxFieldSize)) {
      // An EventNotificationList (Part 4 §7.25.3) in the Default Binary encoding (Part 6 §5.2.5,
      // §5.2.6): its Events, each a ClientHandle and EventFields.
      writer.encoder.encodeInt32(events.length);

      for (EventFieldList event : events) {
        Variant[] fields = event.getEventFields();

        writer.encoder.encodeUInt32(event.getClientHandle());
        writer.encoder.encodeInt32(fields != null ? fields.length : -1);

        for (int i = 0; fields != null && i < fields.length; i++) {
          Variant field = fields[i];

          Throwable failure = writer.write(encoder -> encoder.encodeVariant(field));

          if (failure != null) {
            StatusCode status = encodingFailureStatus(failure);

            LOGGER.warn(
                "[id={}] clientHandle={}: event field {} can't be sent, sending {} in its"
                    + " place: {}",
                subscriptionId,
                event.getClientHandle(),
                i,
                status,
                failure.toString());

            writer.encoder.encodeVariant(new Variant(status));
          }
        }
      }

      return writer.toExtensionObject(EventNotificationList.BINARY_ENCODING_ID);
    }
  }

  /** The Session's MaxResponseMessageSize, or 0 if it sets no limit. */
  private long maxResponseMessageSize() {
    Session session = getSession();
    UInteger limit = session != null ? session.getMaxResponseMessageSize() : null;

    return limit != null ? limit.longValue() : 0L;
  }

  /**
   * The DataValue to send in place of {@code value}: {@code status}, no value, and {@code value}'s
   * timestamps. The Overflow bit is kept, since it reports values the item's queue discarded before
   * this one (Part 4 §7.25.2).
   */
  private static DataValue statusInPlaceOf(DataValue value, StatusCode status) {
    StatusCode replacement = value.statusCode().isOverflowSet() ? status.withOverflow() : status;

    return value.copy(b -> b.setValue(Variant.NULL_VALUE).setStatus(replacement));
  }

  /**
   * The status to send in place of a value the server can't encode: Bad_EncodingLimitsExceeded if
   * the value is too large or too deeply nested for the encoder, Bad_EncodingError otherwise.
   */
  private static StatusCode encodingFailureStatus(Throwable failure) {
    boolean limitExceeded =
        failure instanceof StackOverflowError
            || statusOf(failure, StatusCodes.Bad_EncodingError)
                == StatusCodes.Bad_EncodingLimitsExceeded;

    return new StatusCode(
        limitExceeded ? StatusCodes.Bad_EncodingLimitsExceeded : StatusCodes.Bad_EncodingError);
  }

  /**
   * A notification written one value at a time, in the Default Binary encoding. Each value is
   * encoded on its own before it is added, so one that fails leaves nothing of itself behind, and
   * the bytes of each value that is sent are the bytes that encoded.
   */
  private final class ValueByValueWriter implements AutoCloseable {

    private final ByteBuf message = BufferUtil.pooledBuffer();
    private final ByteBuf scratch = BufferUtil.pooledBuffer();

    private final long maxValueSize;

    /** Writes the parts of the notification around its values. */
    final OpcUaBinaryEncoder encoder = new OpcUaBinaryEncoder(encodingContext).setBuffer(message);

    /**
     * @param maxValueSize the largest encoded value to add, or 0 for no limit beyond the encoder's.
     */
    ValueByValueWriter(long maxValueSize) {
      this.maxValueSize = maxValueSize;
    }

    /**
     * Encode one value with an encoder of its own, and add its bytes if it encodes within the
     * writer's limit.
     *
     * @param value writes the value with the encoder it is given.
     * @return what the encoder threw, or a Bad_EncodingLimitsExceeded {@link
     *     UaSerializationException} if the value is over the writer's limit, in which case nothing
     *     was added; or {@code null}.
     */
    @Nullable Throwable write(Consumer<OpcUaBinaryEncoder> value) {
      scratch.clear();

      try {
        value.accept(new OpcUaBinaryEncoder(encodingContext).setBuffer(scratch));
      } catch (RuntimeException | StackOverflowError e) {
        return e;
      }

      if (maxValueSize > 0 && scratch.readableBytes() > maxValueSize) {
        return new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            "encoded size "
                + scratch.readableBytes()
                + " exceeds the Session's MaxResponseMessageSize "
                + maxValueSize);
      }

      message.writeBytes(scratch);

      return null;
    }

    ExtensionObject toExtensionObject(ExpandedNodeId encodingId) {
      NodeId id = encodingId.toNodeId(encodingContext.getNamespaceTable()).orElseThrow();

      return ExtensionObject.of(ByteString.of(ByteBufUtil.getBytes(message)), id);
    }

    @Override
    public void close() {
      message.release();
      scratch.release();
    }
  }

  private boolean notificationsAvailable() {
    for (BaseMonitoredItem<?> item : itemsById.values()) {
      if (item.hasNotifications() || item.isTriggered()) {
        return true;
      }
    }
    return false;
  }

  private void setState(State state) {
    State previousState = this.state.getAndSet(state);

    LOGGER.debug("[id={}] {} -> {}", subscriptionId, previousState, state);

    StateListener listener = stateListener.get();

    if (listener != null) {
      listener.onStateChange(this, previousState, state);
    }

    if (state == State.Late) {
      subscriptionDiagnostics.getLatePublishRequestCount().increment();
    }
  }

  public UInteger getId() {
    return subscriptionId;
  }

  public double getPublishingInterval() {
    return publishingInterval;
  }

  public long getMaxKeepAliveCount() {
    return maxKeepAliveCount;
  }

  public long getLifetimeCount() {
    return lifetimeCount;
  }

  public int getMaxNotificationsPerPublish() {
    return maxNotificationsPerPublish;
  }

  public boolean isPublishingEnabled() {
    return publishingEnabled;
  }

  public int getPriority() {
    return priority;
  }

  /**
   * Get the current value of the keep alive counter.
   *
   * @return the current value of the keep alive counter.
   */
  public long getKeepAliveCounter() {
    return keepAliveCounter;
  }

  /**
   * Get the current value of the lifetime counter.
   *
   * @return the current value of the lifetime counter.
   */
  public long getLifetimeCounter() {
    return lifetimeCounter;
  }

  public synchronized UInteger getMonitoredItemCount() {
    return uint(itemsById.size());
  }

  public synchronized UInteger getDisabledMonitoredItemCount() {
    return uint(
        itemsById.values().stream()
            .filter(m -> m.getMonitoringMode() == MonitoringMode.Disabled)
            .count());
  }

  /**
   * Get the sequence number of the next notification message.
   *
   * @return the sequence number of the next notification message.
   */
  public UInteger getNextSequenceNumber() {
    return uint(sequenceNumber.get());
  }

  public synchronized UInteger[] getAvailableSequenceNumbers() {
    Set<UInteger> uIntegers = availableMessages.keySet();
    UInteger[] available = uIntegers.toArray(new UInteger[0]);
    Arrays.sort(available);
    return available;
  }

  public synchronized UInteger getUnacknowledgeMessageCount() {
    return uint(availableMessages.size());
  }

  public synchronized SubscriptionManager getSubscriptionManager() {
    return subscriptionManager;
  }

  public synchronized void setSubscriptionManager(SubscriptionManager subscriptionManager) {
    this.subscriptionManager = subscriptionManager;
  }

  public Session getSession() {
    return subscriptionManager.getSession();
  }

  public long nextItemId() {
    return itemIds.getAndIncrement();
  }

  public void setStateListener(StateListener listener) {
    stateListener.set(listener);
  }

  // A response callback can start another cycle on this thread. Only the outermost cycle
  // releases the monitor, so it also runs deferred work from any nested cycles.
  static void withPublishingLock(Subscription subscription, Runnable action) {
    List<Runnable> deferred = null;
    try {
      synchronized (subscription) {
        subscription.publishingLockDepth++;
        try {
          action.run();
        } finally {
          if (--subscription.publishingLockDepth == 0) {
            deferred = subscription.deferredActions;
            subscription.deferredActions = null;
          }
        }
      }
    } finally {
      if (deferred != null) {
        deferred.forEach(Runnable::run);
      }
    }
  }

  // Completing a fault can transfer the Subscription or run a delivery for another one.
  // Neither should interrupt the cycle that took a request or hold its lock across dispatch.
  static void afterPublishing(Subscription subscription, Runnable action) {
    if (Thread.holdsLock(subscription) && subscription.publishingLockDepth > 0) {
      if (subscription.deferredActions == null) {
        subscription.deferredActions = new ArrayList<>();
      }
      subscription.deferredActions.add(action);
    } else {
      action.run();
    }
  }

  /** Handle an incoming {@link PublishRequest}. */
  void onPublish(PendingPublish pending) {
    withPublishingLock(this, () -> handlePublish(pending));
  }

  private void handlePublish(PendingPublish pending) {
    State state = this.state.get();

    if (LOGGER.isTraceEnabled()) {
      LOGGER.trace(
          "[id={}] onPublish(), state={}, keep-alive={}, lifetime={}",
          subscriptionId,
          state,
          keepAliveCounter,
          lifetimeCounter);
    }

    int owned = ownedRequests.size();
    ownedRequests.add(pending);

    RuntimeException failure = null;

    try {
      if (state == State.Normal) {
        publishHandler.whenNormal(pending);
      } else if (state == State.KeepAlive) {
        publishHandler.whenKeepAlive(pending);
      } else if (state == State.Late) {
        publishHandler.whenLate(pending);
      } else if (state == State.Closing || state == State.Closed) {
        publishHandler.whenClosed(pending);
      } else {
        throw new RuntimeException("Unhandled subscription state: " + state);
      }
    } catch (RuntimeException e) {
      failure = e;
      LOGGER.error("[id={}] publishing cycle failed", subscriptionId, e);
    } finally {
      answerOwnedRequests(owned, failure);
    }
  }

  /** The publishing timer has elapsed. */
  void onPublishingTimer() {
    withPublishingLock(this, this::handlePublishingTimer);
  }

  private void handlePublishingTimer() {
    State state = this.state.get();

    if (LOGGER.isTraceEnabled()) {
      LOGGER.trace(
          "[id={}] onPublishingTimer(), state={}, keep-alive={}, lifetime={}",
          subscriptionId,
          state,
          keepAliveCounter,
          lifetimeCounter);
    }

    long startNanos = System.nanoTime();

    int owned = ownedRequests.size();
    RuntimeException failure = null;

    try {
      // Part 4 §5.14.1.2, row 27. A queued Publish renews the lifetime even when this tick
      // leaves it queued for a keep-alive or hands it to the executor for a Late Subscription.
      if (state != State.Closed
          && state != State.Closing
          && publishQueue().hasValidQueuedRequest()) {
        resetLifetimeCounter();
      } else {
        lifetimeCounter--;
      }

      if (state == State.Normal) {
        timerHandler.whenNormal();
      } else if (state == State.KeepAlive) {
        timerHandler.whenKeepAlive();
      } else if (state == State.Late) {
        timerHandler.whenLate();
      } else if (state == State.Closed) {
        LOGGER.debug("[id={}] onPublish(), state={}", subscriptionId, state); // No-op.
      } else if (state == State.Closing) {
        LOGGER.debug("[id={}] onPublish(), state={}", subscriptionId, state); // No-op.
      } else {
        throw new RuntimeException("unhandled subscription state: " + state);
      }
    } catch (RuntimeException e) {
      failure = e;
      LOGGER.error("[id={}] publishing cycle failed", subscriptionId, e);
    } finally {
      try {
        answerOwnedRequests(owned, failure);
      } finally {
        // Part 4 §5.14.1.2: the timer is restarted whenever it expires, whatever this cycle did,
        // so keep-alives, the lifetime count and the next cycle go on.
        restartPublishingTimer(startNanos);
      }
    }
  }

  /**
   * Take a Publish request from the queue for this cycle to answer.
   *
   * @return the request, or {@code null} if none is queued.
   */
  private @Nullable PendingPublish takeRequest() {
    PendingPublish pending = publishQueue().poll(this);

    if (pending != null) {
      ownedRequests.add(pending);
    }

    return pending;
  }

  /** Give up this cycle's claim before its cleanup can fault the unused request. */
  private void requeue(PendingPublish pending) {
    deferReturn(pending.originOr(publishQueue()), pending);
    ownedRequests.remove(pending);
  }

  // Called under the publishing lock. A transfer can change the owner as soon as the lock
  // is released, so remember the queue that supplied the request.
  void deferReturn(PublishQueue queue, PendingPublish pending) {
    afterPublishing(this, () -> restoreRequest(queue, pending));
  }

  private static void restoreRequest(PublishQueue queue, PendingPublish pending) {
    try {
      queue.restoreRequest(pending);
    } catch (RuntimeException e) {
      // A failed return must not leave this request or any later one unanswered.
      pending.fail(new UaException(statusOf(e, StatusCodes.Bad_InternalError), e));
      LOGGER.error(
          "Failed to restore PublishRequest requestHandle={}",
          pending.request.getRequestHeader().getRequestHandle(),
          e);
    }
  }

  /**
   * Answer each request this cycle owns that it didn't respond to, and give them all up.
   *
   * @param from the index in {@link #ownedRequests} of the first request this cycle added.
   * @param failure what the cycle threw, or {@code null} if it threw nothing it could catch.
   */
  private void answerOwnedRequests(int from, @Nullable Throwable failure) {
    // Give the requests up before answering any: an answer runs the request's callbacks, and one
    // can start a cycle of its own on this thread.
    List<PendingPublish> owned = ownedRequests.subList(from, ownedRequests.size());
    List<PendingPublish> requests = List.copyOf(owned);
    owned.clear();

    long status = statusOf(failure, StatusCodes.Bad_InternalError);

    for (PendingPublish pending : requests) {
      if (!pending.responseFuture.isDone()) {
        pending.fail(failure != null ? new UaException(status, failure) : new UaException(status));
      }
    }
  }

  /**
   * The status of the first exception in {@code failure}'s chain of causes that has one.
   *
   * <p>The chain is followed only until it repeats, since causes can form a cycle.
   *
   * @param failure the exception to look in, or {@code null}.
   * @param otherwise the status to return if none in the chain has one.
   * @return the status code's value.
   */
  private static long statusOf(@Nullable Throwable failure, long otherwise) {
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());

    for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
      if (t instanceof UaExceptionStatus exception) {
        return exception.getStatusCode().getValue();
      }
    }

    return otherwise;
  }

  /**
   * Start the publishing timer for the tick after the one that started at {@code startNanos}.
   *
   * @param startNanos the {@link System#nanoTime()} at which the elapsed tick started.
   */
  private void restartPublishingTimer(long startNanos) {
    long nowNanos = System.nanoTime();

    long intervalNanos =
        TimeUnit.NANOSECONDS.convert(
            DoubleMath.roundToLong(publishingInterval, RoundingMode.UP), TimeUnit.MILLISECONDS);

    nextPublishTargetNanos =
        nextPublishTargetNanos(
            hasNextPublishTarget, nextPublishTargetNanos, intervalNanos, startNanos, nowNanos);
    hasNextPublishTarget = true;

    long adjustedIntervalNanos = Math.max(0L, nextPublishTargetNanos - nowNanos);

    startPublishingTimer(adjustedIntervalNanos);
  }

  /**
   * Compute the next monotonic publishing timer target timestamp in nanoseconds.
   *
   * <p>All comparisons use signed subtraction so {@link System#nanoTime()} wraparound across {@link
   * Long#MAX_VALUE} is handled cleanly. When a timer tick wakes up near its target, the next target
   * advances by {@code intervalNanos} from the previous target so wakeup jitter does not accumulate
   * as downward drift. When no target is set, the tick fired well ahead of schedule, or a stall
   * delayed the tick start by at least one full interval, the schedule re-anchors to {@code
   * startNanos + intervalNanos}. If the computed target is still at or behind {@code nowNanos}, it
   * advances to {@code nowNanos + intervalNanos} so a stall never triggers back-to-back zero-delay
   * ticks that prematurely decrement {@code keepAliveCounter} or {@code lifetimeCounter}.
   */
  static long nextPublishTargetNanos(
      boolean hasTarget,
      long previousTargetNanos,
      long intervalNanos,
      long startNanos,
      long nowNanos) {

    long nextTarget;
    if (!hasTarget
        || (previousTargetNanos - startNanos) > (intervalNanos >>> 1)
        || (startNanos - previousTargetNanos) >= intervalNanos) {
      nextTarget = startNanos + intervalNanos;
    } else {
      nextTarget = previousTargetNanos + intervalNanos;
    }

    if ((nextTarget - nowNanos) <= 0L) {
      nextTarget = nowNanos + intervalNanos;
    }

    return nextTarget;
  }

  synchronized void startPublishingTimer() {
    long intervalNanos =
        TimeUnit.NANOSECONDS.convert(
            DoubleMath.roundToLong(publishingInterval, RoundingMode.UP), TimeUnit.MILLISECONDS);

    nextPublishTargetNanos = System.nanoTime() + intervalNanos;
    hasNextPublishTarget = true;

    startPublishingTimer(intervalNanos);
  }

  private synchronized void startPublishingTimer(long delayNanos) {
    State s = this.state.get();
    if (s == State.Closing || s == State.Closed) return;

    if (lifetimeCounter < 1) {
      LOGGER.debug("[id={}] lifetime expired.", subscriptionId);

      // The manager reserves the timeout notification as it removes this Subscription.
      setState(State.Closing);
      // Only the final status may still be sent. Do not retain the retransmission queue or
      // the last batch of items while waiting for a Publish to carry it.
      availableMessages.clear();
      lastIterator = Collections.emptyIterator();
      setState(State.Closed);
    } else {
      publishingTimer =
          subscriptionManager
              .getServer()
              .getScheduledExecutorService()
              .schedule(
                  // Each tick schedules the next, so a rejected tick must still run, and once.
                  () ->
                      RejectedExecutionFallback.execute(
                          subscriptionManager.getServer().getExecutorService(),
                          this::onPublishingTimer),
                  delayNanos,
                  TimeUnit.NANOSECONDS);
    }
  }

  public synchronized StatusCode acknowledge(UInteger sequenceNumber) {
    if (availableMessages.remove(sequenceNumber) != null) {
      LOGGER.debug("[id={}] sequence number acknowledged: {}", subscriptionId, sequenceNumber);

      return StatusCode.GOOD;
    } else {
      LOGGER.debug("[id={}] sequence number unknown: {}", subscriptionId, sequenceNumber);

      return new StatusCode(StatusCodes.Bad_SequenceNumberUnknown);
    }
  }

  public synchronized NotificationMessage republish(UInteger sequenceNumber) {
    resetLifetimeCounter();

    subscriptionDiagnostics.getRepublishRequestCount().increment();
    subscriptionDiagnostics.getRepublishMessageRequestCount().increment();

    NotificationMessage notificationMessage = availableMessages.get(sequenceNumber);

    if (notificationMessage != null) {
      subscriptionDiagnostics.getRepublishMessageCount().increment();
    }

    return notificationMessage;
  }

  public SubscriptionDiagnostics getSubscriptionDiagnostics() {
    return subscriptionDiagnostics;
  }

  private class PublishHandler {
    private void whenNormal(PendingPublish pending) {
      /* Subscription State Table Rows 4 and 5 */
      if (!publishingEnabled || !moreNotifications || !returnNotifications(pending)) {
        requeue(pending);
      }
    }

    private void whenLate(PendingPublish pending) {
      /* Subscription State Table Rows 10 and 11 */
      if (publishingEnabled
          && (notificationsAvailable() || moreNotifications)
          && returnNotifications(pending)) {
        return;
      }

      subscriptionDiagnostics.getPublishRequestCount().increment();
      setState(State.KeepAlive);
      resetLifetimeCounter();
      resetKeepAliveCounter();
      returnKeepAlive(pending);
    }

    private void whenKeepAlive(PendingPublish pending) {
      /* Subscription State Table Row 13 */
      requeue(pending);
    }

    private void whenClosed(PendingPublish pending) {
      requeue(pending);
    }
  }

  private class TimerHandler {
    // As for a tick with no ready items, the first response and an expired counter call for a
    // keep-alive (Part 4 §5.14.1). Otherwise leave the request available to any Subscription.
    private void onEmptyGather(PendingPublish pending) {
      if (messageSent) {
        if (state.get() == State.Normal) {
          setState(State.KeepAlive);
          resetKeepAliveCounter();
        }
        if (--keepAliveCounter > 0) {
          requeue(pending);
          return;
        }
      }

      subscriptionDiagnostics.getPublishRequestCount().increment();
      resetLifetimeCounter();
      resetKeepAliveCounter();
      returnKeepAlive(pending);
    }

    private void whenNormal() {
      boolean publishRequestQueued = publishQueue().canPoll();
      boolean publishingEnabled = Subscription.this.publishingEnabled;
      boolean notificationsAvailable = notificationsAvailable();

      if (publishRequestQueued && publishingEnabled && notificationsAvailable) {
        /* Subscription State Table Row 6 */
        PendingPublish pending = takeRequest();

        if (pending != null) {
          if (!returnNotifications(pending)) {
            onEmptyGather(pending);
          }
        } else {
          whenNormal();
        }
      } else if (publishRequestQueued
          && !messageSent
          && (!publishingEnabled || (publishingEnabled && !notificationsAvailable))) {
        /* Subscription State Table Row 7 */
        PendingPublish pending = takeRequest();

        if (pending != null) {
          subscriptionDiagnostics.getPublishRequestCount().increment();

          resetLifetimeCounter();
          resetKeepAliveCounter();
          returnKeepAlive(pending);
        } else {
          whenNormal();
        }
      } else if (!publishRequestQueued
          && (!messageSent || (publishingEnabled && notificationsAvailable))) {
        /* Subscription State Table Row 8 */
        setState(State.Late);

        publishQueue().addSubscription(Subscription.this);
      } else if (messageSent
          && (!publishingEnabled || (publishingEnabled && !notificationsAvailable))) {
        /* Subscription State Table Row 9 */
        setState(State.KeepAlive);
        resetKeepAliveCounter();
        keepAliveCounter--;

        if (keepAliveCounter < 1) {
          PendingPublish pending = publishRequestQueued ? takeRequest() : null;

          if (pending != null) {
            subscriptionDiagnostics.getPublishRequestCount().increment();

            resetLifetimeCounter();
            resetKeepAliveCounter();
            returnKeepAlive(pending);
          } else {
            setState(State.Late);
            publishQueue().addSubscription(Subscription.this);
          }
        }
      } else {
        throw new IllegalStateException("unhandled subscription state");
      }
    }

    private void whenLate() {
      /* Subscription State Table Row 12 */

      // Ensure this subscription is in the PublishQueue wait list.
      // Publishing timer will be started after this method returns.
      publishQueue().addSubscription(Subscription.this);

      subscriptionDiagnostics.getLatePublishRequestCount().increment();
    }

    private void whenKeepAlive() {
      boolean publishingEnabled = Subscription.this.publishingEnabled;
      boolean notificationsAvailable = notificationsAvailable();
      boolean publishRequestQueued = publishQueue().canPoll();

      if (publishingEnabled && notificationsAvailable && publishRequestQueued) {
        /* Subscription State Table Row 14 */
        PendingPublish pending = takeRequest();

        if (pending != null) {
          if (!returnNotifications(pending)) {
            onEmptyGather(pending);
          }
        } else {
          whenKeepAlive();
        }
      } else if (publishRequestQueued
          && keepAliveCounter == 1
          && (!publishingEnabled || (publishingEnabled && !notificationsAvailable))) {
        /* Subscription State Table Row 15 */

        PendingPublish pending = takeRequest();

        if (pending != null) {
          subscriptionDiagnostics.getPublishRequestCount().increment();

          resetLifetimeCounter();
          resetKeepAliveCounter();
          returnKeepAlive(pending);
        } else {
          whenKeepAlive();
        }
      } else if (keepAliveCounter > 1
          && (!publishingEnabled || (publishingEnabled && !notificationsAvailable))) {
        /* Subscription State Table Row 16 */

        keepAliveCounter--;
      } else if (!publishRequestQueued
          && (keepAliveCounter == 1
              || (keepAliveCounter > 1 && publishingEnabled && notificationsAvailable))) {
        /* Subscription State Table Row 17 */

        setState(State.Late);

        publishQueue().addSubscription(Subscription.this);
      }
    }
  }

  public enum State {
    Closed,
    Normal,
    KeepAlive,
    Late,
    Closing
  }

  public interface StateListener {
    void onStateChange(Subscription subscription, State previousState, State currentState);
  }
}
