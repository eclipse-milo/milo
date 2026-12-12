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

import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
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
 *
 * <p>A Subscription is handed a request only while it still takes requests from this queue. One
 * deleted, or transferred to another Session, after it was matched with a request does not get it;
 * the request is put back, ahead of the requests that arrived after it.
 *
 * <p>The queue's lock is its monitor. A Subscription's lock is taken before its queue's, never
 * after: publishing cycles and TransferSubscriptions hold the Subscription's lock while they use
 * the queue. So the queue hands requests to Subscriptions, and answers requests, only after it
 * releases its lock. A hand-over takes the Subscription's lock, on the calling thread if the
 * executor runs tasks there, and an answer runs the request's callbacks, which can send the next
 * Publish request.
 */
public class PublishQueue {

  private static final Logger LOGGER = LoggerFactory.getLogger(PublishQueue.class);

  private final LinkedList<PendingPublish> pendingQueue = new LinkedList<>();

  private final LinkedHashMap<UInteger, WaitingSubscription> waitList = new LinkedHashMap<>();

  /** The arrival number of the next request added; queued requests are kept in arrival order. */
  private long nextArrival = 0L;

  private final ExecutorService executor;
  private final IntSupplier maxQueuedRequests;
  private final @Nullable LongSupplier secureChannelId;
  private final Consumer<PendingPublish> returnRequest;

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

