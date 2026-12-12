/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.binary;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.netty.buffer.ByteBufUtil;
import org.eclipse.milo.opcua.stack.core.types.UaEnumeratedType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ServerState;
import org.eclipse.milo.opcua.stack.core.types.structured.RedundantServerDataType;
import org.eclipse.milo.opcua.stack.core.types.structured.SecuritySettingsDataType;
import org.junit.jupiter.api.Test;

class BinaryUnknownEnumTest extends BinarySerializationFixture {

  // Part 6 §5.2.4 represents an enum as Int32. ServerState.Unknown is a real value (7),
  // so it cannot stand in for a number the local model doesn't define.
  @Test
  void unknownStateKeepsItsWireValueAndIdentity() {
    RedundantServerDataType server = decodeServer(99);
    assertNull(server.getServerState());
    assertEquals(99, server.getServerStateValue());

    RedundantServerDataType known = decodeServer(7);
    assertEquals(ServerState.Unknown, known.getServerState());
    assertEquals(7, known.getServerStateValue());

    assertNotEquals(server, decodeServer(98));
    RedundantServerDataType same = decodeServer(99);
    assertEquals(server, same);
    assertEquals(server.hashCode(), same.hashCode());

    writer.encodeStruct(null, server, RedundantServerDataType.TYPE_ID);
    assertEquals("ffffffff0163000000", ByteBufUtil.hexDump(buffer));
  }

  private RedundantServerDataType decodeServer(int state) {
    buffer.writeIntLE(-1).writeByte(1).writeIntLE(state);
    return (RedundantServerDataType) reader.decodeStruct(null, RedundantServerDataType.TYPE_ID);
  }

  // A subtype generated in another package can pass only null to the typed constructor.
  // The parent codec used to miss the subtype's retained number and throw on the null.
  @Test
  void parentCodecWritesAnUnknownStateHeldByADownstreamSubtype() {
    record Unknown(ExpandedNodeId getTypeId, int getValue) implements UaEnumeratedType {}

    var server =
        new RedundantServerDataType(null, ubyte(1), null) {
          @Override
          protected UaEnumeratedType opcUaEnumServerState() {
            return new Unknown(ServerState.TypeInfo.TYPE_ID, 99);
          }
        };

    writer.encodeStruct(null, server, RedundantServerDataType.TYPE_ID);
    assertEquals("ffffffff0163000000", ByteBufUtil.hexDump(buffer));
  }

  // Unknown array elements used to become null and crash the next write. A known replacement
  // through the existing mutable array getter must take precedence over the decoded number.
  @Test
  void unknownModeKeepsItsPositionUntilReplaced() {
    buffer.writeIntLE(-1).writeIntLE(-1);
    buffer.writeIntLE(3).writeIntLE(1).writeIntLE(99).writeIntLE(3);
    buffer.writeIntLE(-1).writeIntLE(1).writeByte('x');
    String original = ByteBufUtil.hexDump(buffer);

    var value =
        (SecuritySettingsDataType) reader.decodeStruct(null, SecuritySettingsDataType.TYPE_ID);
    assertEquals("x", value.getCertificateGroupName());
    assertArrayEquals(
        new MessageSecurityMode[] {
          MessageSecurityMode.None, null, MessageSecurityMode.SignAndEncrypt
        },
        value.getSecurityModes());
    assertArrayEquals(new Integer[] {1, 99, 3}, value.getSecurityModesValues());

    writer.encodeStruct(null, value, SecuritySettingsDataType.TYPE_ID);
    assertEquals(original, ByteBufUtil.hexDump(buffer));

    buffer.clear();
    value.getSecurityModes()[1] = MessageSecurityMode.Sign;
    assertArrayEquals(new Integer[] {1, 2, 3}, value.getSecurityModesValues());
    writer.encodeStruct(null, value, SecuritySettingsDataType.TYPE_ID);
    var updated =
        (SecuritySettingsDataType) reader.decodeStruct(null, SecuritySettingsDataType.TYPE_ID);
    assertEquals(MessageSecurityMode.Sign, updated.getSecurityModes()[1]);
    assertEquals(value, updated);
    assertEquals(value.hashCode(), updated.hashCode());
  }
}
