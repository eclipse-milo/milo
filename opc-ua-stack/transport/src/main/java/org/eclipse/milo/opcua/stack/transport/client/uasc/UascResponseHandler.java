/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client.uasc;

import io.netty.channel.Channel;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.jspecify.annotations.Nullable;

public interface UascResponseHandler {

  // response successfully received and decoded
  void handleResponse(long requestId, UaResponseMessageType responseMessage);

  /**
   * A response with a Good ServiceResult arrived and was decoded.
   *
   * <p>The default ignores {@code stats} and calls {@link #handleResponse(long,
   * UaResponseMessageType)}.
   *
   * @param requestId the RequestId the response carries.
   * @param responseMessage the decoded response.
   * @param stats what the message handler measured as it decoded the response, or {@code null} if
   *     it measured nothing.
   */
  default void handleResponse(
      long requestId, UaResponseMessageType responseMessage, @Nullable MessageStats stats) {

    handleResponse(requestId, responseMessage);
  }

  /**
   * A ServiceFault, or a response with a Bad ServiceResult, arrived and was decoded.
   *
   * <p>The default ignores {@code responseMessage} and {@code stats} and calls {@link
   * #handleReceiveFailure(long, UaException)} with {@code exception}.
   *
   * @param requestId the RequestId the response carries.
   * @param responseMessage the decoded response, as it arrived.
   * @param exception the failure made from {@code responseMessage}, to fail the request with.
   * @param stats what the message handler measured as it decoded the response, or {@code null} if
   *     it measured nothing.
   */
  default void handleServiceFault(
      long requestId,
      UaResponseMessageType responseMessage,
      UaServiceFaultException exception,
      @Nullable MessageStats stats) {

    handleReceiveFailure(requestId, exception);
  }

  // failed while sending request
  void handleSendFailure(long requestId, UaException exception);

  // failed while decoding response, aborted, decode exception
  void handleReceiveFailure(long requestId, UaException exception);

  /**
   * A channel-level Error message arrived on {@code channel}.
   *
   * <p>Implementations must scope the resulting failure to requests carried by {@code channel}: a
   * transport can outlive any one channel, and requests not yet written may be waiting for its
   * replacement. See the {@link org.eclipse.milo.opcua.stack.transport.client} package
   * documentation for the channel and request lifecycle.
   *
   * @param channel the {@link Channel} the Error message arrived on.
   * @param exception the {@link UaException} carrying the Error message's status and reason.
   */
  void handleChannelError(Channel channel, UaException exception);

  /**
   * {@code channel} went inactive; fail the requests it was carrying.
   *
   * <p>The same scoping requirement described on {@link #handleChannelError} applies.
   *
   * @param channel the {@link Channel} that went inactive.
   */
  void handleChannelInactive(Channel channel);
}
