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

import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.toList;
import static org.eclipse.milo.opcua.sdk.server.servicesets.AbstractServiceSet.createResponseHeader;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.util.FutureUtils.failedUaFuture;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.NumericRange;
import org.eclipse.milo.opcua.sdk.core.util.GroupMapCollate;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.ReadContext;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedDataItemParameters;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedEventItemParameters;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.events.internal.SessionFilterContext;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.TransferPublishScope;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers.BrowseHelper;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers.BrowsePathsHelper;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue.PendingPublish;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription.State;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DeadbandType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePath;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePathResult;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePathTarget;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSubscriptionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSubscriptionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteSubscriptionsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifyMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifyMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifySubscriptionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifySubscriptionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateResult;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemModifyRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemModifyResult;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.NotificationMessage;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePath;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePathElement;
import org.eclipse.milo.opcua.stack.core.types.structured.RepublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RepublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SetMonitoringModeRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.SetMonitoringModeResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.SetPublishingModeRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.SetPublishingModeResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.SetTriggeringRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.SetTriggeringResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.SubscriptionAcknowledgement;
import org.eclipse.milo.opcua.stack.core.types.structured.TranslateBrowsePathsToNodeIdsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.TranslateBrowsePathsToNodeIdsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription;
import org.eclipse.milo.opcua.stack.core.util.Lists;
import org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@NullMarked
public class SubscriptionManager {

  private static final AtomicLong SUBSCRIPTION_IDS = new AtomicLong(0L);
  private static final QualifiedName EU_RANGE_BROWSE_NAME = new QualifiedName(0, "EURange");

  /** How long after a read access check that could not be made it is made again. */
  private static final long READ_ACCESS_RETRY_DELAY_MILLIS = 1_000L;

  /**
   * The answer for an item whose read access check threw: a denial that {@linkplain
   * AccessResult#isReadCheckFailure() says its check could not be made}.
   */
  private static final AccessResult READ_ACCESS_CHECK_FAILED =
      new AccessResult.Denied(StatusCodes.Bad_InternalError);

  private static final Logger LOGGER = LoggerFactory.getLogger(SubscriptionManager.class);
  private final Map<UInteger, Subscription> subscriptions = new ConcurrentHashMap<>();
  private final AtomicLong monitoredItemCount = new AtomicLong(0L);
  private final PublishQueue publishQueue;
  private final Session session;
  private final OpcUaServer server;

  /**
   * Guards {@link #closed}, {@link #deleteOnClose} and {@link #arriving}, and every addition to
   * {@link #subscriptions}.
   *
   * <p>It is the last lock taken: a thread may hold a Subscription's lock when it takes this one,
   * and takes no other lock and runs no callback while it holds it. That rules out every method of
   * a Subscription, {@code getId}, {@code hashCode} and {@code equals} included: an application can
   * override them, and one that takes the Subscription's lock would wait for the thread that is
   * moving the Subscription, which needs this lock to end its move. So a Subscription's id is read
   * before this lock is taken, and under it Subscriptions are looked up by that id and compared by
   * identity. The one thing reached outside this class is the server's map of Subscriptions, which
   * a closing Session takes its arrivals off.
   */
  private final Object admissionLock = new Object();

  /** Set when the Session begins to close. It takes no more Subscriptions from then on. */
  private boolean closed = false;

  /** Whether the Session deletes its Subscriptions as it closes. */
  private boolean deleteOnClose = false;

  /**
   * The Subscriptions that a transfer is moving to this Session, which does not list them yet, by
   * their ids. Each is locked by the thread that is moving it, and that thread may be waiting for
   * this Session to close, so a close never waits for one and calls nothing on it.
   */
  private final Map<UInteger, Subscription> arriving = new HashMap<>();

  /** Whether {@link #retryReadAccessChecks()} is scheduled or running. */
  private final AtomicBoolean readAccessRetryPending = new AtomicBoolean(false);

  public SubscriptionManager(Session session, OpcUaServer server) {
    this.session = session;
    this.server = server;

    publishQueue =
        new PublishQueue(
            server.getConfig().getExecutor(),
            this::getMaxQueuedPublishRequests,
            session::getSecureChannelId,
            () -> !subscriptions.isEmpty());
  }

  /**
   * Get the number of Publish requests this Session may have queued right now.
   *
   * <p>Part 4 §5.14.5.1 requires a Server to accept more queued Publish requests than the Session
   * has Subscriptions, so the configured limit is raised to one more than the Subscription count
   * when it is smaller.
   */
  private int getMaxQueuedPublishRequests() {
    long configured = server.getConfig().getLimits().getMaxPublishRequestsPerSession().longValue();
    long required = subscriptions.size() + 1L;

    return (int) Math.min(Integer.MAX_VALUE, Math.max(configured, required));
  }

  public Session getSession() {
    return session;
  }

  public PublishQueue getPublishQueue() {
    return publishQueue;
  }

  public OpcUaServer getServer() {
    return server;
  }

  @Nullable
  public Subscription getSubscription(UInteger subscriptionId) {
    return subscriptions.get(subscriptionId);
  }

  public List<Subscription> getSubscriptions() {
    return new ArrayList<>(subscriptions.values());
  }

  /**
   * Check the read access of every data item in this Session's Subscriptions now, and apply each
   * result to its item, then drop the queued Events the Session may no longer receive from every
   * event item, and the NotificationMessages it may no longer have from those every Subscription
   * keeps for Republish.
   *
   * <p>The server calls this when the Session's identity or endpoint changes, the two events that
   * can change every answer for a Session at once, so the items stop enforcing answers for the
   * previous user or channel whoever samples them (Part 4 §5.13.2.1). A {@link MonitoredDataItem}
   * has held back the values it queued for the previous user or channel since the change; {@link
   * MonitoredDataItem#setReadAccessResultAfterSessionChange(AccessResult, Session, long, long,
   * long)} releases those the same user may still read and discards the rest. A {@link
   * MonitoredEventItem} has held back the Events it queued for the previous user or channel since
   * the change; {@link MonitoredEventItem#recheckQueuedEvents} drops those queued for another user,
   * checks the others against the Session's access to the item's notifier and its ReceiveEvents
   * decisions as they are now, and releases those the Session may receive. A {@link Subscription}
   * has held back the NotificationMessages it keeps for Republish in the same way; {@link
   * #recheckRetainedMessages} discards those sent to the previous user, checks what each of the
   * others was read from, and makes those the Session may receive available again. It is called
   * from ActivateSession after the change is committed, so it never throws: a failure is logged.
   * When the check itself throws, no data item keeps the answer it had, which may be another
   * user's: each withholds its values, reports {@code Bad_InternalError}, and is checked again
   * until a check can be made. An item that a TransferSubscriptions moved to another Session
   * meanwhile is skipped, even if another has moved it back since, because each transfer applies
   * the answer for the item's new Session itself, and so is any data item this refresh reaches
   * after the Session's identity or endpoint changed again, since that change runs a refresh of its
   * own. An answer from this refresh never lands on an item after that later refresh's answer. An
   * item left with a denial that says its check could not be made is checked again, as {@link
   * #scheduleReadAccessRetry()} describes.
   */
  public void refreshReadAccess() {
    refreshDataItems();
    subscriptions.values().forEach(this::recheckQueuedEvents);
    subscriptions
        .values()
        .forEach(subscription -> recheckRetainedMessages(subscription, subscription.getMoves()));
  }

  private void refreshDataItems() {
    try {
      long accessEpoch = session.getAccessEpoch();

      List<DataItem> dataItems =
          subscriptions.values().stream()
              .flatMap(subscription -> subscription.getMonitoredItems().values().stream())
              .filter(item -> item instanceof DataItem)
              .map(item -> (DataItem) item)
              .toList();

      refreshDataItems(dataItems, accessEpoch, false);
    } catch (Throwable t) {
      LOGGER.warn("Read access refresh failed for Session {}", session.getSessionId(), t);
    }
  }

  /**
   * Check the read access of {@code dataItems} for this Session, and apply each answer to its item
   * if the item is still on this Session at {@code accessEpoch} and has not moved since the check
   * began, even to another Session and back.
   *
   * <p>If the check throws, every item is denied with {@link #READ_ACCESS_CHECK_FAILED}, whatever
   * it was answered before. The answer an item holds can be the one for the user the Session had
   * before, and a check that cannot be made must not extend it to the user it has now (Part 4
   * §5.7.3.1). {@link #scheduleReadAccessRetry()} checks the items again.
   *
   * <p>A {@link MonitoredDataItem} has held its queue back since the change this check is made for,
   * and the answer releases it. An item the check decided nothing for, because the controller left
   * the item out or does not know its Node, is released too, without what it queued before the
   * change: held back, it would publish nothing until the Session changed again.
   *
   * <p>Another check of the same items can overlap this one at the same access epoch. Each check
   * {@linkplain MonitoredDataItem#beginReadAccessCheck() begins} before it calls the controller,
   * and an item leaves out the answer of a check that began before the one whose decision it holds.
   *
   * @param dataItems the items to check.
   * @param accessEpoch this Session's access epoch, read before the items were collected.
   * @param retry whether this checks again the items whose last check could not be made. An item
   *     its sampler has had an answer for meanwhile then keeps that answer.
   */
  private void refreshDataItems(List<DataItem> dataItems, long accessEpoch, boolean retry) {
    if (dataItems.isEmpty()) {
      return;
    }

    List<ReadValueId> readValueIds =
        dataItems.stream().map(MonitoredItem::getReadValueId).distinct().toList();

    // Read before the check. A TransferSubscriptions that moves an item meanwhile applies an
    // answer of its own, also when a second one moves the item back to this Session.
    long[] moves =
        dataItems.stream()
            .mapToLong(
                item -> item instanceof MonitoredDataItem dataItem ? dataItem.getMoves() : 0L)
            .toArray();

    // Begun before the check, and after the access epoch and the moves were read. Another check
    // of an item can overlap this one at the same access epoch: a create's second check and the
    // refresh of the change that overtook the create, or a transfer's. Each item keeps the
    // decision of the check that began last, whichever answers first.
    long[] checks =
        dataItems.stream()
            .mapToLong(item ->
                item instanceof MonitoredDataItem dataItem ? dataItem.beginReadAccessCheck() : 0L)
            .toArray();

    // Copied here, so that a failure of the controller, or of the Map it returns, denies every
    // item rather than leaves some of them without a visit.
    var results = new HashMap<ReadValueId, AccessResult>();

    try {
      Map<ReadValueId, AccessResult> answers =
          server.getAccessController().checkReadAccess(session, readValueIds);

      for (ReadValueId readValueId : readValueIds) {
        AccessResult result = answers.get(readValueId);

        if (result != null) {
          results.put(readValueId, result);
        }
      }
    } catch (Throwable t) {
      if (retry) {
        // Logged as a warning when it first failed, and made again every second until it succeeds.
        LOGGER.debug("Read access check failed again for Session {}", session.getSessionId(), t);
      } else {
        LOGGER.warn("Read access check failed for Session {}", session.getSessionId(), t);
      }

      readValueIds.forEach(readValueId -> results.put(readValueId, READ_ACCESS_CHECK_FAILED));
    }

    for (int i = 0; i < dataItems.size(); i++) {
      DataItem item = dataItems.get(i);
      AccessResult result = results.get(item.getReadValueId());

      try {
        // The lock a MonitoredDataItem applies its answers under, so that no sampler's answer
        // lands between the comparison here and the update.
        synchronized (item) {
          if (retry && !item.getReadAccessResult().isReadCheckFailure()) {
            // A sampler's answers take no place among these checks. This one may have begun
            // first, and a denial from it would discard what the item has queued since.
            continue;
          }

          if (item instanceof MonitoredDataItem dataItem) {
            // MonitoredDataItem compares and applies under its own lock, so a later change's
            // refresh, which bumps the epoch before it applies, either lands after this result
            // or stops it, and so does the decision of a check that began after this one. The
            // item decides what the queue it held back keeps.
            dataItem.setReadAccessResultAfterSessionChange(
                result, session, moves[i], accessEpoch, checks[i]);
          } else if (result != null) {
            item.setReadAccessResult(result, session, accessEpoch);
          }
        }
      } catch (Throwable t) {
        // The change has committed. A failure in one item must not leave the others waiting
        // for their answers.
        LOGGER.warn(
            "Read access refresh failed for item {} of Session {}",
            item.getId(),
            session.getSessionId(),
            t);
      }
    }

    scheduleReadAccessRetry();
  }

