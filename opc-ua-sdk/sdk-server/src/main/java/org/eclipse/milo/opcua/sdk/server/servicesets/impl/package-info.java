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
 * Default server implementations of the OPC UA service sets. Session-bound operations resolve the
 * requesting Session through {@link org.eclipse.milo.opcua.sdk.server.SessionManager} before
 * handing work to that Session's managers.
 *
 * <p>For a batch of attribute operations, {@link
 * org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultAttributeServiceSet} checks access for
 * the requesting Session, sends permitted operations to the AddressSpace, and returns results in
 * request order alongside any denials.
 *
 * <p>The Write service uses those per-operation results to tell the {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessControlManager} which Nodes had access attributes
 * written successfully. It invalidates cached decisions across all Sessions before returning the
 * response. Changes made directly in the AddressSpace bypass this step.
 *
 * <p>For TransferSubscriptions, {@link
 * org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet} looks up each
 * Subscription on the server because its previous Session may have closed without deleting it. The
 * current owner can only renew its lifetime. For a different Session the service checks eligibility
 * and read access, then moves the Subscription under its lock. Each Session keeps its own {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue} throughout. The old queue reserves
 * the transfer status and any remaining faults before the move. Their callbacks can start another
 * transfer, so the service releases the Subscription lock before sending them.
 *
 * <p>The default {@link org.eclipse.milo.opcua.sdk.server.ServiceSets#createSubscriptionServiceSet}
 * supplies the server's data item dispatcher. A service that wraps the default implementation
 * should use this factory so registered listeners still hear about transfers.
 *
 * <p>The read access check calls the AccessController, so it runs outside the Subscription's lock.
 * Meanwhile the Subscription can expire, be deleted, be moved by another transfer, or gain items.
 * Under the lock, before anything moves, the service verifies that the Subscription is still on the
 * server, that its owner has not changed, and that the check answered for every data item it holds.
 * An item added during the check sends the service back to check again, a bounded number of times.
 * The requesting Session can also close meanwhile, and its manager then refuses the Subscription
 * with {@code Bad_SessionClosed}. A transfer refused at any of these points moves nothing, and the
 * former Session is not told of a transfer.
 *
 * <p>The move runs callbacks under the Subscription's lock: the former Session is told of the
 * transfer, and the Subscription's setter can belong to the application. A request for the same
 * Subscription from one of them, on the thread that is moving it, is refused with {@code
 * Bad_SubscriptionIdInvalid} before it does anything, since a second move would run in the middle
 * of the first. If the former Session deletes the Subscription as it is told, nothing moves and the
 * transfer returns {@code Bad_SubscriptionIdInvalid} as well.
 *
 * <p>The requesting Session can still close during the move, on another thread or from a callback
 * on the same one, and delete its Subscriptions. Its manager then deletes the Subscription as the
 * move ends. The former Session was told and gave the Subscription up, so the transfer is Good and
 * counts in the Subscription's diagnostics. The service finds the Subscription off the server when
 * the move returns, and stops there: it gives the items no new Session, sends no initial values,
 * runs no rechecks, reports no available sequence numbers, and tells no listener of transferred
 * items. A Subscription whose Session closed without deleting it is still on the server, and the
 * transfer completes as usual. A move that throws fails the request. If the former Session had
 * given the Subscription up by then, the manager has deleted it all the same.
 */
package org.eclipse.milo.opcua.sdk.server.servicesets.impl;
