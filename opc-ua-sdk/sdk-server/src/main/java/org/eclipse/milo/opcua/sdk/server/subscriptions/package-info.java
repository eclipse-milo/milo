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
 * Session through TransferSubscriptions, in which case it moves to the new Session's manager.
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
 * keeps a bounded queue of notifications. The Subscription's publishing timer drains those queues
 * into NotificationMessages and completes queued Publish requests with them.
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
 * <p>The publishing timer is started again whatever a cycle throws, and each Publish request the
 * cycle took is answered, with a ServiceFault if the cycle failed before it responded.
 *
 * <p>The PublishQueue holds a bounded number of Publish requests per Session. The bound is {@link
 * org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits#getMaxPublishRequestsPerSession}, or
 * one more than the Session's Subscription count if that is larger. A request that arrives when the
 * queue is full replaces the oldest one, which is answered with {@code Bad_TooManyPublishRequests}
 * (Part 4 §5.14.5.1).
 *
 * <p>A Publish request is answered with a NotificationMessage or a status change only while its
 * Session is on the SecureChannel the request arrived on. When ActivateSession moves the Session to
 * another SecureChannel, the requests still queued from the previous one are answered with {@code
 * Bad_SecureChannelIdInvalid}. So is any request from that channel that reaches {@code
 * SubscriptionManager.publish()} later, before it acknowledges anything, any the queue receives or
 * hands out later, and any that comes back to the Session from a Subscription that could not take
 * it (Part 4 §5.7.3.1). The client's requests on the new channel are then the first in line.
 *
 * <p>A Publish request is answered only by a Subscription that still belongs to its Session. When
 * TransferSubscriptions moves a Subscription, the former Session gets one {@code
 * Good_SubscriptionTransferred} status change from it, and the Subscription stops waiting on the
 * former Session's queue. A transfer to the Session that already owns the Subscription is answered
 * with {@code Bad_NothingToDo} and changes nothing (Part 4 §5.14.7.4). A request the queue matched
 * with a Subscription just before DeleteSubscriptions or TransferSubscriptions removed it goes back
 * to the Session, which handles it as it would a new request: it carries a transfer status change
 * still waiting to be sent, or {@code Bad_NoSubscription} if the Session has no Subscriptions left,
 * or it returns to the queue ahead of the requests that arrived after it, so the oldest request is
 * still the first to go when the queue is full. When a transfer or delete removes a Session's last
 * Subscription, the requests still queued are answered the same way, so none is left waiting for a
 * Subscription that is gone.
 *
 * <h2>Locking</h2>
 *
 * <p>A Subscription's lock is taken before its Session's PublishQueue's lock, never after.
 * Publishing cycles hold the Subscription's lock while they take requests from the queue or wait on
 * it, and TransferSubscriptions holds it while it moves the Subscription. While the queue's lock is
 * held, nothing takes a Subscription's lock, answers a Publish request, or hands one to a
 * Subscription: that work is decided under the lock and carried out after it is released. A
 * hand-over takes the Subscription's lock, on the calling thread when the executor runs tasks
 * there, and an answer runs the request's callbacks, which can send the next Publish request.
 *
 * <p>The SubscriptionManager also holds the queue's lock while it decides how to answer a new or
 * returned Publish request, records a status change waiting for a request, or removes a
 * Subscription. A request admitted to the queue while the Session still had a Subscription is then
 * always found by the transfer or delete that removes it.
 *
 * <h2>Ownership</h2>
 *
 * <p>The AddressSpace owns sampling: when and how a value is read. This package owns everything the
 * specification makes the server responsible for regardless of the data source: request validation,
 * quotas, monitoring mode, filters and deadbands, queue overflow, sequence numbers, keep-alives,
 * and lifetime.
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