  /**
   * Check this Session's data items again shortly if any of them enforces a denial that {@linkplain
   * AccessResult#isReadCheckFailure() says its check could not be made}, and keep doing so until
   * none does or the Session closes.
   *
   * <p>An item is checked when its Session changes, and while a device is not ready that check
   * cannot read what it decides from. The item then withholds its values, and nothing else would
   * check it again: the sampling framework checks the items it samples, but an AddressSpace that
   * samples its own items only gives them values.
   *
   * <p>The server calls this after it applies the answers of a check it made for a change of the
   * Session or for a TransferSubscriptions. It does nothing if a check is already scheduled.
   */
  public void scheduleReadAccessRetry() {
    if (session.isClosed()
        || findUncheckedDataItems().isEmpty()
        || !readAccessRetryPending.compareAndSet(false, true)) {

      return;
    }

    try {
      server
          .getScheduledExecutorService()
          .schedule(
              () ->
                  RejectedExecutionFallback.execute(
                      server.getConfig().getExecutor(), this::retryReadAccessChecks),
              READ_ACCESS_RETRY_DELAY_MILLIS,
              TimeUnit.MILLISECONDS);
    } catch (Throwable t) {
      // The change this follows has committed, so it must not fail. The server may be shutting
      // down.
      readAccessRetryPending.set(false);
      LOGGER.warn("Read access retry not scheduled for Session {}", session.getSessionId(), t);
    }
  }

  private void retryReadAccessChecks() {
    try {
      if (!session.isClosed()) {
        // The access epoch first, as in every refresh.
        long accessEpoch = session.getAccessEpoch();

        refreshDataItems(findUncheckedDataItems(), accessEpoch, true);
      }
    } catch (Throwable t) {
      LOGGER.warn("Read access retry failed for Session {}", session.getSessionId(), t);
    } finally {
      // Cleared only now, so a check slower than the delay never overlaps the next. A refresh
      // that ran meanwhile scheduled nothing, so look for the items it left too.
      readAccessRetryPending.set(false);
      scheduleReadAccessRetry();
    }
  }

  /** The data items that enforce a denial because their last check could not be made. */
  private List<DataItem> findUncheckedDataItems() {
    return subscriptions.values().stream()
        .flatMap(subscription -> subscription.getMonitoredItems().values().stream())
        .filter(item -> item instanceof DataItem)
        .map(item -> (DataItem) item)
        .filter(item -> item.getReadAccessResult().isReadCheckFailure())
        .toList();
  }

  /**
   * Recheck the queued Events of the items still on this Session after a change of identity,
   * channel, or Subscription owner. Call outside the Subscription lock.
   *
   * @param subscription the Subscription whose event items to refresh.
   */
  public void recheckQueuedEvents(Subscription subscription) {
    for (BaseMonitoredItem<?> item : subscription.getMonitoredItems().values()) {
      if (item instanceof MonitoredEventItem eventItem) {
        try {
          eventItem.recheckQueuedEvents(session);
        } catch (Throwable t) {
          // The move has committed. Even an unexpected failure in one item must not abort
          // the transfer or leave the remaining items waiting for their recheck.
          LOGGER.warn(
              "Queued Event recheck failed for item {} of Session {}",
              item.getId(),
              session.getSessionId(),
              t);
        }
      }
    }
  }

  /**
   * Recheck the NotificationMessages {@code subscription} keeps for Republish after a change of
   * identity, channel, or Subscription owner, and get the sequence numbers of those available to
   * this Session. Call outside the Subscription lock, after the Subscription's items have their
   * answers for the change.
   *
   * <p>A Subscription holds its kept messages back from the moment of such a change. This discards
   * those sent to another user and those this Session may not receive, and makes the rest available
   * again. It never throws: a failure is logged and leaves the messages held back.
   *
   * @param subscription the Subscription whose kept NotificationMessages to recheck.
   * @param moves the Subscription's {@linkplain Subscription#getMoves() count of moves}, read under
   *     its lock when the change committed.
   * @return the sequence numbers of the NotificationMessages available for Republish, in ascending
   *     order; none if the Subscription has left this Session or moved since {@code moves} was
   *     read, if this Session changed again during the recheck, or if the recheck failed.
   */
  public UInteger[] recheckRetainedMessages(Subscription subscription, long moves) {
    try {
      return subscription.recheckRetainedMessages(session, moves);
    } catch (Throwable t) {
      // The change has committed. Even an unexpected failure must not abort it. The messages
      // stay held back.
      LOGGER.warn(
          "NotificationMessage recheck failed for Subscription {} of Session {}",
          subscription.getId(),
          session.getSessionId(),
          t);

      return new UInteger[0];
    }
  }

  public CompletableFuture<CreateSubscriptionResponse> createSubscription(
      CreateSubscriptionRequest request) {
    if (subscriptions.size()
        >= server.getConfig().getLimits().getMaxSubscriptionsPerSession().intValue()) {
      return failedUaFuture(StatusCodes.Bad_TooManySubscriptions);
    }

    if (server.getSubscriptions().size()
        >= server.getConfig().getLimits().getMaxSubscriptions().intValue()) {
      return failedUaFuture(StatusCodes.Bad_TooManySubscriptions);
    }

    UInteger subscriptionId = nextSubscriptionId();

    var subscription =
        new Subscription(
            this,
            subscriptionId,
            request.getRequestedPublishingInterval(),
            request.getRequestedMaxKeepAliveCount().longValue(),
            request.getRequestedLifetimeCount().longValue(),
            request.getMaxNotificationsPerPublish().longValue(),
            request.getPublishingEnabled(),
            request.getPriority().intValue());

    // The Session may begin to close at any point of this request. Once it has, it takes no
    // more Subscriptions. One that it took just before stays locked until it is on the server
    // and running, so the close finds it whole when it deletes the Session's Subscriptions.
    synchronized (subscription) {
      synchronized (admissionLock) {
        if (closed) {
          return failedUaFuture(StatusCodes.Bad_SessionClosed);
        }

        subscriptions.put(subscriptionId, subscription);
      }

      server.getSubscriptions().put(subscriptionId, subscription);
      server.getDiagnosticsSummary().getCumulatedSubscriptionCount().increment();
      server.getInternalEventBus().post(new SubscriptionCreatedEvent(subscription));

      setClosingStateListener(subscription);

      subscription.startPublishingTimer();
    }

    ResponseHeader header = createResponseHeader(request);

    var response =
        new CreateSubscriptionResponse(
            header,
            subscriptionId,
            subscription.getPublishingInterval(),
            uint(subscription.getLifetimeCount()),
            uint(subscription.getMaxKeepAliveCount()));

    return CompletableFuture.completedFuture(response);
  }

  public CompletableFuture<ModifySubscriptionResponse> modifySubscription(
      ModifySubscriptionRequest request) {
    UInteger subscriptionId = request.getSubscriptionId();
    Subscription subscription = subscriptions.get(subscriptionId);

    if (subscription == null) {
      return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
    }

    synchronized (subscription) {
      if (!isStillOwned(subscription)) {
        return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
      }

      subscription.modifySubscription(request);

      var response =
          new ModifySubscriptionResponse(
              createResponseHeader(request),
              subscription.getPublishingInterval(),
              uint(subscription.getLifetimeCount()),
              uint(subscription.getMaxKeepAliveCount()));

      return CompletableFuture.completedFuture(response);
    }
  }

  public CompletableFuture<DeleteSubscriptionsResponse> deleteSubscriptions(
      DeleteSubscriptionsRequest request) {
    UInteger[] subscriptionIds = requireNonNullElse(request.getSubscriptionIds(), new UInteger[0]);

    if (subscriptionIds.length == 0) {
      return failedUaFuture(StatusCodes.Bad_NothingToDo);
    }

    StatusCode[] results = new StatusCode[subscriptionIds.length];

    for (int i = 0; i < subscriptionIds.length; i++) {
      UInteger subscriptionId = subscriptionIds[i];
      Subscription subscription = subscriptions.get(subscriptionId);

      Deletion deletion = subscription != null ? deleteIfStillOwned(subscription, false) : null;

      if (subscription != null && deletion != null) {
        List<BaseMonitoredItem<?>> deletedItems = deletion.items();

        server.getInternalEventBus().post(new SubscriptionDeletedEvent(subscription));

        publishQueue.removeSubscription(subscriptionId, subscription);

        /*
         * Notify AddressSpaces of the items we just deleted.
         */

        notifyItemsDeleted(subscription, deletedItems);

        results[i] = StatusCode.GOOD;

        monitoredItemCount.getAndUpdate(count -> count - deletedItems.size());
        server.getMonitoredItemCount().getAndUpdate(count -> count - deletedItems.size());

        // The Subscription is deleted, reported and counted out even if its state listener
        // threw as it closed. The listener's failure still fails the request.
        RuntimeException failure = deletion.failure();

        if (failure != null) {
          throw failure;
        }
      } else {
        results[i] = new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid);
      }
    }

    ResponseHeader header = createResponseHeader(request);

    var response = new DeleteSubscriptionsResponse(header, results, new DiagnosticInfo[0]);

