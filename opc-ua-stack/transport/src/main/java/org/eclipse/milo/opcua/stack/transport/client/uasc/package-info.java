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
 * Establishes and renews client SecureChannels and carries service messages over UASC. The client
 * message handler owns its connection's chunk encoder, decoder, and partial-response buffers.
 * OpenSecureChannel and symmetric service traffic share the directional sequence stream across
 * token renewals.
 *
 * <p>The UASC handshake starts in {@link
 * org.eclipse.milo.opcua.stack.transport.client.uasc.UascClientAcknowledgeHandler}, which sends
 * {@code Hello} and waits for {@code Acknowledge}, then installs {@link
 * org.eclipse.milo.opcua.stack.transport.client.uasc.UascClientMessageHandler} to open the
 * SecureChannel. Both complete the transport's handshake future. A failure after that handoff is
 * wrapped in a {@link
 * org.eclipse.milo.opcua.stack.transport.client.SecureChannelHandshakeException} and one before it
 * is not. A reply that either handler cannot decode fails the handshake with a {@link
 * org.eclipse.milo.opcua.stack.core.UaException}, never with Netty's decoder wrapper.
 *
 * <p>The transport installs a response handler before the handshake. It both marks where the
 * message handler belongs in the pipeline and passes decoded responses back to the transport. The
 * message handler goes immediately before it, after any transport framing and TLS handlers.
 *
 * <p>Intermediate response chunks remain retained until a final or Abort chunk arrives. The core
 * decoder then validates security and sequence state and takes ownership of those buffers. An
 * authenticated Abort fails the affected request without invalidating the channel's sequence
 * stream. An Abort may follow the maximum allowed number of intermediate chunks; its size and
 * security checks still apply, and the decoder releases the accumulated message. Disconnect,
 * handler removal, and exception cleanup release any partial message that can no longer complete.
 *
 * <p>A request or response that fails on its own does not close the channel. A request over the
 * server's MaxMessageSize or MaxChunkCount is refused with {@code Bad_RequestTooLarge} before any
 * of its chunks is written. A response whose chunks pass their security and sequence checks but
 * whose body does not decode fails its request with the decoder's status, {@code Bad_DecodingError}
 * or {@code Bad_EncodingLimitsExceeded}. Message boundaries come from the chunk headers, and the
 * sequence state advances with each chunk, so the next message on the channel is unaffected. A
 * chunk that fails its own checks, or a request that fails once the encoder has started framing it,
 * still closes the channel.
 *
 * <p>The transport treats a service request as written only once every chunk write succeeds. A
 * handler nearer the socket can complete writes out of order, so the last chunk alone cannot
 * establish success. A failed write fails the request immediately, even if other chunks are still
 * pending. A failed intermediate chunk also raises a pipeline exception so the message handler can
 * close the channel after a partial write.
 *
 * <p>When the config has a {@link
 * org.eclipse.milo.opcua.stack.transport.client.uasc.UascMessageListener}, the client message
 * handler measures each service message it encodes or decodes: its chunk count, its size with and
 * without chunk headers, padding, and signatures, and the TokenId in its chunk headers. It records
 * a request's {@link org.eclipse.milo.opcua.stack.transport.client.uasc.MessageStats} on the {@link
 * org.eclipse.milo.opcua.stack.transport.client.uasc.UascRequest} and a response's on the {@link
 * org.eclipse.milo.opcua.stack.transport.client.uasc.UascResponse}, and the transport reports them.
 * A decoded ServiceFault reaches the transport as a response, as a response with a Bad
 * ServiceResult does, so the listener sees it before the request fails. OpenSecureChannel and
 * CloseSecureChannel, which the handler writes itself, are neither measured nor reported.
 *
 * <p>Channel state and buffer ownership follow the Netty event loop. The transport receives decoded
 * responses and owns their request-future completion; this package handles framing, cryptographic
 * state, handshake completion, and renewal scheduling.
 */
package org.eclipse.milo.opcua.stack.transport.client.uasc;
