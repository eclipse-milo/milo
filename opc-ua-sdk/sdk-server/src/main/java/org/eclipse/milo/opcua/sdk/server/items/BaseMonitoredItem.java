/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.items;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.google.common.primitives.Ints;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.util.RingBuffer;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;

public abstract class BaseMonitoredItem<T> implements MonitoredItem {

  private static final int MAX_QUEUE_SIZE = 0xFFFF;

  protected volatile Map<UInteger, BaseMonitoredItem<?>> triggeredItems;
  protected volatile boolean triggered = false;

  protected volatile RingBuffer<T> queue;
  // Seqlock counter guarding queue replacement in modify(): odd while resizing, even when idle.
  // Writes happen under synchronized (this).
  private volatile int queueResizeSeq = 0;

  protected volatile long clientHandle;
  private volatile UInteger cachedClientHandle;
  protected volatile int queueSize;
  protected volatile double samplingInterval;
  protected volatile boolean discardOldest;

  protected final OpcUaServer server;
  protected volatile Session session;
  protected final UInteger id;
  protected final UInteger subscriptionId;
  protected final ReadValueId readValueId;
  protected volatile MonitoringMode monitoringMode;
  protected volatile TimestampsToReturn timestamps;

  protected BaseMonitoredItem(
      OpcUaServer server,
      Session session,
      UInteger id,
      UInteger subscriptionId,
      ReadValueId readValueId,
      MonitoringMode monitoringMode,
      TimestampsToReturn timestamps,
      UInteger clientHandle,
      double samplingInterval,
      UInteger queueSize,
      boolean discardOldest) {

    this.server = server;
    this.session = session;
    this.id = id;
    this.subscriptionId = subscriptionId;
    this.readValueId = readValueId;
    this.monitoringMode = monitoringMode;
    this.timestamps = timestamps;
    this.clientHandle = clientHandle.longValue();
    this.cachedClientHandle = clientHandle;
    this.samplingInterval = samplingInterval;
    this.discardOldest = discardOldest;

    setQueueSize(queueSize);

    queue = new RingBuffer<>(this.queueSize);
  }

  protected void setQueueSize(UInteger queueSize) {
    int qs = Ints.saturatedCast(queueSize.longValue());
    qs = Math.min(qs, MAX_QUEUE_SIZE);
    qs = Math.max(qs, 1);
    this.queueSize = qs;
  }

  /**
   * Add up to {@code max} of this item's queued notifications to the end of {@code notifications}.
   *
   * <p>The Subscription that publishes the list tells what an item contributed by what the list
   * gained during the call, and nothing looks again at what the list held before it. An override
   * may therefore only add to the end of the list. The entries already there are other items', or
   * an earlier call's, and must stay as they were, in number, order, and content.
   *
   * @param notifications the list to add the notifications to.
   * @param max the largest number of queued values to take.
   * @return {@code true} if this item has nothing more to gather in this publishing cycle.
   */
  public synchronized boolean getNotifications(List<UaStructuredType> notifications, int max) {
    int queueSize = queue.size();
    int count = Math.min(queueSize, max);

    for (int i = 0; i < count; i++) {
      T value = queue.remove();
      UaStructuredType notification = wrapQueueValue(value);

      notifications.add(notification);
      onGathered(value, notification, notifications);
    }

    boolean queueIsEmpty = queue.isEmpty();

    if (queueIsEmpty && triggered) {
      triggered = false;
    }

    return queueIsEmpty;
  }

  /**
   * Called under this item's lock each time {@link #getNotifications} has taken a value from the
   * queue and added the notification it became to {@code notifications}.
   *
   * <p>An item that must know what it has gathered overrides this. It is told of each value as the
   * value leaves the queue, so it neither has to read the queue to find out, which would cost a
   * pass over the queue for every gather, nor depends on how a subclass wraps a value.
   *
   * @param value the value taken from the queue.
   * @param notification the notification {@link #wrapQueueValue} made of it.
   * @param notifications the list the notification was added to.
   */
  void onGathered(T value, UaStructuredType notification, List<UaStructuredType> notifications) {}

  public boolean hasNotifications() {
    int seq = queueResizeSeq;
    if ((seq & 1) == 0) {
      boolean ready = !queue.isEmpty() && monitoringMode == MonitoringMode.Reporting;
      if (queueResizeSeq == seq) {
        return ready;
      }
    }
    synchronized (this) {
      return !queue.isEmpty() && monitoringMode == MonitoringMode.Reporting;
    }
  }

  public synchronized void modify(
      TimestampsToReturn timestamps,
      UInteger clientHandle,
      double samplingInterval,
      MonitoringFilter filter,
      UInteger queueSize,
      boolean discardOldest)
      throws UaException {

    installFilter(filter);

    this.timestamps = timestamps;
    this.clientHandle = clientHandle.longValue();
    this.cachedClientHandle = clientHandle;
    this.samplingInterval = samplingInterval;
    this.discardOldest = discardOldest;

    // Compare revised sizes; a requested size outside the bounds never equals the revised size.
    int previousQueueSize = this.queueSize;
    setQueueSize(queueSize);

    if (this.queueSize != previousQueueSize) {
      queueResizeSeq = queueResizeSeq + 1;
      try {
        RingBuffer<T> oldQueue = queue;
        queue = new RingBuffer<>(this.queueSize);

        while (!oldQueue.isEmpty()) {
          enqueue(oldQueue.remove());
        }
      } finally {
        queueResizeSeq = queueResizeSeq + 1;
      }
    }
  }

  protected abstract void enqueue(T value);

  public synchronized void setMonitoringMode(MonitoringMode monitoringMode) {
    this.monitoringMode = monitoringMode;

    if (monitoringMode == MonitoringMode.Disabled) {
      queue.clear();
    }
  }

  public void setSession(Session session) {
    this.session = session;
  }

  @Override
  public Session getSession() {
    return session;
  }

  @Override
  public UInteger getId() {
    return id;
  }

  @Override
  public UInteger getSubscriptionId() {
    return subscriptionId;
  }

  @Override
  public ReadValueId getReadValueId() {
    return readValueId;
  }

  @Override
  public TimestampsToReturn getTimestampsToReturn() {
    return timestamps;
  }

  public long getClientHandle() {
    return clientHandle;
  }

  /**
   * Return the {@link UInteger} client handle, reusing the cached instance when {@link
   * #getClientHandle()} matches it.
   */
  protected UInteger getClientHandleUInt() {
    long handle = getClientHandle();
    UInteger cached = cachedClientHandle;
    if (cached != null && cached.longValue() == handle) {
      return cached;
    }
    return uint(handle);
  }

  public int getQueueSize() {
    return queueSize;
  }

  public double getSamplingInterval() {
    return samplingInterval;
  }

  public boolean isDiscardOldest() {
    return discardOldest;
  }

  public MonitoringMode getMonitoringMode() {
    return monitoringMode;
  }

  public synchronized Map<UInteger, BaseMonitoredItem<?>> getTriggeredItems() {
    // SetTriggering changes the links under the Subscription's lock, while a value that arrives
    // reads them under this item's.
    if (triggeredItems == null) triggeredItems = new ConcurrentHashMap<>();

    return triggeredItems;
  }

  public boolean isTriggered() {
    return triggered;
  }

  public abstract ExtensionObject getFilterResult();

  public abstract void installFilter(MonitoringFilter filter) throws UaException;

  protected abstract UaStructuredType wrapQueueValue(T value);
}
