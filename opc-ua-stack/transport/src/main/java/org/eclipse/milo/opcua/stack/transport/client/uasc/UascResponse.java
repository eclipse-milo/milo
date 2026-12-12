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

import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.jspecify.annotations.Nullable;

public final class UascResponse {

  private final long requestId;
  private final UaResponseMessageType responseMessage;
  private final UaException exception;
  private final @Nullable MessageStats stats;

  private UascResponse(
      long requestId,
      @Nullable UaResponseMessageType responseMessage,
      @Nullable UaException exception,
      @Nullable MessageStats stats) {

    this.requestId = requestId;
    this.responseMessage = responseMessage;
    this.exception = exception;
    this.stats = stats;

    // response can't both succeed and fail, one must be null
    assert responseMessage == null || exception == null;
  }

  public long getRequestId() {
    return requestId;
  }

  public @Nullable UaResponseMessageType getResponseMessage() {
    return responseMessage;
  }

  public @Nullable UaException getException() {
    return exception;
  }

  /**
   * Get what the message handler measured as it decoded this response from its chunks.
   *
   * @return the response's {@link MessageStats}, or {@code null} for a failure, or if the transport
   *     has no {@link UascMessageListener} to report them to.
   */
  public @Nullable MessageStats getStats() {
    return stats;
  }

  public boolean isSuccess() {
    return responseMessage != null;
  }

  public boolean isFailure() {
    return exception != null;
  }

  public static UascResponse success(long requestId, UaResponseMessageType responseMessage) {
    return success(requestId, responseMessage, null);
  }

  /**
   * Create a response that was decoded, whatever its ServiceResult, from chunks measured as {@code
   * stats}.
   *
   * @param requestId the RequestId the response carries.
   * @param responseMessage the decoded response, which may be a ServiceFault.
   * @param stats what the message handler measured, or {@code null} if it measured nothing.
   * @return a successful {@link UascResponse}.
   */
  public static UascResponse success(
      long requestId, UaResponseMessageType responseMessage, @Nullable MessageStats stats) {

    return new UascResponse(requestId, responseMessage, null, stats);
  }

  public static UascResponse failure(long requestId, UaException exception) {
    return new UascResponse(requestId, null, exception, null);
  }
}
