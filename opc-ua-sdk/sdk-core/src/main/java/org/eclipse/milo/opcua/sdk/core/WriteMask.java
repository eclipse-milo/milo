/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core;

import java.util.EnumSet;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;

public enum WriteMask {
  AccessLevel(1),
  ArrayDimensions(1 << 1),
  BrowseName(1 << 2),
  ContainsNoLoops(1 << 3),
  DataType(1 << 4),
  Description(1 << 5),
  DisplayName(1 << 6),
  EventNotifier(1 << 7),
  Executable(1 << 8),
  Historizing(1 << 9),
  InverseName(1 << 10),
  IsAbstract(1 << 11),
  MinimumSamplingInterval(1 << 12),
  NodeClass(1 << 13),
  NodeId(1 << 14),
  Symmetric(1 << 15),
  UserAccessLevel(1 << 16),
  UserExecutable(1 << 17),
  UserWriteMask(1 << 18),
  ValueRank(1 << 19),
  WriteMask(1 << 20),
  ValueForVariableType(1 << 21),
  DataTypeDefinition(1 << 22),
  RolePermissions(1 << 23),
  AccessRestrictions(1 << 24),
  AccessLevelEx(1 << 25);

  public static final Set<WriteMask> NONE = Set.of();

  private static final WriteMask[] VALUES = values();

  private final int value;

  WriteMask(int value) {
    this.value = value;
  }

  public int getValue() {
    return value;
  }

  /**
   * Test whether {@code flag} is set in {@code writeMask}.
   *
   * @param writeMask a {@link UInteger} bitmask.
   * @param flag the {@link WriteMask} flag to test.
   * @return {@code true} if the bit for {@code flag} is set.
   */
  public static boolean isSet(UInteger writeMask, WriteMask flag) {
    return (writeMask.intValue() & flag.value) != 0;
  }

  /**
   * Test whether {@code flag} is set in {@code writeMask}.
   *
   * @param writeMask an int bitmask.
   * @param flag the {@link WriteMask} flag to test.
   * @return {@code true} if the bit for {@code flag} is set.
   */
  public static boolean isSet(int writeMask, WriteMask flag) {
    return (writeMask & flag.value) != 0;
  }

  public static EnumSet<WriteMask> fromMask(int accessLevel) {
    EnumSet<WriteMask> e = EnumSet.noneOf(WriteMask.class);
    for (WriteMask wm : VALUES) {
      if ((wm.value & accessLevel) != 0) {
        e.add(wm);
      }
    }
    return e;
  }

  public static EnumSet<WriteMask> fromMask(UInteger accessLevel) {
    return fromMask(accessLevel.intValue());
  }

  public static WriteMask forAttribute(AttributeId attributeId) {
    return switch (attributeId) {
      case AccessLevel -> org.eclipse.milo.opcua.sdk.core.WriteMask.AccessLevel;
      case ArrayDimensions -> org.eclipse.milo.opcua.sdk.core.WriteMask.ArrayDimensions;
      case BrowseName -> org.eclipse.milo.opcua.sdk.core.WriteMask.BrowseName;
      case ContainsNoLoops -> org.eclipse.milo.opcua.sdk.core.WriteMask.ContainsNoLoops;
      case DataType -> org.eclipse.milo.opcua.sdk.core.WriteMask.DataType;
      case Description -> org.eclipse.milo.opcua.sdk.core.WriteMask.Description;
      case DisplayName -> org.eclipse.milo.opcua.sdk.core.WriteMask.DisplayName;
      case EventNotifier -> org.eclipse.milo.opcua.sdk.core.WriteMask.EventNotifier;
      case Executable -> org.eclipse.milo.opcua.sdk.core.WriteMask.Executable;
      case Historizing -> org.eclipse.milo.opcua.sdk.core.WriteMask.Historizing;
      case InverseName -> org.eclipse.milo.opcua.sdk.core.WriteMask.InverseName;
      case IsAbstract -> org.eclipse.milo.opcua.sdk.core.WriteMask.IsAbstract;
      case MinimumSamplingInterval ->
          org.eclipse.milo.opcua.sdk.core.WriteMask.MinimumSamplingInterval;
      case NodeClass -> org.eclipse.milo.opcua.sdk.core.WriteMask.NodeClass;
      case NodeId -> org.eclipse.milo.opcua.sdk.core.WriteMask.NodeId;
      case Symmetric -> org.eclipse.milo.opcua.sdk.core.WriteMask.Symmetric;
      case UserAccessLevel -> org.eclipse.milo.opcua.sdk.core.WriteMask.UserAccessLevel;
      case UserExecutable -> org.eclipse.milo.opcua.sdk.core.WriteMask.UserExecutable;
      case UserWriteMask -> org.eclipse.milo.opcua.sdk.core.WriteMask.UserWriteMask;
      case Value -> org.eclipse.milo.opcua.sdk.core.WriteMask.ValueForVariableType;
      case ValueRank -> org.eclipse.milo.opcua.sdk.core.WriteMask.ValueRank;
      case WriteMask -> org.eclipse.milo.opcua.sdk.core.WriteMask.WriteMask;
      case RolePermissions -> org.eclipse.milo.opcua.sdk.core.WriteMask.RolePermissions;
      case AccessRestrictions -> org.eclipse.milo.opcua.sdk.core.WriteMask.AccessRestrictions;
      case AccessLevelEx -> org.eclipse.milo.opcua.sdk.core.WriteMask.AccessLevelEx;
      case DataTypeDefinition -> org.eclipse.milo.opcua.sdk.core.WriteMask.DataTypeDefinition;
      default -> throw new IllegalArgumentException("unknown AttributeId: " + attributeId);
    };
  }
}
