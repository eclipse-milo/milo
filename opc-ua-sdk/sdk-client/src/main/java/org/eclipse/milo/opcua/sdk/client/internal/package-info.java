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
 * Implementation shared by the client's Session and Subscription packages. Session notifications
 * and each Subscription's transition handoffs use separate serial executors. Delivery of
 * Subscription data has its own queue.
 */
@NullMarked
package org.eclipse.milo.opcua.sdk.client.internal;

import org.jspecify.annotations.NullMarked;
