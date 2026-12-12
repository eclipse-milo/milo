/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

/**
 * Server-side Subscriptions and MonitoredItems (OPC UA Part 4 §5.13 and §5.12).
 *
 * <p>Each Session owns a {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager} that implements the
 * Subscription and MonitoredItem service sets for that Session. It creates {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription}s, validates and creates the
 * MonitoredItems that belong to them, and answers Publish requests from the shared {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue}. A Subscription can outlive its
 * Session through TransferSubscriptions, in which case it moves to the new Session's manager. A
 * request from the Session that already owns it renews its lifetime and returns {@code
 * Bad_NothingToDo} for that Subscription, leaving the Session's Publish requests alone (Part 4
 * §5.14.7.4 and §5.14.1.2, row 22).
 *
 * <h2>Data flow</h2>
 *
 * <p>CreateMonitoredItems reads the attributes it needs from the {@link
 * org.eclipse.milo.opcua.sdk.server.AddressSpace}, validates the request against them, and creates
 * a {@link org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem} or {@link
 * org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem}. Data items are handed to the owning
 * AddressSpace through {@code onDataItemsCreated}, and from then on the AddressSpace samples them
 * and pushes values with {@link org.eclipse.milo.opcua.sdk.server.items.DataItem#setValue}. Event
 * items are registered with the server's event notifier. Each item filters what it is given and
 * keeps a bounded queue of notifications. An event item also holds back each Event its Session may
 * not receive, as the server's {@link org.eclipse.milo.opcua.sdk.server.access.AccessController}
 * decides from the ReceiveEvents Permission on the Event's EventType and SourceNode (OPC 10000-3
 * §8.55); see {@link org.eclipse.milo.opcua.sdk.server.access}. When the user, channel, or Session
 * behind an event item changes, the item holds its queue back until the queued Events are checked
 * for the Session as it is now, and drops those it may not receive. The Subscription's publishing
 * timer drains those queues into NotificationMessages and completes queued Publish requests with
 * them.
 *
 * <p>New items join a Subscription under its lock, and only if it still belongs to the Session that
 * created them. The manager's map and the Subscription's owner must agree. TransferSubscriptions
 * takes the same lock and verifies that the owner it checked still owns the Subscription before
 * moving it, and that the Subscription is still on the server, which expiry and deletion remove it
 * from. An overtaken transfer or creation returns {@code Bad_SubscriptionIdInvalid} for the
 * affected operations. A failed creation also releases its reserved quota. An item that joins while
 * a transfer checks read access for the new Session is checked for that Session before the
 * Subscription moves.
 *
 * <p>The ready check is a hint. If an item becomes unavailable before the publishing cycle gathers
 * notifications, the cycle can collect nothing. It then answers with a keep-alive if due or returns
 * the request to the Session's queue in its original arrival order. Even if another request filled
 * the queue during the gather, the oldest request is the one rejected. Neither path advances the
 * sequence number or adds a message for Republish.
 *
 * <p>A value the server can't encode costs only its own item. When a cycle's notifications can't be
 * encoded together, they are written again one value at a time, and each value that fails is sent
 * as a status in its place: {@code Bad_EncodingLimitsExceeded} if it is too large or too deeply
 * nested for the encoder, {@code Bad_EncodingError} otherwise. A data item gets a DataValue with
 * that status, no value, its own timestamps and its Overflow bit (Part 4 §7.25.2); an event field
 * holds that StatusCode (Part 4 §7.22.3). EventId, EventType and ReceiveTime can't hold a
 * StatusCode, so a MonitoredEventItem encodes each of them it selects as it selects an event's
 * fields, which costs a few dozen bytes of encoding per event. An event with one the server can't
 * encode is dropped there, before it is queued, and never reaches a NotificationMessage; the other
 * events and items are sent.
 *
 * <p>The Session's MaxResponseMessageSize is a limit on whole responses, which the transport
 * enforces: a NotificationMessage over it is answered with Bad_ResponseTooLarge, and so is a
 * Republish of it (Part 4 §5.14.5.1). Its sequence number is used, and it stays available for
 * Republish until acknowledged or discarded. Part 4 §7.22.3 also applies the limit to each event
 * field: a field over it is sent as {@code Bad_EncodingLimitsExceeded}, and an event whose EventId,
 * EventType or ReceiveTime is over it is dropped, as if it could not be encoded. That check is made
 * against the Session the event is selected for: an event queued when TransferSubscriptions moves
 * its Subscription to a Session with a smaller limit is not checked again, and a required field
 * over the new limit is sent as a StatusCode. Data change values get no per-value check; one over
 * the limit makes its Publish response too large.
 *
 * <p>When a NotificationMessage reaches its notification limit, the Subscription resumes with the
 * remaining MonitoredItems before it takes newly ready items. Only items that still belong to the
 * Subscription keep their place. A deleted item's queued values must never follow the Subscription
 * to another Session, since TransferSubscriptions checks only the items it moves.
 *
 * <p>At each publishing tick, a valid Publish request in the Session's queue renews the
 * Subscription's lifetime, even if no response is due yet or the queue is holding the request for a
 * possible status retry. With none, the lifetime counts down. Completed, expired or stale requests
 * do not count. Reserving a request for a status or handing it to the executor takes it out of the
 * queue (Part 4 §5.14.1.2, row 27).
 *
 * <p>The publishing timer is started again whatever a cycle throws, and each Publish request the
 * cycle took is answered, with a ServiceFault if the cycle failed before it responded.
 *
 * <p>Returning an unused request to the Session's queue can start a publishing cycle for another
 * Subscription on the same thread. Two Subscriptions could then each hold their own lock while
 * waiting for the other. The outermost cycle returns requests only after releasing its lock,
 * including requests from cycles that ran inside a response callback.
 *
 * <p>The PublishQueue holds a bounded number of Publish requests per Session. The bound is {@link
 * org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits#getMaxPublishRequestsPerSession}, or
 * one more than the Session's Subscription count if that is larger. A request that arrives when the
 * queue is full replaces the oldest one, which is answered with {@code Bad_TooManyPublishRequests}
 * (Part 4 §5.14.5.1).
 *
 * <p>A Publish request is answered with a NotificationMessage only while its Session is on the
 * SecureChannel the request arrived on. When ActivateSession moves the Session to another
 * SecureChannel, the requests still queued from the previous one are answered with {@code
 * Bad_SecureChannelIdInvalid}. So is any request from that channel that reaches {@code
 * SubscriptionManager.publish()} later, before it acknowledges anything, and any the queue receives
 * or hands out later (Part 4 §5.7.3.1). The client's requests on the new channel are then the first
 * in line.
 *
 * <p>Publish requests stay with the Session that received them. TransferSubscriptions removes a
 * waiting Subscription from its old queue. A delivery already on the executor checks ownership
 * under the Subscription's lock and returns an unused request to the old queue. A returned request
 * keeps its original place in arrival order, even if it is the oldest request and must be rejected
 * because the queue filled in the meantime. The former Session receives {@code
 * Good_SubscriptionTransferred} once, then uses its requests for its remaining Subscriptions or
 * receives {@code Bad_NoSubscription} (Part 4 §5.14.7.1 and §5.14.5.3).
 *
 * <p>The queue tracks outstanding requests on the executor and in publishing cycles as well as
 * those still queued. A ready response or fault claims its request by removing it from that set
 * under the queue lock. Closing the Session claims the entire remaining set for {@code
 * Bad_SessionClosed} under the same lock, even when the Subscriptions survive for transfer (Part 4
 * §5.7.4.1). Subscriptions selected for deletion leave transfer lookup before the first fault
 * callback runs. Each winner completes its futures after releasing the queue lock.
 *
 * <p>A Subscription that expires on a live Session returns its delayed deliveries to the queue and
 * leaves one {@code Bad_Timeout} status change for the oldest available request or the next
 * Publish. The queue reserves requests in arrival order. A status can start only after the transfer
 * or expiry has released its Subscription and the reserved request is ready. A nested callback may
 * release a later reservation first. If an earlier request is cancelled or fails to encode its
 * status, the next eligible request takes its place. Once encoding starts, another status can
 * proceed independently.
 *
 * <p>Until all pending statuses have been sent, the queue holds the surplus within its usual limit.
 * That leaves a request for a retry even if another Publish arrives during encoding. A successful
 * response releases the surplus immediately, including for calls made by its completion callbacks.
 * The same rule applies to new, returned and reclaimed requests. If the last Subscription has
 * expired, the surplus receives {@code Bad_NoSubscription} (Part 4 §5.14.1.1 and §5.14.5.3). Expiry
 * responses and faults from polling wait for the outermost publishing cycle to release its lock.
 *
 * <p>A Subscription keeps its place among waiters while its matched request is on the executor. If
 * the request is cancelled, the delivery checks under the publishing lock whether the Subscription
 * still needs a request from this Session. An earlier delivery may have already sent its
 * keep-alive. Once the lock is released, the queue can match the next request in priority order
 * without waiting for another publishing interval.
 *
 * <h2>Ownership</h2>
 *
 * <p>The AddressSpace owns sampling: when and how a value is read. This package owns everything the
 * specification makes the server responsible for regardless of the data source: request validation,
 * quotas, monitoring mode, filters and deadbands, queue overflow, sequence numbers, keep-alives,
 * and lifetime.
 *
 * <p>TransferSubscriptions moves the Subscription's MonitoredItems from the former Session's count
 * to the new Session's count under the Subscription's lock. The server-wide count stays the same.
 * The new Session's limit applies when it creates more items.
 *
 * <p>Read access control for data items is split. CreateMonitoredItems fails an item only for
 * denials that are not about read access, such as an AccessRestriction the channel does not
 * satisfy. Part 4 §5.13.2.1 requires an item the Session may not read to be created anyway and to
 * report {@code Bad_UserAccessDenied} or {@code Bad_NotReadable} in the Publish response, including
 * when access rights change later. A MonitoredDataItem therefore carries the result of the most
 * recent read access check, exposes it through {@link
 * org.eclipse.milo.opcua.sdk.server.items.DataItem#getReadAccessResult}, and replaces the values it
 * is given with the denial status while access is denied; this package seeds that result at create
 * time. It also re-checks every data item of a Session whose identity or endpoint changes, with
 * {@link org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager#refreshReadAccess}
 * from ActivateSession, and TransferSubscriptions checks the items it moves for their new Session,
 * whoever samples them. For every other change, keeping the result current is the server's
 * responsibility, and the server chooses where that happens: the sampling framework in {@link
 * org.eclipse.milo.opcua.sdk.server.sampling} refreshes it before every sample, an AddressSpace
 * that samples on its own can do the same through {@link
 * org.eclipse.milo.opcua.sdk.server.items.DataItem#setReadAccessResult}, or a component of the
 * server's own can refresh every item it knows of on configuration events, on any schedule that
 * bounds how stale a result can be. That method is safe to call from any thread alongside the
 * sampler's {@code setValue} and is idempotent, and results apply in call order, so a refresher
 * with several triggers must order its checks per item. Its overload that also takes the Session
 * and access epoch read before the check applies a result only if neither has changed since, so a
 * result checked before a transfer or an identity or endpoint change never replaces the answer the
 * SDK applied for it. An item whose result is never refreshed is stale, not unsafe: it keeps
 * enforcing the result it was created with.
 *
 * <p>A sampler's read access check governs subsequent samples. After a transfer or a change of
 * identity or endpoint, the check also governs what the new Session or user may receive from the
 * old queue. On denial, {@link org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem} drops
 * queued samples even if a denial already follows them. It also withholds the last sample that
 * passed the filter, since a transfer can request initial values after Publish drains the queue.
 *
 * <p>A component that refreshes on its own schedule can learn of every data item on the server from
 * a {@link org.eclipse.milo.opcua.sdk.server.DataItemListener}, and of the events that change a
 * result between refreshes: {@link
 * org.eclipse.milo.opcua.sdk.server.DataItemListener#onDataItemsTransferred} when items move to
 * another Session, {@link
 * org.eclipse.milo.opcua.sdk.server.SessionListener#onSessionIdentityChanged} and {@link
 * org.eclipse.milo.opcua.sdk.server.SessionListener#onSessionEndpointChanged} when a Session's user
 * or security changes, a {@link org.eclipse.milo.opcua.sdk.server.access.ReadAccessListener} for
 * every {@link org.eclipse.milo.opcua.sdk.server.access.AccessControlManager#invalidateReadAccess},
 * and {@link org.eclipse.milo.opcua.sdk.server.Session#isClosed} to skip a Session that has closed
 * since it was last seen.
 */
package org.eclipse.milo.opcua.sdk.server.subscriptions;
