/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.uasc;

import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.transport.server.ServiceResponse;

public class UascServiceResponse extends ServiceResponse {

  private final long requestId;
  private final long maxBodySize;

  public UascServiceResponse(UaResponseMessageType responseMessage, long requestId) {
    this(responseMessage, requestId, 0L);
  }

  /**
   * @param responseMessage the response to send.
   * @param requestId the id of the request this response answers.
   * @param maxBodySize the largest encoded body the client accepts for this response, or 0 if only
   *     the channel's limits apply. A response over it is sent as a Bad_ResponseTooLarge
   *     ServiceFault.
   */
  public UascServiceResponse(
      UaResponseMessageType responseMessage, long requestId, long maxBodySize) {

    super(responseMessage);

    this.requestId = requestId;
    this.maxBodySize = maxBodySize;
  }

  public long getRequestId() {
    return requestId;
  }

  /**
   * Get the largest encoded body the client accepts for this response.
   *
   * @return the largest encoded body the client accepts for this response, or 0 if only the
   *     channel's limits apply.
   */
  public long getMaxBodySize() {
    return maxBodySize;
  }
}
