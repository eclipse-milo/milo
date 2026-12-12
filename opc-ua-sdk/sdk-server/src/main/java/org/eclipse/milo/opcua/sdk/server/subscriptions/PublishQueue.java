/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.subscriptions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds a Session's Publish requests until one of its Subscriptions has something to send, and its
 * Subscriptions until a Publish request arrives for them.
 *
 * <p>The number of waiting requests is bounded. A request that arrives when the queue is full takes
 * the place of the oldest one, which is answered with {@code Bad_TooManyPublishRequests}, as Part 4
 * §5.14.5.1 requires.
 *
 * <p>A queue given its Session's SecureChannel id hands Subscriptions only the requests that
 * arrived on that channel. Part 4 §5.7.3.1 has the Server reject requests sent via the old
 * SecureChannel once ActivateSession moves the Session to a new one, so a request from any other
 * channel is completed with {@code Bad_SecureChannelIdInvalid} instead.
 */
public class PublishQueue {

  private static final Logger LOGGER = LoggerFactory.getLogger(PublishQueue.class);

  private final LinkedList<PendingPublish> pendingQueue = new LinkedList<>();

  private long nextArrivalOrder;

  private final LinkedHashMap<UInteger, WaitingSubscription> waitList = new LinkedHashMap<>();

  private final ArrayDeque<StatusChange> statusChanges = new ArrayDeque<>();

  private final ExecutorService executor;
  private final BooleanSupplier hasSubscriptions;
  private final IntSupplier maxQueuedRequests;
  private final @Nullable LongSupplier secureChannelId;

  /**
   * Create a PublishQueue that does not limit the number of queued Publish requests.
   *
   * @param executor the executor that delivers Publish requests to waiting Subscriptions.
   */
  public PublishQueue(ExecutorService executor) {
    this(executor, () -> Integer.MAX_VALUE);
  }

  /**
   * Create a PublishQueue that queues at most {@code maxQueuedRequests} Publish requests.
   *
   * <p>The limit is read each time a request is queued, so it can follow the Session's current
   * number of Subscriptions. A value less than one is treated as one.
   *
   * @param executor the executor that delivers Publish requests to waiting Subscriptions.
   * @param maxQueuedRequests supplies the maximum number of Publish requests to queue.
   */
  public PublishQueue(ExecutorService executor, IntSupplier maxQueuedRequests) {
    this(executor, maxQueuedRequests, null);
  }

  /**
   * Create a PublishQueue that queues at most {@code maxQueuedRequests} Publish requests and hands
   * Subscriptions only those that arrived on the Session's current SecureChannel.
   *
   * <p>The channel id is read each time a request is queued or handed to a Subscription. After the
   * Session moves to another SecureChannel, call {@link #discardStaleRequests()} to answer the
   * requests still queued from the previous one.
   *
   * @param executor the executor that delivers Publish requests to waiting Subscriptions.
   * @param maxQueuedRequests supplies the maximum number of Publish requests to queue.
   * @param secureChannelId supplies the id of the SecureChannel the Session is on, or {@code null}
   *     to hand out requests from any SecureChannel.
   */
  public PublishQueue(
      ExecutorService executor,
      IntSupplier maxQueuedRequests,
      @Nullable LongSupplier secureChannelId) {

    this(executor, maxQueuedRequests, secureChannelId, () -> true);
  }

  PublishQueue(
      ExecutorService executor,
      IntSupplier maxQueuedRequests,
      @Nullable LongSupplier secureChannelId,
      BooleanSupplier hasSubscriptions) {

    this.executor = executor;
    this.hasSubscriptions = hasSubscriptions;
    this.maxQueuedRequests = maxQueuedRequests;
    this.secureChannelId = secureChannelId;
  }

