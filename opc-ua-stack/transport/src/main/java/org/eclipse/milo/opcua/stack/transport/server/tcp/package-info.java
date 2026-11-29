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
 * Server-side UA-TCP transport support for passive listeners and Reverse Connect attempts.
 *
 * <p>The normal server path is listener-oriented: {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport} binds one or more local
 * TCP sockets, accepts client-opened channels, applies listener-specific protections such as {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.RateLimitingHandler}, and installs the server
 * UASC {@code Hello}/{@code Acknowledge} pipeline through {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerChannelInitializer}. After {@code
 * Hello} is accepted, control moves into the shared server UASC package, where SecureChannel and
 * service request handling are independent of how the TCP socket was created.
 *
 * <p>Reverse Connect changes only the direction of the initial TCP connection. {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnector} opens an outbound
 * socket to a client reverse listener, sends {@code ReverseHello(serverUri, endpointUrl)}, and then
 * installs the server-side Hello path without passive rate limiting or the passive {@code Hello}
 * deadline (OPC 10000-6 §7.1.3 Table 78 allows clients to hold a spare socket before sending {@code
 * Hello}). Once {@code Hello} arrives, the server enforces the initial {@code OpenSecureChannel}
 * negotiation deadline so a stalled client cannot hold the socket indefinitely. The client still
 * sends {@code Hello}, opens the SecureChannel, validates server identity, and drives Session
 * creation through the normal client transport flow; {@code ReverseHello} is only an
 * unauthenticated routing and admission hint.
 *
 * <p>The package keeps the low-level socket mechanics separate from later SDK concerns. Target
 * registries, retry scheduling, public server configuration, and {@code OpcUaServer} lifecycle
 * integration belong in higher layers. The types here provide the primitives those layers can
 * schedule and observe: connection parameters, caller-owned attempt futures ({@code
 * channelFuture()} at {@code Hello} handoff, {@code secureChannelFuture()} once the initial {@code
 * OpenSecureChannel} response write succeeds, {@code closeFuture()} once the underlying channel
 * closes in any terminal state—observed as soon as the channel exists—and {@code closeAsync()} /
 * {@code cancelAsync()} which return a caller-owned copy of {@code closeFuture()} before handoff),
 * attempt state transitions, Netty pipeline handoff, and connector-owned channel cleanup.
 *
 * <h2>Reverse-connect attempt state machine</h2>
 *
 * <p>A low-level attempt emits the non-terminal progression {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#CONNECTING}
 * to {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#CONNECTED}
 * to {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#REVERSE_HELLO_SENT}
 * to {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#HELLO_HANDLER_INSTALLED}.
 * When the client sends {@code Hello}, the attempt enters terminal {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#HANDOFF}
 * and {@code channelFuture()} completes with the channel now running the normal server UASC path.
 * {@code secureChannelFuture()} completes with the same channel once {@link
 * org.eclipse.milo.opcua.stack.transport.server.uasc.SecureChannelOpenedEvent} is observed on the
 * pipeline, or fails with {@code Bad_Timeout} or {@code Bad_ConnectionClosed} if negotiation times
 * out or closes first. Terminal failure states are {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#CLIENT_ERROR}
 * when the client listener returns {@code ERR/F}, {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#FAILED}
 * for connect, encode, write, protocol, or premature-close failures, {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#CANCELLED}
 * for caller cancellation, and {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState#CLOSED}
 * for connector or attempt shutdown before handoff.
 *
 * <h2>Threading and lifecycle boundaries</h2>
 *
 * <p>Pipeline mutation and protocol I/O run on each Netty channel's event loop. {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport} holds its internal lock
 * only to admit, retire, or snapshot entries and never across {@code bind()}, {@code
 * unbindAsync()}, {@code unbind()}, {@code connectReverse()} callbacks, or Netty waits. {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport#unbindAsync()} is the
 * nonblocking core: it retires active listeners (splitting registration from binding so retirement
 * revokes permission to bind before a registered channel acquires its address), closes every
 * listener, accepted child, and reverse-connect channel through {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport#closeOrForce(io.netty.channel.Channel)}
 * (forcing closure past the pipeline with one warning if a handler refuses or stalls past the close
 * bound, or if an unregistered channel sits on a shut-down event loop), and returns a caller-owned
 * dependent future that completes normally once every socket in the retiring generation has closed.
 * {@code unbind()} (and {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttempt#close()} /
 * {@code cancel()}) are the blocking wrappers for independent callers: they wait until their
 * underlying close settles, refuse immediately with {@link
 * io.netty.util.concurrent.BlockingOperationException} only on the transport's own event loops
 * ({@code config.getEventLoop()}), and make no guarantee about other executors—a handler or
 * callback on another executor (such as a separate pipeline executor or {@code
 * UnorderedThreadPoolEventExecutor}) that blocks in {@code unbind()} or attempt {@code close()} /
 * {@code cancel()} on a close it must forward will deadlock, just as it would in Netty. Callbacks
 * and handlers must call {@code unbindAsync()}, {@code closeAsync()}, or {@code cancelAsync()}.
 * {@link org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport#isInEventLoop()}
 * exposes the same transport event-loop predicate for higher-level managers. Reverse-only callers
 * can call {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport#openReverseConnect()} to
 * restart after shutdown without binding a passive listener. Observers on reverse-connect attempts
 * must stay lightweight because transitions may be emitted on an event-loop thread.
 */
package org.eclipse.milo.opcua.stack.transport.server.tcp;
