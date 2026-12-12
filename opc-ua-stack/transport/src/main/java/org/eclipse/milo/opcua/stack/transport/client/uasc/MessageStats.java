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

/**
 * What the client transport knows about one service message it wrote or read, as reported to a
 * {@link UascMessageListener}.
 *
 * @param secureChannelId the SecureChannelId of the channel that carried the message.
 * @param tokenId the TokenId in the message's chunk headers: the security token that protected the
 *     message. A response may still carry the previous token for a short time after a renewal.
 * @param bodyBytes the size of the encoded message body, without chunk headers, padding, or
 *     signatures.
 * @param chunkCount the number of chunks the message was sent or received in.
 * @param wireBytes the size of all the message's chunks, including their headers, padding, and
 *     signatures.
 * @param nanoTime the {@link System#nanoTime()} when the transport finished encoding the request
 *     into chunks, or decoding the response from them.
 */
public record MessageStats(
    long secureChannelId,
    long tokenId,
    int bodyBytes,
    int chunkCount,
    long wireBytes,
    long nanoTime) {}