  /**
   * Use a Publish request for a pending status change or hand it to the Subscription that has
   * waited longest among those with the highest priority. If none is waiting, queue the request
   * unless the Session has no Subscriptions left.
   *
   * <p>If the queue is full, the oldest queued request is removed and completed with {@code
   * Bad_TooManyPublishRequests} to make room. A request that arrived on a SecureChannel the Session
   * has left is completed with {@code Bad_SecureChannelIdInvalid} instead.
   *
   * @param pending the Publish request to deliver or queue.
   */
  public void addRequest(PendingPublish pending) {
    offer(pending, true);
  }

  /**
   * Return an unused request to this queue ahead of every request that arrived after it. If that
   * puts the queue over its limit, the oldest request is rejected, possibly this one.
   *
   * @param pending a request previously taken from this queue.
   */
  void restoreRequest(PendingPublish pending) {
    offer(pending, false);
  }

  private void offer(PendingPublish pending, boolean newRequest) {
    StatusChange change;
    WaitingSubscription waiting;

    synchronized (this) {
      if (newRequest) {
        // Assign the position even when the request goes directly to a waiting Subscription.
        pending.arrivalOrder = nextArrivalOrder++;
      }

      if (isStale(pending)) {
        reject(pending);
        return;
      }

      // A Closing Subscription has left the Session's active set but still owes Bad_Timeout.
      // Check the wait list before deciding that no Subscription can use this request.
      change = statusChanges.poll();
      waiting = change == null ? takeWaitingSubscription() : null;

      if (change == null && waiting == null && hasSubscriptions.getAsBoolean()) {
        enqueue(pending);

        LOGGER.debug(
            "Queued PublishRequest requestHandle={}, size={}",
            pending.request.getRequestHeader().getRequestHandle(),
            pendingQueue.size());
        return;
      }
    }

    // An executor can run the task inline. Never take a Subscription's lock under the queue lock:
    // publishing cycles and transfers enter the queue holding the Subscription's lock.
    if (change != null) {
      change.subscription.publishStatusChangeNotification(pending, change.status);
    } else if (waiting != null) {
      RejectedExecutionFallback.execute(executor, () -> deliver(waiting.subscription, pending));
    } else {
      pending.responseFuture.completeExceptionally(new UaException(StatusCodes.Bad_NoSubscription));
    }
  }

  private @Nullable WaitingSubscription takeWaitingSubscription() {
    List<WaitingSubscription> waitingSubscriptions = List.copyOf(waitList.values());

    if (waitingSubscriptions.isEmpty()) {
      return null;
    } else {
      LOGGER.debug("{} subscriptions waiting", waitingSubscriptions.size());

      WaitingSubscription subscription = null;

      int maxPriority = 0;
      long minWaitingSince = Long.MAX_VALUE;

      for (WaitingSubscription waiting : waitingSubscriptions) {
        final int priority = waiting.getSubscription().getPriority();
        final long waitingSince = waiting.getWaitingSince().getTime();

        LOGGER.debug(
            "subscription id={} priority={} waitingSince={}",
            waiting.getSubscription().getId(),
            priority,
            waitingSince);

        if (priority > maxPriority) {
          maxPriority = priority;
          minWaitingSince = Long.MAX_VALUE;
        }
        if (priority >= maxPriority && waitingSince < minWaitingSince) {
          minWaitingSince = waitingSince;
          subscription = waiting;

          LOGGER.debug(
              "subscription id={} priority={} now next in line",
              waiting.getSubscription().getId(),
              priority);
        }
      }

      if (subscription != null) {
        waitList.remove(subscription.subscription.getId());

        LOGGER.debug(
            "delivering PublishRequest to subscription id={} priority={}",
            subscription.getSubscription().getId(),
            subscription.getSubscription().getPriority());
      }

      return subscription;
    }
  }