    this(executor, maxQueuedRequests, secureChannelId, null);
  }

  /**
   * Create a PublishQueue that also gives {@code returnRequest} each request it matched with a
   * Subscription that was deleted, or transferred to another Session, before it could take the
   * request.
   *
   * @param executor the executor that delivers Publish requests to waiting Subscriptions.
   * @param maxQueuedRequests supplies the maximum number of Publish requests to queue.
   * @param secureChannelId supplies the id of the SecureChannel the Session is on, or {@code null}
   *     to hand out requests from any SecureChannel.
   * @param returnRequest takes back each such request, or {@code null} to {@link #restoreRequest
   *     restore} it to this queue.
   */
  PublishQueue(
      ExecutorService executor,
      IntSupplier maxQueuedRequests,
      @Nullable LongSupplier secureChannelId,
      @Nullable Consumer<PendingPublish> returnRequest) {

    this.executor = executor;
    this.maxQueuedRequests = maxQueuedRequests;
    this.secureChannelId = secureChannelId;
    this.returnRequest = returnRequest != null ? returnRequest : this::restoreRequest;
  }

  /**
   * Hand a Publish request to the Subscription that has waited longest among those with the highest
   * priority, or queue it if no Subscription is waiting.
   *
   * <p>If the queue is full, the oldest queued request is removed and completed with {@code
   * Bad_TooManyPublishRequests} to make room. A request that arrived on a SecureChannel the Session
   * has left is completed with {@code Bad_SecureChannelIdInvalid} instead.
   *
   * @param pending the Publish request to deliver or queue.
   */
  public void addRequest(PendingPublish pending) {
    var deferred = new Deferred();

    synchronized (this) {
      addRequestLocked(pending, deferred);
    }

    deferred.run();
  }

  /**
   * Add a Publish request as {@link #addRequest} does, with this queue's lock held.
   *
   * @param pending the Publish request to deliver or queue.
   * @param deferred takes the hand-over and answers to carry out once the lock is released.
   */
  void addRequestLocked(PendingPublish pending, Deferred deferred) {
    pending.arrival = nextArrival++;

    handOverOrQueue(pending, deferred);
  }

  /**
   * Put back a request taken from this queue, ahead of every request that arrived after it; if the
   * queue is then over its limit, reject the oldest.
   *
   * <p>Like a new request, it goes to a waiting Subscription if there is one, and it is completed
   * with {@code Bad_SecureChannelIdInvalid} if it arrived on a SecureChannel the Session has left.
   *
   * @param pending a Publish request this queue handed out that was not answered.
   */
  void restoreRequest(PendingPublish pending) {
    var deferred = new Deferred();

    synchronized (this) {
      restoreRequestLocked(pending, deferred);
    }

    deferred.run();
  }

  /**
   * Put back a request as {@link #restoreRequest} does, with this queue's lock held.
   *
   * @param pending a Publish request this queue handed out that was not answered.
   * @param deferred takes the hand-over and answers to carry out once the lock is released.
   */
  void restoreRequestLocked(PendingPublish pending, Deferred deferred) {
    handOverOrQueue(pending, deferred);
  }

  private void handOverOrQueue(PendingPublish pending, Deferred deferred) {
    if (isStale(pending)) {
      deferred.add(() -> reject(pending));
      return;
    }

    List<WaitingSubscription> waitingSubscriptions = List.copyOf(waitList.values());

    if (waitingSubscriptions.isEmpty()) {
      enqueue(pending, deferred);

      LOGGER.debug(
          "Queued PublishRequest requestHandle={}, size={}",
          pending.request.getRequestHeader().getRequestHandle(),
          pendingQueue.size());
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

        handOver(subscription.subscription, pending, deferred);
      } else {
        enqueue(pending, deferred);
      }
    }
  }

  /** Hand {@code pending} to {@code subscription} on the executor once the lock is released. */
  private void handOver(Subscription subscription, PendingPublish pending, Deferred deferred) {
    deferred.add(
        () -> RejectedExecutionFallback.execute(executor, () -> deliver(subscription, pending)));
  }

  /**
   * Add {@code pending} to the queue in arrival order, then answer the oldest queued requests with
   * {@code Bad_TooManyPublishRequests} until the queue is within its limit.
   */
  private void enqueue(PendingPublish pending, Deferred deferred) {
    ListIterator<PendingPublish> iterator = pendingQueue.listIterator(pendingQueue.size());

    while (iterator.hasPrevious()) {
      if (iterator.previous().arrival < pending.arrival) {
        iterator.next();
        break;
      }
    }

    iterator.add(pending);

    int maxSize = Math.max(1, maxQueuedRequests.getAsInt());

    while (pendingQueue.size() > maxSize) {
      PendingPublish oldest = pendingQueue.removeFirst();

      LOGGER.debug(
          "Too many queued PublishRequests, returning oldest requestHandle={}, maxSize={}",
          oldest.request.getRequestHeader().getRequestHandle(),
          maxSize);

      deferred.fail(oldest, StatusCodes.Bad_TooManyPublishRequests);
    }
  }

  /**
   * Complete each queued request that arrived on a SecureChannel other than the Session's current
   * one with {@code Bad_SecureChannelIdInvalid}, and remove it from the queue.
   *
   * <p>Call this after the Session moves to another SecureChannel. Requests from the new channel
   * stay queued.
   */
  public void discardStaleRequests() {
    var deferred = new Deferred();

    synchronized (this) {
      for (Iterator<PendingPublish> iterator = pendingQueue.iterator(); iterator.hasNext(); ) {
        PendingPublish pending = iterator.next();

        if (isStale(pending)) {
          iterator.remove();
          deferred.add(() -> reject(pending));
        }
      }
    }

    deferred.run();
  }

  /**
   * Hand {@code pending} to {@code subscription}, which was matched with it while waiting for a
   * request.
   *
   * <p>The channel check runs under the Subscription's lock, the one its publishing cycles hold.
   * The hand-over can wait there for a running cycle, and the Session can move to another
   * SecureChannel during that wait. By then the request is out of the queue, so {@link
   * #discardStaleRequests()} can't answer it.
   *
   * <p>The Subscription can also be deleted, or transferred to another Session, between the match
   * and the hand-over. It no longer takes requests from this queue then, so the request goes back
   * to the queue's owner instead.
   */
  private void deliver(Subscription subscription, PendingPublish pending) {
    boolean returned = false;

    synchronized (subscription) {
      if (isStale(pending)) {
        reject(pending);

        // The Subscription still has something to send, so it waits for the next request: a
        // Closing Subscription has no publishing timer that would put it back on the wait list.
        // One deleted or transferred during the wait no longer takes requests from this queue.
        if (subscription.takesRequestsFrom(this)) {
          addSubscription(subscription);
        }
      } else if (subscription.takesRequestsFrom(this)) {
        subscription.onPublish(pending);
      } else {
        // A deleted Subscription can't answer the request, and a transferred one would answer a
        // Session it no longer belongs to. Neither waits on this queue again.
        returned = true;
      }
    }

    if (returned) {
      // Outside the Subscription's lock: the request can be handed to another Subscription.
      returnRequest.accept(pending);
    }
  }

  /**
   * Check whether {@code pending} arrived on a SecureChannel the Session has since left.
   *
   * <p>ActivateSession moves the Session before it calls {@link #discardStaleRequests()}, which
   * takes this queue's lock. Checked under the same lock, a request found current and then queued
   * is queued in time for the discard.
   *
   * @param pending the Publish request to check.
   * @return {@code true} if the request can no longer be answered with a NotificationMessage.
   */
  boolean isStale(PendingPublish pending) {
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
    var deferred = new Deferred();

    synchronized (this) {
      PendingPublish pending = waitList.isEmpty() ? pollLocked(deferred) : null;

      if (pending != null) {
        handOver(subscription, pending, deferred);
      } else {
        waitList.putIfAbsent(subscription.getId(), new WaitingSubscription(subscription));
      }
    }

    deferred.run();
  }

  /**
   * Remove a subscription from the wait list, if it is waiting.
   *
   * <p>Call this when the Subscription stops taking requests from this queue, such as when
   * TransferSubscriptions moves it to another Session.
   *
   * @param subscription the subscription to remove from the wait list.
   */
  synchronized void removeSubscription(Subscription subscription) {
    waitList.remove(subscription.getId());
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

  /**
   * Take the oldest queued Publish request that can still be answered.
   *
   * <p>Older requests that arrived on a SecureChannel the Session has left, or whose timeoutHint
   * has passed, are removed on the way and answered with {@code Bad_SecureChannelIdInvalid} or
   * {@code Bad_Timeout}.
   *
   * @return the request, or {@code null} if none is queued.
   */
  public PublishQueue.@Nullable PendingPublish poll() {
    var deferred = new Deferred();
    PendingPublish pending;

    synchronized (this) {
      pending = pollLocked(deferred);
    }

    deferred.run();

    return pending;
  }

  /**
   * Take the oldest queued Publish request as {@link #poll} does, with this queue's lock held.
   *
   * @param deferred takes the answers to the requests removed on the way, to send once the lock is
   *     released.
   * @return the request, or {@code null} if none is queued.
   */
  @Nullable PendingPublish pollLocked(Deferred deferred) {
    long nowNanos = System.nanoTime();

    while (true) {
      PendingPublish pending = pendingQueue.poll();

      if (pending == null) {
        return null;
      } else if (isStale(pending)) {
        deferred.add(() -> reject(pending));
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

          deferred.fail(pending, StatusCodes.Bad_Timeout);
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

  /**
   * The hand-overs and answers a PublishQueue decides on under its lock, to carry out once the lock
   * is released.
   */
  static final class Deferred {

    private final List<Runnable> tasks = new ArrayList<>();

    /**
     * Add {@code task} to run once the lock is released.
     *
     * @param task the task to run.
     */
    void add(Runnable task) {
      tasks.add(task);
    }

    /**
     * Answer {@code pending} with {@code statusCode} once the lock is released.
     *
     * @param pending the Publish request to answer.
     * @param statusCode the status to answer it with.
     */
    void fail(PendingPublish pending, long statusCode) {
      tasks.add(() -> pending.responseFuture.completeExceptionally(new UaException(statusCode)));
    }

    /**
     * Run the tasks in the order they were added. Call this without holding the queue's lock.
     *
     * <p>A task that throws doesn't stop the ones after it, each of which answers or hands over a
     * request nothing else holds. The first exception is rethrown once all have run.
     */
    void run() {
      RuntimeException failure = null;

      for (Runnable task : tasks) {
        try {
          task.run();
        } catch (RuntimeException e) {
          if (failure == null) {
            failure = e;
          } else {
            failure.addSuppressed(e);
          }
        }
      }

      if (failure != null) {
        throw failure;
      }
    }
  }

  public static class PendingPublish {

    public final CompletableFuture<PublishResponse> responseFuture = new CompletableFuture<>();

    public final ServiceRequestContext context;
    public final PublishRequest request;
    public final StatusCode[] acknowledgeResults;

    /** The order in which the request was added to its {@link PublishQueue}. */
    private long arrival;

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
