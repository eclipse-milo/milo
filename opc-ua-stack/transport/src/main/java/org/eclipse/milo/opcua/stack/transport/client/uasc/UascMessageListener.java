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

/**
 * Observes each service request a client transport writes, and the response it reads or the failure
 * that ends the request, together with what only the transport knows: each message's size and chunk
 * count, the SecureChannel and token that carried it, and when it was written or read.
 *
 * <p>Install a listener with {@link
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
 * <p>Each method receives the UASC RequestId the transport assigned to the request. It is unique
 * among requests in flight, and every chunk of the response carries it back, so it matches a
 * response or failure to its request. The RequestHandle in the request header can't do this: a
 * client chooses its own, and a response that can't be decoded has no header.
 *
 * <p>Every service request is reported, including Publish, the SDK's keep-alive Read, discovery,
 * and the Session's CreateSession and ActivateSession. OpenSecureChannel and CloseSecureChannel are
 * not, so no channel nonces or keys reach the listener, and their RequestIds leave gaps in the
 * sequence the listener sees.
 *
 * <p>The methods run on the transport's event loop and executor threads, and must not block. Milo
 * logs anything they throw and carries on. Messages arrive as sent and received: an
 * ActivateSessionRequest carries its user identity token.
 */
public interface UascMessageListener {

  /**
   * Called once the transport has encoded {@code request} and handed its chunks to the channel.
   *
   * <p>Runs on the channel's event loop. A written request can still fail, if its write fails, its
   * channel closes, or it times out. A request refused before it is written, such as one over the
   * server's MaxMessageSize, is reported only to {@link #onRequestFailed}.
   *
   * @param requestId the RequestId the transport assigned to the request.
   * @param request the request, as encoded.
   * @param stats the request's size, chunks, SecureChannel, token, and write time.
   */
  default void onRequestWritten(long requestId, UaRequestMessageType request, MessageStats stats) {}

  /**
   * Called once the transport has decoded {@code response}, before the response completes its
   * request.
   *
   * <p>Runs on the channel's event loop. The response is reported as decoded: a {@link
   * ServiceFault} as itself, and a response with a Bad ServiceResult as that response. The
   * request's future then fails with a {@link UaServiceFaultException}, which is not reported again
   * to {@link #onRequestFailed}. A response that arrives after its request timed out is still
   * reported.
   *
   * @param requestId the RequestId the response carries.
   * @param response the decoded response.
   * @param stats the response's size, chunks, SecureChannel, token, and read time.
   */
  default void onResponseRead(long requestId, UaResponseMessageType response, MessageStats stats) {}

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
   * @param requestId the RequestId the transport assigned to the request.
   * @param request the request.
   * @param failure the failure the request's future fails with: usually a {@link UaException}, or
   *     the I/O error that failed the write.
   */
  default void onRequestFailed(long requestId, UaRequestMessageType request, Throwable failure) {}
}
