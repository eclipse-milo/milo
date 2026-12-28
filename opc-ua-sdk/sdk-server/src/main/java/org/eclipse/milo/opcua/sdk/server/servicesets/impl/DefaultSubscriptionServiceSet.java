/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.servicesets.impl;

import static org.eclipse.milo.opcua.sdk.server.servicesets.AbstractServiceSet.createResponseHeader;
import static org.eclipse.milo.opcua.stack.core.util.FutureUtils.failedUaFuture;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessScope;
import org.eclipse.milo.opcua.sdk.server.identity.Identity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity.AnonymousIdentity;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.servicesets.SubscriptionServiceSet;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSubscriptionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSubscriptionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteSubscriptionsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifySubscriptionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifySubscriptionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RepublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RepublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.SetPublishingModeRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.SetPublishingModeResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferResult;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsResponse;
import org.eclipse.milo.opcua.stack.core.util.Lists;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DefaultSubscriptionServiceSet implements SubscriptionServiceSet {

  private static final Logger logger = LoggerFactory.getLogger(DefaultSubscriptionServiceSet.class);

  /**
   * Limit retries when items keep joining the Subscription during the access check or the
   * AccessController omits a result for a requested item.
   */
  private static final int MAX_READ_ACCESS_CHECKS = 3;

  /**
   * The answer for an item when the check made after its transfer threw: a denial that {@linkplain
   * AccessResult#isReadCheckFailure() says its check could not be made}.
   */
  private static final AccessResult READ_ACCESS_CHECK_FAILED =
      new AccessResult.Denied(StatusCodes.Bad_InternalError);

  private final OpcUaServer server;

  public DefaultSubscriptionServiceSet(OpcUaServer server) {
    this.server = server;
  }

  @Override
  public CreateSubscriptionResponse onCreateSubscription(
      ServiceRequestContext context, CreateSubscriptionRequest request) throws UaException {

    Session session = server.getSessionManager().getSession(context, request.getRequestHeader());

    try {
      return session.getSubscriptionManager().createSubscription(request).get();
    } catch (Exception e) {
      session.getSessionDiagnostics().getCreateSubscriptionCount().incrementErrorCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementErrorCount();

      throw new UaException(e);
    } finally {
      session.getSessionDiagnostics().getCreateSubscriptionCount().incrementTotalCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementTotalCount();
    }
  }

  @Override
  public ModifySubscriptionResponse onModifySubscription(
      ServiceRequestContext context, ModifySubscriptionRequest request) throws UaException {

    Session session = server.getSessionManager().getSession(context, request.getRequestHeader());

    try {
      return session.getSubscriptionManager().modifySubscription(request).get();
    } catch (Exception e) {
      session.getSessionDiagnostics().getModifySubscriptionCount().incrementErrorCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementErrorCount();

      throw new UaException(e);
    } finally {
      session.getSessionDiagnostics().getModifySubscriptionCount().incrementTotalCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementTotalCount();
    }
  }

  @Override
  public DeleteSubscriptionsResponse onDeleteSubscriptions(
      ServiceRequestContext context, DeleteSubscriptionsRequest request) throws UaException {

    Session session = server.getSessionManager().getSession(context, request.getRequestHeader());

    try {
      return session.getSubscriptionManager().deleteSubscriptions(request).get();
    } catch (Exception e) {
      session.getSessionDiagnostics().getDeleteSubscriptionsCount().incrementErrorCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementErrorCount();

      throw new UaException(e);
    } finally {
      session.getSessionDiagnostics().getDeleteSubscriptionsCount().incrementTotalCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementTotalCount();
    }
  }

  @Override
  public TransferSubscriptionsResponse onTransferSubscriptions(
      ServiceRequestContext context, TransferSubscriptionsRequest request) throws UaException {

    Session session = server.getSessionManager().getSession(context, request.getRequestHeader());

    try {
      return transferSubscriptions(request, session).get();
    } catch (Exception e) {
      session.getSessionDiagnostics().getTransferSubscriptionsCount().incrementErrorCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementErrorCount();

      throw new UaException(e);
    } finally {
      session.getSessionDiagnostics().getTransferSubscriptionsCount().incrementTotalCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementTotalCount();
    }
  }

  @Override
  public SetPublishingModeResponse onSetPublishingMode(
      ServiceRequestContext context, SetPublishingModeRequest request) throws UaException {

    Session session = server.getSessionManager().getSession(context, request.getRequestHeader());

    try {
      return session.getSubscriptionManager().setPublishingMode(request).get();
    } catch (Exception e) {
      session.getSessionDiagnostics().getSetPublishingModeCount().incrementErrorCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementErrorCount();

      throw new UaException(e);
    } finally {
      session.getSessionDiagnostics().getSetPublishingModeCount().incrementTotalCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementTotalCount();
    }
  }

  @Override
  public RepublishResponse onRepublish(ServiceRequestContext context, RepublishRequest request)
      throws UaException {

    Session session = server.getSessionManager().getSession(context, request.getRequestHeader());

    try {
      return session.getSubscriptionManager().republish(request).get();
    } catch (Exception e) {
      session.getSessionDiagnostics().getRepublishCount().incrementErrorCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementErrorCount();

      throw new UaException(e);
    } finally {
      session.getSessionDiagnostics().getRepublishCount().incrementTotalCount();
      session.getSessionDiagnostics().getTotalRequestCount().incrementTotalCount();
    }
  }

  @Override
  public CompletableFuture<PublishResponse> onPublish(
      ServiceRequestContext context, PublishRequest request) {
    Session session;
    try {
      session = server.getSessionManager().getSession(context, request.getRequestHeader());
    } catch (UaException e) {
      return CompletableFuture.failedFuture(e);
    }

    CompletableFuture<PublishResponse> future =
        session.getSubscriptionManager().publish(context, request);

    session.getSessionDiagnostics().getPublishCount().record(future);
    session.getSessionDiagnostics().getTotalRequestCount().record(future);

    return future;
  }

  private CompletableFuture<TransferSubscriptionsResponse> transferSubscriptions(
      TransferSubscriptionsRequest request, Session session) {

    List<UInteger> subscriptionIds = Lists.ofNullable(request.getSubscriptionIds());

    if (subscriptionIds.isEmpty()) {
      return failedUaFuture(StatusCodes.Bad_NothingToDo);
    }

    var results = new ArrayList<TransferResult>();

    for (UInteger subscriptionId : subscriptionIds) {
      results.add(transferSubscription(subscriptionId, session, request.getSendInitialValues()));
    }

    var response =
        new TransferSubscriptionsResponse(
            createResponseHeader(request),
            results.toArray(TransferResult[]::new),
            new DiagnosticInfo[0]);

    return CompletableFuture.completedFuture(response);
  }

  /**
   * Transfer the Subscription with {@code subscriptionId} to {@code session}.
   *
   * <p>A transfer that is refused moves nothing: the Subscription, its items and their queued
   * values stay with the Session that owns them, which is not told of a transfer. A request made
   * from a callback inside another transfer of the same Subscription, before that transfer has
   * released the Subscription, is refused with {@code Bad_SubscriptionIdInvalid}.
   *
   * <p>A Subscription can be deleted as it arrives, when its new Session closes during the move and
   * deletes its Subscriptions. That transfer has happened, so it is Good and counts in the
   * Subscription's diagnostics, but nothing is handed over to the new Session and no sequence
   * number is available.
   *
   * @return the result for this Subscription: Good with its available sequence numbers, or the
   *     status the transfer was refused with.
   */
  private TransferResult transferSubscription(
      UInteger subscriptionId, Session session, boolean sendInitialValues) {

    Subscription subscription = server.getSubscriptions().get(subscriptionId);

    if (subscription == null) {
      return refused(StatusCodes.Bad_SubscriptionIdInvalid);
    }

    // A callback can ask for this Subscription from inside another transfer of it, on the thread
    // that holds its lock and has yet to finish that transfer. The lock does not keep this
    // thread out, and a second move would run in the middle of the first. On another thread the
    // request would wait and find the Subscription where the first transfer put it.
    if (TransferPublishScope.isOpenFor(subscription)) {
      return refused(StatusCodes.Bad_SubscriptionIdInvalid);
    }

    Session otherSession;
    synchronized (subscription) {
      otherSession = subscription.getSession();

      // Part 4 §5.14.7.4 and §5.14.1.2 row 22: the owner only renews the lifetime.
      // Even a temporary removal would fault its queued Publish requests.
      if (session == otherSession) {
        subscription.resetLifetimeCounter();
        subscription.getSubscriptionDiagnostics().getTransferRequestCount().increment();

        return refused(StatusCodes.Bad_NothingToDo);
      }
    }

    // Read before the two Sessions' users are compared, so the comparison holds for the Sessions
    // at these epochs. What was built for the old Session's user is carried to the new Session
    // only while both are still at them: a change of either Session's user from here on shows
    // as a change of its user epoch.
    long otherUserEpoch = otherSession.getUserEpoch();
    long userEpoch = session.getUserEpoch();

    if (!sessionsHaveSameUser(session, otherSession)) {
      return refused(StatusCodes.Bad_UserAccessDenied);
    }

    if (session.getIdentity() instanceof AnonymousIdentity) {
      // https://reference.opcfoundation.org/Core/Part4/v105/docs/5.14.7
      // If the Client uses an ANONYMOUS UserTokenType, the Server shall validate if the
      // ApplicationUri is the same for the old and the new Session and the
      // MessageSecurityMode is SIGN or SIGN_AND_ENCRYPT.

      if (session.getEndpoint().getSecurityMode() == MessageSecurityMode.None) {
        return refused(StatusCodes.Bad_UserAccessDenied);
      }

      String toUri = session.getClientDescription().getApplicationUri();
      String fromUri = otherSession.getClientDescription().getApplicationUri();

      if (!Objects.equals(toUri, fromUri)) {
        return refused(StatusCodes.Bad_UserAccessDenied);
      }
    }

    List<DataItem> transferredDataItems;
    boolean overtaken;
    long moves;

    for (int attempt = 1; ; attempt++) {
      // The items' read access results were checked for the old Session. Check them for the
      // new one before anything is sent to it, so an initial value below, or a value from a
      // sampler that samples its own items, is gated by an answer for the Session that
      // receives it (Part 4 §5.13.2.1). The new Session's access epoch is read first, so an
      // identity or endpoint change that commits during the check can be detected below.
      long accessEpoch = session.getAccessEpoch();
      Optional<Map<ReadValueId, AccessResult>> checked = checkReadAccess(session, subscription);

      if (checked.isEmpty()) {
        // Without an answer for the new Session, the items would keep enforcing the answers
        // for the old one and send the new one values checked for the old one. Refuse this
        // transfer before anything moves; the client can retry it or recreate the
        // Subscription.
        return refused(StatusCodes.Bad_InternalError);
      }

      Map<ReadValueId, AccessResult> readAccessResults = checked.get();

      // The check ran outside the Subscription's lock, since the AccessController can call
      // into the application. What it relied on is verified again under the lock, before
      // anything moves.
      try (var ignored =
          new TransferPublishScope(
              otherSession.getSubscriptionManager().getPublishQueue(), subscription)) {
        synchronized (subscription) {
          // The Subscription's lifetime may have run out, or it may have been deleted, while
          // we checked access. Either removes it from the server, and moving it would give the
          // new Session a Subscription that never publishes. A Subscription whose Session
          // closed without deleting it is still on the server, and can still be transferred.
          if (server.getSubscriptions().get(subscriptionId) != subscription) {
            return refused(StatusCodes.Bad_SubscriptionIdInvalid);
          }

          // Another transfer may have committed while we checked access. Detaching from the
          // old manager again would leave the Subscription registered with two managers.
          if (subscription.getSession() != otherSession) {
            return refused(StatusCodes.Bad_SubscriptionIdInvalid);
          }

          transferredDataItems =
              subscription.getMonitoredItems().values().stream()
                  .filter(item -> item instanceof DataItem)
                  .map(item -> (DataItem) item)
                  .toList();

          // CreateMonitoredItems may have added an item while we checked access. It holds the
          // answer for the old Session, and may have queued values checked for that Session,
          // so nothing moves until a check has answered for every item.
          boolean everyItemChecked =
              transferredDataItems.stream()
                  .allMatch(item -> readAccessResults.containsKey(item.getReadValueId()));

          if (!everyItemChecked) {
            if (attempt < MAX_READ_ACCESS_CHECKS) {
              continue;
            }

            logger.warn(
                "Refused transfer of Subscription {} to Session {} because read access results"
                    + " were incomplete after {} attempts",
                subscriptionId,
                session.getSessionId(),
                MAX_READ_ACCESS_CHECKS);

            return refused(StatusCodes.Bad_InternalError);
          }

          // The new Session may have begun to close while we checked access. It takes no more
          // Subscriptions then, and the old Session keeps this one, untouched. The old Session
          // can also delete the Subscription as it is told of the transfer, before it gives it
          // up. Nothing moves then either, and the Subscription has left the server.
          if (!session
              .getSubscriptionManager()
              .transferSubscription(subscription, otherUserEpoch, userEpoch)) {

            boolean deleted = server.getSubscriptions().get(subscriptionId) != subscription;

            return refused(
                deleted ? StatusCodes.Bad_SubscriptionIdInvalid : StatusCodes.Bad_SessionClosed);
          }

          // The new Session can close during the move and delete its Subscriptions, this one
          // with them. The old Session was told of the transfer and gave the Subscription up,
          // so the transfer has happened, but a Subscription that has left the server has no
          // items, values or messages to hand over. One whose Session closed without deleting
          // it is still on the server, and is handed over as usual.
          if (server.getSubscriptions().get(subscriptionId) != subscription) {
            return transferred(subscription, session, otherSession, new UInteger[0]);
          }

          // Tells this transfer from a later one, once the lock is released.
          moves = subscription.getMoves();

          for (BaseMonitoredItem<?> item : subscription.getMonitoredItems().values()) {
            if (item instanceof MonitoredEventItem eventItem) {
              // Its queued Events stay queued for the same user, as the kept messages do.
              eventItem.setSession(session, otherUserEpoch, userEpoch);
            } else if (item instanceof MonitoredDataItem dataItem) {
              // Its queued values stay queued for the same user too. The item also takes the
              // request for an initial value and the answer of this transfer's check with it.
              // The first check to release its queue, this transfer's or one that began since,
              // sends the initial value, and falls back on a denial among these answers if it
              // decides nothing itself.
              dataItem.setSession(
                  session,
                  otherUserEpoch,
                  userEpoch,
                  sendInitialValues,
                  readAccessResults.get(dataItem.getReadValueId()));
            } else {
              item.setSession(session);
            }
          }

          // A change to the new Session from here on finds the Subscription. Its
          // refresh reads the items after this lock is released. If the change committed
          // during the access check it could have missed the Subscription, so check the
          // items again after this block.
          overtaken = session.getAccessEpoch() != accessEpoch;

          for (DataItem item : transferredDataItems) {
            AccessResult result = readAccessResults.get(item.getReadValueId());

            if (item instanceof MonitoredDataItem dataItem) {
              // The item has held its queue back since it moved, and the answer releases it,
              // with the initial value if one was asked for. A denial drops the values queued
              // for the old Session, and so does a change of either Session's user since the two
              // were compared. An answer checked before a change of the new Session releases
              // nothing and is not applied. The item has kept a denial since it moved, in case
              // the first check to answer for the Session as it is decides nothing. An item
              // that a check begun since the move has already decided for keeps that decision.
              if (!dataItem.setReadAccessResultAfterTransfer(result, session, accessEpoch)) {
                overtaken = true;
              }
            } else {
              item.setReadAccessResult(result);
            }
          }

          break;
        }
      }
    }

    if (overtaken) {
      // Outside the block, so the AccessController is not called under the Subscription's
      // lock. The initial values wait, with the items, for answers for the Session as it is.
      recheckReadAccess(session, subscription, moves);
    }

    // An item whose Node could not be read for either check withholds its values until a check
    // can be made.
    session.getSubscriptionManager().scheduleReadAccessRetry();

    // The queued Events were checked for the old Session. Each event item holds its queue
    // back from the moment it moved until this checks the queue for the new Session, outside
    // the Subscription's lock like the read access check above.
    session.getSubscriptionManager().recheckQueuedEvents(subscription);

    // The NotificationMessages kept for Republish were sent to the old Session, and the
    // Subscription has held them back since it moved. Report those the new Session may
    // receive (Part 4 §5.14.7.2). If another transfer has moved the Subscription since this
    // one committed, the messages are no longer this Session's to list.
    UInteger[] availableSequenceNumbers =
        session.getSubscriptionManager().recheckRetainedMessages(subscription, moves);

    // Every item carries its new Session now, so the server's DataItemListeners and then
    // the AddressSpace see the transfer complete. A failing callback must not fail a
    // transfer that has already happened.
    if (!transferredDataItems.isEmpty()) {
      // The items now answer to another Session, so whatever was cached for their Nodes
      // under this Session, if anything, may predate the transfer. Say so before the
      // listeners hear about it.
      List<NodeId> transferredNodeIds =
          transferredDataItems.stream()
              .map(item -> item.getReadValueId().getNodeId())
              .distinct()
              .toList();

      server
          .getAccessControlManager()
          .invalidateReadAccess(ReadAccessScope.nodes(transferredNodeIds).forSession(session));

      server
          .getDataItemListener()
          .onDataItemsTransferred(transferredDataItems, otherSession, session);

      try {
        server.getAddressSpaceManager().onDataItemsTransferred(transferredDataItems);
      } catch (Throwable t) {
        logger.error("Uncaught Throwable in onDataItemsTransferred", t);
      }
    }

    return transferred(subscription, session, otherSession, availableSequenceNumbers);
  }

  /**
   * Count a transfer that has happened in the Subscription's diagnostics.
   *
   * @return the Good result, with {@code availableSequenceNumbers}.
   */
  private static TransferResult transferred(
      Subscription subscription,
      Session session,
      Session otherSession,
      UInteger[] availableSequenceNumbers) {

    subscription.getSubscriptionDiagnostics().getTransferRequestCount().increment();

    ApplicationDescription toClient = session.getClientDescription();
    ApplicationDescription fromClient = otherSession.getClientDescription();

    if (Objects.equals(toClient, fromClient)) {
      subscription.getSubscriptionDiagnostics().getTransferredToSameClientCount().increment();
    } else {
      subscription.getSubscriptionDiagnostics().getTransferredToAltClientCount().increment();
    }

    return new TransferResult(StatusCode.GOOD, availableSequenceNumbers);
  }

  private static TransferResult refused(long statusCode) {
    return new TransferResult(new StatusCode(statusCode), new UInteger[0]);
  }

  /**
   * Check the read access of {@code subscription}'s data items for {@code session}, the Session it
   * is being transferred to.
   *
   * @return the results for the items the Subscription held when the check started, or empty if the
   *     check threw, which is logged. An item the AccessController did not answer for has no
   *     result.
   */
  private Optional<Map<ReadValueId, AccessResult>> checkReadAccess(
      Session session, Subscription subscription) {

    List<ReadValueId> readValueIds =
        subscription.getMonitoredItems().values().stream()
            .filter(item -> item instanceof DataItem)
            .map(BaseMonitoredItem::getReadValueId)
            .distinct()
            .toList();

    if (readValueIds.isEmpty()) {
      return Optional.of(Map.of());
    }

    try {
      Map<ReadValueId, AccessResult> results =
          server.getAccessController().checkReadAccess(session, readValueIds);

      // Copy the answers to what was asked. The transfer looks them up under the Subscription's
      // lock, where the AccessController's Map must not run, and takes a missing answer to mean
      // that the item was not checked.
      var checked = new HashMap<ReadValueId, AccessResult>();

      for (ReadValueId readValueId : readValueIds) {
        AccessResult result = results.get(readValueId);

        if (result != null) {
          checked.put(readValueId, result);
        }
      }

      return Optional.of(checked);
    } catch (Throwable t) {
      logger.warn(
          "Read access check failed for Subscription {} transferred to Session {}",
          subscription.getId(),
          session.getSessionId(),
          t);

      return Optional.empty();
    }
  }

  /**
   * Check {@code subscription}'s data items again for {@code session}, after an identity or
   * endpoint change of the Session overtook the check made before the transfer, and apply each
   * answer to an item still on the Session at the access epoch read before this check.
   *
   * <p>If the check throws, every item is denied with {@link #READ_ACCESS_CHECK_FAILED}, whatever
   * it was answered before. The answer an item holds can be the one for the user the Session had
   * before the change, as {@link SubscriptionManager#refreshReadAccess()} describes. The transfer
   * then has the items checked again until a check can be made.
   *
   * <p>An item whose check answered no decision falls back on the first check's denial, if that
   * check denied it and no other check has answered for the item since it moved, and keeps the
   * answer it has otherwise. It discards the values it queued, so nothing sampled for the Session
   * as it was is sent on it. An item whose check was overtaken again keeps holding its queue back;
   * the refresh of the change that overtook this check applies the answer for that change. An item
   * that another transfer has moved since this check began, even back to {@code session}, is left
   * alone too: that transfer applies the answer for the item's new stay.
   *
   * <p>The refresh of the change that overtook the transfer can check the same items beside this
   * check, at the same access epoch. Each check {@linkplain
   * MonitoredDataItem#beginReadAccessCheck() begins} before it calls the controller, and an item
   * keeps the decision of the check that began last. An item that holds the decision of a check
   * that began after this one leaves this answer out.
   *
   * <p>The initial values the transfer was asked for are not sent from here. Each item has owed its
   * own since it moved, and sends it with the first answer to release its queue, this check's or
   * the refresh's, in the step that releases the queue.
   *
   * @param moves the Subscription's {@linkplain Subscription#getMoves() count of moves} when the
   *     transfer committed.
   */
  private void recheckReadAccess(Session session, Subscription subscription, long moves) {

    long accessEpoch = session.getAccessEpoch();

    List<BaseMonitoredItem<?>> items;
    long[] itemMoves;
    long[] itemChecks;

    // Read before the check, and together, so that every item is on the stay this transfer gave
    // it. A later transfer checks the items itself.
    synchronized (subscription) {
      if (subscription.getMoves() != moves) {
        return;
      }

      items = List.copyOf(subscription.getMonitoredItems().values());
      itemMoves =
          items.stream()
              .mapToLong(
                  item -> item instanceof MonitoredDataItem dataItem ? dataItem.getMoves() : 0L)
              .toArray();

      // Begun before the check, and after the access epoch and the moves were read. The refresh
      // of the change that overtook the transfer checks the same items at the same access epoch,
      // beside this check. Each item keeps the decision of the check that began last.
      itemChecks =
          items.stream()
              .mapToLong(item ->
                  item instanceof MonitoredDataItem dataItem ? dataItem.beginReadAccessCheck() : 0L)
              .toArray();
    }

    Optional<Map<ReadValueId, AccessResult>> checked = checkReadAccess(session, subscription);

    for (int i = 0; i < items.size(); i++) {
      BaseMonitoredItem<?> item = items.get(i);
      AccessResult result =
          checked.isPresent() ? checked.get().get(item.getReadValueId()) : READ_ACCESS_CHECK_FAILED;
      boolean decided = result != null && result.isDecision();

      if (item instanceof MonitoredDataItem dataItem) {
        // Compared and applied under the item's lock, like the refresh this stands in for, so
        // the answer of a change that overtook this check, of a transfer that has moved the
        // item since, or of a check that began after this one is never replaced. The answer
        // releases the queue the item has held back since it moved, and the item decides what
        // that queue keeps and whether it still owes an initial value.
        dataItem.setReadAccessResultAfterSessionChange(
            result, session, itemMoves[i], accessEpoch, itemChecks[i]);
      } else if (item instanceof DataItem dataItem && decided) {
        dataItem.setReadAccessResult(result, session, accessEpoch);
      }
    }
  }

  private static boolean sessionsHaveSameUser(Session s1, Session s2) {
    Identity i1 = s1.getIdentity();
    Identity i2 = s2.getIdentity();
    return i1 != null && i2 != null && i1.equalTo(i2);
  }
}
