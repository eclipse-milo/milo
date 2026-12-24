/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client.uasc;

import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransport;
import org.jspecify.annotations.NullMarked;

/**
 * Observes each service request a client transport writes, and the response it reads or the failure
 * that ends the request, together with what only the transport knows: each message's size and chunk
 * count, the SecureChannel and token that carried it, and when it was written or read.
 *
 * <p>For binary WebSocket connections, return the listener from {@link
 * UascClientConfig#getMessageListener()}. For TCP, install it with {@link
 * org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfigBuilder#setMessageListener}.
 * {@code OpcUaClient.create} and the static {@code DiscoveryClient} methods apply the same
 * transport configuration to the transports they build for discovery, so one listener also sees
 * GetEndpoints and FindServers:
 *
 * <pre>{@code
 * OpcUaClient client = OpcUaClient.create(
 *     endpointUrl,
 *     endpoints -> endpoints.stream().findFirst(),
 *     transport -> transport.setMessageListener(trafficLog),
 *     config -> {});
 * }</pre>
 *
 * <h2>Matching requests to responses</h2>
 *
 * <p>Each method receives the transport that sent the request and the UASC RequestId that transport
 * assigned to it. Every chunk of the response carries the RequestId back. A RequestId is unique
 * only among one transport's requests in flight: each transport numbers its requests from 1, and a
 * listener installed as above sees requests from several transports. Match a response or failure to
 * its request on the transport and the RequestId together:
 *
 * <pre>{@code
 * record InFlight(OpcClientTransport transport, long requestId) {}
 *
 * Map<InFlight, MessageStats> written = new ConcurrentHashMap<>();
 *
 * public void onRequestWritten(
 *     OpcClientTransport transport,
 *     long requestId,
 *     UaRequestMessageType request,
 *     MessageStats stats) {
 *
 *   written.put(new InFlight(transport, requestId), stats);
 * }
 * }</pre>
 *
 * <p>A client's own requests come from the transport {@code OpcUaClient.getTransport()} returns,
 * and each discovery call's from a transport of its own. The RequestHandle in the request header
 * can't match requests to responses: a client chooses its own, and a response that can't be decoded
 * has no header.
 *
 * <h2>What is reported</h2>
 *
 * <p>Every service request is reported, including Publish, the SDK's keep-alive Read, discovery,
 * and the Session's CreateSession and ActivateSession. OpenSecureChannel and CloseSecureChannel are
 * not, so no channel nonces or keys reach the listener, and their RequestIds leave gaps in the
 * sequence the listener sees.
 *
 * <h2>Threading</h2>
 *
 * <p>The methods run on the transport's event loop and executor threads, and must not block. Milo
 * logs anything they throw and carries on. They can run concurrently, even for the same request: a
 * request can time out, and be reported to {@link #onRequestFailed} on the executor, while {@link
 * #onRequestWritten} runs on the event loop. A listener must be thread-safe.
 *
 * <h2>Shared messages</h2>
 *
 * <p>The requests, responses, and failures a listener receives are the same objects the transport
 * sends, and the application receives. Treat them, and the arrays inside them, as read-only. A
 * listener that logs asynchronously should copy what it needs before the method returns. Messages
 * arrive as sent and received: an ActivateSessionRequest carries its user identity token.
 */
@NullMarked
public interface UascMessageListener {

  /**
   * Called once the transport has written every one of {@code request}'s chunks to the channel.
   *
   * <p>Runs on the channel's event loop. A written request can still fail, if its channel closes or
   * it times out. A request refused or not written, such as one over the server's MaxMessageSize or
   * one whose write fails, is reported only to {@link #onRequestFailed}.
   *
   * @param transport the transport that sent the request.
   * @param requestId the RequestId {@code transport} assigned to the request.
   * @param request the request, as encoded.
   * @param stats the request's size, chunks, SecureChannel, token, and encoding time.
   */
  default void onRequestWritten(
      OpcClientTransport transport,
      long requestId,
      UaRequestMessageType request,
      MessageStats stats) {}

  /**
   * Called once the transport has decoded {@code response} and matched it to its request, before
   * the response completes the request.
   *
   * <p>Runs on the channel's event loop. The response is reported as decoded: a {@link
   * ServiceFault} as itself, and a response with a Bad ServiceResult as that response. The
   * request's future then fails with a {@link UaServiceFaultException}, which is not reported again
   * to {@link #onRequestFailed}. A response that arrives after its request timed out is still
   * reported, so a listener can see both this and {@link #onRequestFailed} for one request.
   *
   * @param transport the transport that sent the request.
   * @param requestId the RequestId the response carries.
   * @param response the decoded response.
   * @param stats the response's size, chunks, SecureChannel, token, and decoding time.
   */
  default void onResponseRead(
      OpcClientTransport transport,
      long requestId,
      UaResponseMessageType response,
      MessageStats stats) {}

  /**
   * Called when a request ends without a response read: it timed out, no channel arrived to carry
   * it, its encoding or write failed, it was over the server's limits, its response could not be
   * decoded or was aborted, or the channel carrying it closed or received an Error message.
   *
   * <p>Runs on the transport's executor, or on one of Milo's fallback threads if that executor
   * rejects it, just before the request's future fails. A request whose timeout races its write can
   * be reported here before {@link #onRequestWritten}.
   *
   * <p>Not called for a request that fails before the transport assigns it a RequestId: a
   * channel-bound request whose builder throws or whose channel does not arrive in time, or one
   * sent with {@code sendRequestMessageOn} on a channel that is no longer active. Nor for a request
   * whose caller completes or cancels its future before the transport writes it.
   *
   * @param transport the transport that sent the request.
   * @param requestId the RequestId {@code transport} assigned to the request.
   * @param request the request.
   * @param failure the failure the request's future fails with: usually a {@link UaException}, or
   *     the I/O error that failed the write.
   */
  default void onRequestFailed(
      OpcClientTransport transport,
      long requestId,
      UaRequestMessageType request,
      Throwable failure) {}
}
