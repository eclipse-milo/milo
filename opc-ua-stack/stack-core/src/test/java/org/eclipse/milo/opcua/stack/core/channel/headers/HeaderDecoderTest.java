/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.channel.headers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Part 6 §7.1.2.2: MessageSize includes the 8 bytes of the message header, so no message is shorter
 * than its header.
 */
class HeaderDecoderTest {

  private static final int MAX_MESSAGE_LENGTH = 8192;

  private final HeaderDecoder headerDecoder = new HeaderDecoder() {};

  // Callers slice the message, header included, out of the buffer by this length. A shorter length
  // would leave them a slice without a complete header.
  @ParameterizedTest
  @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7})
  void lengthShorterThanHeaderIsRejected(int messageLength) {
    UaException exception =
        assertThrows(
            UaException.class,
            () -> headerDecoder.getMessageLength(header(messageLength), MAX_MESSAGE_LENGTH));

    assertEquals(StatusCodes.Bad_DecodingError, exception.getStatusCode().value());
  }

  // The lower bound is inclusive. Whether a message type needs more than a header is decided later,
  // when the message is decoded.
  @Test
  void lengthEqualToHeaderIsAccepted() throws UaException {
    assertEquals(8, headerDecoder.getMessageLength(header(8), MAX_MESSAGE_LENGTH));
  }

  private static ByteBuf header(int messageLength) {
    return Unpooled.buffer(8).writeBytes(new byte[] {'M', 'S', 'G', 'F'}).writeIntLE(messageLength);
  }
}