    return CompletableFuture.completedFuture(response);
  }

  /**
   * Delete {@code subscription} if it is still one of this Session's Subscriptions: take it off
   * this Session and off the server, and close it, as one step under the Subscription's lock.
   *
   * <p>A TransferSubscriptions holds that lock while it verifies that the Subscription is still on
   * the server and moves it to another Session, so only one of the two happens. The lifetime also
   * runs out under that lock, so a Subscription that is deleted never reports a timeout as well.
   *
   * <p>Closing the Subscription can fail: its state listener and its timer can belong to the
   * application. The Subscription has left this Session and the server by then, so it is deleted
   * all the same. The failure is returned with the deletion instead of thrown, so the caller can
   * report the deletion and release the items' quota before it lets the failure go on.
   *
   * @param detachListener whether to remove the Subscription's state listener before it closes. A
   *     closing Session removes it, so the application's listener does not run during the close.
   * @return the deletion, or {@code null} if the Subscription was not deleted because it expired,
   *     was deleted, or moved to another Session first.
   */
  private @Nullable Deletion deleteIfStillOwned(Subscription subscription, boolean detachListener) {
    synchronized (subscription) {
      if (subscription.getSubscriptionManager() != this
          || !subscriptions.remove(subscription.getId(), subscription)) {
        return null;
      }

      return unregisterAndClose(subscription, detachListener);
    }
  }

  /**
   * Take {@code subscription} off the server and close it. The caller holds its lock, and has made
   * sure that no Session lists it.
   *
   * @param detachListener whether to remove the Subscription's state listener before it closes.
   * @return the deletion, with the failure if the Subscription did not close cleanly.
   */
  private Deletion unregisterAndClose(Subscription subscription, boolean detachListener) {
    server.getSubscriptions().remove(subscription.getId());

    if (detachListener) {
      subscription.setStateListener(null);
    }

    try {
      return new Deletion(subscription.deleteSubscription(), null);
    } catch (RuntimeException e) {
      return new Deletion(List.copyOf(subscription.getMonitoredItems().values()), e);
    }
  }

  /**
   * A Subscription's deletion: the items it held, and the failure if it did not close cleanly.
   *
   * @param items the items the Subscription held when it was deleted.
   * @param failure what closing the Subscription threw, or {@code null} if it closed cleanly.
   */
  private record Deletion(List<BaseMonitoredItem<?>> items, @Nullable RuntimeException failure) {}

  public CompletableFuture<SetPublishingModeResponse> setPublishingMode(
      SetPublishingModeRequest request) {
    UInteger[] subscriptionIds = request.getSubscriptionIds();

    if (subscriptionIds == null || subscriptionIds.length == 0) {
      return failedUaFuture(StatusCodes.Bad_NothingToDo);
    }

    StatusCode[] results = new StatusCode[subscriptionIds.length];

    for (int i = 0; i < subscriptionIds.length; i++) {
      Subscription subscription = subscriptions.get(subscriptionIds[i]);
      if (subscription == null) {
        results[i] = new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid);
      } else {
        synchronized (subscription) {
          if (isStillOwned(subscription)) {
            subscription.setPublishingMode(request);
            results[i] = StatusCode.GOOD;
          } else {
            results[i] = new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid);
          }
        }
      }
    }

    ResponseHeader header = createResponseHeader(request);

    var response = new SetPublishingModeResponse(header, results, new DiagnosticInfo[0]);

    return CompletableFuture.completedFuture(response);
  }

  public CreateMonitoredItemsResponse createMonitoredItems(
      ServiceRequestContext context, CreateMonitoredItemsRequest request) throws UaException {

    UInteger subscriptionId = request.getSubscriptionId();
    Subscription subscription = subscriptions.get(subscriptionId);
    TimestampsToReturn timestamps = request.getTimestampsToReturn();
    List<MonitoredItemCreateRequest> itemsToCreate = Lists.ofNullable(request.getItemsToCreate());

    if (subscription == null) {
      throw new UaException(StatusCodes.Bad_SubscriptionIdInvalid);
    }
    if (timestamps == null) {
      throw new UaException(StatusCodes.Bad_TimestampsToReturnInvalid);
    }
    if (itemsToCreate.isEmpty()) {
      throw new UaException(StatusCodes.Bad_NothingToDo);
    }
    if (exceedsMaxMonitoredItemsPerCall(itemsToCreate.size())) {
      throw new UaException(StatusCodes.Bad_TooManyOperations);
    }

    // Read before the check, so that an identity or endpoint change of the Session that commits
    // before the items join their Subscription shows, and a change of its user with it.
    long accessEpoch = session.getAccessEpoch();
    long userEpoch = session.getUserEpoch();

    Map<ReadValueId, AccessResult> accessResults =
        server
            .getAccessController()
            .checkReadAccess(
                session,
                itemsToCreate.stream().map(MonitoredItemCreateRequest::getItemToMonitor).toList());

    // Part 4 §5.13.2.1: a data item the user is denied read access to is still created, and the
    // denial is reported in the Publish response instead. Other denials, such as an unmet
    // AccessRestriction, fail the item here, and so does any denial of an event item, which has
    // no sampled value to carry the denial.
    List<MonitoredItemCreateResult> results =
        GroupMapCollate.groupMapCollate(
            itemsToCreate,
            createRequest ->
                new CreateGroup(
                    accessResults.get(createRequest.getItemToMonitor()),
                    isEventItemRequest(createRequest)),
            createGroup ->
                group -> {
                  AccessResult accessResult = createGroup.accessResult();

                  if (accessResult instanceof AccessResult.Denied denied
                      && (createGroup.eventItem() || !isReadAccessDenial(denied))) {
                    var result =
                        new MonitoredItemCreateResult(
                            denied.statusCode(), uint(0), 0.0, uint(0), null);
                    return Collections.nCopies(group.size(), result);
                  } else {
                    return createMonitoredItems(
                        subscription, timestamps, group, accessResult, accessEpoch, userEpoch);
                  }
                });

    ResponseHeader header = createResponseHeader(request);

    return new CreateMonitoredItemsResponse(
        header, results.toArray(new MonitoredItemCreateResult[0]), new DiagnosticInfo[0]);
  }

  /**
   * How a group of create requests is handled: by its access result, null if the controller
   * returned none, and by item kind.
   */
  private record CreateGroup(@Nullable AccessResult accessResult, boolean eventItem) {}

  private static boolean isEventItemRequest(MonitoredItemCreateRequest request) {
    return AttributeId.EventNotifier.uid().equals(request.getItemToMonitor().getAttributeId());
  }

  /**
   * Whether {@code denied} is one of the read-access denials that Part 4 §5.13.2.1 says must be
   * reported in the Publish response rather than fail CreateMonitoredItems.
   */
  private static boolean isReadAccessDenial(AccessResult.Denied denied) {
    long code = denied.statusCode().getValue();

    return code == StatusCodes.Bad_UserAccessDenied || code == StatusCodes.Bad_NotReadable;
  }

  private List<MonitoredItemCreateResult> createMonitoredItems(
      Subscription subscription,
      TimestampsToReturn timestamps,
      List<MonitoredItemCreateRequest> requests,
      @Nullable AccessResult readAccessResult,
      long accessEpoch,
      long userEpoch) {

    // Split requests by filter type to enable targeted attribute reading.
    // Only Percent Deadband requests on Value attributes need the expensive TypeDefinition +
    // EURange lookups, since Percent Deadband filtering only applies to Value attributes.
    var regularRequests = new ArrayList<MonitoredItemCreateRequest>();
    var percentDeadbandRequests = new ArrayList<MonitoredItemCreateRequest>();

    for (MonitoredItemCreateRequest request : requests) {
      boolean isValueAttribute =
          request.getItemToMonitor().getAttributeId().equals(AttributeId.Value.uid());

      if (isValueAttribute && hasPercentDeadbandFilter(request)) {
        percentDeadbandRequests.add(request);
      } else {
        regularRequests.add(request);
      }
    }

    Map<NodeId, AttributesResponse> regularAttributes;
    if (regularRequests.isEmpty()) {
      regularAttributes = Collections.emptyMap();
    } else {
      regularAttributes =
          readMonitoringAttributes(
              regularRequests.stream().map(r -> r.getItemToMonitor().getNodeId()).toList());
    }

    Map<NodeId, AttributesResponse> analogItemAttributes;
    if (percentDeadbandRequests.isEmpty()) {
      analogItemAttributes = Collections.emptyMap();
    } else {
      analogItemAttributes =
          readAnalogItemAttributes(
              percentDeadbandRequests.stream().map(r -> r.getItemToMonitor().getNodeId()).toList());
    }

    var results = new ArrayList<MonitoredItemCreateResult>();
    List<BaseMonitoredItem<?>> monitoredItems = new ArrayList<>();

    long globalMax = server.getConfig().getLimits().getMaxMonitoredItems().longValue();
    long sessionMax = server.getConfig().getLimits().getMaxMonitoredItemsPerSession().longValue();

    for (MonitoredItemCreateRequest request : requests) {
      long globalCount = server.getMonitoredItemCount().incrementAndGet();
      long sessionCount = monitoredItemCount.incrementAndGet();
      boolean created = false;

      try {
        if (globalCount > globalMax || sessionCount > sessionMax) {
          throw new UaException(StatusCodes.Bad_TooManyMonitoredItems);
        }

        boolean isValueAttribute =
            request.getItemToMonitor().getAttributeId().equals(AttributeId.Value.uid());

        AttributesResponse attributesResponse =
            (isValueAttribute && hasPercentDeadbandFilter(request))
                ? analogItemAttributes.get(request.getItemToMonitor().getNodeId())
                : regularAttributes.get(request.getItemToMonitor().getNodeId());

        BaseMonitoredItem<?> monitoredItem =
            createMonitoredItem(request, subscription, timestamps, attributesResponse);

        // Seed the item with the create-time check, for the Session as that check saw it. The
        // item enforces a denial from here on. The denial's report waits until the item has
        // joined the Subscription, below. A controller that answered nothing leaves the item
        // allowed, as before the check was seeded; whatever samples it re-checks from here on.
        if (monitoredItem instanceof MonitoredDataItem dataItem) {
          dataItem.setReadAccessResultAtCreation(readAccessResult, accessEpoch, userEpoch);
        }

        // getFilterResult() can throw while encoding the filter result, so it must be
        // called before the item is added to monitoredItems; otherwise a failure would
        // commit an item to the subscription after its quota reservation is released.
        MonitoredItemCreateResult result =
            new MonitoredItemCreateResult(
                StatusCode.GOOD,
                monitoredItem.getId(),
                monitoredItem.getSamplingInterval(),
                uint(monitoredItem.getQueueSize()),
                monitoredItem.getFilterResult());

        monitoredItems.add(monitoredItem);
        results.add(result);
        created = true;
      } catch (Exception e) {
        StatusCode statusCode;
        if (e instanceof UaException ue) {
          statusCode = ue.getStatusCode();
        } else {
          LOGGER.error("Unexpected error creating MonitoredItem", e);
          statusCode = new StatusCode(StatusCodes.Bad_InternalError);
        }

        results.add(
            new MonitoredItemCreateResult(statusCode, UInteger.MIN, 0.0, UInteger.MIN, null));
      } finally {
        if (!created) {
          monitoredItemCount.decrementAndGet();
          server.getMonitoredItemCount().decrementAndGet();
        }
      }
    }

    if (!addIfStillOwned(subscription, monitoredItems)) {
      // A TransferSubscriptions moved the Subscription to another Session while the items were
      // created. They were made and checked for this Session, so they must not join it: an event
      // item would check Events for this Session and publish them to the other. Answer as if the
      // request had arrived after the transfer, and release the items' quota.
      monitoredItemCount.addAndGet(-monitoredItems.size());
      server.getMonitoredItemCount().addAndGet(-monitoredItems.size());

      var overtaken =
          new MonitoredItemCreateResult(
              new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid),
              UInteger.MIN,
              0.0,
              UInteger.MIN,
              null);

      results.replaceAll(result -> result.getStatusCode().isGood() ? overtaken : result);

      return results;
    }

    // Report the denial an item was seeded with, so that it is queued before anything samples
    // the item. Nothing is applied here: the item enforces its create-time answer already, and a
    // decision that reached it since it joined the Subscription stands. An ActivateSession may
    // have changed the Session's identity or endpoint since the items were checked, and
    // refreshed the Session's items before these joined them. Such an item reports nothing, so
    // check it for the Session as it is now, before anything samples it: a grant replaces the
    // denial unreported, and the item reports the denial it enforces otherwise. A change from
    // here on finds the items in the Subscription.
    var overtakenDataItems = new ArrayList<DataItem>();

    for (BaseMonitoredItem<?> item : monitoredItems) {
      if (item instanceof MonitoredDataItem dataItem
          && !dataItem.reportReadAccessResultAtCreation()) {

        overtakenDataItems.add(dataItem);
      }
    }

    if (!overtakenDataItems.isEmpty()) {
      refreshDataItems(overtakenDataItems, session.getAccessEpoch(), false);
    }

    byMonitoredItemType(
        monitoredItems,
        dataItems -> {
          try {
            server.getDataItemListener().onDataItemsCreated(dataItems);
            server.getAddressSpaceManager().onDataItemsCreated(dataItems);
          } finally {
            reportDataItemDeletions(subscription, dataItems);
          }
        },
        eventItems -> {
          try {
            eventItems.forEach(item -> updateEventRegistration(subscription, item));
            server.getAddressSpaceManager().onEventItemsCreated(eventItems);
          } finally {
            reportEventItemDeletions(subscription, eventItems);
          }
        });

    return results;
  }

  /**
   * Add {@code items} to {@code subscription} if it is still one of this Session's Subscriptions,
   * under the Subscription's lock. A TransferSubscriptions holds that lock while it removes the
   * Subscription from this Session and moves it and its items to another.
   *
   * @return {@code true} if the items were added.
   */
  private boolean addIfStillOwned(Subscription subscription, List<BaseMonitoredItem<?>> items) {
    synchronized (subscription) {
      if (!isStillOwned(subscription)) {
        return false;
      }

      // An override can delete the Subscription before its add returns.
      subscription.beginItemCreation(items);
      try {
        subscription.addMonitoredItems(items);
        return true;
      } catch (Subscription.ClosedDuringAdd e) {
        subscription.deletionsToReport(items);
        return false;
      } catch (RuntimeException | Error e) {
        // No creation callback will follow a failed add. Release its pending entries here.
        subscription.deletionsToReport(items);
        throw e;
      }
    }
  }

  /**
   * Whether {@code subscription} is still one of this Session's Subscriptions: it belongs to this
   * manager, and this manager lists it.
   *
   * <p>A request looks its Subscription up without a lock. Call this under the Subscription's lock
   * before acting on the Subscription. A transfer, a deletion and the end of the lifetime each
   * change the answer under that lock.
   */
  private boolean isStillOwned(Subscription subscription) {
    return subscription.getSubscriptionManager() == this
        && subscriptions.get(subscription.getId()) == subscription;
  }

  private boolean hasPercentDeadbandFilter(MonitoredItemCreateRequest request) {
    try {
      ExtensionObject filterXo = request.getRequestedParameters().getFilter();
      if (filterXo == null || filterXo.isNull()) {
        return false;
      }

      Object filterObject = filterXo.decode(server.getStaticEncodingContext());
      if (filterObject instanceof DataChangeFilter filter) {
        DeadbandType deadbandType = DeadbandType.from(filter.getDeadbandType().intValue());
        return deadbandType == DeadbandType.Percent;
      }

      return false;
    } catch (UaSerializationException e) {
      LOGGER.debug("Failed to decode filter when checking for Percent Deadband", e);
      return false;
    }
  }

  /** Create a {@link MonitoredDataItem}. */
  private MonitoredDataItem createMonitoredDataItem(
      MonitoredItemCreateRequest request,
      Subscription subscription,
      TimestampsToReturn timestamps,
      AttributeId attributeId,
      MonitoringAttributes attributes,
      @Nullable Range euRange)
      throws UaException {

    NodeClass nodeClass = attributes.nodeClass();
    if (nodeClass == null) {
      throw new UaException(StatusCodes.Bad_NodeIdUnknown);
    }
    if (!AttributeId.getAttributes(nodeClass).contains(attributeId)) {
      throw new UaException(StatusCodes.Bad_AttributeIdInvalid);
    }

    // Validate the requested index range by parsing it.
    String indexRange = request.getItemToMonitor().getIndexRange();
    if (indexRange != null && !indexRange.isEmpty()) {
      NumericRange.parse(indexRange);
    }

    Double minimumSamplingInterval = attributes.minimumSamplingInterval();
    if (minimumSamplingInterval == null) {
      minimumSamplingInterval = server.getConfig().getLimits().getMinSupportedSampleRate();
    }

    MonitoringFilter filter = MonitoredDataItem.DEFAULT_FILTER;

    try {
      ExtensionObject filterXo = request.getRequestedParameters().getFilter();

      if (filterXo != null && !filterXo.isNull()) {
        Object filterObject = filterXo.decode(server.getStaticEncodingContext());

        filter = validateDataItemFilter(filterObject, attributeId, attributes);
      }
    } catch (UaSerializationException e) {
      LOGGER.debug("error decoding MonitoringFilter", e);

      throw new UaException(StatusCodes.Bad_MonitoredItemFilterInvalid, e);
    }

    double requestedSamplingInterval =
        getSamplingInterval(
            subscription,
            minimumSamplingInterval,
            request.getRequestedParameters().getSamplingInterval());

    RevisedDataItemParameters revisedParameters;

    try {
      revisedParameters =
          server
              .getAddressSpaceManager()
              .onCreateDataItem(
                  request.getItemToMonitor(),
                  requestedSamplingInterval,
                  request.getRequestedParameters().getQueueSize());
    } catch (Throwable t) {
      throw new UaException(StatusCodes.Bad_InternalError, t);
    }

    MonitoredDataItem monitoredItem =
        new MonitoredDataItem(
            server,
            session,
            uint(subscription.nextItemId()),
            subscription.getId(),
            request.getItemToMonitor(),
            request.getMonitoringMode(),
            timestamps,
            request.getRequestedParameters().getClientHandle(),
            revisedParameters.revisedSamplingInterval(),
            revisedParameters.revisedQueueSize(),
            request.getRequestedParameters().getDiscardOldest());

    // Set euRange before installFilter() so Percent Deadband validation can access it
    if (euRange != null) {
      monitoredItem.setEuRange(euRange);
    }

    monitoredItem.installFilter(filter);

    return monitoredItem;
  }

  /** Create a {@link MonitoredEventItem} for EventNotifier attribute monitoring. */
  private MonitoredEventItem createMonitoredEventItem(
      MonitoredItemCreateRequest request,
      Subscription subscription,
      TimestampsToReturn timestamps,
      MonitoringAttributes attributes)
      throws UaException {

    UByte eventNotifier = attributes.eventNotifier();

    // Verify that the SubscribeToEvents bit is set
    if (eventNotifier == null || (eventNotifier.intValue() & 1) == 0) {
      throw new UaException(StatusCodes.Bad_AttributeIdInvalid);
    }

    MonitoringFilter filter;

    try {
      ExtensionObject filterXo = request.getRequestedParameters().getFilter();

      if (filterXo == null || filterXo.isNull()) {
        throw new UaException(StatusCodes.Bad_MonitoredItemFilterInvalid);
      }

      Object filterObject = filterXo.decode(server.getStaticEncodingContext());

      filter = validateEventItemFilter(filterObject);
    } catch (UaSerializationException e) {
      LOGGER.debug("error decoding MonitoringFilter", e);

      throw new UaException(StatusCodes.Bad_MonitoredItemFilterInvalid, e);
    }

    RevisedEventItemParameters revisedParameters;

    try {
      revisedParameters =
          server
              .getAddressSpaceManager()
              .onCreateEventItem(
                  request.getItemToMonitor(), request.getRequestedParameters().getQueueSize());
    } catch (Throwable t) {
      throw new UaException(StatusCodes.Bad_InternalError, t);
    }

    MonitoredEventItem monitoredEventItem =
        new MonitoredEventItem(
            server,
            session,
            uint(subscription.nextItemId()),
            subscription.getId(),
            request.getItemToMonitor(),
            request.getMonitoringMode(),
            timestamps,
            request.getRequestedParameters().getClientHandle(),
            0.0,
            revisedParameters.revisedQueueSize(),
            request.getRequestedParameters().getDiscardOldest());

    monitoredEventItem.installFilter(filter);

    return monitoredEventItem;
  }

  /**
   * Create a monitored item, dispatching to the appropriate specialized method based on the
   * response type. Pattern matches on AttributesResponse to route to event items or data items. For
   * AnalogItemType nodes with EURange, sets the euRange on the MonitoredDataItem to enable Percent
   * Deadband filtering.
   */
  private BaseMonitoredItem<?> createMonitoredItem(
      MonitoredItemCreateRequest request,
      Subscription subscription,
      TimestampsToReturn timestamps,
      AttributesResponse attributeResponse)
      throws UaException {

    AttributeId attributeId =
        AttributeId.from(request.getItemToMonitor().getAttributeId())
            .orElseThrow(() -> new UaException(StatusCodes.Bad_AttributeIdInvalid));

    if (attributeResponse instanceof NegativeResponse negativeResponse) {
      throw new UaException(negativeResponse.statusCode());
    } else if (attributeResponse instanceof AnalogItemAttributes analogItemAttributes) {
      // AnalogItemAttributes should only be received for Value attribute requests.
      // This is guaranteed by the request splitting logic in createMonitoredItems().
      if (attributeId != AttributeId.Value) {
        throw new IllegalStateException(
            "AnalogItemAttributes received for non-Value attribute: " + attributeId);
      }

      MonitoringAttributes monitoringAttributes = analogItemAttributes.monitoringAttributes();
      Range euRange = analogItemAttributes.euRange();

      if (euRange == null) {
        throw new UaException(
            StatusCodes.Bad_MonitoredItemFilterUnsupported,
            "Percent Deadband requires AnalogItemType with valid EURange property");
      }

      return createMonitoredDataItem(
          request, subscription, timestamps, attributeId, monitoringAttributes, euRange);
    } else if (attributeResponse instanceof MonitoringAttributes monitoringAttributes) {
      if (attributeId == AttributeId.EventNotifier) {
        return createMonitoredEventItem(request, subscription, timestamps, monitoringAttributes);
      } else {
        return createMonitoredDataItem(
            request, subscription, timestamps, attributeId, monitoringAttributes, null);
      }
    } else {
      throw new UaException(StatusCodes.Bad_InternalError, "Unexpected AttributesResponse type");
    }
  }

  private MonitoringFilter validateDataItemFilter(
      Object filterObject, AttributeId attributeId, MonitoringAttributes monitoringAttributes)
      throws UaException {

    if (filterObject instanceof MonitoringFilter) {
      if (filterObject instanceof DataChangeFilter filter) {
        DeadbandType deadbandType = DeadbandType.from(filter.getDeadbandType().intValue());

        if (deadbandType == null) {
          throw new UaException(StatusCodes.Bad_DeadbandFilterInvalid);
        }

        // Percent Deadband is now supported for AnalogItemType nodes

        if ((deadbandType == DeadbandType.Absolute || deadbandType == DeadbandType.Percent)
            && attributeId != AttributeId.Value) {
          // Absolute deadband is only allowed for Value attributes
          throw new UaException(StatusCodes.Bad_FilterNotAllowed);
        }

        if (deadbandType != DeadbandType.None) {
          NodeId dataTypeId = monitoringAttributes.dataType();
          if (dataTypeId == null) {
            dataTypeId = NodeId.NULL_VALUE;
          }

          if (!NodeIds.Number.equals(dataTypeId)
              && !server.getDataTypeTree().isSubtypeOf(dataTypeId, NodeIds.Number)) {
            throw new UaException(StatusCodes.Bad_FilterNotAllowed);
          }
        }

        return filter;
      } else if (filterObject instanceof EventFilter) {
        throw new UaException(StatusCodes.Bad_FilterNotAllowed);
      } else {
        // AggregateFilter or some future unimplemented filter
        throw new UaException(StatusCodes.Bad_MonitoredItemFilterUnsupported);
      }
    } else {
      throw new UaException(StatusCodes.Bad_MonitoredItemFilterInvalid);
    }
  }

  private EventFilter validateEventItemFilter(Object filterObject) throws UaException {
    if (filterObject instanceof MonitoringFilter) {
      if (!(filterObject instanceof EventFilter)) {
        throw new UaException(StatusCodes.Bad_FilterNotAllowed);
      }
      return (EventFilter) filterObject;
    } else {
      throw new UaException(StatusCodes.Bad_MonitoredItemFilterInvalid);
    }
  }

  public ModifyMonitoredItemsResponse modifyMonitoredItems(
      ServiceRequestContext context, ModifyMonitoredItemsRequest request) throws UaException {

    UInteger subscriptionId = request.getSubscriptionId();
    Subscription subscription = subscriptions.get(subscriptionId);
    TimestampsToReturn timestamps = request.getTimestampsToReturn();
    MonitoredItemModifyRequest[] itemsToModify = request.getItemsToModify();

    if (subscription == null) {
      throw new UaException(StatusCodes.Bad_SubscriptionIdInvalid);
    }
    if (timestamps == null) {
      throw new UaException(StatusCodes.Bad_TimestampsToReturnInvalid);
    }
    if (itemsToModify == null || itemsToModify.length == 0) {
      throw new UaException(StatusCodes.Bad_NothingToDo);
    }
    if (exceedsMaxMonitoredItemsPerCall(itemsToModify.length)) {
      throw new UaException(StatusCodes.Bad_TooManyOperations);
    }

    List<NodeId> nodeIds =
        Stream.of(itemsToModify)
            .map(item -> {
              UInteger itemId = item.getMonitoredItemId();
              BaseMonitoredItem<?> monitoredItem = subscription.getMonitoredItems().get(itemId);
              return monitoredItem != null
                  ? monitoredItem.getReadValueId().getNodeId()
                  : NodeId.NULL_VALUE;
            })
            .filter(NodeId::isNotNull)
            .collect(toList());

    Map<NodeId, AttributesResponse> attributesMap = readMonitoringAttributes(nodeIds);

    MonitoredItemModifyResult[] modifyResults = new MonitoredItemModifyResult[itemsToModify.length];

    // Let the AddressSpace revise parameters outside the lock. A transfer may finish during
    // those calls, so commit the whole batch only after checking ownership again.
    var changes = new ItemModification[itemsToModify.length];
    for (int i = 0; i < itemsToModify.length; i++) {
      try {
        changes[i] = prepareModification(itemsToModify[i], subscription, attributesMap);
      } catch (UaException e) {
        modifyResults[i] =
            new MonitoredItemModifyResult(e.getStatusCode(), 0.0, UInteger.MIN, null);
      }
    }

    var monitoredItems = new ArrayList<BaseMonitoredItem<?>>();
    synchronized (subscription) {
      if (!isStillOwned(subscription)) {
        throw new UaException(StatusCodes.Bad_SubscriptionIdInvalid);
      }

      for (int i = 0; i < changes.length; i++) {
        ItemModification change = changes[i];
        if (change == null) {
          continue;
        }

        try {
          BaseMonitoredItem<?> item = change.item();
          if (subscription.getMonitoredItems().get(item.getId()) != item) {
            throw new UaException(StatusCodes.Bad_MonitoredItemIdInvalid);
          }

          change.apply(timestamps);
          monitoredItems.add(item);
          modifyResults[i] =
              new MonitoredItemModifyResult(
                  StatusCode.GOOD,
                  item.getSamplingInterval(),
                  uint(item.getQueueSize()),
                  item.getFilterResult());
        } catch (UaException e) {
          modifyResults[i] =
              new MonitoredItemModifyResult(e.getStatusCode(), 0.0, UInteger.MIN, null);
        }
      }

      subscription.resetLifetimeCounter();
    }

    /*
     * Notify AddressSpaces of the items we just modified.
     */

    byMonitoredItemType(
        monitoredItems,
        dataItems -> server.getAddressSpaceManager().onDataItemsModified(dataItems),
        eventItems -> server.getAddressSpaceManager().onEventItemsModified(eventItems));

    /*
     * AddressSpaces have been notified; send the response.
     */

    ResponseHeader header = createResponseHeader(request);

    return new ModifyMonitoredItemsResponse(header, modifyResults, new DiagnosticInfo[0]);
  }

  private record ItemModification(
      BaseMonitoredItem<?> item,
      MonitoringParameters parameters,
      double samplingInterval,
      MonitoringFilter filter,
      UInteger queueSize,
      @Nullable Range euRange) {

    void apply(TimestampsToReturn timestamps) throws UaException {
      if (euRange != null && item instanceof MonitoredDataItem dataItem) {
        dataItem.setEuRange(euRange);
      }

      item.modify(
          timestamps,
          parameters.getClientHandle(),
          samplingInterval,
          filter,
          queueSize,
          parameters.getDiscardOldest());
    }
  }

  private ItemModification prepareModification(
      MonitoredItemModifyRequest request,
      Subscription subscription,
      Map<NodeId, AttributesResponse> attributeResponses)
      throws UaException {

    UInteger itemId = request.getMonitoredItemId();
    MonitoringParameters parameters = request.getRequestedParameters();

    BaseMonitoredItem<?> monitoredItem = subscription.getMonitoredItems().get(itemId);

    if (monitoredItem == null) {
      throw new UaException(StatusCodes.Bad_MonitoredItemIdInvalid);
    }

    NodeId nodeId = monitoredItem.getReadValueId().getNodeId();
    AttributeId attributeId =
        AttributeId.from(monitoredItem.getReadValueId().getAttributeId())
            .orElseThrow(() -> new UaException(StatusCodes.Bad_AttributeIdInvalid));

    MonitoringAttributes monitoringAttributes;
    AttributesResponse response = attributeResponses.get(nodeId);
    if (response instanceof NegativeResponse negativeResponse) {
      throw new UaException(negativeResponse.statusCode());
    } else {
      monitoringAttributes = (MonitoringAttributes) response;
    }

    if (attributeId == AttributeId.EventNotifier) {
      EventFilter filter;

      try {
        ExtensionObject filterXo = request.getRequestedParameters().getFilter();

        if (filterXo == null || filterXo.isNull()) {
          throw new UaException(StatusCodes.Bad_MonitoredItemFilterInvalid);
        }

        Object filterObject = filterXo.decode(server.getStaticEncodingContext());

        filter = validateEventItemFilter(filterObject);
      } catch (UaSerializationException e) {
        LOGGER.debug("error decoding MonitoringFilter", e);

        throw new UaException(StatusCodes.Bad_MonitoredItemFilterInvalid, e);
      }

      RevisedEventItemParameters revisedParameters;

      try {
        revisedParameters =
            server
                .getAddressSpaceManager()
                .onModifyEventItem(monitoredItem.getReadValueId(), parameters.getQueueSize());
      } catch (Throwable t) {
        throw new UaException(StatusCodes.Bad_InternalError, t);
      }

      return new ItemModification(
          monitoredItem,
          parameters,
          monitoredItem.getSamplingInterval(),
          new SessionFilterContext(server, session).validate(filter),
          revisedParameters.revisedQueueSize(),
          null);
    } else {
      MonitoringFilter filter = MonitoredDataItem.DEFAULT_FILTER;
      Range euRange = null;

      try {
        ExtensionObject filterXo = request.getRequestedParameters().getFilter();

        if (filterXo != null && !filterXo.isNull()) {
          Object filterObject = filterXo.decode(server.getStaticEncodingContext());

          filter = validateDataItemFilter(filterObject, attributeId, monitoringAttributes);

          // If Percent Deadband is requested and the item doesn't have euRange yet, read it from
          // the address space.
          if (filterObject instanceof DataChangeFilter dataChangeFilter
              && monitoredItem instanceof MonitoredDataItem dataItem
              && attributeId == AttributeId.Value) {
            DeadbandType deadbandType =
                DeadbandType.from(dataChangeFilter.getDeadbandType().intValue());

            if (deadbandType == DeadbandType.Percent && dataItem.getEuRange() == null) {
              // Read AnalogItemAttributes to get EURange
              Map<NodeId, AttributesResponse> analogAttrs =
                  readAnalogItemAttributes(List.of(nodeId));
              AttributesResponse analogResponse = analogAttrs.get(nodeId);

              if (analogResponse instanceof AnalogItemAttributes analogItemAttributes) {
                euRange = analogItemAttributes.euRange();
                if (euRange == null) {
                  throw new UaException(
                      StatusCodes.Bad_MonitoredItemFilterUnsupported,
                      "Percent Deadband requires AnalogItemType with valid EURange property");
                }
              } else if (analogResponse instanceof NegativeResponse negResp) {
                throw new UaException(negResp.statusCode());
              } else {
                // Node is not AnalogItemType
                throw new UaException(
                    StatusCodes.Bad_MonitoredItemFilterUnsupported,
                    "Percent Deadband requires AnalogItemType with valid EURange property");
              }
            }
          }
        }
      } catch (UaSerializationException e) {
        LOGGER.debug("error decoding MonitoringFilter", e);

        throw new UaException(StatusCodes.Bad_MonitoredItemFilterInvalid, e);
      }

      Double minimumSamplingInterval = monitoringAttributes.minimumSamplingInterval();
      if (minimumSamplingInterval == null) {
        minimumSamplingInterval = server.getConfig().getLimits().getMinSupportedSampleRate();
      }

      double requestedSamplingInterval =
          getSamplingInterval(
              subscription,
              minimumSamplingInterval,
              request.getRequestedParameters().getSamplingInterval());

      UInteger requestedQueueSize = parameters.getQueueSize();

      RevisedDataItemParameters revisedParameters;

      try {
        revisedParameters =
            server
                .getAddressSpaceManager()
                .onModifyDataItem(
                    monitoredItem.getReadValueId(), requestedSamplingInterval, requestedQueueSize);
      } catch (Throwable t) {
        throw new UaException(StatusCodes.Bad_InternalError, t);
      }

      return new ItemModification(
          monitoredItem,
          parameters,
          revisedParameters.revisedSamplingInterval(),
          filter,
          revisedParameters.revisedQueueSize(),
          euRange);
    }
  }

  private double getSamplingInterval(
      Subscription subscription, Double minimumSamplingInterval, Double requestedSamplingInterval) {

    double samplingInterval = requestedSamplingInterval;

    if (requestedSamplingInterval < 0) {
      samplingInterval = subscription.getPublishingInterval();
    } else if (requestedSamplingInterval == 0) {
      if (minimumSamplingInterval < 0) {
        // Node has no opinion on the sampling interval (indeterminate)
        samplingInterval = subscription.getPublishingInterval();
      } else if (minimumSamplingInterval == 0) {
        // Node allows report-by-exception
        samplingInterval = minimumSamplingInterval;
      } else if (minimumSamplingInterval > 0) {
        // Node has a defined minimum sampling interval, use that
        // because requested rate of 0 means "fastest practical rate"
        samplingInterval = minimumSamplingInterval;
      }
    } else {
      if (requestedSamplingInterval < minimumSamplingInterval) {
        samplingInterval = minimumSamplingInterval;
      }
    }

    double minSupportedSampleRate = server.getConfig().getLimits().getMinSupportedSampleRate();
    double maxSupportedSampleRate = server.getConfig().getLimits().getMaxSupportedSampleRate();

    if (samplingInterval < minSupportedSampleRate) {
      samplingInterval = minSupportedSampleRate;
    }
    if (samplingInterval > maxSupportedSampleRate) {
      samplingInterval = maxSupportedSampleRate;
    }

    return samplingInterval;
  }

  private Map<NodeId, AttributesResponse> readMonitoringAttributes(List<NodeId> nodeIds) {
    List<ReadValueId> readValueIds =
        nodeIds.stream()
            .distinct()
            .flatMap(nodeId -> {
              Function<AttributeId, ReadValueId> f =
                  id -> new ReadValueId(nodeId, id.uid(), null, QualifiedName.NULL_VALUE);

              return Stream.of(
                  f.apply(AttributeId.NodeClass),
                  f.apply(AttributeId.EventNotifier),
                  f.apply(AttributeId.DataType),
                  f.apply(AttributeId.MinimumSamplingInterval));
            })
            .collect(toList());

    var context = new ReadContext(server, session);

    List<DataValue> values =
        server
            .getAddressSpaceManager()
            .read(context, 0.0, TimestampsToReturn.Neither, readValueIds);

    var attributesMap = new HashMap<NodeId, AttributesResponse>();

    for (int i = 0; i < values.size(); i += 4) {
      NodeId nodeId = readValueIds.get(i).getNodeId();

      DataValue dv0 = values.get(i);
      if (dv0.statusCode().isBad()) {
        attributesMap.put(nodeId, new NegativeResponse(dv0.statusCode()));
      } else {
        Object v0 = dv0.value().value();
        Object v1 = values.get(i + 1).value().value();
        Object v2 = values.get(i + 2).value().value();
        Object v3 = values.get(i + 3).value().value();

        NodeClass nodeClass = (NodeClass) v0;
        NodeId dataType = null;
        UByte eventNotifier = null;
        Double minimumSamplingInterval = null;

        if (v1 instanceof UByte b) {
          eventNotifier = b;
        }
        if (v2 instanceof NodeId id) {
          dataType = id;
        }
        if (v3 instanceof Double d) {
          minimumSamplingInterval = d;
        }

        var attributes =
            new MonitoringAttributes(nodeClass, eventNotifier, dataType, minimumSamplingInterval);

        attributesMap.put(nodeId, attributes);
      }
    }

    return attributesMap;
  }

  /**
   * Read monitoring attributes plus AnalogItem-specific metadata for nodes with Percent Deadband
   * filters. This extended read includes TypeDefinition lookup and EURange property reading, which
   * are only needed when the client explicitly requests Percent Deadband filtering. Combining these
   * reads avoids the overhead for the common case where Percent Deadband isn't used.
   *
   * @param nodeIds the nodes to read attributes for.
   * @return map of nodeId to AttributesResponse (AnalogItemAttributes if AnalogItemType, else
   *     MonitoringAttributes).
   */
  private Map<NodeId, AttributesResponse> readAnalogItemAttributes(List<NodeId> nodeIds) {
    Map<NodeId, AttributesResponse> basicAttributes = readMonitoringAttributes(nodeIds);

    List<NodeId> distinctNodeIds = nodeIds.stream().distinct().toList();
    Map<NodeId, NodeId> typeDefinitions = readTypeDefinitions(distinctNodeIds);

    var analogItemNodeIds = new ArrayList<NodeId>();
    for (var entry : typeDefinitions.entrySet()) {
      if (isAnalogItemType(entry.getValue())) {
        analogItemNodeIds.add(entry.getKey());
      }
    }

    Map<NodeId, Range> euRanges = readEURanges(analogItemNodeIds);

    var result = new HashMap<NodeId, AttributesResponse>();

    for (NodeId nodeId : nodeIds) {
      AttributesResponse attrs = basicAttributes.get(nodeId);
      Range euRange = euRanges.get(nodeId);

      if (attrs instanceof MonitoringAttributes monitoringAttrs) {
        result.put(nodeId, new AnalogItemAttributes(monitoringAttrs, euRange));
      } else if (attrs instanceof NegativeResponse negResp) {
        result.put(nodeId, negResp);
      }
    }

    return result;
  }

  /**
   * Read TypeDefinition NodeIds for multiple nodes via bulk browse operation.
   *
   * @param nodeIds the nodes to read TypeDefinitions for.
   * @return map of nodeId to typeDefinitionId (null if not found).
   */
  private Map<NodeId, NodeId> readTypeDefinitions(List<NodeId> nodeIds) {
    var browseDescriptions =
        nodeIds.stream()
            .map(nodeId ->
                new BrowseDescription(
                    nodeId,
                    BrowseDirection.Forward,
                    NodeIds.HasTypeDefinition,
                    false,
                    uint(NodeClass.ObjectType.getValue() | NodeClass.VariableType.getValue()),
                    uint(BrowseResultMask.None.getValue())))
            .toArray(BrowseDescription[]::new);

    var browseRequest =
        new BrowseRequest(
            new RequestHeader(
                NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(0), null),
            new ViewDescription(NodeId.NULL_VALUE, DateTime.NULL_VALUE, uint(0)),
            uint(0),
            browseDescriptions);

    List<BrowseResult> results =
        BrowseHelper.browse(server, () -> Optional.of(session), browseRequest);

    var typeDefinitions = new HashMap<NodeId, NodeId>();

    for (int i = 0; i < results.size(); i++) {
      BrowseResult result = results.get(i);
      if (result.getStatusCode().isGood() && result.getReferences() != null) {
        ReferenceDescription[] references = result.getReferences();
        if (references.length > 0) {
          Optional<NodeId> targetId =
              references[0].getNodeId().toNodeId(server.getNamespaceTable());
          if (targetId.isPresent()) {
            typeDefinitions.put(nodeIds.get(i), targetId.get());
          }
        }
      }
    }

    return typeDefinitions;
  }

  /**
   * Check if the type identified by {@code typeDefinitionId} is AnalogItemType or a subtype. Uses
   * the server's VariableTypeTree, which handles caching internally.
   *
   * @param typeDefinitionId the TypeDefinition NodeId to check.
   * @return true if typeDefId is AnalogItemType or a subtype.
   */
  private boolean isAnalogItemType(NodeId typeDefinitionId) {
    return typeDefinitionId.equals(NodeIds.AnalogItemType)
        || server.getVariableTypeTree().isSubtypeOf(typeDefinitionId, NodeIds.AnalogItemType);
  }

  /**
   * Read EURange properties for multiple AnalogItem nodes in bulk.
   *
   * @param analogItemNodeIds nodes that are AnalogItemType.
   * @return map of nodeId to Range (null if EURange not found).
   */
  private Map<NodeId, Range> readEURanges(List<NodeId> analogItemNodeIds) {
    if (analogItemNodeIds.isEmpty()) {
      return Collections.emptyMap();
    }

    var browsePaths =
        analogItemNodeIds.stream().map(this::createEURangeBrowsePath).toArray(BrowsePath[]::new);

    var request =
        new TranslateBrowsePathsToNodeIdsRequest(
            new RequestHeader(
                NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(0), null),
            browsePaths);

    TranslateBrowsePathsToNodeIdsResponse response;
    try {
      var helper = new BrowsePathsHelper(() -> Optional.of(session), server);
      response = helper.translateBrowsePaths(request);
    } catch (UaException e) {
      LOGGER.warn("Failed to translate EURange browse paths", e);
      return Collections.emptyMap();
    }

    var euRangeNodeIds = new ArrayList<NodeId>();
    var nodeIdMapping = new HashMap<Integer, NodeId>();

    for (int i = 0; i < Objects.requireNonNull(response.getResults()).length; i++) {
      BrowsePathResult result = response.getResults()[i];
      if (result.getStatusCode().isGood()
          && Objects.requireNonNull(result.getTargets()).length > 0) {
        BrowsePathTarget target = result.getTargets()[0];
        Optional<NodeId> euRangeNodeId = target.getTargetId().toNodeId(server.getNamespaceTable());
        if (euRangeNodeId.isPresent()) {
          nodeIdMapping.put(euRangeNodeIds.size(), analogItemNodeIds.get(i));
          euRangeNodeIds.add(euRangeNodeId.get());
        }
      }
    }

    if (euRangeNodeIds.isEmpty()) {
      return Collections.emptyMap();
    }

    List<ReadValueId> readValueIds =
        euRangeNodeIds.stream()
            .map(id -> new ReadValueId(id, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE))
            .toList();

    var context = new ReadContext(server, session);
    List<DataValue> values =
        server
            .getAddressSpaceManager()
            .read(context, 0.0, TimestampsToReturn.Neither, readValueIds);

    var euRanges = new HashMap<NodeId, Range>();
    for (int i = 0; i < values.size(); i++) {
      DataValue value = values.get(i);
      if (value.getStatusCode().isGood() && value.getValue().isNotNull()) {
        Object rangeObj = value.getValue().getValue();
        if (rangeObj instanceof Range range) {
          NodeId originalNodeId = nodeIdMapping.get(i);
          euRanges.put(originalNodeId, range);
        }
      }
    }

    return euRanges;
  }

  private BrowsePath createEURangeBrowsePath(NodeId startNodeId) {
    var element = new RelativePathElement(NodeIds.HasProperty, false, true, EU_RANGE_BROWSE_NAME);

    return new BrowsePath(startNodeId, new RelativePath(new RelativePathElement[] {element}));
  }

  public CompletableFuture<DeleteMonitoredItemsResponse> deleteMonitoredItems(
      ServiceRequestContext context, DeleteMonitoredItemsRequest request) {

    UInteger subscriptionId = request.getSubscriptionId();
    Subscription subscription = subscriptions.get(subscriptionId);
    UInteger[] itemsToDelete = request.getMonitoredItemIds();

    if (subscription == null) {
      return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
    }
    if (itemsToDelete == null || itemsToDelete.length == 0) {
      return failedUaFuture(StatusCodes.Bad_NothingToDo);
    }
    if (exceedsMaxMonitoredItemsPerCall(itemsToDelete.length)) {
      return failedUaFuture(StatusCodes.Bad_TooManyOperations);
    }

    var deleteResults = new StatusCode[itemsToDelete.length];
    var deletedItems = new ArrayList<BaseMonitoredItem<?>>(itemsToDelete.length);
    Set<UInteger> deletedItemIds = new HashSet<>();

    synchronized (subscription) {
      // The Subscription may have moved to another Session, been deleted, or expired since the
      // lookup above. Its items are then the other Session's, or have already been counted out
      // and reported. Answer as if the request had arrived afterwards.
      if (!isStillOwned(subscription)) {
        return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
      }

      for (int i = 0; i < itemsToDelete.length; i++) {
        UInteger itemId = itemsToDelete[i];
        BaseMonitoredItem<?> item = subscription.getMonitoredItems().get(itemId);

        if (item == null) {
          deleteResults[i] = new StatusCode(StatusCodes.Bad_MonitoredItemIdInvalid);
        } else {
          if (deletedItemIds.add(itemId)) {
            deletedItems.add(item);

            monitoredItemCount.decrementAndGet();
            server.getMonitoredItemCount().decrementAndGet();
          }

          deleteResults[i] = StatusCode.GOOD;
        }
      }

      subscription.removeMonitoredItems(deletedItems);
    }

    /*
     * Notify AddressSpaces of the items that have been deleted.
     */

    notifyItemsDeleted(subscription, deletedItems);

    /*
     * Build and return results.
     */

    ResponseHeader header = createResponseHeader(request);

    var response = new DeleteMonitoredItemsResponse(header, deleteResults, new DiagnosticInfo[0]);

    return CompletableFuture.completedFuture(response);
  }

  public CompletableFuture<SetMonitoringModeResponse> setMonitoringMode(
      ServiceRequestContext context, SetMonitoringModeRequest request) {

    UInteger subscriptionId = request.getSubscriptionId();
    Subscription subscription = subscriptions.get(subscriptionId);
    UInteger[] itemsToModify = request.getMonitoredItemIds();

    if (subscription == null) {
      return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
    }
    if (itemsToModify == null || itemsToModify.length == 0) {
      return failedUaFuture(StatusCodes.Bad_NothingToDo);
    }
    if (exceedsMaxMonitoredItemsPerCall(itemsToModify.length)) {
      return failedUaFuture(StatusCodes.Bad_TooManyOperations);
    }

    /*
     * Set MonitoringMode on each monitored item, if it exists.
     */

    MonitoringMode monitoringMode = request.getMonitoringMode();
    var results = new StatusCode[itemsToModify.length];
    var modified = new ArrayList<MonitoredItem>(itemsToModify.length);

    synchronized (subscription) {
      if (!isStillOwned(subscription)) {
        return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
      }

      for (int i = 0; i < itemsToModify.length; i++) {
        UInteger itemId = itemsToModify[i];
        BaseMonitoredItem<?> item = subscription.getMonitoredItems().get(itemId);

        if (item != null) {
          item.setMonitoringMode(monitoringMode);

          modified.add(item);

          results[i] = StatusCode.GOOD;
        } else {
          results[i] = new StatusCode(StatusCodes.Bad_MonitoredItemIdInvalid);
        }
      }
    }

    /*
     * Toggle EventNotifier registration for EventItems whose sampling state changed with the
     * MonitoringMode.
     */

    for (MonitoredItem item : modified) {
      if (item instanceof EventItem eventItem) {
        updateEventRegistration(subscription, eventItem);
      }
    }

    /*
     * Notify the server's DataItemListeners and then the AddressSpaces of the items whose
     * MonitoringMode has been modified.
     */

    List<DataItem> modifiedDataItems =
        modified.stream().filter(DataItem.class::isInstance).map(DataItem.class::cast).toList();

    if (!modifiedDataItems.isEmpty()) {
      server.getDataItemListener().onMonitoringModeChanged(modifiedDataItems);
    }

    server.getAddressSpaceManager().onMonitoringModeChanged(modified);

    /*
     * Build and return results.
     */

    ResponseHeader header = createResponseHeader(request);

    var response = new SetMonitoringModeResponse(header, results, new DiagnosticInfo[0]);

    return CompletableFuture.completedFuture(response);
  }

  public CompletableFuture<PublishResponse> publish(
      ServiceRequestContext context, PublishRequest request) {

    if (session.isClosed()) {
      return failedUaFuture(StatusCodes.Bad_SessionClosed);
    }

    // ActivateSession may have moved the Session to another SecureChannel since getSession checked
    // this request's channel. Part 4 §5.7.3.1: reject it before it acknowledges anything or takes
    // a transfer status change meant for the client.
    if (context.getSecureChannel().getChannelId() != session.getSecureChannelId()) {
      return failedUaFuture(StatusCodes.Bad_SecureChannelIdInvalid);
    }

    SubscriptionAcknowledgement[] acknowledgements = request.getSubscriptionAcknowledgements();

    StatusCode[] results;

    if (acknowledgements != null) {
      results = new StatusCode[acknowledgements.length];

      for (int i = 0; i < acknowledgements.length; i++) {
        SubscriptionAcknowledgement acknowledgement = acknowledgements[i];

        UInteger sequenceNumber = acknowledgement.getSequenceNumber();
        UInteger subscriptionId = acknowledgement.getSubscriptionId();

        Subscription subscription = subscriptions.get(subscriptionId);

        if (subscription == null) {
          LOGGER.debug(
              "Can't acknowledge sequenceNumber={} on subscriptionId={}; id not valid for this"
                  + " session",
              sequenceNumber,
              subscriptionId);
          results[i] = new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid);
        } else {
          LOGGER.debug(
              "Acknowledging sequenceNumber={} on subscriptionId={}",
              sequenceNumber,
              subscriptionId);
          synchronized (subscription) {
            // Only the owner may retire a message the next client can still Republish.
            results[i] =
                isStillOwned(subscription)
                    ? subscription.acknowledge(sequenceNumber)
                    : new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid);
          }
        }
      }
    } else {
      results = new StatusCode[0];
    }

    PendingPublish pending = new PendingPublish(context, request, results);
    publishQueue.addRequest(pending);

    return pending.responseFuture;
  }

  public CompletableFuture<RepublishResponse> republish(RepublishRequest request) {
    if (subscriptions.isEmpty()) {
      return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
    }

    UInteger subscriptionId = request.getSubscriptionId();
    Subscription subscription = subscriptions.get(subscriptionId);

    if (subscription == null) {
      return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
    }

    UInteger sequenceNumber = request.getRetransmitSequenceNumber();
    NotificationMessage notificationMessage;

    synchronized (subscription) {
      // A transfer may have moved the Subscription since the lookup above. Its kept messages
      // are then the new Session's, whatever it has made available for itself.
      if (!isStillOwned(subscription)) {
        return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
      }

      notificationMessage = subscription.republish(sequenceNumber);
    }

    if (notificationMessage == null) {
      return failedUaFuture(StatusCodes.Bad_MessageNotAvailable);
    }

    ResponseHeader header = createResponseHeader(request);
    var response = new RepublishResponse(header, notificationMessage);

    return CompletableFuture.completedFuture(response);
  }

  public CompletableFuture<SetTriggeringResponse> setTriggering(
      ServiceRequestContext context, SetTriggeringRequest request) {

    UInteger subscriptionId = request.getSubscriptionId();
    Subscription subscription = subscriptions.get(subscriptionId);

    if (subscription == null) {
      return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
    }

    UInteger triggerId = request.getTriggeringItemId();
    UInteger[] linksToAdd = requireNonNullElse(request.getLinksToAdd(), new UInteger[0]);
    UInteger[] linksToRemove = requireNonNullElse(request.getLinksToRemove(), new UInteger[0]);

    if (linksToAdd.length == 0 && linksToRemove.length == 0) {
      return failedUaFuture(StatusCodes.Bad_NothingToDo);
    }
    if (exceedsMaxMonitoredItemsPerCall((long) linksToAdd.length + linksToRemove.length)) {
      return failedUaFuture(StatusCodes.Bad_TooManyOperations);
    }

    StatusCode[] addResults;
    StatusCode[] removeResults;

    synchronized (subscription) {
      if (!isStillOwned(subscription)) {
        return failedUaFuture(StatusCodes.Bad_SubscriptionIdInvalid);
      }

      Map<UInteger, BaseMonitoredItem<?>> itemsById = subscription.getMonitoredItems();

      BaseMonitoredItem<?> triggerItem = itemsById.get(triggerId);
      if (triggerItem == null) {
        return failedUaFuture(StatusCodes.Bad_MonitoredItemIdInvalid);
      }

      removeResults =
          Stream.of(linksToRemove)
              .map(linkedItemId -> {
                BaseMonitoredItem<?> item = itemsById.get(linkedItemId);
                if (item != null) {
                  if (triggerItem.getTriggeredItems().remove(linkedItemId) != null) {
                    return StatusCode.GOOD;
                  } else {
                    return new StatusCode(StatusCodes.Bad_MonitoredItemIdInvalid);
                  }
                } else {
                  return new StatusCode(StatusCodes.Bad_MonitoredItemIdInvalid);
                }
              })
              .toArray(StatusCode[]::new);

      addResults =
          Stream.of(linksToAdd)
              .map(linkedItemId -> {
                BaseMonitoredItem<?> linkedItem = itemsById.get(linkedItemId);
                if (linkedItem != null) {
                  triggerItem.getTriggeredItems().put(linkedItemId, linkedItem);
                  return StatusCode.GOOD;
                } else {
                  return new StatusCode(StatusCodes.Bad_MonitoredItemIdInvalid);
                }
              })
              .toArray(StatusCode[]::new);
    }

    var response =
        new SetTriggeringResponse(
            createResponseHeader(request),
            addResults,
            new DiagnosticInfo[0],
            removeResults,
            new DiagnosticInfo[0]);

    return CompletableFuture.completedFuture(response);
  }

  /**
   * Close this manager with its Session: answer the outstanding Publish requests, and delete the
   * Session's Subscriptions or let go of them.
   *
   * <p>The Session takes no more Subscriptions from the first step of the close. A
   * CreateSubscription or a transfer that reaches it later is refused, and a Subscription that it
   * took just before is dealt with like the ones the Session already had.
   *
   * <p>A transfer may be moving a Subscription to this Session, which does not list it yet. The
   * transfer holds the Subscription's lock, and it can be waiting for this close: the close can run
   * on the transfer's own thread, from a callback inside the move, or the transfer can be closing a
   * Session that this thread is moving a Subscription to. So the close never waits for an arrival.
   * It calls nothing on one either, since any method of a Subscription can take its lock. A close
   * that deletes the Session's Subscriptions takes each arrival off the server at its first step,
   * before it answers the Publish requests, so no callback and no other transfer can find it. The
   * transfer that is moving the Subscription deletes it when its move ends, or puts it back if the
   * move ended before the old Session gave the Subscription up and the Subscription is still alive.
   *
   * <p>A Subscription that fails to close is deleted and reported like the others, and the close
   * completes before the failure is thrown.
   *
   * @param deleteSubscriptions {@code true} to delete the Session's Subscriptions; {@code false} to
   *     leave them on the server, where another Session can transfer them until their lifetime runs
   *     out.
   * @throws RuntimeException the first failure of a Subscription to close, with those of later
   *     Subscriptions suppressed in it. The Session's Subscriptions are deleted nevertheless.
   */
  public void sessionClosed(boolean deleteSubscriptions) {
    List<Subscription> listed;

    synchronized (admissionLock) {
      closed = true;
      deleteOnClose = deleteSubscriptions;

      listed = new ArrayList<>(subscriptions.values());

      if (deleteSubscriptions) {
        // The thread that is moving an arrival here holds its lock, and may be waiting for
        // this close. Off the server, nothing can transfer the arrival, and its move deletes
        // it. This is done under the admission lock so that the move, which reads the close
        // under the same lock as it ends, knows whether its Subscription was taken off.
        arriving.forEach(this::withdraw);
      }
    }

    // Outstanding Publish requests belong to this Session even when its Subscriptions survive.
    Runnable sendFaults = publishQueue.close();
    var deleted = new LinkedHashMap<Subscription, List<BaseMonitoredItem<?>>>();

    try {
      if (deleteSubscriptions) {
        // A fault callback can try to transfer any of these Subscriptions to another Session.
        // Delete all of them before running the first callback. One that a transfer has already
        // moved belongs to the other Session now, and stays as it is. One that fails to close
        // is deleted like the others, and does not keep the rest from being deleted.
        RuntimeException failure = null;

        for (Subscription s : listed) {
          Deletion deletion = deleteIfStillOwned(s, true);

          if (deletion != null) {
            deleted.put(s, deletion.items());
            failure = firstOf(failure, deletion.failure());
          }
        }

        // The faults are sent and the deletions reported below before the failure goes on.
        if (failure != null) {
          throw failure;
        }
      }
    } finally {
      try {
        sendFaults.run();
      } finally {
        if (deleteSubscriptions) {
          deleted.forEach(this::afterSessionDeleted);
        } else {
          // A Subscription that was not deleted stays on the server, where another Session can
          // transfer it until its lifetime runs out.
          subscriptions.clear();
        }
      }
    }
  }

  /**
   * Take {@code subscription} off the server, if it is the one that the server has under {@code
   * subscriptionId}. Nothing is called on the Subscription, so a closing Session can do this under
   * the admission lock for a Subscription that another thread has locked.
   */
  private void withdraw(UInteger subscriptionId, Subscription subscription) {
    server
        .getSubscriptions()
        .computeIfPresent(
            subscriptionId, (id, registered) -> registered == subscription ? null : registered);
  }

  /**
   * Keep the first of the failures of a close: {@code first} if there is one, with {@code later}
   * attached to it as suppressed, and otherwise {@code later}.
   */
  private static @Nullable RuntimeException firstOf(
      @Nullable RuntimeException first, @Nullable RuntimeException later) {

    if (first == null) {
      return later;
    }

    if (later != null && later != first) {
      first.addSuppressed(later);
    }

    return first;
  }

  /** Report a Subscription that the closing Session deleted, and release its items' quota. */
  private void afterSessionDeleted(
      Subscription subscription, List<BaseMonitoredItem<?>> deletedItems) {

    reportDeleted(subscription, deletedItems);

    monitoredItemCount.getAndUpdate(count -> count - deletedItems.size());
  }

  /**
   * Report a deleted Subscription, and release its items' share of the server's quota. The share of
   * a Session that lists the Subscription is the caller's to release.
   */
  private void reportDeleted(Subscription subscription, List<BaseMonitoredItem<?>> deletedItems) {
    server.getInternalEventBus().post(new SubscriptionDeletedEvent(subscription));

    /*
     * Notify AddressSpaces the items for this subscription are deleted.
     */

    notifyItemsDeleted(subscription, deletedItems);

    server.getMonitoredItemCount().getAndUpdate(count -> count - deletedItems.size());
  }

  /**
   * Move {@code subscription} from the Session that owns it to this Session, as
   * TransferSubscriptions does once it has made its checks.
   *
   * <p>The old Session is told of the transfer and gives the Subscription up, and this Session
   * takes it with its lifetime renewed (Part 4 §5.14.7). The Sessions are told in that order, and
   * this Session lists the Subscription only once it owns it.
   *
   * <p>A Session that has begun to close takes no more Subscriptions, so the transfer is refused
   * before anything changes on the old Session. A Session that begins to close while the
   * Subscription is on its way never lists it. One that keeps its Subscriptions leaves it on the
   * server, as it leaves them. One that deletes them takes it off the server at once, and this
   * method deletes it as the move ends. A Subscription that is deleted this way has left the server
   * when this method returns, which tells the caller that there is nothing to hand over to this
   * Session.
   *
   * <p>That holds for a move that fails as well, when a step of it throws after the old Session
   * gave the Subscription up: the Subscription is deleted, and the failure is thrown. A move that
   * fails earlier has changed nothing, so the Subscription stays with its old Session and is put
   * back on the server.
   *
   * <p>The old Session is told of the transfer before it gives the Subscription up, and can delete
   * the Subscription there, from a callback on this thread. That deletion stands: the Subscription
   * is not moved, deleted again or put back on the server, whether or not the move fails next.
   *
   * <p>The deletion is reported once no lock on the Subscription is held: with the old Session's
   * Publish responses, when the caller's {@link TransferPublishScope} closes, or, if the transfer
   * runs inside one of the Subscription's publishing cycles, at the end of that cycle. A failure of
   * the Subscription to close is thrown there, after the report, and not by this method. It fails
   * the TransferSubscriptions call, or the publishing cycle around it. Where the move itself
   * failed, the scope adds the Subscription's failure to the move's as suppressed.
   *
   * <p>This is a step of the SDK's TransferSubscriptions service, and only that service can call
   * it. The caller holds the Subscription's lock, and has verified under it that the Subscription
   * is on the server and belongs to the Session it expects. It also has a {@link
   * TransferPublishScope} open for the old Session's Publish queue and the Subscription, which
   * holds the old Session's Publish responses back until the caller has released the lock. Only the
   * service can open one. A call that lacks the lock or the scope fails before anything changes, so
   * a response callback never runs under the Subscription's lock, in the middle of the move.
   *
   * @param subscription the {@link Subscription} to move. It belongs to another Session.
   * @param previousUserEpoch the {@linkplain Session#getUserEpoch() user epoch} of the old Session,
   *     read before the caller compared the two Sessions' users.
   * @param userEpoch the user epoch of this Session, read at the same time.
   * @return {@code false} if nothing moved: this Session has begun to close, and nothing has
   *     changed, or the old Session deleted the Subscription as it was told of the transfer, and
   *     the Subscription has left the server.
   * @throws IllegalStateException if the caller does not hold the Subscription's lock, has no
   *     {@link TransferPublishScope} open for the old Session's Publish queue and the Subscription,
   *     or the Subscription already belongs to this Session. Nothing has changed.
   * @throws RuntimeException what a step of the move threw: the old Session's notification, or the
   *     Subscription's setter, which can belong to the application.
   */
  public boolean transferSubscription(
      Subscription subscription, long previousUserEpoch, long userEpoch) {

    if (!Thread.holdsLock(subscription)) {
      throw new IllegalStateException("the Subscription's lock is not held");
    }

    SubscriptionManager source = subscription.getSubscriptionManager();

    if (source == this) {
      throw new IllegalStateException("the Subscription already belongs to this Session");
    }

    if (!TransferPublishScope.isOpenFor(source.publishQueue, subscription)) {
      throw new IllegalStateException("the old Session's Publish responses are not deferred");
    }

    // Read here, under the Subscription's lock. Nothing is called on a Subscription under the
    // admission lock.
    UInteger subscriptionId = subscription.getId();

    synchronized (admissionLock) {
      if (closed) {
        return false;
      }

      arriving.put(subscriptionId, subscription);
    }

    Subscription released = null;
    boolean left = false;
    boolean moved = false;
    boolean deleted;

    try {
      source.sendStatusChangeNotification(
          subscription, new StatusCode(StatusCodes.Good_SubscriptionTransferred));

      // Telling the old Session can run a callback on this thread, which holds the
      // Subscription's lock. If the old Session deleted the Subscription there, it has reported
      // and counted that deletion, and nothing is left to move.
      if (subscription.isClosed()) {
        return false;
      }

      released = source.release(subscriptionId);
      left = true;

      subscription.setSubscriptionManager(this, previousUserEpoch, userEpoch);
      subscription.resetLifetimeCounter();

      moved = true;
    } finally {
      deleted = endArrival(subscriptionId, subscription, source, left, moved);

      if (released != null && !moved && !deleted) {
        watchUnclaimedSubscription(subscription);
      }
    }

    if (deleted) {
      return true;
    }

    monitoredItemCount.addAndGet(subscription.getMonitoredItems().size());

    setClosingStateListener(subscription);

    // The move is complete before anything outside this class hears of it. A listener sees the
    // Subscription leave the old Session before it joins this one.
    if (released != null) {
      server.getInternalEventBus().post(new SubscriptionDeletedEvent(subscription));
    }

    server.getInternalEventBus().post(new SubscriptionCreatedEvent(subscription));

    return true;
  }

  /**
   * The setter threw after release detached the old listener. No Session counts the items now. A
   * later transfer installs its own listener. Otherwise the server still has to release them when
   * the lifetime runs out, whichever Session the setter left the Subscription on.
   */
  private void watchUnclaimedSubscription(Subscription subscription) {
    subscription.setStateListener((s, previous, current) -> {
      if (current == State.Closing) {
        server.getSubscriptions().remove(s.getId(), s);
        s.getSubscriptionManager().getPublishQueue().removeSubscription(s.getId(), s);

        var items = List.copyOf(s.getMonitoredItems().values());
        s.getMonitoredItems().clear();

        Subscription.afterPublishing(s, () -> reportDeleted(s, items));
      }
    });
  }

  /**
   * End the move of {@code subscription} to this Session, however it ended: list the Subscription,
   * or settle it with a Session that began to close during the move.
   *
   * <p>A Session that keeps its Subscriptions as it closes has let go of them, and does not list
   * another. One that deletes them took this one off the server as it began to close, and left the
   * rest to the thread that is moving the Subscription and holds its lock. If the old Session has
   * given the Subscription up, that thread deletes it here, whether or not the move succeeded.
   * Otherwise the move ended before it changed anything, and the Subscription goes back on the
   * server, unless its old Session deleted it meanwhile.
   *
   * @param subscriptionId the Subscription's id, read before the move began.
   * @param subscription the Subscription that was on its way. The caller holds its lock.
   * @param source the manager of the Session that the Subscription came from.
   * @param left whether the old Session has given the Subscription up.
   * @param moved whether the move succeeded, so that the Subscription belongs to this Session.
   * @return whether the Subscription was deleted.
   */
  private boolean endArrival(
      UInteger subscriptionId,
      Subscription subscription,
      SubscriptionManager source,
      boolean left,
      boolean moved) {

    boolean deleting;

    synchronized (admissionLock) {
      arriving.remove(subscriptionId);

      if (moved && !closed) {
        subscriptions.put(subscriptionId, subscription);
      }

      deleting = closed && deleteOnClose;
    }

    if (!deleting) {
      return false;
    }

    if (left) {
      deleteArrival(subscription, source);
    } else if (!subscription.isClosed()) {
      // The Subscription has not left its old Session, and has to be on the server for as long
      // as it lives. One that the old Session deleted meanwhile stays off.
      server.getSubscriptions().putIfAbsent(subscriptionId, subscription);
    }

    return left;
  }

  /**
   * Delete a Subscription whose move to this Session ended after the Session began to close and
   * delete its Subscriptions.
   *
   * <p>The close did not delete it. It does not wait for a Subscription that is on its way, whose
   * lock the moving thread holds, and only took it off the server. That thread deletes the
   * Subscription here, before it releases the lock and the old Session's Publish responses go out:
   * the callback of one could otherwise transfer the Subscription to another Session. No Session
   * lists the Subscription. Its old Session gave it up, and this one never took it.
   *
   * <p>The deletion is reported, and a failure of the Subscription to close is thrown, with those
   * Publish responses, once no lock on the Subscription is held. Inside one of the Subscription's
   * publishing cycles that is the end of the cycle, and the failure is thrown from the cycle
   * instead of the transfer.
   *
   * @param subscription the Subscription that was on its way. The caller holds its lock.
   * @param source the manager of the Session that the Subscription came from.
   */
  private void deleteArrival(Subscription subscription, SubscriptionManager source) {
    Deletion deletion = unregisterAndClose(subscription, true);

    Runnable report =
        () -> {
          // Only the server counted the Subscription's items: its old Session counted them out
          // as it gave the Subscription up, and this one never counted them in.
          reportDeleted(subscription, deletion.items());

          RuntimeException failure = deletion.failure();

          if (failure != null) {
            throw failure;
          }
        };

    // The transfer may itself run inside one of the Subscription's publishing cycles, which
    // still holds the lock when the transfer lets go of it.
    TransferPublishScope.afterTransfer(
        source.publishQueue,
        subscription,
        () -> Subscription.afterPublishing(subscription, report));
  }

  /**
   * Add (transfer) {@code subscription} to this {@link SubscriptionManager}.
   *
   * <p>This is one step of a move, and cannot refuse it. A Session that has begun to close does not
   * list the Subscription, which then stays on the server until its lifetime runs out.
   *
   * @param subscription the {@link Subscription} to add.
   */
  public void addSubscription(Subscription subscription) {
    UInteger subscriptionId = subscription.getId();
    int itemCount = subscription.getMonitoredItems().size();

    boolean alreadyListed;

    synchronized (admissionLock) {
      alreadyListed = !closed && subscriptions.put(subscriptionId, subscription) != null;
    }

    if (!alreadyListed) {
      monitoredItemCount.addAndGet(itemCount);
    }

    server.getInternalEventBus().post(new SubscriptionCreatedEvent(subscription));

    setClosingStateListener(subscription);
  }

  /**
   * Remove (transfer from) the Subscription by {@code subscriptionId} from this {@link
   * SubscriptionManager}.
   *
   * @param subscriptionId the id of the {@link Subscription} to remove.
   * @return the removed {@link Subscription}.
   */
  public @Nullable Subscription removeSubscription(UInteger subscriptionId) {
    Subscription subscription = release(subscriptionId);

    if (subscription != null) {
      server.getInternalEventBus().post(new SubscriptionDeletedEvent(subscription));
    }

    return subscription;
  }

  /**
   * Take the Subscription by {@code subscriptionId} from this manager and its Publish queue,
   * without reporting it.
   *
   * @return the Subscription this manager gave up, or {@code null} if it did not list one.
   */
  private @Nullable Subscription release(UInteger subscriptionId) {
    Subscription subscription = subscriptions.remove(subscriptionId);
    publishQueue.removeSubscription(subscriptionId, subscription);

    if (subscription != null) {
      subscription.setStateListener(null);

      monitoredItemCount.getAndUpdate(count -> count - subscription.getMonitoredItems().size());
    }

    return subscription;
  }

  public void sendStatusChangeNotification(Subscription subscription, StatusCode status) {
    publishQueue.sendStatusChangeNotification(subscription, status);
  }

  /**
   * Generates and returns the next unique subscription identifier.
   *
   * @return the next unique subscription identifier as an {@link UInteger}.
   */
  private static UInteger nextSubscriptionId() {
    return uint(SUBSCRIPTION_IDS.incrementAndGet());
  }

  /**
   * Check a monitored item service request against the MaxMonitoredItemsPerCall operation limit.
   *
   * <p>Part 5 §6.3.11 applies the limit to the size of the operation array in CreateMonitoredItems,
   * ModifyMonitoredItems, SetMonitoringMode, and DeleteMonitoredItems, and to the combined size of
   * linksToAdd and linksToRemove in SetTriggering.
   *
   * @param operationCount the number of operations in the request.
   * @return {@code true} if the request has more operations than the server allows in one call.
   */
  private boolean exceedsMaxMonitoredItemsPerCall(long operationCount) {
    return operationCount
        > server.getConfig().getLimits().getMaxMonitoredItemsPerCall().longValue();
  }

  private void setClosingStateListener(Subscription subscription) {
    subscription.setStateListener((s, ps, cs) -> {
      if (cs == State.Closing) {
        Runnable sendResponses;
        synchronized (publishQueue) {
          subscriptions.remove(s.getId());
          sendResponses = publishQueue.expireSubscription(s);
        }

        server.getSubscriptions().remove(s.getId());
        Subscription.afterPublishing(s, sendResponses);
        server.getInternalEventBus().post(new SubscriptionDeletedEvent(s));

        /*
         * Notify AddressSpaces the items for this subscription are deleted.
         */

        Map<UInteger, BaseMonitoredItem<?>> monitoredItems = s.getMonitoredItems();

        notifyItemsDeleted(s, monitoredItems.values());

        monitoredItemCount.getAndUpdate(count -> count - monitoredItems.size());
        server.getMonitoredItemCount().getAndUpdate(count -> count - monitoredItems.size());

        monitoredItems.clear();
      }
    });
  }

  /**
   * Keep listener registration in sync with sampling, even when notifier calls finish out of order.
   */
  private void updateEventRegistration(Subscription subscription, EventItem item) {
    // A concurrent mode change can finish its notifier call first. If the mode changed
    // during ours, apply the new sampling state without holding a lock across the call.
    boolean enabled;
    do {
      enabled = item.isSamplingEnabled();
      if (enabled) {
        server.getEventNotifier().register(item);
      } else {
        server.getEventNotifier().unregister(item);
      }
    } while (enabled != item.isSamplingEnabled());

    // Deletion can unregister the item while this registration is in progress.
    // A transfer alone leaves the same item on the same Subscription.
    if (enabled
        && (subscription.isClosed()
            || subscription.getMonitoredItems().get(item.getId()) != item)) {
      server.getEventNotifier().unregister(item);
    }
  }

  /** Unregister {@code eventItems} from the Server's EventNotifier. */
  private void unregisterEventItems(List<EventItem> eventItems) {
    eventItems.forEach(item -> server.getEventNotifier().unregister(item));
  }

  private void notifyItemsDeleted(
      Subscription subscription, Collection<BaseMonitoredItem<?>> items) {
    byMonitoredItemType(
        items,
        dataItems -> {
          server.getDataItemListener().onDataItemsDeleted(dataItems);
          reportDataItemDeletions(subscription, dataItems);
        },
        eventItems -> reportEventItemDeletions(subscription, eventItems));
  }

  private void reportDataItemDeletions(Subscription subscription, List<DataItem> items) {
    List<DataItem> deleted = subscription.deletionsToReport(items);
    if (!deleted.isEmpty()) {
      server.getAddressSpaceManager().onDataItemsDeleted(deleted);
    }
  }

  private void reportEventItemDeletions(Subscription subscription, List<EventItem> items) {
    List<EventItem> deleted = subscription.deletionsToReport(items);
    if (!deleted.isEmpty()) {
      unregisterEventItems(deleted);
      server.getAddressSpaceManager().onEventItemsDeleted(deleted);
    }
  }

  /**
   * Split {@code monitoredItems} into a list of {@link DataItem}s and a list of {@link EventItem}s
   * and invoke the corresponding {@link Consumer} for each list if non-empty.
   *
   * @param monitoredItems the list of MonitoredItems to group.
   * @param dataItemConsumer a {@link Consumer} that accepts a non-empty list of {@link DataItem}s.
   * @param eventItemConsumer a {@link Consumer} that accepts a non-empty list of {@link
   *     EventItem}s.
   */
  private static void byMonitoredItemType(
      Collection<BaseMonitoredItem<?>> monitoredItems,
      Consumer<List<DataItem>> dataItemConsumer,
      Consumer<List<EventItem>> eventItemConsumer) {

    var dataItems = new ArrayList<DataItem>();
    var eventItems = new ArrayList<EventItem>();

    for (BaseMonitoredItem<?> item : monitoredItems) {
      if (item instanceof MonitoredDataItem) {
        dataItems.add((DataItem) item);
      } else if (item instanceof MonitoredEventItem) {
        eventItems.add((EventItem) item);
      }
    }

    try {
      if (!dataItems.isEmpty()) {
        dataItemConsumer.accept(dataItems);
      }
    } catch (Throwable t) {
      LOGGER.error("Uncaught Throwable in dataItemConsumer", t);
    }

    try {
      if (!eventItems.isEmpty()) {
        eventItemConsumer.accept(eventItems);
      }
    } catch (Throwable t) {
      LOGGER.error("Uncaught Throwable in eventItemConsumer", t);
    }
  }

  /**
   * Response from bulk attribute reads for monitored item creation.
   *
   * <p>This sealed interface represents the results of bulk attribute reads during monitored item
   * creation. The response type determines which specialized creation method is invoked:
   *
   * <ul>
   *   <li>{@link MonitoringAttributes} → regular data items or event items
   *   <li>{@link AnalogItemAttributes} → AnalogItemType nodes with Percent Deadband support
   *   <li>{@link NegativeResponse} → attribute read failures
   * </ul>
   *
   * <p>This sealed interface provides type-safe responses that flow through the monitored item
   * creation process. Pattern matching on this type in {@link #createMonitoredItem} determines
   * which specialized creation method to invoke.
   *
   * <p>The splitting logic in {@link #createMonitoredItems} ensures that expensive AnalogItem
   * attribute reads (TypeDefinition + EURange) are only performed for Value attributes with Percent
   * Deadband filters, optimizing the common case where Percent Deadband isn't used.
   */
  sealed interface AttributesResponse
      permits MonitoringAttributes, AnalogItemAttributes, NegativeResponse {}

  /**
   * Standard monitoring attributes read from the address space.
   *
   * <p>Contains the four core attributes needed to create any monitored item: NodeClass,
   * EventNotifier, DataType, and MinimumSamplingInterval. Returned by {@link
   * #readMonitoringAttributes} for regular monitored item requests.
   *
   * <p>Used for:
   *
   * <ul>
   *   <li>Regular data item monitoring (non-Percent Deadband)
   *   <li>Event item monitoring
   *   <li>All non-Value attributes
   * </ul>
   */
  private record MonitoringAttributes(
      @Nullable NodeClass nodeClass,
      @Nullable UByte eventNotifier,
      @Nullable NodeId dataType,
      @Nullable Double minimumSamplingInterval)
      implements AttributesResponse {}

  /**
   * Extended monitoring attributes for AnalogItemType nodes with Percent Deadband filtering.
   *
   * <p>Contains the standard {@link MonitoringAttributes} plus the EURange property needed for
   * Percent Deadband calculation. Only returned by {@link #readAnalogItemAttributes} when the
   * client requests Percent Deadband filtering on a Value attribute.
   *
   * <p>The {@code euRange} field may be {@code null} if:
   *
   * <ul>
   *   <li>The node is not an AnalogItemType
   *   <li>The node is an AnalogItemType but lacks the EURange property
   *   <li>The EURange property read failed
   * </ul>
   *
   * <p>A {@code null} euRange with Percent Deadband will cause {@link #createMonitoredItem} to
   * throw {@link UaException} with {@code Bad_MonitoredItemFilterUnsupported}.
   */
  private record AnalogItemAttributes(
      MonitoringAttributes monitoringAttributes, @Nullable Range euRange)
      implements AttributesResponse {}

  /**
   * Error response when attribute reads fail.
   *
   * <p>Represents a failed bulk attribute read operation, containing the bad {@link StatusCode}
   * that caused the failure. When received by {@link #createMonitoredItem}, immediately throws
   * {@link UaException} with this status code.
   */
  private record NegativeResponse(StatusCode statusCode) implements AttributesResponse {}
}
