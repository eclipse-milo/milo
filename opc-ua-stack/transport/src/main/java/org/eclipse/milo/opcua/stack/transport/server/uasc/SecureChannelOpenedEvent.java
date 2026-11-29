/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.uasc;

/**
 * Netty pipeline user event fired once when a server channel's initial {@code
 * OpenSecureChannelResponse} has been written successfully.
 *
 * <p>The event is propagated through {@link
 * io.netty.channel.ChannelPipeline#fireUserEventTriggered(Object)} only for the initial {@code
 * OpenSecureChannel} ({@code Issue}), not for subsequent token renewals ({@code Renew}), and only
 * after the response write completes successfully.
 *
 * @param secureChannelId the server-assigned identifier of the opened SecureChannel.
 */
public record SecureChannelOpenedEvent(long secureChannelId) {}
