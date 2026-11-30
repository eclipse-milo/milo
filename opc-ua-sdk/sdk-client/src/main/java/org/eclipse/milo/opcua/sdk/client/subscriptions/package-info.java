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
 * Maintains client-side Subscriptions, their desired MonitoredItems, and ordered notification
 * delivery. {@link org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription} owns the
 * desired configuration and server-assigned state. The publishing manager maintains the Session's
 * Publish pipeline and routes responses to registered Subscriptions.
 *
 * <p>A reset starts a new incarnation of a Subscription object. Service responses captured for an
 * earlier incarnation cannot update its replacement, and pending Publish responses retain their
 * registration identities when server-assigned ids are reused. Publish requests may also serve a
 * Subscription first registered after the request was sent. Registration changes publish an
 * immutable registry snapshot; retaining it for each Publish request needs no registry lock or map
 * copy. Per-subscription processing and delivery queues preserve the order received from the
 * transport. A NotificationMessage that carries notifications under a legal sequence number is
 * acknowledged as it is received; a keep-alive is not, since its sequence number is that of the
 * next message. NotificationData is decoded one element at a time as it is delivered: an element
 * that can't be decoded is reported as lost data in its place, and the rest are still delivered. If
 * a callback resets the Subscription during delivery, the remaining notifications for that
 * registration are discarded and reported as lost data.
 *
 * <p>Watchdog expiries are validated again when their queued notifications reach delivery. Reset,
 * pause, and rearm invalidate older expiries; application callbacks run outside the watchdog lock.
 *
 * <p>Lifecycle operations claim a serial transition slot without holding a lock across service
 * calls. Completing a transition hands the slot to the next waiter through a serial executor, which
 * moves to Milo's fallback threads when the caller-owned transport executor rejects dispatch. Reset
 * and item add/remove operations coordinate collection membership and ClientHandle ownership; code
 * requiring both locks takes the lifecycle lock before the item collection lock. Each {@link
 * org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem} serializes its own state
 * transitions with an internal lock acquired innermost, after any Subscription lock, and never held
 * across service calls or callbacks. Parameter updates made while a CreateMonitoredItems or
 * ModifyMonitoredItems call is in flight are preserved: a Good response leaves the item
 * unsynchronized so the next synchronization pass sends the latest desired parameters, while a
 * failed CreateMonitoredItems leaves the item {@code INITIAL} so the next create attempt uses them
 * directly. Operation results remain readable after a MonitoredItem is deleted and are cleared when
 * the item is added to a Subscription again (including when a re-added item's in-flight deletion
 * completes) or when the Subscription is reset.
 *
 * <p>Discovering a monitored-item partition limit may wait for Session activation and server I/O.
 * Reset invalidates that cache without waiting for an in-progress lookup, because Session recovery
 * itself may need to reset Subscriptions before activation can finish.
 */
package org.eclipse.milo.opcua.sdk.client.subscriptions;
