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

import static java.util.Objects.requireNonNullElse;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import io.netty.buffer.ByteBuf;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessCache;
import org.eclipse.milo.opcua.sdk.server.events.EventContentFilter;
import org.eclipse.milo.opcua.sdk.server.events.FilterContext;
import org.eclipse.milo.opcua.sdk.server.events.internal.RequiredEventFields;
import org.eclipse.milo.opcua.sdk.server.events.internal.SessionFilterContext;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.objects.ConditionTypeNode;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElementResult;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFieldList;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilterResult;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.eclipse.milo.opcua.stack.core.util.BufferUtil;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An event MonitoredItem: it queues the selected fields of each Event delivered to it, for its
 * Subscription to publish.
 *
 * <p>Events reach an item in three ways. {@link #onEvent} takes live Events from the server's
 * EventNotifier and the Condition Events that ConditionRefresh replays, and delivers those that
 * pass the item's where clause and that its Session may receive. The server's {@link
 * AccessController} decides that: the Session needs access to the Node the item monitors, as it did
 * to create the item, and the ReceiveEvents Permission on the Event's EventType and SourceNode (OPC
 * 10000-3 §8.55). {@link #onRefreshMarker} takes the RefreshStart, RefreshEnd, and RefreshRequired
 * markers, and the item makes an EventQueueOverflow Event itself when its queue overflows. Those
 * tell the client about the item, so they skip the where clause and the access checks.
 *
 * <p>Each queued Event keeps the EventType and SourceNode it was checked for, and the queue as a
 * whole is published only while the Events in it were checked for the Session as it is now: the
 * Session the item is on, at that Session's current {@link Session#getAccessEpoch() access epoch}.
 * When the Session behind the item changes, through an ActivateSession that changes its user
 * identity or endpoint or a TransferSubscriptions that moves the item, the queue is held back from
 * that moment, without any call, until the server calls {@link #recheckQueuedEvents}. The recheck
 * drops the queued Events the Session may no longer receive and releases the rest.
 *
 * <p>Each queued Event also keeps the user it was queued for, as a count of the changes of user the
 * item has seen. The recheck drops the Events queued for another user without asking whether the
 * Session's user may receive them, so a client that changes the user of a Session loses the Events
 * the item had not yet published, and a one-time Event among them is not sent again. A switch to
 * another user and back loses them too. An activation by the same user, and a
 * TransferSubscriptions, which moves the item between two Sessions of one user, keep them, subject
 * to the notifier and ReceiveEvents checks. The RefreshStart, RefreshEnd, RefreshRequired, and
 * EventQueueOverflow Events belong to no user and are never dropped. If a dropped Event may have
 * been a Condition's, the item asks for a RefreshRequired marker, as it does after an overflow.
 */
public class MonitoredEventItem extends BaseMonitoredItem<MonitoredEventItem.QueuedEvent>
    implements EventItem {

  private static final Logger LOGGER = LoggerFactory.getLogger(MonitoredEventItem.class);

  /** How many times an Event is checked before Session changes that keep overtaking it win. */
  private static final int MAX_DELIVERY_ATTEMPTS = 3;

  private volatile EventFilter filter;
  private volatile EventFilterResult filterResult;

  /**
   * True when the installed filter's where clause validated without error and can be evaluated.
   *
   * <p>Select clause errors do not affect this flag. Part 4 §7.22.3 requires the event to be
   * delivered with a null value in each field whose select clause failed validation; {@link
   * EventContentFilter#select} produces that null.
   */
  private volatile boolean whereClauseGood;

  private final AtomicBoolean eventOverflow = new AtomicBoolean(false);

  /**
   * True while the queue may contain notifications derived from ConditionType-descendant events.
   * Guarded by this item's monitor; cleared when the queue fully drains.
   */
  private boolean queuedConditionEvents = false;

  /**
   * True when a notification that may have derived from a ConditionType-descendant event was
   * discarded and the ConditionManager's {@code onConditionEventOverflow} has not yet been invoked.
   * Guarded by this item's monitor.
   */
  private boolean conditionEventDiscarded = false;

  /**
   * Counts this item's moves to another Session, so that an authorization from before a move never
   * matches one from after it, even when the item moves back to a Session it was on. Written under
   * this item's lock, together with the Session.
   */
  private volatile long moves = 0L;

  /**
   * What to add to the {@linkplain Session#getUserEpoch() user epoch} of this item's Session to get
   * the item's {@linkplain #userGeneration(long) user generation}. A move sets it so that the
   * generation carries on from the Session the item left. Written under this item's lock, together
   * with the Session.
   */
  private volatile long userGenerationOffset = 0L;

  /**
   * What every Event in the queue was checked for, or {@code null} before anything was queued. The
   * queue is published only while this is the {@linkplain #currentAuthorization() current
   * authorization}. Written under this item's lock.
   */
  private volatile @Nullable Authorization queueAuthorization;

  /**
   * The comparison of users that the {@link #setSession(Session, long, long)} call in progress was
   * given, until the move it was made for has used it, or {@code null}. Guarded by this item's
   * lock.
   */
  private @Nullable UserComparison userComparison;

  /**
   * What the {@link #getNotifications(List, int, OriginCollector)} call in progress has gathered,
   * or {@code null} while there is none. Guarded by this item's lock.
   */
  private @Nullable Gather gather;

  public MonitoredEventItem(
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

    super(
        server,
        session,
        id,
        subscriptionId,
        readValueId,
        monitoringMode,
        timestamps,
        clientHandle,
        samplingInterval,
        queueSize,
        discardOldest);
  }

  /**
   * Deliver {@code eventNode} to this item if it passes the where clause and this item's Session
   * may receive it: the server's {@link AccessController} must not deny the Session access to the
   * Node this item monitors, or the ReceiveEvents Permission on the Event's EventType and
   * SourceNode (OPC 10000-3 §8.55).
   *
   * <p>Live Events and the Condition Events that ConditionRefresh replays both arrive here. An
   * exception from the filter, or from the check of whether the Session may receive the Event, is
   * logged and the Event is not delivered. One from the check of a field costs only that field.
   *
   * @param eventNode the Event to deliver.
   */
  @Override
  public void onEvent(BaseEventTypeNode eventNode) {
    try {
      if (whereClauseGood) {
        deliver(eventNode, filter.getWhereClause());
      }
    } catch (Exception | StackOverflowError e) {
      LOGGER.error("Event filter or access check failed: {}", e.getMessage(), e);
    }
  }

  /**
   * Queue {@code eventNode} if it passes {@code whereClause} and this item's Session may receive
   * it.
   *
   * <p>The access check, the where clause, and the select clauses all run for the Session the item
   * is on when the attempt starts, at that Session's access epoch, and the Event is queued, for the
   * user the Session had then, only if the item is still on that Session at that epoch. Otherwise
   * the answers may be for the Session as it was before a change, so the Event is checked again.
   * After {@value #MAX_DELIVERY_ATTEMPTS} attempts overtaken like that, the Event is dropped.
   */
  private void deliver(BaseEventTypeNode eventNode, ContentFilter whereClause) throws UaException {

    var origin = new EventOrigin(eventNode.getEventType(), eventNode.getSourceNode());
    boolean conditionDerived = eventNode instanceof ConditionTypeNode;

    for (int attempt = 1; attempt <= MAX_DELIVERY_ATTEMPTS; attempt++) {
      Authorization authorization;
      synchronized (this) {
        authorization = currentAuthorization();
      }

      Session session = authorization.session();
      FilterContext context = filterContext(session);

      // The access check is a cache lookup for most Events; the where clause can be expensive.
      if (!mayReceive(session, origin)
          || !EventContentFilter.evaluate(context, whereClause, eventNode)) {
        return;
      }

      Variant[] fields = selectEventFields(context, eventNode);

      if (fields == null) {
        return;
      }

      synchronized (this) {
        if (authorization.equals(currentAuthorization())) {
          var event = new QueuedEvent(fields, origin, authorization.userGeneration());

          enqueueChecked(authorization, event, conditionDerived);
          return;
        }
      }
    }

    LOGGER.debug(
        "[id={}] clientHandle={}: Session changes kept overtaking an Event's access check;"
            + " dropping the Event",
        subscriptionId,
        getClientHandle());
  }

  /**
   * Queue {@code event}, checked for {@code authorization}, the current one, under this item's
   * lock. An empty queue holds nothing checked for anything else, so it is released for {@code
   * authorization}; otherwise the queue stays as it was, published or held back.
   */
  private void enqueueChecked(
      Authorization authorization, QueuedEvent event, boolean conditionDerived) {

    if (queue.isEmpty()) {
      queueAuthorization = authorization;
    }

    enqueueEvent(event, conditionDerived);
  }

  /**
   * Whether {@code session} may receive an Event from {@code origin} through this item, as the
   * server's cached decisions say: it may still access the Node this item monitors, and it has the
   * ReceiveEvents Permission on the Event's own Nodes.
   */
  private boolean mayReceive(Session session, EventOrigin origin) {
    if (!mayAccessNotifier(session)) {
      return false;
    }

    AccessResult result =
        server
            .getAccessControlManager()
            .getReceiveEventsAccessCache()
            .getOrCheck(session, origin.eventType(), origin.sourceNode());

    return !result.isDenied();
  }

  /**
   * Whether {@code session} may access the Node this item monitors, by the check
   * CreateMonitoredItems made for the user who created the item. The user may have changed since,
   * and the item must not deliver to a user it could not have been created for (Part 4 §5.7.3.1).
   *
   * <p>As when the item is created, only a denial counts. This is asked for every Event, so a
   * decision the cache has is taken from it directly.
   */
  private boolean mayAccessNotifier(Session session) {
    ReadValueId notifier = getReadValueId();

    ReadAccessCache cache = server.getAccessControlManager().getReadAccessCache();

    AccessResult result =
        cache
            .get(session, notifier)
            .orElseGet(() -> cache.getOrCheck(session, List.of(notifier)).get(notifier));

    return result == null || !result.isDenied();
  }

  /**
   * Check the Events queued on this item again for {@code session}, drop those queued for another
   * user and those it may not receive, and release the rest for publishing, if this item is on
   * {@code session} when the recheck reads its queue.
   *
   * <p>Each queued Event was checked for this item's Session as it was when the Event arrived. When
   * the Session behind the item changes, through an ActivateSession that changes its user identity
   * or endpoint or a TransferSubscriptions that moves this item, the queue is held back from that
   * moment until this call releases it. The server calls it after each such change, once the change
   * is committed. A caller whose change may have made the cached ReceiveEvents decisions wrong in
   * other ways drops them first, with {@link
   * org.eclipse.milo.opcua.sdk.server.access.AccessControlManager#invalidateReadAccess}. An item
   * that has moved to another Session is left alone: its queued Events are that Session's concern,
   * and the move rechecks them.
   *
   * <p>An Event queued for another user is dropped without a check, even if the Session's user may
   * receive it: the item's {@linkplain #userGeneration(long) user generation} has changed since the
   * Event was queued. The Events queued since the change, for the user the Session has now, are
   * checked like the rest. If a dropped Event may have been a Condition's, the client's view of the
   * Condition is stale, as after an overflow, and the item asks the ConditionManager for a
   * RefreshRequired marker.
   *
   * <p>The checks run outside this item's lock, so the item keeps taking Events and its
   * Subscription keeps publishing its other items meanwhile. If the Session changes again, or this
   * item moves, before the checks finish, this call changes nothing and leaves the queue held back
   * for the recheck that follows that change. RefreshStart, RefreshEnd, and RefreshRequired markers
   * stay queued. An Event whose check throws is dropped. The result applies only to the entries
   * read at the start of the check. If the queue itself cannot be read, the item discards it and
   * resumes with new Events.
   *
   * @param session the Session this item must be on, and the one the queued Events must be
   *     receivable by.
   */
  public void recheckQueuedEvents(Session session) {
    Authorization authorization;
    Set<QueuedEvent> snapshot = Collections.newSetFromMap(new IdentityHashMap<>());

    synchronized (this) {
      authorization = currentAuthorization();
      if (authorization.session() != session) {
        return;
      }

      try {
        for (int i = 0; i < queue.size(); i++) {
          QueuedEvent event = queue.get(i);
          if (event.origin != null) {
            snapshot.add(event);
          }
        }
      } catch (RuntimeException e) {
        discardUnreadableQueue(authorization, e);
        return;
      }
    }

    // Check each origin once, and only for the Events queued for the Session's user. A newer
    // Event can pass a fresh check for the same origin while this one is in flight. Only
    // entries in the snapshot can be discarded by this recheck.
    long userGeneration = authorization.userGeneration();
    var decisions = new HashMap<EventOrigin, Boolean>();
    try {
      snapshot.removeIf(event ->
          event.userGeneration == userGeneration
              && decisions.computeIfAbsent(event.origin, origin -> recheckOrigin(session, origin)));
    } catch (RuntimeException e) {
      // Only verified entries have left the snapshot. Discard the rest.
      LOGGER.warn(
          "[id={}] clientHandle={}: incomplete queue recheck",
          subscriptionId,
          getClientHandle(),
          e);
    }

    synchronized (this) {
      if (!authorization.equals(currentAuthorization())) {
        return;
      }

      try {
        boolean droppedForAnotherUser = false;

        if (!snapshot.isEmpty()) {
          int queued = queue.size();
          for (int i = 0; i < queued; i++) {
            QueuedEvent event = queue.remove();
            if (!snapshot.contains(event)) {
              queue.add(event);
            } else if (event.userGeneration != userGeneration) {
              droppedForAnotherUser = true;
            }
          }
        }

        queueAuthorization = authorization;

        // The Session's user might have received what was dropped. Which entries derived from
        // condition events is not tracked, as for an overflow, so this over-approximates too.
        if (droppedForAnotherUser && queuedConditionEvents) {
          conditionEventDiscarded = true;
        }
      } catch (RuntimeException e) {
        discardUnreadableQueue(authorization, e);
      }

      // Here and not on the next drain, which an emptied queue would not get.
      requestRefreshRequired();
    }
  }

  private boolean recheckOrigin(Session session, EventOrigin origin) {
    try {
      return mayReceive(session, origin);
    } catch (Exception e) {
      LOGGER.warn(
          "[id={}] clientHandle={}: queued Event access check failed",
          subscriptionId,
          getClientHandle(),
          e);
      return false;
    }
  }

  // Under the item lock. A queue we cannot inspect must never publish its old contents or
  // prevent this item from publishing new Events. Other items can finish their own rechecks.
  private void discardUnreadableQueue(Authorization authorization, RuntimeException failure) {
    queue.clear();
    queuedConditionEvents = false;
    queueAuthorization = authorization;
    LOGGER.warn(
        "[id={}] clientHandle={}: discarded unreadable Event queue",
        subscriptionId,
        getClientHandle(),
        failure);
  }

  /**
   * Move this item to {@code session}, without saying that it has the user of the Session the item
   * leaves. The queue is held back until {@link #recheckQueuedEvents} has checked it for {@code
   * session}, and that check drops the Events queued before the move, as queued for another user.
   *
   * <p>A call with the Session the item is already on moves nothing, so the queued Events stay
   * queued for their user. The queue is still held back until the recheck, as it always was.
   *
   * <p>A TransferSubscriptions, which compares the users of the two Sessions, calls {@link
   * #setSession(Session, long, long)}, and that method moves the item through this one. A subclass
   * that overrides this method finds the item moved, for the user it has on {@code session}, as
   * soon as its call to this method returns.
   *
   * @param session the Session this item is now on.
   */
  @Override
  public synchronized void setSession(Session session) {
    Session previous = this.session;

    if (session != previous) {
      // Read here, as the item moves: a subclass can run code of its own before it calls this.
      long previousUserEpoch = previous.getUserEpoch();
      long userGeneration = userGeneration(previousUserEpoch);

      UserComparison comparison = this.userComparison;

      if (comparison != null && comparison.isFor(previous, session)) {
        // For this move, and no later one.
        this.userComparison = null;

        // The Session the item leaves has changed its user since the comparison, which was
        // made for the user before the change.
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
    }

    super.setSession(session);
    moves++;
  }

  /**
   * Move this item to {@code session}, which the caller found to have the user of the Session the
   * item leaves. The queue is held back until {@link #recheckQueuedEvents} has checked it for
   * {@code session}.
   *
   * <p>The caller reads the {@linkplain Session#getUserEpoch() user epoch} of each Session, then
   * compares their users. The comparison holds for the two Sessions at those epochs. If the Session
   * the item leaves is still at {@code previousUserEpoch}, the Events queued for its user stay
   * queued for the user of {@code session} for as long as it stays at {@code userEpoch}. If either
   * Session has changed its user since the caller read its epoch, even to another user and back,
   * the check that follows the move drops them, as queued for another user.
   *
   * <p>The move itself is made by {@link #setSession(Session)}, so a subclass that overrides that
   * method to learn of the item's moves is told of this one too. The comparison is used for one
   * move only, from the Session the item is on when this is called to {@code session}, and only
   * during this call. An exception discards any unused comparison. If the superclass setter has
   * already moved the item, the move stands.
   *
   * @param session the Session this item is now on.
   * @param previousUserEpoch the user epoch of the Session the item leaves, read before the users
   *     were compared.
   * @param userEpoch the user epoch of {@code session}, read before the users were compared.
   */
  public synchronized void setSession(Session session, long previousUserEpoch, long userEpoch) {
    // A subclass can call this again from its setter. Each call has its own comparison, and the
    // one of the call around it is back in place when the inner call is over.
    UserComparison outer = this.userComparison;
    this.userComparison = new UserComparison(this.session, session, previousUserEpoch, userEpoch);

    try {
      setSession(session);
    } finally {
      this.userComparison = outer;
    }
  }

  /**
   * Deliver a ConditionRefresh marker event (RefreshStart, RefreshEnd, or RefreshRequired) to this
   * item: select clauses are evaluated but the where clause is bypassed, as Part 9 §4.5 requires
   * marker events be delivered regardless of the item's filter. The ReceiveEvents check is skipped
   * too: a marker tells the client about this item, not about the AddressSpace.
   *
   * <p>Used only by ConditionRefresh/ConditionRefresh2 execution and RefreshRequired delivery; all
   * other delivery goes through {@link #onEvent(BaseEventTypeNode)}.
   *
   * @param eventNode the marker event to deliver.
   */
  public synchronized void onRefreshMarker(BaseEventTypeNode eventNode) {
    if (whereClauseGood) {
      Variant[] fields = selectEventFields(itemEventContext(), eventNode);

      if (fields != null) {
        enqueueChecked(currentAuthorization(), new QueuedEvent(fields), false);
      }
    }
  }

  /**
   * Select an event's fields with the installed filter's select clauses.
   *
   * <p>EventId, EventType and ReceiveTime can't hold a StatusCode in place of a value the server
   * can't encode, or one larger than the Session's MaxResponseMessageSize, as other fields can when
   * the event is published (Part 4 §7.22.3). So each of them that is selected is encoded here, and
   * an event with one that can't be sent is not sent at all. Here the event is judged by the select
   * clauses that selected its fields, whatever the filter is when it is published.
   *
   * @return the event's fields, or {@code null} if the event can't be sent.
   */
  private Variant @Nullable [] selectEventFields(
      FilterContext context, BaseEventTypeNode eventNode) {
    SimpleAttributeOperand[] selectClauses = filter.getSelectClauses();

    if (selectClauses == null) {
      return new Variant[0];
    }

    Variant[] fields = EventContentFilter.select(context, selectClauses, eventNode);

    for (int i = 0; i < selectClauses.length && i < fields.length; i++) {
      if (RequiredEventFields.isSelectedBy(selectClauses[i])) {
        Throwable failure = encodeFailure(fields[i]);

        if (failure != null) {
          LOGGER.warn(
              "[id={}] clientHandle={}: event field {} can't be sent, and the event can't be"
                  + " sent without it; dropping the event: {}",
              subscriptionId,
              getClientHandle(),
              i,
              failure.toString());

          return null;
        }
      }
    }

    return fields;
  }

  /**
   * Encode an event field only to learn whether the server can send it.
   *
   * @return what the encoder threw, a Bad_EncodingLimitsExceeded {@link UaSerializationException}
   *     if the field is larger than the Session's MaxResponseMessageSize, or {@code null} if the
   *     field can be sent.
   */
  private @Nullable Throwable encodeFailure(Variant field) {
    ByteBuf buffer = BufferUtil.pooledBuffer();

    try {
      new OpcUaBinaryEncoder(server.getEncodingContext()).setBuffer(buffer).encodeVariant(field);

      long limit = maxResponseMessageSize();

      if (limit > 0 && buffer.readableBytes() > limit) {
        return new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            "encoded size "
                + buffer.readableBytes()
                + " exceeds the Session's MaxResponseMessageSize "
                + limit);
      }

      return null;
    } catch (RuntimeException | StackOverflowError e) {
      return e;
    } finally {
      buffer.release();
    }
  }

  /** The Session's MaxResponseMessageSize, or 0 if it sets no limit. */
  private long maxResponseMessageSize() {
    Session session = getSession();
    UInteger limit = session != null ? session.getMaxResponseMessageSize() : null;

    return limit != null ? limit.longValue() : 0L;
  }

  @Override
  protected synchronized void enqueue(QueuedEvent value) {
    // Base-class path (queue-size modification re-enqueues drained values); whether the values
    // derived from condition events is unknown, so carry the current approximation forward.
    enqueueEvent(value, queuedConditionEvents);
  }

  private synchronized void enqueueEvent(QueuedEvent value, boolean conditionDerived) {
    if (queue.size() < queue.maxSize()) {
      queue.add(value);
    } else {
      // A queued notification is discarded. If it may have derived from a condition event the
      // client's condition state is now stale: flag it so a RefreshRequired marker is delivered
      // once the queue has capacity again (§5.11.4). The discarded notification's provenance is
      // not tracked per-entry; "the queue held a condition-derived notification" over-approximates
      // it, which at worst prompts a redundant refresh.
      if (conditionDerived || queuedConditionEvents) {
        conditionEventDiscarded = true;
      }

      if (getQueueSize() > 1) {
        eventOverflow.set(true);

        Subscription subscription =
            session.getSubscriptionManager().getSubscription(subscriptionId);

        if (subscription != null) {
          subscription.getSubscriptionDiagnostics().getEventQueueOverflowCount().increment();
        }
      }

      if (discardOldest) {
        queue.add(value);
      } else {
        queue.set(queue.maxSize() - 1, value);
      }
    }

    if (conditionDerived) {
      queuedConditionEvents = true;
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>An item whose queued Events were checked for the Session as it was before a change reports
   * none until {@link #recheckQueuedEvents} has checked them for the Session as it is now.
   */
  @Override
  public boolean hasNotifications() {
    // The recheck can discard every queued Event. The overflow Event is generated at gather time.
    boolean overflowReady = eventOverflow.get() && getMonitoringMode() == MonitoringMode.Reporting;
    return (overflowReady || super.hasNotifications()) && isQueueAuthorized();
  }

  /**
   * {@inheritDoc}
   *
   * <p>Gathers nothing, and reports the item done, while the queued Events wait for {@link
   * #recheckQueuedEvents} after a change of the Session; the Subscription publishes them on a later
   * cycle.
   *
   * <p>{@link #getNotifications(List, int, OriginCollector)} relies on the rule that an override
   * only adds to the end of {@code notifications}: it accounts for what the list gained during the
   * call, and for nothing the list held before.
   */
  @Override
  public synchronized boolean getNotifications(List<UaStructuredType> notifications, int max) {
    if ((!queue.isEmpty() || eventOverflow.get()) && !isQueueAuthorized()) {
      return true;
    }

    boolean more;

    if (eventOverflow.compareAndSet(true, false)) {
      var overflowEvent = new QueuedEvent(generateOverflowEventFields());

      if (discardOldest) {
        // insert overflow event at beginning
        gatherUnqueued(overflowEvent, notifications);

        more = super.getNotifications(notifications, max);
      } else {
        // insert overflow event at end
        more = super.getNotifications(notifications, max);

        gatherUnqueued(overflowEvent, notifications);
      }
    } else {
      more = super.getNotifications(notifications, max);
    }

    if (queue.isEmpty()) {
      queuedConditionEvents = false;
    }

    if (requestRefreshRequired()) {
      // The marker (if any) is enqueued after super.getNotifications computed 'more'; reflect the
      // now-pending marker so the subscription re-publishes it promptly rather than next interval.
      more = more && queue.isEmpty();
    }

    return more;
  }

  /**
   * Ask the ConditionManager for a RefreshRequired marker, if a notification that may have derived
   * from a condition event was discarded and the queue has room for the marker. Called under this
   * item's lock.
   *
   * @return {@code true} if the ConditionManager was asked.
   */
  private boolean requestRefreshRequired() {
    if (conditionEventDiscarded && queue.size() < queue.maxSize()) {
      conditionEventDiscarded = false;

      // A RefreshRequired marker is delivered by the ConditionManager (§5.11.4); the default
      // no-op applies to managers that don't track condition state.
      server.getConditionManager().onConditionEventOverflow(this);

      return true;
    }

    return false;
  }

  /**
   * Add {@code event}, which the item made for this gather and never queued, to {@code
   * notifications}, as {@link #getNotifications(List, int)} adds a queued Event. Called under this
   * item's lock.
   */
  private void gatherUnqueued(QueuedEvent event, List<UaStructuredType> notifications) {
    EventFieldList notification = wrapQueueValue(event);

    notifications.add(notification);
    onGathered(event, notification, notifications);
  }

  @Override
  void onGathered(
      QueuedEvent event, UaStructuredType notification, List<UaStructuredType> notifications) {

    Gather gather = this.gather;

    // A subclass can start another gather on this item, into another list, while it wraps an
    // Event of the one in progress. What that gather takes went to its own list.
    if (gather != null && gather.notifications == notifications) {
      gather.add(event, notification);
    }
  }

  /**
   * Gather this item's notifications as {@link #getNotifications(List, int)} does, and tell {@code
   * origins} what the gathered Events were checked for.
   *
   * <p>A Subscription keeps the origins with the NotificationMessage it retains for Republish, so
   * the Events in the message can be checked again for the Session as it is after a change. The
   * RefreshStart, RefreshEnd, RefreshRequired, and EventQueueOverflow Events tell the client about
   * this item and have no origin.
   *
   * <p>The item records each Event as the Event leaves the queue. The origins are therefore those
   * of the Events this call gathered, however few of the queued Events that is and whatever a
   * subclass does to wrap them, and a gather costs no more than the Events it takes. A gather that
   * a subclass starts on this item while this one is in progress records its own Events. If {@code
   * notifications} gained anything but the Events the item added to it, in the order it added them,
   * a subclass put it there: the item cannot say what such a notification was checked for, and
   * tells {@code origins} so.
   *
   * <p>The item looks only at what the list gained, from the size the list had when this call
   * started, so that a gather costs nothing for the notifications already in the list. A subclass
   * must therefore leave those as they were, in number, order, and content, and only add after
   * them. A subclass that removes, replaces, or reorders an earlier entry is not found out, and the
   * origins recorded for the list no longer describe it.
   *
   * @param notifications the list to add the gathered notifications to.
   * @param max the largest number of queued Events to gather.
   * @param origins told what the gathered Events were checked for, once the gather is over and this
   *     call no longer holds this item's lock.
   * @return {@code true} if this item has nothing more to gather in this publishing cycle.
   */
  public boolean getNotifications(
      List<UaStructuredType> notifications, int max, OriginCollector origins) {

    var gather = new Gather(notifications);
    boolean gatheredAll;

    synchronized (this) {
      Gather outer = this.gather;
      this.gather = gather;

      try {
        gatheredAll = getNotifications(notifications, max);
      } finally {
        this.gather = outer;
      }
    }

    gather.report(origins);

    return gatheredAll;
  }

  @NonNull
  private Variant[] generateOverflowEventFields() {
    BaseEventTypeNode overflowEvent = null;

    try {
      UUID eventId = UUID.randomUUID();

      overflowEvent =
          server
              .getEventInstantiator()
              .createEvent(new NodeId(1, eventId), NodeIds.EventQueueOverflowEventType);

      overflowEvent.setBrowseName(new QualifiedName(1, "EventQueueOverflow"));
      overflowEvent.setDisplayName(LocalizedText.english("EventQueueOverflow"));

      ByteBuffer buffer = ByteBuffer.allocate(64);
      buffer.putLong(eventId.getMostSignificantBits());
      buffer.putLong(eventId.getLeastSignificantBits());

      overflowEvent.setEventId(ByteString.of(buffer.array()));
      overflowEvent.setEventType(NodeIds.EventQueueOverflowEventType);
      overflowEvent.setSourceNode(NodeIds.Server);
      overflowEvent.setSourceName("Server");
      overflowEvent.setTime(DateTime.now());
      overflowEvent.setReceiveTime(DateTime.NULL_VALUE);
      overflowEvent.setMessage(LocalizedText.english("Event Queue Overflow"));
      overflowEvent.setSeverity(ushort(0));

      return requireNonNullElse(
          selectEventFields(itemEventContext(), overflowEvent), new Variant[0]);
    } catch (UaException e) {
      LOGGER.error("Error creating overflow event: {}", e.getMessage(), e);

      return new Variant[0];
    } finally {
      if (overflowEvent != null) {
        overflowEvent.delete();
      }
    }
  }

  @Override
  public ExtensionObject getFilterResult() {
    return ExtensionObject.encode(server.getStaticEncodingContext(), filterResult);
  }

  @Override
  public void installFilter(MonitoringFilter filter) throws UaException {
    if (filter instanceof EventFilter eventFilter) {
      this.filter = eventFilter;

      filterResult =
          eventFilter instanceof SessionFilterContext.ValidatedFilter validated
              ? validated.result()
              : EventContentFilter.validate(filterContext(session), eventFilter);

      ContentFilterElementResult[] elementResults =
          requireNonNullElse(
              filterResult.getWhereClauseResult().getElementResults(),
              new ContentFilterElementResult[0]);

      whereClauseGood =
          Stream.of(elementResults)
              .allMatch(elementResult ->
                  elementResult.getStatusCode().isGood()
                      && Stream.of(
                              requireNonNullElse(
                                  elementResult.getOperandStatusCodes(), new StatusCode[0]))
                          .allMatch(StatusCode::isGood));
    } else {
      whereClauseGood = false;

      throw new UaException(StatusCodes.Bad_MonitoredItemFilterUnsupported);
    }
  }

  @Override
  protected EventFieldList wrapQueueValue(QueuedEvent value) {
    return new EventFieldList(getClientHandleUInt(), value.fields());
  }

  @Override
  public boolean isSamplingEnabled() {
    return getMonitoringMode() != MonitoringMode.Disabled;
  }

  /**
   * The authorization an Event delivered now is checked for. Read under this item's lock, it is
   * consistent; read without it, it may mix a move in progress with the state before it, which
   * matches no authorization and only holds the queue back a little longer.
   */
  private Authorization currentAuthorization() {
    Session session = this.session;

    // The access epoch first. The Session changes it together with its user, so the user read
    // after it is never older than it.
    long accessEpoch = session.getAccessEpoch();

    return new Authorization(session, moves, accessEpoch, userGeneration(session.getUserEpoch()));
  }

  /**
   * Get a count of the changes of the user this item queues Events for, across the Sessions it has
   * been on: the changes of user of each of those Sessions while the item was on it, and the moves
   * that did not keep the user. An Event queued at another value was queued for another user.
   *
   * @param userEpoch the user epoch of the Session this item is on.
   */
  private long userGeneration(long userEpoch) {
    return userGenerationOffset + userEpoch;
  }

  /**
   * Whether the queued Events may be published: they were all checked for the current
   * authorization. Read without the lock by {@link #hasNotifications()}, where a stale answer costs
   * at most a publishing cycle, and under it by {@link #getNotifications}.
   */
  private boolean isQueueAuthorized() {
    Authorization authorization = queueAuthorization;

    return authorization != null && authorization.equals(currentAuthorization());
  }

  private FilterContext filterContext(Session session) {
    return new SessionFilterContext(server, session);
  }

  /**
   * The context to select the fields of an Event that tells the client about this item with. It
   * names no Session, so the fields are not checked: they hold nothing of the AddressSpace, and the
   * {@link AccessController} is not called under this item's lock.
   */
  private FilterContext itemEventContext() {
    return new FilterContext() {
      @Override
      public OpcUaServer getServer() {
        return server;
      }

      @Override
      public Optional<Session> getSession() {
        return Optional.empty();
      }
    };
  }

  /** The EventType and SourceNode of an Event: the Nodes its ReceiveEvents check is made on. */
  private record EventOrigin(@Nullable NodeId eventType, @Nullable NodeId sourceNode) {}

  /**
   * What the caller of {@link #setSession(Session, long, long)} found: the user {@code previous}
   * had at {@code previousUserEpoch} is the user {@code session} had at {@code userEpoch}. It says
   * nothing of a move between any other two Sessions.
   */
  private record UserComparison(
      Session previous, Session session, long previousUserEpoch, long userEpoch) {

    /** Whether this is a comparison of the users of the two Sessions of a move. */
    private boolean isFor(Session previous, Session session) {
      return this.previous == previous && this.session == session;
    }
  }

  /**
   * What a ReceiveEvents decision is made for: the Session this item is on, the count of its moves
   * that tells one stay on that Session from another, the Session's access epoch, which changes
   * with its user identity and endpoint, and the item's {@linkplain #userGeneration(long) user
   * generation}, which changes with the user.
   */
  private record Authorization(
      Session session, long moves, long accessEpoch, long userGeneration) {}

  /**
   * Told what the notifications of one {@linkplain #getNotifications(List, int, OriginCollector)
   * gather} were checked for, so that whoever keeps the notifications can check them again.
   */
  public interface OriginCollector {

    /**
     * Add the origin of an Event that was checked for the ReceiveEvents Permission.
     *
     * @param eventType the EventType of the Event, or {@code null} if it has none.
     * @param sourceNode the SourceNode of the Event, or {@code null} if it has none.
     */
    void addOrigin(@Nullable NodeId eventType, @Nullable NodeId sourceNode);

    /**
     * Add the origin of a notification the item cannot account for: a subclass added it, and the
     * item neither took it from its queue nor made it. Nothing says what to check it against, so it
     * cannot be checked again.
     */
    void addUnknownOrigin();
  }

  /**
   * What one {@link #getNotifications(List, int, OriginCollector)} call has added to its list: the
   * Events, and the notification each became, in the order the item added them.
   */
  private static final class Gather {

    private final List<UaStructuredType> notifications;
    private final int first;

    private final List<QueuedEvent> events = new ArrayList<>();
    private final List<UaStructuredType> gathered = new ArrayList<>();

    private Gather(List<UaStructuredType> notifications) {
      this.notifications = notifications;
      this.first = notifications.size();
    }

    private void add(QueuedEvent event, UaStructuredType notification) {
      events.add(event);
      gathered.add(notification);
    }

    /** Tell {@code origins} what this gather added to its list. Called once the gather is over. */
    private void report(OriginCollector origins) {
      for (QueuedEvent event : events) {
        EventOrigin origin = event.origin;

        if (origin != null) {
          origins.addOrigin(origin.eventType(), origin.sourceNode());
        }
      }

      if (!accountsForItsList()) {
        origins.addUnknownOrigin();
      }
    }

    /**
     * Whether the list holds, from where this gather started, the notifications the item added to
     * it, in that order, and nothing else.
     */
    private boolean accountsForItsList() {
      if (notifications.size() - first != gathered.size()) {
        return false;
      }

      Iterator<UaStructuredType> added = notifications.listIterator(first);

      for (UaStructuredType notification : gathered) {
        if (added.next() != notification) {
          return false;
        }
      }

      return true;
    }
  }

  /**
   * An Event queued for publishing. Subclasses that override {@link
   * MonitoredEventItem#enqueue(QueuedEvent) enqueue} should pass the original entry to the
   * superclass so it retains its permission checks across queue resizes and Session changes.
   */
  public static final class QueuedEvent {

    private final Variant[] fields;
    private final @Nullable EventOrigin origin;
    private final long userGeneration;

    /** An Event checked for {@code origin} and queued for the user of {@code userGeneration}. */
    private QueuedEvent(Variant[] fields, EventOrigin origin, long userGeneration) {
      this.fields = fields;
      this.origin = origin;
      this.userGeneration = userGeneration;
    }

    /** An Event that tells the client about the item: it has no origin and belongs to no user. */
    private QueuedEvent(Variant[] fields) {
      this.fields = fields;
      this.origin = null;
      this.userGeneration = 0L;
    }

    /**
     * Get the selected fields for this notification.
     *
     * @return the queued fields in select-clause order. Treat the array as read-only.
     */
    public Variant[] fields() {
      return fields;
    }
  }
}
