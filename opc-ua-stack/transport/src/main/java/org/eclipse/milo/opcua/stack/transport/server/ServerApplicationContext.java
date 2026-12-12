/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeysListener;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.jspecify.annotations.Nullable;

public interface ServerApplicationContext {

  /**
   * Get the {@link EndpointDescription}s the server is providing.
   *
   * @return the {@link EndpointDescription}s the server is providing.
   */
  List<EndpointDescription> getEndpointDescriptions();

  /**
   * Select the unique {@link EndpointDescription} identified by {@code key}.
   *
   * <p>Used by the server transport to associate exactly one endpoint with a SecureChannel during
   * OpenSecureChannel. Implementations must never choose arbitrarily among multiple non-equivalent
   * endpoints matching {@code key}: if the key is ambiguous, they must return empty.
   *
   * @param key the {@link EndpointSelectionKey} derived from the channel's wire-observable inputs.
   * @param requestedEndpointUrl the endpoint URL requested by the client, used to prefer among
   *     host/port substitution aliases of the same effective endpoint; may be null.
   * @return the unique endpoint identified by {@code key}, or empty if there is none or the key is
   *     ambiguous.
   */
  default Optional<EndpointDescription> selectEndpoint(
      EndpointSelectionKey key, @Nullable String requestedEndpointUrl) {

    return EndpointSelectionKey.selectUnique(getEndpointDescriptions(), key, requestedEndpointUrl);
  }

  /**
   * Get the server's {@link CertificateManager}.
   *
   * @return the server's {@link CertificateManager}.
   */
  CertificateManager getCertificateManager();

  /**
   * Get the {@link EncodingContext} the server decodes requests and encodes responses with.
   *
   * @return the {@link EncodingContext} the server decodes requests and encodes responses with.
   */
  EncodingContext getEncodingContext();

  /**
   * Get the next unique secure channel id to assign to a secure channel.
   *
   * @return the next unique secure channel id to assign to a secure channel.
   */
  Long getNextSecureChannelId();

  /**
   * Get the next unique secure channel token id to assign when a secure channel is renewed.
   *
   * @return the next unique secure channel token id to assign when a secure channel is renewed.
   */
  Long getNextSecureChannelTokenId();

  /**
   * Handle an inbound service request.
   *
   * <p>The transport answers the request when the returned future completes. If it completes
   * exceptionally, the answer is a ServiceFault with the failure's StatusCode when that StatusCode
   * is Bad, and {@code Bad_UnexpectedError} otherwise. The future must not complete with {@code
   * null}; the transport logs one that does and answers with a {@code Bad_InternalError}
   * ServiceFault.
   *
   * @param context the {@link ServiceRequestContext}.
   * @param requestMessage the {@link UaRequestMessageType} to handle.
   * @return a future that completes with the {@link UaResponseMessageType} service response.
   */
  CompletableFuture<UaResponseMessageType> handleServiceRequest(
      ServiceRequestContext context, UaRequestMessageType requestMessage);

  /**
   * Get the largest response body, in bytes, the client that sent a request accepts.
   *
   * <p>A client sets this limit for its Session with the MaxResponseMessageSize it sends in
   * CreateSession (Part 4 §5.7.2.2). The transport asks for it when the request arrives, before
   * {@link #handleServiceRequest}, measures the response as it encodes it, and sends a
   * Bad_ResponseTooLarge ServiceFault in place of a response over it.
   *
   * @param context the {@link ServiceRequestContext} the request arrived with.
   * @param requestMessage the {@link UaRequestMessageType} being answered.
   * @return the largest response body the client accepts, or 0 if there is no limit beyond the
   *     channel's.
   */
  default long getMaxResponseBodySize(
      ServiceRequestContext context, UaRequestMessageType requestMessage) {

    return 0L;
  }

  /**
   * Get the {@link SecurityKeysListener}, if configured.
   *
   * <p>When non-null, the listener is invoked after symmetric keys are derived during an
   * OpenSecureChannel handshake.
   *
   * @return the {@link SecurityKeysListener}, or {@code null} if key logging is not enabled.
   */
  default @Nullable SecurityKeysListener getSecurityKeysListener() {
    return null;
  }
}
