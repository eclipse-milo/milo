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
 * Server-side UA-TCP transport: listeners that accept client-opened connections.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport} binds one or
 * more local TCP sockets, accepts client-opened channels, applies listener protections such as
 * {@link org.eclipse.milo.opcua.stack.transport.server.tcp.RateLimitingHandler}, and installs the
 * server UASC {@code Hello}/{@code Acknowledge} pipeline on each accepted channel. After {@code
 * Hello} is accepted, control moves into the shared server UASC package, which handles the
 * SecureChannel and service requests.
 */
package org.eclipse.milo.opcua.stack.transport.server.tcp;