  private void enqueue(PendingPublish pending) {
    int maxSize = Math.max(1, maxQueuedRequests.getAsInt());

    // Concurrent publishing cycles can return requests in any order. New arrivals always append.
    if (pendingQueue.isEmpty() || pending.arrivalOrder >= pendingQueue.getLast().arrivalOrder) {
      pendingQueue.addLast(pending);
    } else {
      var iterator = pendingQueue.listIterator();
      while (iterator.hasNext()) {
        if (iterator.next().arrivalOrder > pending.arrivalOrder) {
          iterator.previous();
          break;
        }
      }
      iterator.add(pending);
    }

    while (pendingQueue.size() > maxSize) {
      PendingPublish oldest = pendingQueue.removeFirst();

      LOGGER.debug(
          "Too many queued PublishRequests, returning oldest requestHandle={}, maxSize={}",
          oldest.request.getRequestHeader().getRequestHandle(),
          maxSize);

      oldest.responseFuture.completeExceptionally(
          new UaException(StatusCodes.Bad_TooManyPublishRequests));
    }
  }

  /**
   * Complete each queued request that arrived on a SecureChannel other than the Session's current
   * one with {@code Bad_SecureChannelIdInvalid}, and remove it from the queue.
   *
   * <p>Call this after the Session moves to another SecureChannel. Requests from the new channel
   * stay queued.
   */
  public synchronized void discardStaleRequests() {
    var stale = new ArrayList<PendingPublish>();

    for (Iterator<PendingPublish> iterator = pendingQueue.iterator(); iterator.hasNext(); ) {
      PendingPublish pending = iterator.next();

      if (isStale(pending)) {
        iterator.remove();
        stale.add(pending);
      }
    }

    // Complete them only once the queue is consistent: completion runs the response callbacks.
    stale.forEach(PublishQueue::reject);
  }

  /**
   * Hand {@code pending} to {@code subscription}, which was matched with it while waiting for a
   * request.
   *
   * <p>Check the channel and ownership under the lock that publishing cycles and transfers hold.
   * While delivery waits for it, the Session can change channels or the Subscription can change
   * Sessions. The request and Subscription are already off the queue by then.
   */
  private void deliver(Subscription subscription, PendingPublish pending) {
    synchronized (subscription) {
      if (isStale(pending)) {
        reject(pending);

        // The Subscription still has something to send, so it waits for the next request: a
        // Closing Subscription has no publishing timer that would put it back on the wait list.
        // One deleted or transferred during the wait no longer takes requests from this queue.
        if (subscription.takesRequestsFrom(this)) {
          addSubscription(subscription);
        }
        return;
      } else if (subscription.takesRequestsFrom(this)) {
        subscription.onPublish(pending);
        return;
      }
    }

    // A different Subscription can use this request, or it can carry the transfer status.
    // Release the former Subscription's lock before matching it again.
    restoreRequest(pending);
  }

  /**
   * Check whether {@code pending} arrived on a SecureChannel the Session has since left.
   *
   * @param pending the Publish request to check.
   * @return {@code true} if the request can no longer be answered with a NotificationMessage.
   */
  private boolean isStale(PendingPublish pending) {
    return secureChannelId != null
        && pending.context.getSecureChannel().getChannelId() != secureChannelId.getAsLong();
  }

  private static void reject(PendingPublish pending) {
    LOGGER.debug(
        "Rejecting PublishRequest requestHandle={} from previous secureChannelId={}",
        pending.request.getRequestHeader().getRequestHandle(),
        pending.context.getSecureChannel().getChannelId());

    pending.responseFuture.completeExceptionally(
        new UaException(StatusCodes.Bad_SecureChannelIdInvalid));
  }

  // Taking a request and leaving a status change must be one decision. A Publish arriving
  // between the two could otherwise miss the status and be queued with nothing to answer it.
  void sendStatusChangeNotification(Subscription subscription, StatusCode status) {
    PendingPublish pending;

    synchronized (this) {
      pending = poll();
      if (pending == null) {
        statusChanges.add(new StatusChange(subscription, status));
        return;
      }
    }

    subscription.publishStatusChangeNotification(pending, status);
  }

  private record StatusChange(Subscription subscription, StatusCode status) {}

