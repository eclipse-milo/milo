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
 * <p>Each queued Event keeps its selected fields and the origin used for access checks together.
 * Queue overrides can read the fields and must preserve the entry when resizing the queue.
 *
 * <p>When a Session changes, an event item snapshots the entries in its queue under the item lock.
 * It checks each origin outside both the item and Subscription locks, then takes the item lock
 * again to discard denied entries and release the queue. A later change supersedes that work. New
 * arrivals have their own permission checks, so a failed lookup affects only the entries in the
 * snapshot, even if a new Event has the same origin. If the queue itself cannot be inspected, the
 * item discards its contents and can accept fresh Events independently of other items.
 */
package org.eclipse.milo.opcua.sdk.server.items;
