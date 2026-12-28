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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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
import org.eclipse.milo.opcua.sdk.server.access.AccessControlManager;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.diagnostics.SubscriptionDiagnostics;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem.OriginCollector;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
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
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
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

  // Creations in progress follow the Subscription through a transfer. Guarded by its lock.
  private @Nullable Set<MonitoredItem> creatingItems;

  private final Map<UInteger, BaseMonitoredItem<?>> itemsById = new ConcurrentHashMap<>();

  /**
   * The items that trigger each linked item, by the linked item's id. It finds the links to an item
   * that is deleted without a search through every other item. Guarded by this Subscription's lock.
   */
  private final Map<UInteger, Set<BaseMonitoredItem<?>>> triggeringItemsByLinkedId =
      new HashMap<>();

  private final AtomicReference<State> state = new AtomicReference<>(State.Normal);
  private final AtomicReference<StateListener> stateListener = new AtomicReference<>();

  private final AtomicLong sequenceNumber = new AtomicLong(1L);

  /**
   * The NotificationMessages kept for Republish, by sequence number. A message is available while
   * its {@linkplain RetainedMessage#authorization() authorization} is the {@linkplain
   * #currentAuthorization() current} one, and held back otherwise. Written under this
   * Subscription's lock.
   */
  private final ConcurrentSkipListMap<UInteger, RetainedMessage> availableMessages =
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

  /**
   * Counts this Subscription's moves to another Session, so that an authorization from before a
   * move never matches one from after it, even when the Subscription moves back to a Session it was
   * on. Guarded by this Subscription's lock.
   */
  private long moves = 0L;

  /**
   * What to add to the {@linkplain Session#getUserEpoch() user epoch} of this Subscription's
   * Session to get its {@linkplain #userGeneration(long) user generation}. A move sets it so that
   * the generation carries on from the Session this Subscription left. Guarded by this
   * Subscription's lock.
   */
  private long userGenerationOffset = 0L;

  /**
   * The comparison of users that the {@link #setSubscriptionManager(SubscriptionManager, long,
   * long)} call in progress was given, until the move it was made for has used it, or {@code null}.
   * Guarded by this Subscription's lock.
   */
  private @Nullable UserComparison userComparison;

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

  /** Called under the same lock that adds the items, before any deletion can see them. */
  synchronized void beginItemCreation(List<BaseMonitoredItem<?>> items) {
    if (!items.isEmpty()) {
      if (creatingItems == null) {
        creatingItems = Collections.newSetFromMap(new IdentityHashMap<>());
      }
      creatingItems.addAll(items);
    }
  }

  /** The manager must release the quota if an override closes us before adding the batch. */
  static final class ClosedDuringAdd extends IllegalStateException {}

  /**
   * Return the items whose deletion the AddressSpace can hear about now. Called once after the
   * creation callback and once on deletion, in either order. The first removes the item from the
   * set. The second reports the deletion, so a listener that deletes during creation need not wait
   * for its own callback to return.
   */
  synchronized <T extends MonitoredItem> List<T> deletionsToReport(List<T> items) {
    if (creatingItems == null) {
      return items;
    }

    var ready = new ArrayList<T>();
    for (T item : items) {
      if (!creatingItems.remove(item)) {
        ready.add(item);
      }
    }

    if (creatingItems.isEmpty()) {
      creatingItems = null;
    }
    return ready;
  }

  public synchronized void addMonitoredItems(List<BaseMonitoredItem<?>> createdItems) {
    // Check at insertion. A deletion that runs after this point owns the quota even when
    // its callbacks and the release are deferred until the publishing cycle ends.
    if (isClosed()
        && creatingItems != null
        && !createdItems.isEmpty()
        && creatingItems.containsAll(createdItems)) {
      throw new ClosedDuringAdd();
    }

    for (BaseMonitoredItem<?> item : createdItems) {
      itemsById.put(item.getId(), item);
    }

    resetLifetimeCounter();

    LOGGER.debug("[id={}] created {} MonitoredItems.", subscriptionId, createdItems.size());
  }

  public synchronized void removeMonitoredItems(List<BaseMonitoredItem<?>> deletedItems) {
    for (BaseMonitoredItem<?> item : deletedItems) {
      itemsById.remove(item.getId());
      removeTriggeringLinks(item);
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

  /** Have {@code triggeringItem} trigger {@code linkedItem} until either of them is deleted. */
  synchronized void addTriggeringLink(
      BaseMonitoredItem<?> triggeringItem, BaseMonitoredItem<?> linkedItem) {

    triggeringItem.getTriggeredItems().put(linkedItem.getId(), linkedItem);

    triggeringItemsByLinkedId
        .computeIfAbsent(
            linkedItem.getId(), id -> Collections.newSetFromMap(new IdentityHashMap<>()))
        .add(triggeringItem);
  }

  /**
   * Remove the link that {@link #addTriggeringLink} made.
   *
   * @return {@code false} if {@code triggeringItem} did not trigger {@code linkedItem}.
   */
  synchronized boolean removeTriggeringLink(
      BaseMonitoredItem<?> triggeringItem, BaseMonitoredItem<?> linkedItem) {

    forgetTriggeringItem(triggeringItem, linkedItem.getId());

    return triggeringItem.getTriggeredItems().remove(linkedItem.getId()) != null;
  }

  /**
   * Remove every link to and from {@code deletedItem}. A value that was already on its way when the
   * item was deleted must not trigger anything, so its own links are removed under its lock.
   */
  private void removeTriggeringLinks(BaseMonitoredItem<?> deletedItem) {
    if (triggeringItemsByLinkedId.isEmpty()) {
      return;
    }

    Set<BaseMonitoredItem<?>> triggeringItems =
        triggeringItemsByLinkedId.remove(deletedItem.getId());

    if (triggeringItems != null) {
      triggeringItems.forEach(item -> item.getTriggeredItems().remove(deletedItem.getId()));
    }

    synchronized (deletedItem) {
      Map<UInteger, BaseMonitoredItem<?>> linkedItems = deletedItem.getTriggeredItems();
      linkedItems.keySet().forEach(linkedId -> forgetTriggeringItem(deletedItem, linkedId));
      linkedItems.clear();
    }
  }

  private void forgetTriggeringItem(BaseMonitoredItem<?> triggeringItem, UInteger linkedId) {
    triggeringItemsByLinkedId.computeIfPresent(
        linkedId,
        (id, triggeringItems) -> {
          triggeringItems.remove(triggeringItem);
          return triggeringItems.isEmpty() ? null : triggeringItems;
        });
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

  /**
   * Check whether this Subscription is over: it was deleted, or its lifetime ran out.
   *
   * @return {@code true} if this Subscription is closing or closed.
   */
  synchronized boolean isClosed() {
    State current = state.get();
    return current == State.Closed || current == State.Closing;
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
    var origins = new MessageOrigins();

    // Read before the gather, so a change of the Session during it holds the message back.
    Authorization authorization = currentAuthorization();

    while (notifications.size() < maxNotificationsPerPublish && iterator.hasNext()) {
      BaseMonitoredItem<?> item = iterator.peek();

      boolean gatheredAllForItem = gather(item, notifications, origins, maxNotificationsPerPublish);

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
    sendNotifications(pending, notifications, origins, authorization);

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

  /**
   * Gather the notifications of {@code item} and record in {@code origins} what they were read
   * from.
   */
  private boolean gather(
      BaseMonitoredItem<?> item,
      List<UaStructuredType> notifications,
      MessageOrigins origins,
      int maxNotifications) {

    int max = maxNotifications - notifications.size();

    if (item instanceof MonitoredEventItem eventItem) {
      return eventItem.getNotifications(notifications, max, origins.collectorFor(eventItem));
    }

    int gathered = notifications.size();
    boolean gatheredAll = item.getNotifications(notifications, max);

    // An item's report that its Node may not be read counts as read from the Node too. Only the
    // item can tell such a report from a sample, and a message that holds either is kept only
    // for a Session that may read the Node.
    if (notifications.size() > gathered) {
      origins.readValueIds.add(item.getReadValueId());
    }

    return gatheredAll;
  }

  private void sendNotifications(
      PendingPublish pending,
      List<UaStructuredType> notifications,
      MessageOrigins origins,
      Authorization authorization) {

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

    availableMessages.put(
        notificationMessage.getSequenceNumber(),
        new RetainedMessage(notificationMessage, origins, authorization));

    while (availableMessages.size() > MAX_AVAILABLE_MESSAGES) {
      Map.Entry<UInteger, RetainedMessage> entry = availableMessages.pollFirstEntry();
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

  /**
   * Get the sequence numbers of the NotificationMessages available for Republish, in ascending
   * order.
   *
   * <p>A message sent before the Session behind this Subscription last changed is left out until
   * the server has checked it for the Session as it is now, as {@link #republish} describes.
   *
   * @return the sequence numbers of the NotificationMessages available for Republish.
   */
  public synchronized UInteger[] getAvailableSequenceNumbers() {
    Authorization authorization = currentAuthorization();
    var available = new ArrayList<UInteger>();

    availableMessages.forEach((sequenceNumber, retained) -> {
      if (retained.authorization().equals(authorization)) {
        available.add(sequenceNumber);
      }
    });

    return available.toArray(new UInteger[0]);
  }

  public synchronized UInteger getUnacknowledgeMessageCount() {
    return uint(availableMessages.size());
  }

  public synchronized SubscriptionManager getSubscriptionManager() {
    return subscriptionManager;
  }

  /**
   * Move this Subscription to the Session of {@code subscriptionManager}, without saying that the
   * Session has the user of the one this Subscription leaves.
   *
   * <p>The NotificationMessages kept for Republish then count as sent to another user, and the
   * check that follows the move discards them, as {@link #republish} describes. A call with the
   * SubscriptionManager this Subscription already has moves nothing and leaves the kept messages as
   * they are.
   *
   * <p>A TransferSubscriptions, which compares the users of the two Sessions, calls {@link
   * #setSubscriptionManager(SubscriptionManager, long, long)}, and that method moves the
   * Subscription through this one. A subclass that overrides this method finds the Subscription
   * moved, for the user it has on its new Session, as soon as its call to this method returns.
   *
   * @param subscriptionManager the SubscriptionManager of the Session to move to.
   */
  public synchronized void setSubscriptionManager(SubscriptionManager subscriptionManager) {
    SubscriptionManager previous = this.subscriptionManager;

    if (subscriptionManager == previous) {
      return;
    }

    // Read here, as the Subscription moves: a subclass can run code of its own before it calls
    // this.
    long previousUserEpoch = getSession().getUserEpoch();
    long userGeneration = userGeneration(previousUserEpoch);

    UserComparison comparison = this.userComparison;

    if (comparison != null && comparison.isFor(previous, subscriptionManager)) {
      // For this move, and no later one.
      this.userComparison = null;

      // The Session this Subscription leaves has changed its user since the comparison, which
      // was made for the user before the change.
      if (previousUserEpoch != comparison.previousUserEpoch()) {
        userGeneration++;
      }

      // The generation is the new Session's at the epoch it was compared at. A change of its
      // user since then shows as a later generation.
      userGenerationOffset = userGeneration - comparison.userEpoch();
    } else {
      // Past every generation so far, whatever the user epoch of the new Session is.
      userGenerationOffset = userGeneration + 1;
    }

    this.subscriptionManager = subscriptionManager;
    moves++;
  }

  /**
   * Move this Subscription to the Session of {@code subscriptionManager}, which the caller found to
   * have the user of the Session this Subscription leaves.
   *
   * <p>The caller reads the {@linkplain Session#getUserEpoch() user epoch} of each Session, then
   * compares their users, and calls this under this Subscription's lock. The comparison holds for
   * the two Sessions at those epochs. If the Session this Subscription leaves is still at {@code
   * previousUserEpoch}, the NotificationMessages kept for Republish stay recoverable on the new
   * Session for as long as it stays at {@code userEpoch}. If either Session has changed its user
   * since the caller read its epoch, even to another user and back, the kept messages count as sent
   * to another user, and the check that follows the move discards them, as {@link #republish}
   * describes.
   *
   * <p>The move itself is made by {@link #setSubscriptionManager(SubscriptionManager)}, so a
   * subclass that overrides that method to learn of the Subscription's moves is told of this one
   * too. The comparison is used for one move only, from the SubscriptionManager this Subscription
   * has when this is called to {@code subscriptionManager}, and only during this call. An exception
   * discards any unused comparison. If the superclass setter has already moved the Subscription,
   * the move stands.
   *
   * @param subscriptionManager the SubscriptionManager of the Session to move to.
   * @param previousUserEpoch the user epoch of the Session this Subscription leaves, read before
   *     the users were compared.
   * @param userEpoch the user epoch of the Session to move to, read before the users were compared.
   */
  public synchronized void setSubscriptionManager(
      SubscriptionManager subscriptionManager, long previousUserEpoch, long userEpoch) {

    // A subclass can call this again from its setter. Each call has its own comparison, and the
    // one of the call around it is back in place when the inner call is over.
    UserComparison outer = this.userComparison;
    this.userComparison =
        new UserComparison(
            this.subscriptionManager, subscriptionManager, previousUserEpoch, userEpoch);

    try {
      setSubscriptionManager(subscriptionManager);
    } finally {
      this.userComparison = outer;
    }
  }

  /**
   * Get a count of this Subscription's moves to another Session.
   *
   * <p>A TransferSubscriptions reads it under this Subscription's lock, right after it has moved
   * the Subscription, and passes it to {@link SubscriptionManager#recheckRetainedMessages} once it
   * has released the lock. A later transfer changes the count, so the value tells whether the
   * Subscription is still where that transfer put it, even if it has since returned to the same
   * Session. Only a change in the value means anything.
   *
   * @return the current count of moves.
   */
  public synchronized long getMoves() {
    return moves;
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

  /**
   * Get the NotificationMessage kept for Republish under {@code sequenceNumber}.
   *
   * <p>Each kept message was sent to this Subscription's Session as it was at the time. When the
   * Session behind the Subscription changes, through an ActivateSession that changes its user
   * identity or endpoint or a TransferSubscriptions that moves the Subscription, every kept message
   * is held back from that moment: this method does not return it, and it is not among the
   * {@linkplain #getAvailableSequenceNumbers() available sequence numbers}. The server then checks
   * the kept messages for the Session as it is now, discards those sent to another user and those
   * the Session may not receive, and makes the rest available again. A client that changes the user
   * of a Session, or transfers a Subscription while the user of either Session changes, loses the
   * messages it has not acknowledged, even if the new user may read everything in them.
   *
   * @param sequenceNumber the sequence number of the NotificationMessage.
   * @return the NotificationMessage, or {@code null} if it is not available.
   */
  public synchronized @Nullable NotificationMessage republish(UInteger sequenceNumber) {
    resetLifetimeCounter();

    subscriptionDiagnostics.getRepublishRequestCount().increment();
    subscriptionDiagnostics.getRepublishMessageRequestCount().increment();

    RetainedMessage retained = availableMessages.get(sequenceNumber);

    if (retained == null || !retained.authorization().equals(currentAuthorization())) {
      return null;
    }

    subscriptionDiagnostics.getRepublishMessageCount().increment();

    return retained.message();
  }

  /**
   * Check the NotificationMessages kept for Republish again for {@code session}, discard those it
   * may not have, and make the rest available, if this Subscription belongs to {@code session} and
   * has not moved since {@code moves} was read.
   *
   * <p>The server calls this after each change that holds the kept messages back, once the change
   * is committed. A message is discarded if:
   *
   * <ul>
   *   <li>it was sent to another user: this Subscription's {@linkplain #userGeneration(long) user
   *       generation} has changed since. Every change of the {@linkplain Session#getUserEpoch()
   *       user epoch} of the Session it is on changes it, so a switch to another user and back
   *       discards the message too, and so does a move that does not keep the user, as {@link
   *       #setSubscriptionManager(SubscriptionManager, long, long)} describes. The message is
   *       discarded without asking whether the new user may receive it.
   *   <li>the {@link org.eclipse.milo.opcua.sdk.server.access.AccessController} does not answer
   *       that the Session may read every Node the values in the message came from. A Node the
   *       controller does not know counts against the message, since a kept value cannot be read
   *       again.
   *   <li>the Session may not receive one of its Events: it may not access the Node the Event's
   *       item monitors, or the ReceiveEvents decision for the Event's EventType and SourceNode is
   *       a denial.
   *   <li>it holds a notification of unknown origin, which an event item reports for a notification
   *       that a subclass of the item added on its own: nothing says what to check such a
   *       notification against.
   * </ul>
   *
   * <p>A check that fails counts against the message. A message is kept or discarded whole, since
   * it is recovered whole: one value or Event the Session may not receive costs the Session the
   * other notifications in the message. An item's report that its Node may not be read counts as a
   * value of that Node, because only the item can tell the two apart, so a message that holds such
   * a report is discarded for a Session that still may not read the Node. A discarded message
   * counts as discarded in the Subscription's diagnostics.
   *
   * <p>The checks run outside this Subscription's lock, so it keeps publishing meanwhile. If the
   * Session changes again, or this Subscription moves, before the checks finish, this call changes
   * nothing and leaves the messages held back for the recheck that follows that change.
   *
   * @param session the Session this Subscription must belong to, and the one the kept messages must
   *     be receivable by.
   * @param moves the {@linkplain #getMoves() count of moves} this Subscription must be at.
   * @return the sequence numbers of the NotificationMessages available for Republish once the check
   *     has applied, in ascending order; none if it did not apply.
   */
  UInteger[] recheckRetainedMessages(Session session, long moves) {
    Authorization authorization;
    SubscriptionManager manager;
    List<RetainedMessage> snapshot;

    synchronized (this) {
      authorization = currentAuthorization();
      manager = subscriptionManager;

      if (manager.getSession() != session || authorization.moves() != moves) {
        return new UInteger[0];
      }

      // Every message, not only those held back: a message sent since the change can hold a
      // value an item queued before it.
      snapshot = List.copyOf(availableMessages.values());
    }

    Set<UInteger> receivable = receivable(manager, authorization.userGeneration(), snapshot);

    synchronized (this) {
      if (!authorization.equals(currentAuthorization())) {
        return new UInteger[0];
      }

      for (RetainedMessage retained : snapshot) {
        UInteger sequenceNumber = retained.message().getSequenceNumber();

        // Acknowledged or discarded during the checks.
        if (availableMessages.get(sequenceNumber) != retained) {
          continue;
        }

        if (receivable.contains(sequenceNumber)) {
          availableMessages.put(
              sequenceNumber,
              new RetainedMessage(retained.message(), retained.origins(), authorization));
        } else {
          availableMessages.remove(sequenceNumber);

          subscriptionDiagnostics.getDiscardedMessageCount().increment();
          LOGGER.debug(
              "[id={}] Discarded cached NotificationMessage with sequenceNumber={}:"
                  + " not receivable by Session {}",
              subscriptionId,
              sequenceNumber,
              session.getSessionId());
        }
      }

      return getAvailableSequenceNumbers();
    }
  }

  /**
   * Get the sequence numbers of the {@code messages} the Session of {@code manager} may have, as
   * {@link #recheckRetainedMessages} decides, of those sent to the user of {@code userGeneration}.
   * Called outside this Subscription's lock, since it calls into the application.
   */
  private Set<UInteger> receivable(
      SubscriptionManager manager, long userGeneration, List<RetainedMessage> messages) {

    List<RetainedMessage> candidates =
        messages.stream()
            .filter(retained -> retained.authorization().userGeneration() == userGeneration)
            .toList();

    if (candidates.isEmpty()) {
      return Set.of();
    }

    Session session = manager.getSession();
    Set<ReadValueId> deniedReadValueIds = deniedReadValueIds(manager, session, candidates);
    Set<EventOrigin> deniedEventOrigins = deniedEventOrigins(manager, session, candidates);

    var receivable = new HashSet<UInteger>();

    for (RetainedMessage retained : candidates) {
      MessageOrigins origins = retained.origins();

      if (!origins.unknownOrigin
          && origins.readValueIds.stream().noneMatch(deniedReadValueIds::contains)
          && origins.eventOrigins.stream().noneMatch(deniedEventOrigins::contains)) {

        receivable.add(retained.message().getSequenceNumber());
      }
    }

    return receivable;
  }

  private Set<ReadValueId> deniedReadValueIds(
      SubscriptionManager manager, Session session, List<RetainedMessage> messages) {

    List<ReadValueId> readValueIds =
        messages.stream()
            .flatMap(retained -> retained.origins().readValueIds.stream())
            .distinct()
            .toList();

    if (readValueIds.isEmpty()) {
      return Set.of();
    }

    var denied = new HashSet<ReadValueId>();

    try {
      Map<ReadValueId, AccessResult> results =
          manager.getServer().getAccessController().checkReadAccess(session, readValueIds);

      for (ReadValueId readValueId : readValueIds) {
        AccessResult result = results.get(readValueId);

        // Anything but a grant. An item waits for a Node the controller does not know, but a
        // kept value cannot be read again once the Node is there.
        if (result == null || !result.isAllowed()) {
          denied.add(readValueId);
        }
      }
    } catch (Exception e) {
      LOGGER.warn(
          "[id={}] Read access check failed for the NotificationMessages kept for Republish",
          subscriptionId,
          e);

      denied.addAll(readValueIds);
    }

    return denied;
  }

  private Set<EventOrigin> deniedEventOrigins(
      SubscriptionManager manager, Session session, List<RetainedMessage> messages) {

    var denied = new HashSet<EventOrigin>();

    messages.stream()
        .flatMap(retained -> retained.origins().eventOrigins.stream())
        .distinct()
        .forEach(origin -> {
          try {
            AccessControlManager accessControlManager =
                manager.getServer().getAccessControlManager();

            AccessResult notifierResult =
                accessControlManager
                    .getReadAccessCache()
                    .getOrCheck(session, List.of(origin.notifier()))
                    .get(origin.notifier());

            AccessResult eventResult =
                accessControlManager
                    .getReceiveEventsAccessCache()
                    .getOrCheck(session, origin.eventType(), origin.sourceNode());

            // As an event item decides when the Event arrives, only a denial counts: an Event
            // whose EventType or SourceNode names no Node is received.
            if ((notifierResult != null && notifierResult.isDenied()) || eventResult.isDenied()) {
              denied.add(origin);
            }
          } catch (Exception e) {
            LOGGER.warn(
                "[id={}] Event access check failed for the NotificationMessages kept for"
                    + " Republish",
                subscriptionId,
                e);

            denied.add(origin);
          }
        });

    return denied;
  }

  /**
   * What this Subscription publishes for now: the Session it belongs to, as it is now. Read under
   * this Subscription's lock.
   */
  private Authorization currentAuthorization() {
    Session session = getSession();

    // The access epoch first. The Session changes it together with its user, so the user read
    // after it is never older than it.
    long accessEpoch = session.getAccessEpoch();

    return new Authorization(moves, accessEpoch, userGeneration(session.getUserEpoch()));
  }

  /**
   * Get a count of the changes of the user this Subscription publishes for, across the Sessions it
   * has been on: the changes of user of each of those Sessions while this Subscription was on it,
   * and the moves that did not keep the user. What this Subscription built at another value, it
   * built for another user. Called under this Subscription's lock.
   *
   * @param userEpoch the user epoch of the Session this Subscription is on.
   */
  private long userGeneration(long userEpoch) {
    return userGenerationOffset + userEpoch;
  }

  /**
   * What the caller of {@link #setSubscriptionManager(SubscriptionManager, long, long)} found: the
   * user the Session of {@code previous} had at {@code previousUserEpoch} is the user the Session
   * of {@code subscriptionManager} had at {@code userEpoch}. It says nothing of a move between any
   * other two SubscriptionManagers.
   */
  private record UserComparison(
      SubscriptionManager previous,
      SubscriptionManager subscriptionManager,
      long previousUserEpoch,
      long userEpoch) {

    /** Whether this is a comparison of the users of the two SubscriptionManagers of a move. */
    private boolean isFor(SubscriptionManager previous, SubscriptionManager subscriptionManager) {
      return this.previous == previous && this.subscriptionManager == subscriptionManager;
    }
  }

  /**
   * What a kept NotificationMessage was sent or last checked for: the Session that owned the
   * Subscription, as it was then. The message is available while this is the {@linkplain
   * #currentAuthorization() current authorization}.
   *
   * <p>It holds counts only, and neither the Session nor its user identity, so that comparing two
   * of them under this Subscription's lock never calls into the application.
   *
   * @param moves the Subscription's count of moves, which tells one stay on a Session from another.
   * @param accessEpoch the Session's access epoch, which changes with its user identity and
   *     endpoint.
   * @param userGeneration the Subscription's {@linkplain #userGeneration(long) user generation},
   *     which changes with the user.
   */
  private record Authorization(long moves, long accessEpoch, long userGeneration) {}

  /**
   * What an Event was checked for: access to {@code notifier}, which its item monitors, and the
   * ReceiveEvents Permission on its EventType and SourceNode.
   */
  private record EventOrigin(
      ReadValueId notifier, @Nullable NodeId eventType, @Nullable NodeId sourceNode) {}

  /**
   * What the notifications in a NotificationMessage were read from, which is what a Session needs
   * access to in order to receive the message. Filled while the message is gathered, under this
   * Subscription's lock.
   */
  private static final class MessageOrigins {

    /** The Nodes and Attributes of the values in the message. */
    private final List<ReadValueId> readValueIds = new ArrayList<>();

    /** The origins of the Events in the message. */
    private final Set<EventOrigin> eventOrigins = new HashSet<>();

    /** Whether the message holds a notification that nothing can be checked for. */
    private boolean unknownOrigin = false;

    /** Get a collector that adds the origins of the notifications gathered from {@code item}. */
    private OriginCollector collectorFor(MonitoredEventItem item) {
      return new OriginCollector() {
        @Override
        public void addOrigin(@Nullable NodeId eventType, @Nullable NodeId sourceNode) {
          eventOrigins.add(new EventOrigin(item.getReadValueId(), eventType, sourceNode));
        }

        @Override
        public void addUnknownOrigin() {
          unknownOrigin = true;
        }
      };
    }
  }

  /**
   * A NotificationMessage kept for Republish.
   *
   * @param message the message as it was sent.
   * @param origins what the notifications in the message were read from. Not modified once the
   *     message is kept.
   * @param authorization what the message was sent for, or last found receivable by.
   */
  private record RetainedMessage(
      NotificationMessage message, MessageOrigins origins, Authorization authorization) {}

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
