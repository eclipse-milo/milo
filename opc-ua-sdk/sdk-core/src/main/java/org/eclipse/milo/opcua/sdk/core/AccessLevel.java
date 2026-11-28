/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;

import java.util.EnumSet;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;

public enum AccessLevel {
  CurrentRead(0x01),
  CurrentWrite(0x02),
  HistoryRead(0x04),
  HistoryWrite(0x08),
  SemanticChange(0x10),
  StatusWrite(0x20),
  TimestampWrite(0x40);

  public static final Set<AccessLevel> NONE = Set.of();
  public static final Set<AccessLevel> READ_ONLY = Set.of(CurrentRead);
  public static final Set<AccessLevel> WRITE_ONLY = Set.of(CurrentWrite);
  public static final Set<AccessLevel> READ_WRITE = Set.of(CurrentRead, CurrentWrite);
  public static final Set<AccessLevel> HISTORY_READ_ONLY = Set.of(HistoryRead);
  public static final Set<AccessLevel> HISTORY_READ_WRITE = Set.of(HistoryRead, HistoryWrite);

  private static final AccessLevel[] VALUES = values();

  private final int value;

  AccessLevel(int value) {
    this.value = value;
  }

  public int getValue() {
    return value;
  }

  /**
   * Test whether {@code level} is set in {@code accessLevel}.
   *
   * @param accessLevel a {@link UByte} value.
   * @param level the {@link AccessLevel} flag to test.
   * @return {@code true} if the bit for {@code level} is set.
   */
  public static boolean isSet(UByte accessLevel, AccessLevel level) {
    return (accessLevel.intValue() & level.value) != 0;
  }

  /**
   * Test whether {@code level} is set in {@code accessLevel}.
   *
   * @param accessLevel an int bitmask.
   * @param level the {@link AccessLevel} flag to test.
   * @return {@code true} if the bit for {@code level} is set.
   */
  public static boolean isSet(int accessLevel, AccessLevel level) {
    return (accessLevel & level.value) != 0;
  }

  /**
   * Create a Set of {@link AccessLevel} from the {@code accessLevel} value.
   *
   * @param accessLevel a {@link UByte} value.
   * @return the Set of {@link AccessLevel} indicated by {@code accessValue}.
   */
  public static EnumSet<AccessLevel> fromValue(UByte accessLevel) {
    return fromValue(accessLevel.intValue());
  }

  /**
   * Create a Set of {@link AccessLevel} from the {@code accessLevel} value.
   *
   * @param accessLevel an int value.
   * @return the Set of {@link AccessLevel} indicated by {@code accessValue}.
   */
  public static EnumSet<AccessLevel> fromValue(int accessLevel) {
    EnumSet<AccessLevel> e = EnumSet.noneOf(AccessLevel.class);
    for (AccessLevel al : VALUES) {
      if ((al.value & accessLevel) != 0) {
        e.add(al);
      }
    }
    return e;
  }

  /**
   * Convert {@code levels} to a {@link UByte} value for the AccessLevel or UserAccessLevel
   * attribute.
   *
   * @param levels the {@link AccessLevel}s to include in the value.
   * @return a value for the AccessLevel or UserAccessLevel attribute.
   */
  public static UByte toValue(AccessLevel... levels) {
    int result = 0;
    for (AccessLevel level : levels) result |= level.value;
    return ubyte(result);
  }

  /**
   * Convert {@code levels} to a {@link UByte} value for the AccessLevel or UserAccessLevel
   * attribute.
   *
   * @param levels the {@link AccessLevel}s to include in the value.
   * @return a value for the AccessLevel or UserAccessLevel attribute.
   */
  public static UByte toValue(Set<AccessLevel> levels) {
    int result = 0;
    for (AccessLevel level : levels) result |= level.value;
    return ubyte(result);
  }
}