  /**
   * Add a subscription to the wait list.
   *
   * <p>A subscription should be added to the wait list when either:
   *
   * <p>a) The previous Publish response indicated that there were still more Notifications ready to
   * be transferred and there were no more Publish requests queued to transfer them.
   *
   * <p>b) The publishing timer of a Subscription expired and there were either Notifications to be
   * sent or a keep-alive Message to be sent.
   *
   * @param subscription the subscription to wait-list.
   */
  public void addSubscription(Subscription subscription) {
    PendingPublish pending;

    synchronized (this) {
      pending = waitList.isEmpty() ? poll() : null;
      if (pending == null) {
        waitList.putIfAbsent(subscription.getId(), new WaitingSubscription(subscription));
        return;
      }
    }

    RejectedExecutionFallback.execute(executor, () -> deliver(subscription, pending));
  }

  void removeSubscription(UInteger subscriptionId) {
    List<PendingPublish> remaining;

    synchronized (this) {
      waitList.remove(subscriptionId);

      if (pendingQueue.isEmpty() || hasSubscriptions.getAsBoolean()) {
        return;
      }

      // The last Subscription was deleted or transferred. Any transfer status has already
      // taken its request. Detach the rest before new requests can join the queue.
      remaining = new ArrayList<>(pendingQueue.size());
      PendingPublish pending;
      while ((pending = poll()) != null) {
        remaining.add(pending);
      }
    }

    for (PendingPublish pending : remaining) {
      pending.responseFuture.completeExceptionally(new UaException(StatusCodes.Bad_NoSubscription));
    }
  }

  public synchronized boolean isEmpty() {
    return pendingQueue.isEmpty();
  }

  public synchronized boolean isNotEmpty() {
    return !isEmpty();
  }

  public synchronized boolean isWaitListEmpty() {
    return waitList.isEmpty();
  }

  public synchronized PublishQueue.@Nullable PendingPublish poll() {
    long nowNanos = System.nanoTime();

    while (true) {
      PendingPublish pending = pendingQueue.poll();

      if (pending == null) {
        return null;
      } else if (isStale(pending)) {
        reject(pending);
      } else {
        RequestHeader requestHeader = pending.request.getRequestHeader();

        long millisSinceReceived =
            TimeUnit.MILLISECONDS.convert(
                nowNanos - pending.context.receivedAtNanos(), TimeUnit.NANOSECONDS);

        long timeoutHint = requestHeader.getTimeoutHint().longValue();

        if (timeoutHint == 0 || millisSinceReceived < timeoutHint) {
          return pending;
        } else {
          LOGGER.debug(
              "Discarding expired PublishRequest "
                  + "requestHandle={} timestamp={} timeoutHint={} millisSinceReceived={}",
              requestHeader.getRequestHandle(),
              requestHeader.getTimestamp().getJavaDate(),
              timeoutHint,
              millisSinceReceived);

          pending.responseFuture.completeExceptionally(new UaException(StatusCodes.Bad_Timeout));
        }
      }
    }
  }

  /**
   * Get the number of queued Publish ServiceRequests.
   *
   * @return the number of queued Publish ServiceRequests.
   */
  public synchronized int size() {
    return pendingQueue.size();
  }

  public static class PendingPublish {

    private long arrivalOrder;

    public final CompletableFuture<PublishResponse> responseFuture = new CompletableFuture<>();

    public final ServiceRequestContext context;
    public final PublishRequest request;
    public final StatusCode[] acknowledgeResults;

    public PendingPublish(
        ServiceRequestContext context, PublishRequest request, StatusCode[] acknowledgeResults) {

      this.context = context;
      this.request = request;
      this.acknowledgeResults = acknowledgeResults;
    }
  }

  public static class WaitingSubscription {

    private final Date waitingSince = new Date();

    private final Subscription subscription;

    public WaitingSubscription(Subscription subscription) {
      this.subscription = subscription;
    }

    public Subscription getSubscription() {
      return subscription;
    }

    public Date getWaitingSince() {
      return waitingSince;
    }
  }
}
