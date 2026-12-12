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

import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.jspecify.annotations.Nullable;

public final class UascRequest {

  private final long requestId;
  private final UaRequestMessageType requestMessage;

  private volatile @Nullable MessageStats stats;

  public UascRequest(long requestId, UaRequestMessageType requestMessage) {
    this.requestId = requestId;
    this.requestMessage = requestMessage;
  }

  public long getRequestId() {
    return requestId;
  }

  public UaRequestMessageType getRequestMessage() {
    return requestMessage;
  }

  /**
   * Get what the message handler measured as it encoded this request into chunks.
   *
   * @return the request's {@link MessageStats}, or {@code null} if it has not been encoded yet, or
   *     the transport has no {@link UascMessageListener} to report them to.
   */
  public @Nullable MessageStats getStats() {
    return stats;
  }

  /**
   * Record what the message handler measured as it encoded this request into chunks, for the
   * transport to report once the chunks are written.
   *
   * @param stats the request's {@link MessageStats}.
   */
  public void setStats(MessageStats stats) {
    this.stats = stats;
  }
}
