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

import static java.util.Objects.requireNonNull;

import java.util.ArrayDeque;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.TransferPublishScope;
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

  // A request can be on the executor or in a publishing cycle when the Session closes.
  // Track it in arrival order until it is answered, independently of the queue limit.
  private final Set<PendingPublish> outstanding = new LinkedHashSet<>();

  private long nextArrivalOrder;
  private boolean closed;

  private final LinkedHashMap<UInteger, WaitingSubscription> waitList = new LinkedHashMap<>();

  private final ArrayDeque<StatusChange> statusChanges = new ArrayDeque<>();
  private final ArrayDeque<Recipient> recipients = new ArrayDeque<>();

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
    var responses = new Responses();
    synchronized (this) {
      route(pending, responses);
    }
    responses.send();
  }

  /**
   * Return an unused request to this queue ahead of every request that arrived after it. If that
   * puts the queue over its limit, the oldest request is rejected, possibly this one.
   *
   * @param pending a request previously taken from this queue.
   */
  void restoreRequest(PendingPublish pending) {
    addRequest(pending);
  }

  private void route(PendingPublish pending, Responses responses) {
    if (pending.responseFuture.isDone()) {
      return;
    }
    if (pending.owner != null && (pending.owner != this || !outstanding.contains(pending))) {
      // A late return must not re-admit a request whose response has already been claimed.
      return;
    }
    if (closed) {
      responses.fail(pending, StatusCodes.Bad_SessionClosed);
      return;
    }
    if (isStale(pending)) {
      responses.fail(pending, StatusCodes.Bad_SecureChannelIdInvalid);
      return;
    }

    if (pending.owner == null) {
      pending.owner = this;
      pending.arrivalOrder = nextArrivalOrder++;
      outstanding.add(pending);
      pending.responseFuture.whenComplete((r, e) -> forget(pending));
      if (pending.responseFuture.isDone()) {
        return;
      }
    }

    if (responses.reserveQueued()) {
      responses.reserve(pending);
    } else {
      enqueue(pending);
      responses.matchAvailable(pending);
      enforceLimit(responses);
    }
  }

  // Remove a request only when its response or fault is ready. Close claims the entire
  // remaining set under the same lock. Neither winner completes a future while holding it.
  private synchronized boolean claim(PendingPublish pending) {
    return outstanding.remove(pending);
  }

  private synchronized void forget(PendingPublish pending) {
    outstanding.remove(pending);
    if (pending.recipient != null) {
      // Keep only the position of a cancelled reservation until its action runs.
      pending.recipient.pending = null;
      pending.recipient = null;
    }
    pending.matched = null;
    if (pending.queued) {
      // The caller can cancel or otherwise complete the future while it is still queued.
      pendingQueue.remove(pending);
      pending.queued = false;
    }
  }

  Runnable close() {
    List<PendingPublish> requests;
    synchronized (this) {
      closed = true;
      requests = List.copyOf(outstanding);
      // A callback from the first fault can resume a publishing cycle holding a later request.
      // Claim every response before running the first callback.
      outstanding.clear();
      pendingQueue.clear();
      statusChanges.clear();
      recipients.clear();
      waitList.clear();
    }

    return () -> {
      for (PendingPublish pending : requests) {
        pending.responseFuture.completeExceptionally(
            new UaException(StatusCodes.Bad_SessionClosed));
      }
    };
  }

  private @Nullable WaitingSubscription nextWaiter() {
    // The LinkedHashMap preserves arrival order among equal priorities.
    WaitingSubscription next = null;
    for (WaitingSubscription waiting : waitList.values()) {
      if (!waiting.isWaiting()) {
        continue;
      }

      if (next == null || waiting.subscription.getPriority() > next.subscription.getPriority()) {
        next = waiting;
      }
    }
    return next;
  }

  private void enqueue(PendingPublish pending) {
    pending.queued = true;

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
  }

  private void enforceLimit(Responses responses) {
    int maxSize = Math.max(1, maxQueuedRequests.getAsInt());
    if (pendingQueue.size() <= maxSize) {
      return;
    }

    // A caller's cancellation callback can submit a replacement before forget() runs.
    pendingQueue.removeIf(
        pending -> {
          if (pending.responseFuture.isDone()) {
            pending.queued = false;
            return true;
          }
          return false;
        });

    while (pendingQueue.size() > maxSize) {
      PendingPublish oldest = pendingQueue.removeFirst();

      LOGGER.debug(
          "Too many queued PublishRequests, returning oldest requestHandle={}, maxSize={}",
          oldest.request.getRequestHeader().getRequestHandle(),
          maxSize);

      oldest.queued = false;
      responses.fail(oldest, StatusCodes.Bad_TooManyPublishRequests);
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
    var responses = new Responses();
    synchronized (this) {
      for (Iterator<PendingPublish> iterator = pendingQueue.iterator(); iterator.hasNext(); ) {
        PendingPublish pending = iterator.next();
        if (isStale(pending)) {
          iterator.remove();
          pending.queued = false;
          responses.fail(pending, StatusCodes.Bad_SecureChannelIdInvalid);
        }
      }
    }
    responses.send();
  }

  /**
   * Hand {@code pending} to {@code subscription}, which was matched with it while waiting for a
   * request.
   *
   * <p>Check the channel and ownership under the lock that publishing cycles and transfers hold.
   * While delivery waits for it, the Session can change channels or the Subscription can change
   * Sessions. The Subscription keeps its place until delivery in case the request is cancelled.
   */
  private void deliver(Subscription subscription, PendingPublish pending) {
    Subscription.withPublishingLock(subscription, () -> deliverLocked(subscription, pending));
  }

  // Called under the publishing lock. A tick can register the same Subscription again
  // while a delivery is pending. A real delivery consumes that turn too. A cancelled one
  // can only restore its own turn, and only if the Subscription still needs a request.
  private synchronized boolean beginDelivery(Subscription subscription, PendingPublish pending) {
    WaitingSubscription waiting = waitList.get(subscription.getId());
    boolean matched =
        pending.matched == subscription
            && outstanding.contains(pending)
            && !pending.responseFuture.isDone();

    boolean stale = matched && isStale(pending);
    if (matched) {
      pending.matched = null;
    }
    if (stale) {
      Subscription.afterPublishing(
          subscription,
          () -> pending.fail(new UaException(StatusCodes.Bad_SecureChannelIdInvalid)));
    }

    if (matched && !stale) {
      waitList.remove(subscription.getId());
    } else if (waiting != null && waiting.delivery == pending.responseFuture) {
      // A stale or cancelled handoff can release its own turn, never a newer one.
      if (stale ? subscription.takesRequestsFrom(this) : subscription.needsPublishFrom(this)) {
        waiting.delivery = null;
      } else {
        waitList.remove(subscription.getId());
      }
    } else {
      // Close, transfer, expiry or another delivery already disposed of the match.
      return false;
    }

    // Either restoring a cancelled waiter or satisfying it with an earlier delivery
    // can unblock the next queued request. Recheck priority after the cycle unlocks.
    if (waiting != null && waiting.isWaiting() && !pendingQueue.isEmpty()) {
      Subscription.afterPublishing(subscription, new Responses()::send);
    }

    return matched && !stale;
  }

  private void deliverLocked(Subscription subscription, PendingPublish pending) {
    if (!beginDelivery(subscription, pending)) {
      return;
    }

    if (subscription.takesRequestsFrom(this)) {
      subscription.onPublish(pending);
    } else {
      // A different Subscription can use this request, or it can carry the transfer status.
      subscription.deferReturn(this, pending);
    }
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

  // Taking a request and leaving a status change must be one decision. A Publish arriving
  // between the two could otherwise miss the status and be queued with nothing to answer it.
  void sendStatusChangeNotification(Subscription subscription, StatusCode status) {
    var responses = new Responses();
    Runnable release;
    synchronized (this) {
      if (closed) {
        return;
      }
      release = responses.reserveStatus(subscription, status);
      responses.reserveQueued();
    }
    TransferPublishScope.afterTransfer(
        this, subscription, () -> Subscription.afterPublishing(subscription, release));
  }

  // A transfer or expiry releases its status after unlocking the Subscription.
  // Each encoding takes its own request. Other statuses can start independently.
  private static final class StatusChange {
    final Subscription subscription;
    final StatusCode status;
    boolean released;
    @Nullable PendingPublish encoding;

    StatusChange(Subscription subscription, StatusCode status) {
      this.subscription = subscription;
      this.status = status;
    }

    boolean needsRequest() {
      return encoding == null || encoding.responseFuture.isCompletedExceptionally();
    }
  }

  private @Nullable StatusChange nextStatus() {
    for (StatusChange change : statusChanges) {
      if (change.needsRequest()) {
        return change;
      }
    }
    return null;
  }

  // Ordinary delivery must leave room for a retry until every status has succeeded.
  // A success callback can re-enter before sendStatus() removes its change.
  private boolean hasUnsentStatus() {
    for (StatusChange change : statusChanges) {
      if (change.encoding == null
          || !change.encoding.responseFuture.isDone()
          || change.encoding.responseFuture.isCompletedExceptionally()) {
        return true;
      }
    }
    return false;
  }

  private static final class Recipient {
    @Nullable PendingPublish pending;
    boolean ready;

    Recipient(PendingPublish pending) {
      this.pending = pending;
    }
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
    var responses = new Responses();
    synchronized (this) {
      if (closed) {
        return;
      }
      // A repeated tick must not take over matching the requests which an
      // enclosing response callback has yet to release to its existing waiters.
      boolean first = !pendingQueue.isEmpty() && isWaitListEmpty();
      WaitingSubscription previous = waitList.get(subscription.getId());
      if (previous != null && !previous.isWaiting()) {
        // A later tick can match another request while the first is on the executor.
        waitList.remove(subscription.getId());
      }
      waitList.putIfAbsent(subscription.getId(), new WaitingSubscription(subscription));
      responses.reserveQueued();
      if (first) {
        responses.matchAvailable(null);
      }
    }
    responses.sendAfter(subscription);
  }

  void removeSubscription(UInteger subscriptionId, @Nullable Subscription subscription) {
    var responses = new Responses();
    synchronized (this) {
      waitList.remove(subscriptionId);
      responses.reserveQueued();
      responses.matchAvailable(null);
    }
    if (subscription != null) {
      TransferPublishScope.afterTransfer(
          this, subscription, () -> responses.sendAfter(subscription));
    } else {
      responses.send();
    }
  }

  // Called with both the expiring Subscription and its queue locked. The manager removes the
  // Subscription in the same critical section, before another Publish can see it missing.
  Runnable expireSubscription(Subscription subscription) {
    if (closed) {
      return () -> {};
    }
    var responses = new Responses();
    waitList.remove(subscription.getId());
    Runnable release =
        responses.reserveStatus(subscription, new StatusCode(StatusCodes.Bad_Timeout));

    // Merge every delayed match back into arrival order. Another Subscription can expire
    // before any of the original executor tasks run, and must be able to claim the surplus.
    pendingQueue.clear();
    for (PendingPublish pending : outstanding) {
      if (pending.matched == subscription) {
        pending.matched = null;
        pending.queued = true;
      }
      if (pending.queued) {
        pendingQueue.addLast(pending);
      }
    }

    responses.reserveQueued();
    enforceLimit(responses);
    return release;
  }

  public synchronized boolean isEmpty() {
    return pendingQueue.isEmpty();
  }

  public synchronized boolean isNotEmpty() {
    return !isEmpty();
  }

  // A valid request held for a possible status retry still counts toward the lifetime,
  // even while canPoll() is false. A request reserved for a status has left the queue.
  synchronized boolean hasValidQueuedRequest() {
    for (PendingPublish pending : pendingQueue) {
      if (canAnswer(pending, null)) {
        return true;
      }
    }

    return false;
  }

  public synchronized boolean isWaitListEmpty() {
    for (WaitingSubscription waiting : waitList.values()) {
      if (waiting.isWaiting()) {
        return false;
      }
    }
    return true;
  }

  // A tick can run inside a status callback, before earlier waiters get the
  // surplus. Use the same check in the timer and poll so it can't spin or cut in.
  synchronized boolean canPoll() {
    return !pendingQueue.isEmpty() && isWaitListEmpty() && !hasUnsentStatus();
  }

  public PublishQueue.@Nullable PendingPublish poll() {
    return poll(null);
  }

  @Nullable PendingPublish poll(@Nullable Subscription cycle) {
    var responses = new Responses();
    PendingPublish pending;
    synchronized (this) {
      responses.reserveQueued();
      pending = canPoll() ? pollLocked(responses) : null;
    }
    responses.sendAfter(cycle);
    return pending;
  }

  private @Nullable PendingPublish pollLocked(Responses responses) {
    PendingPublish pending;
    while ((pending = pendingQueue.poll()) != null) {
      pending.queued = false;
      if (canAnswer(pending, responses)) {
        return pending;
      }
    }
    return null;
  }

  // Only collect faults when removing a request. Pass null for a read-only check.
  private boolean canAnswer(PendingPublish pending, @Nullable Responses responses) {
    if (pending.responseFuture.isDone()) {
      return false;
    }
    if (isStale(pending)) {
      if (responses != null) {
        responses.fail(pending, StatusCodes.Bad_SecureChannelIdInvalid);
      }
      return false;
    }

    RequestHeader header = pending.request.getRequestHeader();
    long timeout = header.getTimeoutHint().longValue();
    long elapsed =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pending.context.receivedAtNanos());
    if (timeout > 0 && elapsed >= timeout) {
      if (responses != null) {
        LOGGER.debug(
            "Discarding expired PublishRequest requestHandle={}, timeoutHint={},"
                + " millisSinceReceived={}",
            header.getRequestHandle(),
            timeout,
            elapsed);
        responses.fail(pending, StatusCodes.Bad_Timeout);
      }
      return false;
    }
    return true;
  }

  // Select requests under the queue lock, then encode, dispatch and complete unlocked.
  private final class Responses {
    private final ArrayDeque<Runnable> actions = new ArrayDeque<>(1);

    void fail(PendingPublish pending, long code) {
      actions.add(() -> pending.fail(new UaException(code)));
    }

    Runnable reserveStatus(Subscription subscription, StatusCode status) {
      var change = new StatusChange(subscription, status);
      statusChanges.add(change);
      return () -> {
        synchronized (PublishQueue.this) {
          change.released = true;
        }
        send();
      };
    }

    // Reserve in arrival order. A callback may submit a replacement before forget()
    // runs, so check the futures themselves. Return true if another request is needed.
    boolean reserveQueued() {
      if (statusChanges.isEmpty()) {
        return false;
      }
      int needed = 0;
      for (StatusChange change : statusChanges) {
        if (change.needsRequest()) {
          needed++;
        }
      }
      for (Recipient recipient : recipients) {
        if (recipient.pending != null && !recipient.pending.responseFuture.isDone()) {
          needed--;
        }
      }
      while (needed > 0) {
        PendingPublish pending = pollLocked(this);
        if (pending == null) {
          return true;
        }
        reserve(pending);
        needed--;
      }
      return false;
    }

    void reserve(PendingPublish pending) {
      var recipient = new Recipient(pending);
      pending.recipient = recipient;
      recipients.addLast(recipient);
      // A fault for an earlier request can re-enter the queue before this action.
      actions.add(
          () -> {
            synchronized (PublishQueue.this) {
              recipient.ready = true;
            }
          });
    }

    // Keep surplus in the bounded queue while a status can still need a retry.
    // Timeout hints apply when taking a queued request.
    void matchAvailable(@Nullable PendingPublish arrival) {
      if (closed || pendingQueue.isEmpty() || hasUnsentStatus()) {
        return;
      }
      boolean last = !hasSubscriptions.getAsBoolean();
      while (!pendingQueue.isEmpty()) {
        WaitingSubscription waiting = last ? null : nextWaiter();
        if (!last && (waiting == null || waiting.delivery != null)) {
          // A cancelled delivery still has its turn. Its executor task checks readiness.
          return;
        }

        PendingPublish pending = pendingQueue.removeFirst();
        pending.queued = false;
        if (pending != arrival && !canAnswer(pending, this)) {
          // Run faults before matching another waiter. With no Subscriptions left,
          // detach the entire queue before a callback can create a new one.
          if (!last && !actions.isEmpty()) {
            return;
          }
          continue;
        }
        if (waiting == null) {
          fail(pending, StatusCodes.Bad_NoSubscription);
        } else {
          Subscription subscription = waiting.subscription;
          waiting.delivery = pending.responseFuture;
          pending.matched = subscription;
          actions.add(
              () ->
                  RejectedExecutionFallback.execute(
                      executor, () -> deliver(subscription, pending)));
        }
      }
    }

    private void sendStatus(PendingPublish pending, StatusChange change) {
      boolean sent = false;
      UaException failure = null;
      try {
        if (isStale(pending)) {
          failure = new UaException(StatusCodes.Bad_SecureChannelIdInvalid);
        } else {
          sent = change.subscription.publishStatusChangeNotification(pending, change.status);
        }
      } catch (RuntimeException e) {
        long code =
            UaException.extractStatusCode(e)
                .map(StatusCode::value)
                .orElse(StatusCodes.Bad_InternalError);
        failure = new UaException(code, e);
      }

      synchronized (PublishQueue.this) {
        // Cancellation can release this reservation and start another encoding inline.
        if (change.encoding == pending) {
          if (sent) {
            statusChanges.remove(change);
          } else {
            change.encoding = null;
            reserveQueued();
          }
        }
      }
      if (failure != null) {
        pending.fail(failure);
      }
    }

    void sendAfter(@Nullable Subscription cycle) {
      if (cycle == null) {
        send();
      } else if (!actions.isEmpty()) {
        Subscription.afterPublishing(cycle, this::send);
      }
    }

    void send() {
      while (true) {
        while (!actions.isEmpty()) {
          actions.remove().run();
        }

        PendingPublish pending;
        StatusChange change;
        synchronized (PublishQueue.this) {
          reserveQueued();
          if (!actions.isEmpty()) {
            continue;
          }

          // Neither a nested callback nor another transfer may start a later
          // reservation before an earlier one. Whichever side becomes ready last
          // resumes delivery. No thread waits for the unlocking thread or callback.
          Recipient recipient = recipients.peekFirst();
          if (recipient != null
              && recipient.ready
              && (recipient.pending == null || recipient.pending.responseFuture.isDone())) {
            recipients.removeFirst();
            continue;
          }
          change = nextStatus();
          if (change == null) {
            matchAvailable(null);
            if (actions.isEmpty()) {
              return;
            }
            continue;
          }
          if (!change.released || recipient == null || !recipient.ready) {
            return;
          }
          recipients.removeFirst();
          pending = requireNonNull(recipient.pending);
          pending.recipient = null;
          change.encoding = pending;
        }

        sendStatus(pending, change);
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
    private boolean queued;
    private @Nullable Subscription matched;
    private @Nullable Recipient recipient;
    private @Nullable PublishQueue owner;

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

    PublishQueue originOr(PublishQueue fallback) {
      return owner != null ? owner : fallback;
    }

    private boolean claim() {
      // Requests rejected before admission have no owner and cannot be claimed by close.
      return owner == null || owner.claim(this);
    }

    boolean complete(PublishResponse response) {
      return claim() && responseFuture.complete(response);
    }

    void fail(UaException failure) {
      if (claim()) {
        responseFuture.completeExceptionally(failure);
      }
    }
  }

  public static class WaitingSubscription {

    private final Date waitingSince = new Date();

    private final Subscription subscription;

    // A match keeps its position but cannot take a second request. Check the future
    // directly because a cancellation callback may run before the queue's own callback.
    private @Nullable CompletableFuture<PublishResponse> delivery;

    private boolean isWaiting() {
      return delivery == null || delivery.isDone();
    }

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
