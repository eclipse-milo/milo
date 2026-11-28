/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.binary;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.UUID;
import org.junit.jupiter.api.Test;

public class GuidSerializationTest extends BinarySerializationFixture {

  // OPC UA Part 6 §5.2.2.6 specifies a mixed-endian 16-byte GUID wire layout:
  // Data1 (UInt32 LE), Data2 (UInt16 LE), Data3 (UInt16 LE), followed by Data4 (8 bytes BE).
  // A round-trip alone would not catch swapped endianness if encoder and decoder agreed on the
  // wrong byte order, so we assert against the exact specification wire vector.
  @Test
  public void testGuidMixedEndianWireFormat() {
    UUID uuid = UUID.fromString("72962B91-FA75-4ae6-8D28-B404DC7DAF63");
    byte[] expected =
        new byte[] {
          (byte) 0x91,
          (byte) 0x2B,
          (byte) 0x96,
          (byte) 0x72,
          (byte) 0x75,
          (byte) 0xFA,
          (byte) 0xE6,
          (byte) 0x4A,
          (byte) 0x8D,
          (byte) 0x28,
          (byte) 0xB4,
          (byte) 0x04,
          (byte) 0xDC,
          (byte) 0x7D,
          (byte) 0xAF,
          (byte) 0x63
        };

    writer.encodeGuid(uuid);

    byte[] encoded = new byte[buffer.readableBytes()];
    buffer.getBytes(buffer.readerIndex(), encoded);
    assertArrayEquals(expected, encoded);

    assertEquals(uuid, reader.decodeGuid());
  }
}
