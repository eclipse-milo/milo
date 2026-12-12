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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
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
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@NullMarked
public class SubscriptionManager {

  private static final AtomicLong SUBSCRIPTION_IDS = new AtomicLong(0L);
  private static final QualifiedName EU_RANGE_BROWSE_NAME = new QualifiedName(0, "EURange");

  private static final Logger LOGGER = LoggerFactory.getLogger(SubscriptionManager.class);
  private final Map<UInteger, Subscription> subscriptions = new ConcurrentHashMap<>();
  private final AtomicLong monitoredItemCount = new AtomicLong(0L);
  private final PublishQueue publishQueue;
  private final Session session;
  private final OpcUaServer server;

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
   * checks the others against the Session's ReceiveEvents decisions as they are now, and releases
   * those the Session may receive. A {@link Subscription} has held back the NotificationMessages it
   * keeps for Republish in the same way; {@link #recheckRetainedMessages} discards those sent to
   * the previous user, checks what each of the others was read from, and makes those the Session
   * may receive available again. It is called from ActivateSession after the change is committed,
   * so it never throws: a failure is logged. A data item whose check failed keeps the answer it had
   * and discards what it queued before the change. An item that a TransferSubscriptions moved to
   * another Session meanwhile is skipped, even if another has moved it back since, because each
   * transfer applies the answer for the item's new Session itself, and so is any data item this
   * refresh reaches after the Session's identity or endpoint changed again, since that change runs
   * a refresh of its own. An answer from this refresh never lands on an item after that later
   * refresh's answer.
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

      refreshDataItems(dataItems, accessEpoch);
    } catch (Throwable t) {
      LOGGER.warn("Read access refresh failed for Session {}", session.getSessionId(), t);
    }
  }

  /**
   * Check the read access of {@code dataItems} for this Session, and apply each answer to its item
   * if the item is still on this Session at {@code accessEpoch} and has not moved since the check
   * began, even to another Session and back.
   *
   * <p>A {@link MonitoredDataItem} has held its queue back since the change this check is made for,
   * and the answer releases it. An item the check decided nothing for, because the check threw,
   * left the item out, or does not know its Node, is released too, without what it queued before
   * the change: held back, it would publish nothing until the Session changed again.
   *
   * <p>Another check of the same items can overlap this one at the same access epoch. Each check
   * {@linkplain MonitoredDataItem#beginReadAccessCheck() begins} before it calls the controller,
   * and an item leaves out the answer of a check that began before the one whose decision it holds.
   *
   * @param dataItems the items to check.
   * @param accessEpoch this Session's access epoch, read before the items were collected.
   */
  private void refreshDataItems(List<DataItem> dataItems, long accessEpoch) {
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
            .mapToLong(
                item ->
                    item instanceof MonitoredDataItem dataItem
                        ? dataItem.beginReadAccessCheck()
                        : 0L)
            .toArray();

    // Copied here, so that a failure of the controller, or of the Map it returns, leaves every
    // item without an answer rather than some of them without a visit.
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
      LOGGER.warn("Read access check failed for Session {}", session.getSessionId(), t);

      results.clear();
    }

    for (int i = 0; i < dataItems.size(); i++) {
      DataItem item = dataItems.get(i);
      AccessResult result = results.get(item.getReadValueId());

      try {
        if (item instanceof MonitoredDataItem dataItem) {
          // MonitoredDataItem compares and applies under its own lock, so a later change's
          // refresh, which bumps the epoch before it applies, either lands after this result or
          // stops it, and so does the decision of a check that began after this one. The item
          // decides what the queue it held back keeps.
          dataItem.setReadAccessResultAfterSessionChange(
              result, session, moves[i], accessEpoch, checks[i]);
        } else if (result != null) {
          item.setReadAccessResult(result, session, accessEpoch);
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

    subscriptions.put(subscriptionId, subscription);
    server.getSubscriptions().put(subscriptionId, subscription);
    server.getDiagnosticsSummary().getCumulatedSubscriptionCount().increment();
    server.getInternalEventBus().post(new SubscriptionCreatedEvent(subscription));

    setClosingStateListener(subscription);

    subscription.startPublishingTimer();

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

    subscription.modifySubscription(request);

    ResponseHeader header = createResponseHeader(request);

    var response =
        new ModifySubscriptionResponse(
            header,
            subscription.getPublishingInterval(),
            uint(subscription.getLifetimeCount()),
            uint(subscription.getMaxKeepAliveCount()));

    return CompletableFuture.completedFuture(response);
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
      Subscription subscription = subscriptions.remove(subscriptionId);

      if (subscription != null) {
        server.getSubscriptions().remove(subscription.getId());
        server.getInternalEventBus().post(new SubscriptionDeletedEvent(subscription));

        List<BaseMonitoredItem<?>> deletedItems = subscription.deleteSubscription();
        publishQueue.removeSubscription(subscriptionId, subscription);

        /*
         * Notify AddressSpaces of the items we just deleted.
         */

        byMonitoredItemType(
            deletedItems,
            this::notifyDataItemsDeleted,
            eventItems -> {
              unregisterEventItems(eventItems);
              server.getAddressSpaceManager().onEventItemsDeleted(eventItems);
            });

        results[i] = StatusCode.GOOD;

        monitoredItemCount.getAndUpdate(count -> count - deletedItems.size());
        server.getMonitoredItemCount().getAndUpdate(count -> count - deletedItems.size());
      } else {
        results[i] = new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid);
      }
    }

    ResponseHeader header = createResponseHeader(request);

    var response = new DeleteSubscriptionsResponse(header, results, new DiagnosticInfo[0]);

    return CompletableFuture.completedFuture(response);
  }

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
        subscription.setPublishingMode(request);
        results[i] = StatusCode.GOOD;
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
      refreshDataItems(overtakenDataItems, session.getAccessEpoch());
    }

    byMonitoredItemType(
        monitoredItems,
        this::notifyDataItemsCreated,
        eventItems -> {
          registerEventItems(eventItems);
          server.getAddressSpaceManager().onEventItemsCreated(eventItems);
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
      if (subscription.getSubscriptionManager() != this
          || subscriptions.get(subscription.getId()) != subscription) {
        return false;
      }

      subscription.addMonitoredItems(items);

      return true;
    }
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

  private MonitoringFilter validateEventItemFilter(Object filterObject) throws UaException {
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
            .map(
                item -> {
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

    List<BaseMonitoredItem<?>> monitoredItems = new ArrayList<>();

    for (int i = 0; i < itemsToModify.length; i++) {
      MonitoredItemModifyRequest modifyRequest = itemsToModify[i];

      try {
        BaseMonitoredItem<?> monitoredItem =
            modifyMonitoredItem(modifyRequest, timestamps, subscription, attributesMap);

        monitoredItems.add(monitoredItem);

        modifyResults[i] =
            new MonitoredItemModifyResult(
                StatusCode.GOOD,
                monitoredItem.getSamplingInterval(),
                uint(monitoredItem.getQueueSize()),
                monitoredItem.getFilterResult());
      } catch (UaException e) {
        modifyResults[i] =
            new MonitoredItemModifyResult(e.getStatusCode(), 0.0, UInteger.MIN, null);
      }
    }

    subscription.resetLifetimeCounter();

    /*
     * Notify AddressSpaces of the items we just modified.
     */

    byMonitoredItemType(
        monitoredItems,
        dataItems -> server.getAddressSpaceManager().onDataItemsModified(dataItems),
        eventItems -> {
          registerEventItems(eventItems);
          server.getAddressSpaceManager().onEventItemsModified(eventItems);
        });

    /*
     * AddressSpaces have been notified; send the response.
     */

    ResponseHeader header = createResponseHeader(request);

    return new ModifyMonitoredItemsResponse(header, modifyResults, new DiagnosticInfo[0]);
  }

  private BaseMonitoredItem<?> modifyMonitoredItem(
      MonitoredItemModifyRequest request,
      TimestampsToReturn timestamps,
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
                .onModifyEventItem(monitoredItem.getReadValueId(), parameters.getQueueSize());
      } catch (Throwable t) {
        throw new UaException(StatusCodes.Bad_InternalError, t);
      }

      monitoredItem.modify(
          timestamps,
          parameters.getClientHandle(),
          monitoredItem.getSamplingInterval(),
          filter,
          revisedParameters.revisedQueueSize(),
          parameters.getDiscardOldest());
    } else {
      MonitoringFilter filter = MonitoredDataItem.DEFAULT_FILTER;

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
                Range euRange = analogItemAttributes.euRange();
                if (euRange == null) {
                  throw new UaException(
                      StatusCodes.Bad_MonitoredItemFilterUnsupported,
                      "Percent Deadband requires AnalogItemType with valid EURange property");
                }
                dataItem.setEuRange(euRange);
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

      monitoredItem.modify(
          timestamps,
          parameters.getClientHandle(),
          revisedParameters.revisedSamplingInterval(),
          filter,
          revisedParameters.revisedQueueSize(),
          parameters.getDiscardOldest());
    }

    return monitoredItem;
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
            .flatMap(
                nodeId -> {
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
            .map(
                nodeId ->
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

    byMonitoredItemType(
        deletedItems,
        this::notifyDataItemsDeleted,
        eventItems -> {
          unregisterEventItems(eventItems);
          server.getAddressSpaceManager().onEventItemsDeleted(eventItems);
        });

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

    /*
     * Toggle EventNotifier registration for EventItems whose sampling state changed with the
     * MonitoringMode.
     */

    for (MonitoredItem item : modified) {
      if (item instanceof EventItem eventItem) {
        if (eventItem.isSamplingEnabled()) {
          server.getEventNotifier().register(eventItem);
        } else {
          server.getEventNotifier().unregister(eventItem);
        }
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
          results[i] = subscription.acknowledge(sequenceNumber);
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
      if (subscription.getSubscriptionManager() != this
          || subscriptions.get(subscriptionId) != subscription) {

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
      Map<UInteger, BaseMonitoredItem<?>> itemsById = subscription.getMonitoredItems();

      BaseMonitoredItem<?> triggerItem = itemsById.get(triggerId);
      if (triggerItem == null) {
        return failedUaFuture(StatusCodes.Bad_MonitoredItemIdInvalid);
      }

      removeResults =
          Stream.of(linksToRemove)
              .map(
                  linkedItemId -> {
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
              .map(
                  linkedItemId -> {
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

  public void sessionClosed(boolean deleteSubscriptions) {
    // Outstanding Publish requests belong to this Session even when its Subscriptions survive.
    Runnable sendFaults = publishQueue.close();
    try {
      if (deleteSubscriptions) {
        // A fault callback can try to transfer any of these Subscriptions to another Session.
        // Remove all of them from transfer lookup before running the first callback.
        subscriptions.keySet().forEach(server.getSubscriptions()::remove);
      }
    } finally {
      sendFaults.run();
    }

    Iterator<Subscription> iterator = subscriptions.values().iterator();

    while (iterator.hasNext()) {
      Subscription s = iterator.next();

      if (deleteSubscriptions) {
        s.setStateListener(null);
        server.getInternalEventBus().post(new SubscriptionDeletedEvent(s));

        List<BaseMonitoredItem<?>> deletedItems = s.deleteSubscription();

        /*
         * Notify AddressSpaces the items for this subscription are deleted.
         */

        byMonitoredItemType(
            deletedItems,
            this::notifyDataItemsDeleted,
            eventItems -> {
              unregisterEventItems(eventItems);
              server.getAddressSpaceManager().onEventItemsDeleted(eventItems);
            });

        monitoredItemCount.getAndUpdate(count -> count - deletedItems.size());
        server.getMonitoredItemCount().getAndUpdate(count -> count - deletedItems.size());
      }

      iterator.remove();
    }
  }

  /**
   * Add (transfer) {@code subscription} to this {@link SubscriptionManager}.
   *
   * @param subscription the {@link Subscription} to add.
   */
  public void addSubscription(Subscription subscription) {
    if (subscriptions.put(subscription.getId(), subscription) == null) {
      monitoredItemCount.addAndGet(subscription.getMonitoredItems().size());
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
    Subscription subscription = subscriptions.remove(subscriptionId);
    publishQueue.removeSubscription(subscriptionId, subscription);

    if (subscription != null) {
      server.getInternalEventBus().post(new SubscriptionDeletedEvent(subscription));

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
    subscription.setStateListener(
        (s, ps, cs) -> {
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

            byMonitoredItemType(
                monitoredItems.values(),
                this::notifyDataItemsDeleted,
                eventItems -> {
                  unregisterEventItems(eventItems);
                  server.getAddressSpaceManager().onEventItemsDeleted(eventItems);
                });

            monitoredItemCount.getAndUpdate(count -> count - monitoredItems.size());
            server.getMonitoredItemCount().getAndUpdate(count -> count - monitoredItems.size());

            monitoredItems.clear();
          }
        });
  }

  /**
   * Register or unregister {@code eventItems} with the Server's {@link
   * org.eclipse.milo.opcua.sdk.server.EventNotifier} according to each item's sampling state.
   *
   * <p>Registration is SDK-owned and idempotent, for items from all namespaces; the {@code
   * AddressSpace.onEventItems*} callbacks are lifecycle notifications only.
   */
  private void registerEventItems(List<EventItem> eventItems) {
    for (EventItem item : eventItems) {
      if (item.isSamplingEnabled()) {
        server.getEventNotifier().register(item);
      } else {
        server.getEventNotifier().unregister(item);
      }
    }
  }

  /** Unregister {@code eventItems} from the Server's EventNotifier. */
  private void unregisterEventItems(List<EventItem> eventItems) {
    eventItems.forEach(item -> server.getEventNotifier().unregister(item));
  }

  /**
   * Notify the server's {@link org.eclipse.milo.opcua.sdk.server.DataItemListener}s and then the
   * owning AddressSpaces that {@code dataItems} were created.
   */
  private void notifyDataItemsCreated(List<DataItem> dataItems) {
    server.getDataItemListener().onDataItemsCreated(dataItems);
    server.getAddressSpaceManager().onDataItemsCreated(dataItems);
  }

  /**
   * Notify the server's {@link org.eclipse.milo.opcua.sdk.server.DataItemListener}s and then the
   * owning AddressSpaces that {@code dataItems} were deleted.
   */
  private void notifyDataItemsDeleted(List<DataItem> dataItems) {
    server.getDataItemListener().onDataItemsDeleted(dataItems);
    server.getAddressSpaceManager().onDataItemsDeleted(dataItems);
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
