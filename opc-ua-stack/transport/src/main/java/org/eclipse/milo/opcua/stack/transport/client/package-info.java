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
 * Client-side transport layer: connection-oriented transports that carry OPC UA request and
 * response messages between the SDK client and a server.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.transport.client.OpcClientTransport} is the entry point:
 * callers connect, disconnect, and exchange messages through {@code sendRequestMessage}. {@link
 * org.eclipse.milo.opcua.stack.transport.client.AbstractUascClientTransport} implements the request
 * bookkeeping shared by every UASC (binary protocol) transport; concrete transports (opc.tcp in the
 * {@code tcp} subpackage, WebSocket in another module) supply the channel by implementing {@code
 * getChannel()}.
 *
 * <h2>Channel lifecycle</h2>
 *
 * <p>A transport outlives the Netty channels it uses. {@code getChannel()} may complete later
 * rather than immediately: a reconnecting transport is between channels. A request submitted during
 * such a gap parks until the next channel arrives, so the death of one channel must not
 * indiscriminately fail requests that are parked for its replacement. Channel failure is therefore
 * scoped: an Error message or {@code channelInactive} on a channel fails the requests that channel
 * was carrying, and parked requests survive. The ordering that makes this safe: Netty fires {@code
 * channelInactive} from a task queued after the channel's {@code closeFuture} listeners have run,
 * and a reconnecting transport learns of the loss from one of those listeners, so requests parked
 * for the replacement channel can already exist when the dead channel's requests are failed.
 *
 * <h2>Channel-bound requests</h2>
 *
 * <p>That parking suits most requests, but not those that belong to one SecureChannel. A Session's
 * requests do: the Server accepts them only on the channel the Session is bound to. UASC transports
 * implement {@link org.eclipse.milo.opcua.stack.transport.client.ChannelBoundTransport} for them.
 * Its builder send tells the caller which channel carries a request, and {@code
 * sendRequestMessageOn} sends on a channel the caller names, or fails at once with {@code
 * Bad_ServerNotConnected} when that channel is no longer active. Neither waits for or moves to a
 * replacement channel once the request has its channel.
 *
 * <h2>Request lifecycle</h2>
 *
 * <p>Every pending request must eventually terminate; indefinite hangs are never acceptable. Each
 * request reaches exactly one terminal state through one of these paths: a response arrives; its
 * write fails; the channel that carried it fails; its request timeout (from the header's timeout
 * hint) elapses; or timeout scheduling or channel acquisition fails. Two rules close the remaining
 * gaps: a parked request may only survive a channel failure if it has a scheduled timeout, and a
 * subclass's {@code getChannel()} future must be completed exceptionally when the transport reaches
 * a terminal or disconnected state rather than left forever pending.
 *
 * <p>The transport observes the write promise before handing the request to the pipeline. A handler
 * can fail a chunk and close the channel during the write itself. The write failure must reach the
 * pending request before channel cleanup fails the other requests on that channel.
 *
 * <p>A caller can also give a request up. The transport writes each request on its channel's event
 * loop, and checks the caller's response future in the same task, just before the write. If the
 * caller has completed or cancelled that future by then, the request is withdrawn: it is never
 * written, and its bookkeeping is dropped. That task is the commit point. Once it has run, the
 * request is on its way to the server, and cancelling the future only stops the wait for a
 * response; whether the server acted on the request is then unknown. The SDK's session layer uses
 * this to withdraw the requests of attempts it abandons. A subclass that intercepts channel-bound
 * sends overrides {@code AbstractUascClientTransport.sendRequestMessage(UaRequestMessageType,
 * Channel, CompletableFuture)} and passes the caller's future along, so the commit point still sees
 * it.
 *
 * <h2>Observing requests and responses</h2>
 *
 * <p>A {@link org.eclipse.milo.opcua.stack.transport.client.uasc.UascMessageListener} in the UASC
 * transport's config follows requests through that lifecycle. The UASC message handler measures
 * each service message's chunks as it encodes a request or decodes a response, and passes the
 * measurements to the transport with the request and the response. The transport makes every
 * report, so each carries the transport itself and the request's RequestId.
 *
 * <p>The transport reports a request as written once its write succeeds, on the channel's event
 * loop. It reports a response on the event loop too, as soon as the response is decoded. First it
 * marks the response's request as answered, so the request's timeout can no longer fail it while
 * the listener runs. Then the response completes or fails the request through the same {@code
 * UascResponseHandler} methods as without a listener; if an override of those methods throws before
 * the response completes the request, its timeout still fails it. A ServiceFault, or a response
 * with a Bad ServiceResult, is reported as read, and the failure it becomes is not reported again.
 * Any other terminal state is reported as failed, on the executor, just before the request's future
 * fails. Because writes and failures are reported on different threads, a request whose timeout
 * races its write can be reported failed before it is reported written. A request that fails before
 * the transport assigns it a RequestId is not reported. Neither is a request its caller withdraws
 * before it is written.
 *
 * <h2>Threading</h2>
 *
 * <p>Request futures complete on the transport config's executor. If that executor rejects work,
 * completion moves to one of Milo's fallback threads, described by {@link
 * org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback}, so requests do not remain
 * pending after their response or failure has been consumed. Rejection never moves caller
 * continuations onto the transport's I/O or timer threads, and a continuation on a fallback thread
 * may make a blocking request of its own. Publish responses pass through a dedicated {@code
 * ExecutionQueue} that preserves their order across normal dispatch and rejection fallback. The
 * channel state machine runs on the same executor and moves a rejected step to a fallback thread
 * too, so a full executor delays a reconnect but never stalls it.
 *
 * <p>Each connection attempt reads {@link ClientApplicationContext#getEndpoint()} afresh, and
 * transports that implement {@link ChannelStateObservable} report failed attempts through {@link
 * ChannelStateObservable.TransitionListener#onConnectFailure}. Failures during SecureChannel
 * establishment carry a {@link SecureChannelHandshakeException}, including local validation errors,
 * server errors, timeouts, and connection closure during that phase. TCP and Hello/Acknowledge
 * failures do not carry this marker. The SDK uses this boundary to refresh discovery without
 * relying on server status codes; the next attempt reads the updated endpoint. Transports have no
 * dependency on SDK discovery, and an established channel's certificate binding never changes.
 */
package org.eclipse.milo.opcua.stack.transport.client;
