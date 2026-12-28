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
 * Establishes server SecureChannels and translates UASC chunks into service requests and responses.
 * The asymmetric handler validates OpenSecureChannel messages and installs the symmetric handler
 * after a token is established. Both handlers share the connection's chunk encoder and decoder, so
 * asymmetric renewals and symmetric service messages use the same directional sequence streams.
 *
 * <p>An Issue has to name the certificate of a current endpoint. The channel keeps that certificate
 * until it closes, so a Renew is accepted after the endpoints have been given a new one.
 *
 * <p>Each Issue or Renew grants a SecurityToken for the revised lifetime, counted from its
 * CreatedAt. On a signed channel, the symmetric handler refuses a message or CloseSecureChannel
 * secured with an expired token, the previous token's included, with {@code
 * Bad_SecureChannelTokenUnknown}, and the channel closes. A channel with SecurityMode None ignores
 * an expired TokenId. A channel that isn't renewed is closed once its newest token has expired and
 * an overlap of a quarter of its lifetime has passed, which leaves time for a late Renew. The close
 * runs on the channel's event loop, so a Renew being processed always cancels it.
 *
 * <p>Handlers retain partial-message buffers until a final or Abort chunk completes the message.
 * Both terminal chunk types pass through the core decoder, which authenticates the accumulated
 * chunks and advances sequence state. A valid Abort discards the message while leaving the channel
 * open; malformed or unauthenticated chunks follow the decoding-error path. An Abort may follow the
 * maximum allowed number of intermediate chunks, adding at most one size-limited chunk before the
 * decoder releases the accumulated message.
 *
 * <p>A request whose chunks pass their security and sequence checks but whose body does not decode
 * gets a ServiceFault with the decoder's status, {@code Bad_DecodingError} or {@code
 * Bad_EncodingLimitsExceeded}, and the channel stays open. Message boundaries come from the chunk
 * headers, so the next message starts where this one ends, and the decoder keeps no state from one
 * message to the next. The fault carries the request's RequestHandle if its RequestHeader decodes
 * on its own, and 0 if it doesn't. A chunk that fails its own checks still closes the channel.
 *
 * <p>A client that reads slowly, or not at all, is slowed down rather than buffered for. While the
 * channel is unwritable, the symmetric handler holds service responses without encoding them and
 * reads no more from the socket, so each connection queues at most Netty's high watermark plus one
 * encoded response. Requests already read are still dispatched, and their held responses stay on
 * the heap. When the channel becomes writable again, held responses are sent in order, and reading
 * resumes once none are left.
 *
 * <p>A slow client keeps its connection, but one that accepts no data for a whole timeout while the
 * channel is unwritable is closed. Without that timeout, nothing would notice that the client had
 * gone, because a paused channel doesn't read the end of the stream. Below the high watermark there
 * is no timeout: little data is queued, and the server is still reading. A Renew is not read while
 * reading is paused either, so a client that takes longer to catch up than its SecurityToken has
 * left loses the SecureChannel.
 *
 * <p>All of this depends on Netty reporting the channel writable again, which it never does if the
 * low watermark is 0. Such a channel gets no backpressure and no timeout: every response is encoded
 * and queued at once, however many are waiting. Whether the low watermark is 0 is decided once,
 * when the first SecurityToken is issued, so it must not change to or from 0 on an open connection.
 *
 * <p>Buffer ownership stays on the channel's event loop. Accumulation transfers retained buffers to
 * the decoder for message completion, and disconnect, handler removal, and exception cleanup
 * release buffers still owned by the handler. Service dispatch begins only after successful
 * decoding and hands the request to the {@code ServerApplicationContext} on the event loop thread;
 * any handoff to an application executor is the application context's responsibility.
 */
package org.eclipse.milo.opcua.stack.transport.server.uasc;
