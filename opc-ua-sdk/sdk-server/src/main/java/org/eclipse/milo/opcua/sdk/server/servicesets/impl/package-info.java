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
 * <p>TransferSubscriptions crosses this boundary. {@link
 * org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet} looks up each
 * Subscription on the server because its previous Session may have closed without deleting it. The
 * current owner can only renew its lifetime. For a different Session the service checks eligibility
 * and read access, then moves the Subscription under its lock. Each Session keeps its own {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue} throughout.
 */
package org.eclipse.milo.opcua.sdk.server.servicesets.impl;
