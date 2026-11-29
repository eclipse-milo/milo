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
 * SDK-level server-side Reverse Connect target lifecycle support.
 *
 * <p>The package owns the model used by {@link org.eclipse.milo.opcua.sdk.server.OpcUaServer} to
 * open reverse UA-TCP connections toward client listeners. It sits above the low-level stack
 * transport primitive: targets describe <em>what</em> should be dialed and when, while the
 * transport package owns the actual TCP connect, {@code ReverseHello}, and server UASC handoff.
 *
 * <h2>Main entry points</h2>
 *
 * <ul>
 *   <li>{@link org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTarget} describes where a
 *       client reverse listener is reachable and which server endpoint is advertised in {@code
 *       ReverseHello}.
 *   <li>{@link org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetManager} validates
 *       targets, decides when each one dials, applies retry policy, and owns the sockets each
 *       target opens.
 *   <li>{@link org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetHandle}, {@link
 *       org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetSnapshot}, and {@link
 *       org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetListener} expose runtime
 *       control and observability to applications.
 * </ul>
 *
 * <h2>Lifecycle and ownership</h2>
 *
 * <p>Targets can be configured before server startup or added at runtime. Enabled, unpaused targets
 * are validated against the server's current {@code opc.tcp} endpoint descriptions before they are
 * dialed. Disabled targets remain registered but are not dialed; paused targets remain observable
 * and can be resumed later.
 *
 * <p>Each target owns the sockets it dials. A socket moves from dialing, through waiting for the
 * client's {@code Hello} (the spare, which a client may park until it needs a connection) and the
 * handshake up to the first {@code OpenSecureChannel}, to an established SecureChannel, and then
 * closes. Following OPC 10000-6 §7.1.3, Table 78, a running, enabled, unpaused target dials
 * whenever none of its sockets is short of an established SecureChannel. It therefore keeps a spare
 * while a client's Session is active, and never has more than one unfinished handshake. After a
 * failed connect, a client {@code ErrorMessage}, or a close before {@code Hello}, the target's
 * retry policy sets the delay before the next dial. Every automatic dial then passes a pacer that
 * spaces rapid redials, including retries that a policy asks for with short delays.
 *
 * <p>Updating a target replaces its configuration, including enabled and paused state. It closes
 * the previous configuration's sockets that have not yet received the client's {@code Hello},
 * because they advertise the old endpoint, and keeps sockets the client already uses. Pausing
 * closes the same kind of socket. A dial whose connect task has not started is cancelled before it
 * opens a socket. Removing a target, and shutting the manager down, close every socket the target
 * owns and complete once the stack reports those sockets closed; until a shutdown completes,
 * nothing dials and the manager cannot start again. Each socket's callbacks belong to the target
 * that dialed it; reusing a removed target's UUID creates a separate owner, registered once the
 * removal completes, and late callbacks from the removed registration close their sockets rather
 * than reach the replacement.
 *
 * <h2>Runtime boundaries</h2>
 *
 * <p>The manager borrows two execution resources from the server configuration and owns neither.
 * The server executor, the one configured with {@code OpcUaServerConfigBuilder.setExecutor(...)},
 * runs a serial lane that owns all of the manager's state; the stack's attempt observer, the
 * attempt futures, timers, and API calls only post tasks to it, so the state needs no lock and no
 * Netty thread waits on the manager. The executor also runs, outside the lane, each target's {@code
 * connectReverse()} call, since resolving the client listener's host can block, each retry-policy
 * evaluation, since a policy is application code, and listener callbacks, which pass through a
 * second serial queue so they are observed in the order of the changes. The scheduled executor only
 * fires the timers that hold a target's next dial; its callbacks post to the lane.
 *
 * <p>Every operation has an asynchronous form, whose future completes on the server executor;
 * listener callbacks, retry policies, and the server's startup use those. The blocking forms are
 * for independent callers and wait, such as the server's shutdown, which runs on a thread of its
 * own. They refuse on the manager's lane and on the event loops where its sockets close, where the
 * wait could never end, and promise nothing about other executors; in particular, a task on a
 * single-threaded server executor must not call them. Because the server executor is shared with
 * service dispatch, applications may size it or supply a virtual-thread-per-task executor without
 * any reverse-connect specific configuration.
 *
 * <h2>Failure handling</h2>
 *
 * <p>Attempt failures are translated into immutable {@link
 * org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectAttemptEvent}s and retained on target
 * snapshots as the last status or a defensive copy of the last exception. Retry timing is delegated
 * to {@link org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectRetryPolicy}; the default
 * policy uses the target registration period, and a policy that throws falls back to it. Listener
 * dispatch uses a serial execution queue; executor rejection runs callbacks on the submitting
 * thread so notification failures cannot abandon a transition. Callbacks should return promptly
 * even during executor overload.
 *
 * <p>If the server executor rejects a target's {@code connectReverse()} call, the attempt is
 * reported as {@code FAILED} with {@code Bad_ResourceUnavailable} and the rejection as its cause.
 * If it rejects a retry-policy evaluation, the target waits its registration period without
 * consulting the policy. A saturated executor delays reconnection but never leaves a target
 * stranded, and never runs a retry policy on the thread that reported the failure.
 *
 * <p>Successful outbound UA-TCP connections are handed back to the normal server SecureChannel and
 * Session paths after the stack transport installs the standard server Hello handler. Client-side
 * reverse-listener concerns live in the client SDK package.
 */
@NullMarked
package org.eclipse.milo.opcua.sdk.server.reverse;

import org.jspecify.annotations.NullMarked;
