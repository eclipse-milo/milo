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
 * The asymmetric handler validates OpenSecureChannel messages, installs the symmetric handler once
 * a token is established, and fires {@link
 * org.eclipse.milo.opcua.stack.transport.server.uasc.SecureChannelOpenedEvent} through the channel
 * pipeline once the initial {@code OpenSecureChannelResponse} write succeeds while negotiation is
 * still pending. Terminal negotiation outcomes (timeout, write failure, or channel close) commit on
 * the event loop before closing the channel so a buffered response flushed during close cannot
 * signal establishment. Both handlers share the connection's chunk encoder and decoder, so
 * asymmetric renewals and symmetric service messages use the same directional sequence streams.
 *
 * <p>Each Issue or Renew grants a SecurityToken for the revised lifetime, counted from its
 * CreatedAt. On a signed channel, the symmetric handler refuses a message or CloseSecureChannel
 * secured with an expired token, the previous token's included, with {@code
 * Bad_SecureChannelTokenUnknown}, and the channel closes. A channel with SecurityMode None ignores
 * an expired TokenId. A channel that isn't renewed is closed once its newest token has expired and
 * an overlap of a quarter of its lifetime has passed, which leaves time for a late Renew. The close
 * runs on the channel's event loop, so a Renew being processed always cancels it.
 *
 * <p>Passive listener channels enforce {@link
 * org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerConfig#getHelloDeadline()} in {@link
 * org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerHelloHandler}. Server-initiated
 * reverse-connect channels skip that pre-{@code Hello} deadline (OPC 10000-6 §7.1.3 Table 78) and
 * instead enforce {@link
 * org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerConfig#getOpenSecureChannelDeadline()}
 * in {@link org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerAsymmetricHandler} from
 * {@code Hello} until the initial {@code OpenSecureChannelResponse} write succeeds.
 *
 * <p>Handlers retain partial-message buffers until a final or Abort chunk completes the message.
 * Both terminal chunk types pass through the core decoder, which authenticates the accumulated
 * chunks and advances sequence state. A valid Abort discards the message while leaving the channel
 * open; malformed or unauthenticated chunks follow the decoding-error path. An Abort may follow the
 * maximum allowed number of intermediate chunks, adding at most one size-limited chunk before the
 * decoder releases the accumulated message.
 *
 * <p>Buffer ownership stays on the channel's event loop. Accumulation transfers retained buffers to
 * the decoder for message completion, and disconnect, handler removal, and exception cleanup
 * release buffers still owned by the handler. Service dispatch begins only after successful
 * decoding and hands the request to the {@code ServerApplicationContext} on the event loop thread;
 * any handoff to an application executor is the application context's responsibility.
 */
package org.eclipse.milo.opcua.stack.transport.server.uasc;
