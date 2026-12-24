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
 * Event filter evaluation shared by the Subscription services and event monitored items. Validation
 * can call application NodeManagers. ModifyMonitoredItems validates before locking the Subscription
 * and carries the result with the filter so installation needs no second lookup.
 */
package org.eclipse.milo.opcua.sdk.server.events.internal;
