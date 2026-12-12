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
 * A Subscription owns its monitored items. The AddressSpace supplies data samples, and the Event
 * notifier and ConditionRefresh supply Events. Each item owns its queue. Mutations, including the
 * clear when monitoring is disabled, take the item lock. Readiness checks can observe the queue
 * size without that lock.
 *
 * <p>Each queued Event keeps its selected fields, the origin used for access checks, and the user
 * it was queued for together. Queue overrides can read the fields and must preserve the entry when
 * resizing the queue.
 *
 * <p>When a Session changes, an event item snapshots the entries in its queue under the item lock.
 * It checks each origin outside both the item and Subscription locks, then takes the item lock
 * again to discard the denied entries and those queued for another user, and to release the queue.
 * The Events that describe the item itself, such as the ConditionRefresh markers, stay queued. A
 * later change supersedes that work. New arrivals have their own permission checks, so a failed
 * lookup affects only the entries in the snapshot, even if a new Event has the same origin. If the
 * queue itself cannot be inspected, the item discards its contents and can accept fresh Events
 * independently of other items.
 *
 * <p>A Subscription keeps the origin of each Event it publishes with the NotificationMessage it
 * retains for Republish, so it asks an event item what a gather took. {@link
 * org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem} tells the item of each value as the
 * value leaves the queue, and the item records it for the gather in progress on the list the
 * notification went to. The cost of a gather is therefore that of the Events it takes, whatever the
 * length of the queue, and a gather that a subclass starts into another list while it wraps an
 * Event answers for its own Events only. The item reports the recorded origins once the gather is
 * over, outside its lock. If the list gained anything but what the item added, a subclass put it
 * there, and the item reports a notification of unknown origin, which the Subscription never
 * recovers across a change of its Session. The item looks only at what the list gained during the
 * gather, so a subclass that overrides the gather may only add to the end of the list and must
 * leave what the list already held as it was.
 */
package org.eclipse.milo.opcua.sdk.server.items;
