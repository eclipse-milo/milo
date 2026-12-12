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
 * <p>A queue belongs to the Session as it was when its entries arrived. An ActivateSession that
 * changes the Session's user identity or endpoint, or a TransferSubscriptions that moves the item,
 * holds every item's queue back from Publish the moment it commits: each item compares the Session
 * it is on, its count of moves, and that Session's access epoch with what its queue was last
 * checked for. The SDK then checks the item for the Session as it is now and releases the queue.
 *
 * <p>A data item is released by the answer of the read access check the SDK makes for the change,
 * which it applies under the item lock. The check reads the item's count of moves before it begins,
 * and the item applies the answer only on that stay, at the access epoch the check began at. The
 * checks run outside the item lock, so two for the same stay and access epoch can overlap. Each
 * takes its place with the item as it begins, and the item keeps the decision of the check that
 * began last, whichever answers first. A check that decided nothing takes no place. A new item
 * starts bound to the Session as the check made before its creation saw it and enforces that
 * check's denial from the start. The report of the denial waits until the item has joined its
 * Subscription and is queued only if the Session is still as the check saw it. Otherwise the item
 * is checked again, and a grant replaces the denial unreported. The item keeps its queued values
 * only for the same user and only on a grant. A change of user, a denial, or a check that decides
 * nothing discards them, and a change of user or an undecided check also clears the last value the
 * filter compares against, so the next sample is always reported. The item tells a change of user
 * from the Session's user epoch, which it records with its queue; a transfer hands the record on to
 * the new Session as it moves the item, and only while the users it compared are still the two
 * Sessions' users. The same move records the transfer's request for an initial value. The item
 * sends that value with the first answer to release its queue, in the step that releases it, so the
 * value is sent once whichever check answers first. The move also gives the item a denial from the
 * transfer's own check. If the first answer to release the queue decides nothing, the item enforces
 * that denial instead of going on under the answer from its old Session. A decision or a later move
 * drops it. Results from a sampler update what the item enforces on new samples and never release
 * the queue.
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
