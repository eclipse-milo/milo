/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.events.conversions;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HexFormat;
import java.util.UUID;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.junit.jupiter.api.Test;

public class ByteStringConversionsTest {

  // Part 4 Table 121 allows an explicit ByteString to Guid cast but gives no byte layout. The
  // cast reads the Part 6 §5.2.2.6 binary encoding, as OpcUaBinaryDecoder.decodeGuid and the
  // OPC Foundation .NET stack do, so the bytes of a Guid on the wire cast back to that Guid.
  // Reading the bytes as two big-endian longs breaks that.
  @Test
  public void byteStringToGuidReadsTheBinaryEncoding() {
    byte[] encoded =
        HexFormat.of()
            .parseHex(
                "912B9672" // Data1, little-endian
                    + "75FA" // Data2, little-endian
                    + "E64A" // Data3, little-endian
                    + "8D28B404DC7DAF63"); // Data4, in order

    UUID guid = UUID.fromString("72962B91-FA75-4AE6-8D28-B404DC7DAF63");

    assertEquals(guid, ByteStringConversions.byteStringToGuid(ByteString.of(encoded)));
  }
}
