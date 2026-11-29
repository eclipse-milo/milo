/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.reverse;

/**
 * How a {@link ReverseConnectManager} holds pending candidates that no selector has claimed.
 *
 * <p>OPC 10000-6 §7.1.3 lets a Client keep a socket after {@code ReverseHello} for later use, and
 * asks a Server to keep at least one socket without an active Session open to each Client. A client
 * that keeps a Session open while the server holds such a spare socket should use {@link
 * #KEEP_NEWEST_PER_SERVER}: with {@link #EXPIRE}, the spare expires with an Error, and the server
 * waits its configured delay before it opens another.
 */
public enum ReverseConnectHoldPolicy {

  /**
   * Hold each pending candidate for the manager's pending hold time, then close it with an Error
   * Message carrying {@code Bad_Timeout}. This is the default.
   */
  EXPIRE,

  /**
   * Hold the newest pending candidate from each server until it is claimed, rejected, or closed,
   * with no expiry.
   *
   * <p>A server is identified by the {@code ServerUri} and {@code EndpointUrl} of its {@code
   * ReverseHello}. When a newer candidate from the same server becomes pending, the older one is
   * rejected with {@link ReverseConnectRejectionReason#PENDING_REPLACED} and closed with an Error
   * Message carrying {@code Bad_ServerTooBusy}. That closes sockets the network has silently
   * dropped, and holds a server that opens several spare sockets to one.
   */
  KEEP_NEWEST_PER_SERVER
}
