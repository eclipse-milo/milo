/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.channel.messages;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.junit.jupiter.api.Test;

public class HelloMessageTest {

  @Test
  public void testDecodeFailsWhenEndpointUrlLengthIsNegative() {
    ByteBuf buffer = Unpooled.buffer();
    buffer.writeIntLE(0);
    buffer.writeIntLE(8192);
    buffer.writeIntLE(8192);
    buffer.writeIntLE(0);
    buffer.writeIntLE(0);
    buffer.writeIntLE(-2);

    assertThrows(UaException.class, () -> HelloMessage.decode(buffer));

    buffer.release();
  }

  @Test
  public void testDecodeFailsWhenEndpointUrlLengthExceedsReadableBytes() {
    ByteBuf buffer = Unpooled.buffer();
    buffer.writeIntLE(0);
    buffer.writeIntLE(8192);
    buffer.writeIntLE(8192);
    buffer.writeIntLE(0);
    buffer.writeIntLE(0);
    buffer.writeIntLE(HelloMessage.MAX_ENDPOINT_URL_LENGTH);

    assertThrows(UaException.class, () -> HelloMessage.decode(buffer));

    buffer.release();
  }

  @Test
  public void testDecodeFailsWhenEndpointUrlTooLarge() throws UaException {
    int[] lengths = {
      0, HelloMessage.MAX_ENDPOINT_URL_LENGTH, HelloMessage.MAX_ENDPOINT_URL_LENGTH + 1
    };

    for (int length : lengths) {
      ByteBuf buffer = Unpooled.buffer();
      try {
        buffer.writeIntLE(0);
        buffer.writeIntLE(8192);
        buffer.writeIntLE(8192);
        buffer.writeIntLE(0);
        buffer.writeIntLE(0);
        buffer.writeIntLE(length);
        buffer.writeZero(length);

        if (length <= HelloMessage.MAX_ENDPOINT_URL_LENGTH) {
          assertNotNull(HelloMessage.decode(buffer));
        } else {
          assertThrows(UaException.class, () -> HelloMessage.decode(buffer));
        }
      } finally {
        buffer.release();
      }
    }
  }
}
