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
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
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
import org.eclipse.milo.opcua.sdk.server.events.EventContentFilter;
import org.eclipse.milo.opcua.sdk.server.events.FilterContext;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.objects.ConditionTypeNode;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.stack.core.AttributeId;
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
 * pass the item's where clause and that its Session may receive: the ReceiveEvents Permission on
 * the Event's EventType and SourceNode (OPC 10000-3 §8.55), as decided by the server's {@link
 * AccessController}. {@link #onRefreshMarker} takes the RefreshStart, RefreshEnd, and
 * RefreshRequired markers, and the item makes an EventQueueOverflow Event itself when its queue
 * overflows. Those tell the client about the item, so they skip both the where clause and the
 * ReceiveEvents check.
 *
 * <p>Each queued Event keeps the EventType and SourceNode it was checked for, and the queue as a
 * whole is published only while the Events in it were checked for the Session as it is now: the
 * Session the item is on, at that Session's current {@link Session#getAccessEpoch() access epoch}.
 * When the Session behind the item changes, through an ActivateSession that changes its user
 * identity or endpoint or a TransferSubscriptions that moves the item, the queue is held back from
 * that moment, without any call, until the server calls {@link #recheckQueuedEvents}. The recheck
 * drops the queued Events the Session may no longer receive and releases the rest.
 */
public class MonitoredEventItem extends BaseMonitoredItem<MonitoredEventItem.QueuedEvent>
    implements EventItem {

  private static final Logger LOGGER = LoggerFactory.getLogger(MonitoredEventItem.class);

  /** How many times an Event is checked before Session changes that keep overtaking it win. */
  private static final int MAX_DELIVERY_ATTEMPTS = 3;

  /** The fields an event can't be sent without: they can't hold a StatusCode (Part 4 §7.22.3). */
  private static final Set<QualifiedName> REQUIRED_FIELDS =
      Set.of(
          new QualifiedName(0, "EventId"),
          new QualifiedName(0, "EventType"),
          new QualifiedName(0, "ReceiveTime"));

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
   * What every Event in the queue was checked for, or {@code null} before anything was queued. The
   * queue is published only while this is the {@linkplain #currentAuthorization() current
   * authorization}. Written under this item's lock.
   */
  private volatile @Nullable Authorization queueAuthorization;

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
   * may receive it: the server's {@link AccessController} must not deny the Session the
   * ReceiveEvents Permission on the Event's EventType and SourceNode (OPC 10000-3 §8.55).
   *
   * <p>Live Events and the Condition Events that ConditionRefresh replays both arrive here. An
   * exception from the filter or the access check is logged and the Event is not delivered.
   *
   * @param eventNode the Event to deliver.
   */
  @Override
  public void onEvent(BaseEventTypeNode eventNode) {
    try {
      if (whereClauseGood) {
        deliver(eventNode, filter.getWhereClause());
      }
    } catch (Exception e) {
      LOGGER.error("Event filter or access check failed: {}", e.getMessage(), e);
    }
  }

  /**
   * Queue {@code eventNode} if it passes {@code whereClause} and this item's Session may receive
   * it.
   *
   * <p>The where clause, the access check, and the select clauses all run for the Session the item
   * is on when the attempt starts, at that Session's access epoch, and the Event is queued only if
   * the item is still on that Session at that epoch. Otherwise the answers may be for the Session
   * as it was before a change, so the Event is checked again. After {@value #MAX_DELIVERY_ATTEMPTS}
   * attempts overtaken like that, the Event is dropped.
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

      if (!EventContentFilter.evaluate(context, whereClause, eventNode)
          || !mayReceive(session, origin)) {
        return;
      }

      Variant[] fields = selectEventFields(context, eventNode);

      if (fields == null) {
        return;
      }

      synchronized (this) {
        if (authorization.equals(currentAuthorization())) {
          enqueueChecked(authorization, new QueuedEvent(fields, origin), conditionDerived);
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
   * Whether {@code session} may receive an Event from {@code origin}, as the server's cached
   * ReceiveEvents decision says.
   */
  private boolean mayReceive(Session session, EventOrigin origin) {
    AccessResult result =
        server
            .getAccessControlManager()
            .getReceiveEventsAccessCache()
            .getOrCheck(session, origin.eventType(), origin.sourceNode());

    return !result.isDenied();
  }

  /**
   * Check the Events queued on this item again for {@code session}, drop those it may not receive,
   * and release the rest for publishing, if this item is on {@code session} when the recheck reads
   * its queue.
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

    // Check each origin once. A newer Event can pass a fresh check for the same origin while
    // this one is in flight. Only entries in the snapshot can be discarded by this recheck.
    var decisions = new HashMap<EventOrigin, Boolean>();
    try {
      snapshot.removeIf(
          event ->
              decisions.computeIfAbsent(event.origin, origin -> recheckOrigin(session, origin)));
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
        if (!snapshot.isEmpty()) {
          int queued = queue.size();
          for (int i = 0; i < queued; i++) {
            QueuedEvent event = queue.remove();
            if (!snapshot.contains(event)) {
              queue.add(event);
            }
          }
        }

        queueAuthorization = authorization;
      } catch (RuntimeException e) {
        discardUnreadableQueue(authorization, e);
      }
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
   * Move this item to {@code session}. The queue is held back until {@link #recheckQueuedEvents}
   * has checked it for {@code session}.
   *
   * @param session the Session this item is now on.
   */
  @Override
  public synchronized void setSession(Session session) {
    super.setSession(session);

    moves++;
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
      Variant[] fields = selectEventFields(filterContext(session), eventNode);

      if (fields != null) {
        enqueueChecked(currentAuthorization(), new QueuedEvent(fields, null), false);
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
      if (isRequiredField(selectClauses[i])) {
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

  private static boolean isRequiredField(SimpleAttributeOperand selectClause) {
    QualifiedName[] browsePath = selectClause.getBrowsePath();

    return AttributeId.Value.uid().equals(selectClause.getAttributeId())
        && browsePath != null
        && browsePath.length == 1
        && REQUIRED_FIELDS.contains(browsePath[0]);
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
    return super.hasNotifications() && isQueueAuthorized();
  }

  /**
   * {@inheritDoc}
   *
   * <p>Gathers nothing, and reports the item done, while the queued Events wait for {@link
   * #recheckQueuedEvents} after a change of the Session; the Subscription publishes them on a later
   * cycle.
   */
  @Override
  public synchronized boolean getNotifications(List<UaStructuredType> notifications, int max) {
    if (!queue.isEmpty() && !isQueueAuthorized()) {
      return true;
    }

    boolean more;

    if (eventOverflow.compareAndSet(true, false)) {
      var overflowEvent = new QueuedEvent(generateOverflowEventFields(), null);

      if (discardOldest) {
        // insert overflow event at beginning
        notifications.add(wrapQueueValue(overflowEvent));

        more = super.getNotifications(notifications, max);
      } else {
        // insert overflow event at end
        more = super.getNotifications(notifications, max);
        notifications.add(wrapQueueValue(overflowEvent));
      }
    } else {
      more = super.getNotifications(notifications, max);
    }

    if (queue.isEmpty()) {
      queuedConditionEvents = false;
    }

    if (conditionEventDiscarded && queue.size() < queue.maxSize()) {
      conditionEventDiscarded = false;

      // A RefreshRequired marker is delivered by the ConditionManager (§5.11.4); the default
      // no-op applies to managers that don't track condition state.
      server.getConditionManager().onConditionEventOverflow(this);

      // The marker (if any) is enqueued after super.getNotifications computed 'more'; reflect the
      // now-pending marker so the subscription re-publishes it promptly rather than next interval.
      more = more && queue.isEmpty();
    }

    return more;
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
          selectEventFields(filterContext(session), overflowEvent), new Variant[0]);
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

      filterResult = EventContentFilter.validate(filterContext(session), this.filter);

      ContentFilterElementResult[] elementResults =
          requireNonNullElse(
              filterResult.getWhereClauseResult().getElementResults(),
              new ContentFilterElementResult[0]);

      whereClauseGood =
          Stream.of(elementResults)
              .allMatch(
                  elementResult ->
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

    return new Authorization(session, moves, session.getAccessEpoch());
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

  /** The EventType and SourceNode of an Event: the Nodes its ReceiveEvents check is made on. */
  private record EventOrigin(@Nullable NodeId eventType, @Nullable NodeId sourceNode) {}

  /**
   * What a ReceiveEvents decision is made for: the Session this item is on, the count of its moves
   * that tells one stay on that Session from another, and the Session's access epoch, which changes
   * with its user identity and endpoint.
   */
  private record Authorization(Session session, long moves, long accessEpoch) {}

  /**
   * Evaluates an item's filter for one Session: the one an Event is checked for, so the where
   * clause, the select clauses, and the ReceiveEvents check all answer for the same Session.
   */
  private record SessionFilterContext(OpcUaServer server, Session session)
      implements FilterContext {

    @Override
    public OpcUaServer getServer() {
      return server;
    }

    @Override
    public Optional<Session> getSession() {
      return Optional.of(session);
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

    private QueuedEvent(Variant[] fields, @Nullable EventOrigin origin) {
      this.fields = fields;
      this.origin = origin;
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
