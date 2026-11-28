/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import org.junit.jupiter.api.Test;

class AccessLevelWriteMaskTest {

  @Test
  void accessLevelIsSetMatchesFromValue() {
    for (AccessLevel level : AccessLevel.values()) {
      int mask = level.getValue();
      assertTrue(AccessLevel.isSet(mask, level));
      assertTrue(AccessLevel.isSet(ubyte(mask), level));
      assertEquals(EnumSet.of(level), AccessLevel.fromValue(mask));

      for (AccessLevel other : AccessLevel.values()) {
        assertEquals(other == level, AccessLevel.isSet(mask, other));
      }
    }

    assertFalse(AccessLevel.isSet(0, AccessLevel.CurrentRead));
    assertTrue(
        AccessLevel.isSet(
            AccessLevel.toValue(AccessLevel.CurrentRead, AccessLevel.CurrentWrite),
            AccessLevel.CurrentWrite));
  }

  @Test
  void writeMaskIsSetMatchesFromMask() {
    for (WriteMask flag : WriteMask.values()) {
      int mask = flag.getValue();
      assertTrue(WriteMask.isSet(mask, flag));
      assertTrue(WriteMask.isSet(uint(mask), flag));
      assertEquals(EnumSet.of(flag), WriteMask.fromMask(mask));

      for (WriteMask other : WriteMask.values()) {
        assertEquals(other == flag, WriteMask.isSet(mask, other));
      }
    }

    assertFalse(WriteMask.isSet(0, WriteMask.RolePermissions));
  }
}
