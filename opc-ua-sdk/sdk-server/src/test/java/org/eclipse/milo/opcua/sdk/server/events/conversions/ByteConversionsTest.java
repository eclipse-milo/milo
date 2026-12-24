/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.events.conversions;

import static org.eclipse.milo.opcua.sdk.server.events.conversions.ByteConversions.byteToSByte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

public class ByteConversionsTest {

  @Test
  public void testByteToSByte() {
    assertEquals(Byte.valueOf((byte) 0), byteToSByte(ubyte(0)));
    assertEquals(Byte.valueOf(Byte.MAX_VALUE), byteToSByte(ubyte(Byte.MAX_VALUE)));
    assertNull(byteToSByte(ubyte(Byte.MAX_VALUE + 1)));
  }
}
