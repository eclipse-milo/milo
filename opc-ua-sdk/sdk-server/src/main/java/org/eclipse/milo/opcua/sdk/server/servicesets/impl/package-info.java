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
 * <p>The read access check calls the AccessController, so it runs outside the Subscription's lock.
 * Meanwhile the Subscription can expire, be deleted, be moved by another transfer, or gain items.
 * Under the lock, before anything moves, the service verifies that the Subscription is still on the
 * server, that its owner has not changed, and that the check answered for every data item it holds.
 * An item added during the check sends the service back to check again, a bounded number of times.
 * A transfer refused at any of these points moves nothing, and the former Session is not told of a
 * transfer.
 */
package org.eclipse.milo.opcua.sdk.server.servicesets.impl;
