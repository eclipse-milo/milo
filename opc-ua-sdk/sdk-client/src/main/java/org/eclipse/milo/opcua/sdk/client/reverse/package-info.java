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
 * Client-side Reverse Connect support.
 *
 * <p>The package owns the client-side listener and manager responsibilities that happen before
 * normal client UA-TCP handshaking begins. A {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectManager} binds one or more client
 * listener sockets, accepts server-opened TCP channels, requires the first message to be {@code
 * ReverseHello}, applies pre-SecureChannel admission policy, and either claims the channel for a
 * matching selector or holds it briefly as a pending candidate.
 *
 * <h2>Client workflows</h2>
 *
 * <p>Applications that know their expected servers ahead of time can create clients with a shared
 * manager and a {@link org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectSelector}. The
 * client transport registers the selector during connect, waits for one matching candidate, and
 * rejoins the normal client Session path after the channel is claimed.
 *
 * <h2>Candidate lifecycle</h2>
 *
 * <p>Every accepted server-opened socket starts in {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectCandidateState#WAITING_FOR_REVERSE_HELLO}.
 * If the first message is a valid {@code ReverseHello} and the configured {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseHelloVerifier} accepts the candidate, the
 * candidate becomes {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectCandidateState#PENDING}. From pending,
 * exactly one terminal manager outcome is recorded: {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectCandidateState#CLAIMED}, {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectCandidateState#REJECTED}, {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectCandidateState#EXPIRED}, or {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectCandidateState#CLOSED}.
 *
 * <p>Selector matching is one-shot. A registered selector is evaluated against already-pending
 * candidates and later candidates after their {@code ReverseHello} has been verified. The first
 * selector that matches claims the channel and transfers ownership to the returned {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectConnection}; after that handoff, manager
 * shutdown will not close the claimed child channel. Candidates that do not match remain pending as
 * the {@link org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectHoldPolicy} says: for the
 * configured hold time by default, or until a newer candidate from the same server replaces them.
 * Rejection snapshots preserve whether the candidate failed because the first message timed out,
 * the {@code ReverseHello} was malformed, a verifier rejected it, an application rejected it, the
 * pending limit was exceeded, the hold time expired, a newer candidate replaced it, the manager
 * stopped, the peer closed the channel, or a selector threw.
 *
 * <p>Claimed snapshots, callbacks, and counters record ownership reserved for a selector. Delivery
 * to its registration future happens afterward. If the future completes first, by cancellation or
 * otherwise, the undelivered connection is the manager's again from that moment, whether or not its
 * delivery has run: a stop waits for it, and the manager closes it as it closes any accepted socket
 * and logs a debug diagnostic. The recorded claim remains part of the manager's history. A
 * registration whose future is done claims nothing more; a candidate it would have matched goes on
 * to the next selector.
 *
 * <p>Listener callbacks are serialized on the manager callback executor, in the order the manager's
 * state changed. For a successfully claimed candidate the callback order is accepted, then claimed
 * if a selector was already waiting, or accepted, pending, then claimed when the candidate first
 * has to be parked, even when another thread claims it the moment it becomes pending. Rejected,
 * expired, and closed candidates are reported with the terminal snapshot. Manager snapshots expose
 * current pending candidates plus bounded retained histories of claimed and rejected terminal
 * snapshots; snapshots are immutable and can be safely retained by application code.
 *
 * <p>Dynamic applications can observe pending candidates, claim one exact candidate with {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectManager#claim(java.util.UUID)}, resolve
 * application-specific client configuration, and create an {@link
 * org.eclipse.milo.opcua.sdk.client.OpcUaClient} from the resulting {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectConnection}. A direct claimed connection
 * is one-shot: after it is consumed, reconnect requires a new reverse-connect candidate.
 *
 * <p>When a dynamic application does not have a usable {@link
 * org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription} before the first inbound
 * socket arrives, {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.DiscoveryFirstReverseConnectClient} provides the
 * one-shot path: wait for one discovery candidate, run GetEndpoints over that consumed connection,
 * select an endpoint with {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectEndpointSelector}, create a normal
 * reverse client, and wait for a later matching reverse connection for the production Session.
 * Shared-listener applications that want to accept multiple unknown servers can use {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectAcceptor} to repeat the same
 * discovery-first flow per deduplicated candidate key. The default discovery-first endpoint policy
 * selects no-security endpoints that allow anonymous Session activation; callers that configure
 * certificates or another identity provider should supply a matching endpoint selector and client
 * config factory. A discovery result with no endpoints is treated as a configuration failure before
 * endpoint selection runs, so applications can distinguish an empty server response from an
 * endpoint selector that inspected the response but chose no endpoint.
 *
 * <p>The lower-level discovery primitive is {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectDiscovery}. It registers a selector with
 * the manager, consumes the first matching {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectConnection} with {@link
 * org.eclipse.milo.opcua.sdk.client.DiscoveryClient#getEndpoints(org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectConnection)},
 * and returns a {@link org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectDiscoveryResult}
 * containing the claim-time routing snapshot and discovered endpoints. The discovery connection is
 * not reused for the production Session.
 *
 * <h2>Manager lifecycle and threads</h2>
 *
 * <p>A manager starts once and stops once, and its lifecycle is asynchronous at its core. {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectManager#startupAsync()} binds the
 * listeners in order; every caller gets the outcome of the one startup, including after a failed
 * startup has stopped the manager. If a listener cannot bind, the manager stops. {@link
 * org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectManager#shutdownAsync()} closes the
 * listeners and every socket they accepted that no one claimed, and cancels waiting registrations;
 * every caller gets the outcome of the one stop.
 *
 * <p>The manager owns an accepted socket from the moment its listener accepts it, before Netty
 * registers it with a child event loop, until it closes or a claim hands it over, whether or not a
 * stop is under way. The manager closes listeners and accepted sockets the way the server transport
 * does, with {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport#closeOrForce}: the
 * pipeline is asked once, and a close it refuses, that stalls past 5 seconds, or whose event loop
 * has ended, is forced past it with one warning, so every close ends with the socket closed. A
 * stop, and a startup that failed, complete once every listener is closed and released by the
 * operating system, the manager owns no accepted socket, and its last callback has returned, so a
 * stopped manager's events never arrive after a newer manager's. That holds on event loops running
 * or terminated normally; channels moved between loops, rejection handlers that park the submitting
 * thread, and code that blocks a close continuation on another close are outside it. A caller that
 * wants a bound puts it on the future it got, which ends that caller's wait and no one else's.
 *
 * <p>No callback, and no call into the application's scheduler, runs on a thread shared beyond the
 * manager: Netty's global executor, where a socket with {@code SO_LINGER} set closes, or the
 * transport's close threads, where a forced close runs. Work that reaches the manager there goes to
 * the manager's own thread first.
 *
 * <p>Only the listeners' addresses are promised free. The operating system can keep a closed
 * accepted connection for a while, and the manager does not wait for it. On Linux and macOS,
 * listeners set {@code SO_REUSEADDR}, which their accepted sockets inherit, so such a connection
 * does not keep a new listener from binding the same address. On Windows the option has another
 * meaning, which lets any socket bind a port already in use, and the manager leaves it at its
 * default. There the JDK binds listeners with {@code SO_EXCLUSIVEADDRUSE} unless {@code
 * sun.net.useExclusiveBind} is false; that keeps another socket from taking over a bound port, and
 * lets a lingering connection keep the address until Windows releases it.
 *
 * <p>The blocking {@code startup()} and {@code shutdown()} wrap the asynchronous forms for
 * independent callers, and wait. Code the manager runs, such as listener callbacks, the verifier,
 * selectors, and continuations of the manager's futures, composes with the asynchronous forms
 * instead, just as a Netty handler does not call {@code close().sync()}; so does code on any
 * executor the operation could need. The blocking forms refuse only on the manager's own event
 * loops and its own threads, where the wait could never end: they request the operation and then
 * throw. They promise nothing on other executors' threads.
 *
 * <p>Netty's event loops only accept sockets, decode {@code ReverseHello}, and observe closes. The
 * verifier, and the selectors matching a newly verified candidate, run on the callback executor,
 * one candidate at a time, and so do listener callbacks and the completion of claims and lifecycle
 * futures. They run on three serial lanes, for events, matching, and the delivery of registrations'
 * outcomes, so no lane waits behind another. A lane the executor refuses runs, once, on a daemon
 * thread of its own, never on the Netty thread that submitted it. A newly registered selector is
 * matched against the candidates already pending on the thread that registers it, before {@code
 * registerSelector} returns, so a selector can be evaluated on two threads at once.
 *
 * <h2>Transport handoff</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.client.reverse.ReverseTcpClientTransport} is the bridge back
 * to the normal client SDK path. It waits for the manager to hand off a claimed channel, or
 * consumes one pre-claimed connection directly, installs the standard client UASC pipeline, and
 * then lets the Session FSM create and maintain the Session as it would for outbound TCP. Like the
 * outbound transport, it reports its SecureChannel's thumbprint and certificates, which enhanced
 * security policies sign over, builds channel-bound requests only once a channel is open, and
 * closes an open SecureChannel with CloseSecureChannel when it disconnects.
 *
 * <p>The transport acts on a claim where the manager delivers it, on the callback executor. A
 * handshake's outcome and a channel's close are reported on the channel's event loop, and the
 * transport acts on them from its own executor, so when it waits again after losing a channel, the
 * manager runs its selector against the pending candidates off the event loop. The transport
 * reports the lost channel only once that selector has registered, so a listener that then looks at
 * the pending candidates no longer finds the one it claimed. The transport holds each registration
 * from before the manager matches it, so once {@code disconnect()} returns, its attempt claims
 * nothing, and each {@code connect()} returns the outcome of the attempt it started or joined. The
 * transport closes its channels as the manager does, by {@link
 * org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport#closeOrForce}.
 *
 * <p>Failed attempts retain the shared UASC pipeline's handshake phase when reported to channel
 * observers, including when the peer closes the socket without an error response. SecureChannel
 * establishment failures can trigger endpoint refresh on secured clients with a resolver; failures
 * before SecureChannel establishment do not.
 *
 * <p>Shutdown fences listener installation, including a startup still in application bootstrap
 * customization or one waiting for a bind. A selector owns only its pending claim: cancelling or
 * exceptionally completing the registration future removes the selector, and a claim that races
 * that completion closes its undeliverable channel. A claim for a wait the transport has since
 * left, because it was disconnected or connected again, is closed too. Channel observers receive
 * connected and disconnected transitions serially in state-change order, including when a callback
 * itself disconnects the transport.
 *
 * <p>Stopping an acceptor suppresses new discovery work while preserving ownership of delivered
 * clients. Their channel transitions continue updating the reserved keys so restart can discover
 * servers whose delivered clients disconnected during the stopped interval.
 *
 * <h2>Security boundary</h2>
 *
 * <p>{@code ReverseHello} is only a routing and resource-admission hint. The types here
 * deliberately keep server identity validation in the normal Milo client certificate, endpoint,
 * security policy, SecureChannel, and Session validation flow after a claimed channel rejoins the
 * client transport pipeline.
 */
@NullMarked
package org.eclipse.milo.opcua.sdk.client.reverse;

import org.jspecify.annotations.NullMarked;
