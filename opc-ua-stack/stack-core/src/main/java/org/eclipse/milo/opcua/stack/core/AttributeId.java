/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.jspecify.annotations.Nullable;

public enum AttributeId {
  NodeId(1),
  NodeClass(2),
  BrowseName(3),
  DisplayName(4),
  Description(5),
  WriteMask(6),
  UserWriteMask(7),
  IsAbstract(8),
  Symmetric(9),
  InverseName(10),
  ContainsNoLoops(11),
  EventNotifier(12),
  Value(13),
  DataType(14),
  ValueRank(15),
  ArrayDimensions(16),
  AccessLevel(17),
  UserAccessLevel(18),
  MinimumSamplingInterval(19),
  Historizing(20),
  Executable(21),
  UserExecutable(22),
  DataTypeDefinition(23),
  RolePermissions(24),
  UserRolePermissions(25),
  AccessRestrictions(26),
  AccessLevelEx(27);

  private static final AttributeId[] ALL = AttributeId.values();

  public static final Set<AttributeId> BASE_ATTRIBUTES;

  public static final Set<AttributeId> DATA_TYPE_ATTRIBUTES;

  public static final Set<AttributeId> METHOD_ATTRIBUTES;

  public static final Set<AttributeId> OBJECT_ATTRIBUTES;

  public static final Set<AttributeId> OBJECT_TYPE_ATTRIBUTES;

  public static final Set<AttributeId> REFERENCE_TYPE_ATTRIBUTES;

  public static final Set<AttributeId> VARIABLE_ATTRIBUTES;

  public static final Set<AttributeId> VARIABLE_TYPE_ATTRIBUTES;

  public static final Set<AttributeId> VIEW_ATTRIBUTES;

  private static final long DATA_TYPE_MASK;
  private static final long METHOD_MASK;
  private static final long OBJECT_MASK;
  private static final long OBJECT_TYPE_MASK;
  private static final long REFERENCE_TYPE_MASK;
  private static final long VARIABLE_MASK;
  private static final long VARIABLE_TYPE_MASK;
  private static final long VIEW_MASK;

  static {
    var baseAttributes = new LinkedHashSet<AttributeId>();
    baseAttributes.add(NodeId);
    baseAttributes.add(NodeClass);
    baseAttributes.add(BrowseName);
    baseAttributes.add(DisplayName);
    baseAttributes.add(Description);
    baseAttributes.add(WriteMask);
    baseAttributes.add(UserWriteMask);
    baseAttributes.add(RolePermissions);
    baseAttributes.add(UserRolePermissions);
    baseAttributes.add(AccessRestrictions);
    BASE_ATTRIBUTES = Collections.unmodifiableSet(baseAttributes);

    var dataTypeAttributes = new LinkedHashSet<>(baseAttributes);
    dataTypeAttributes.add(IsAbstract);
    dataTypeAttributes.add(DataTypeDefinition);
    DATA_TYPE_ATTRIBUTES = Collections.unmodifiableSet(dataTypeAttributes);
    DATA_TYPE_MASK = bitmaskOf(dataTypeAttributes);

    var methodAttributes = new LinkedHashSet<>(baseAttributes);
    methodAttributes.add(Executable);
    methodAttributes.add(UserExecutable);
    METHOD_ATTRIBUTES = Collections.unmodifiableSet(methodAttributes);
    METHOD_MASK = bitmaskOf(methodAttributes);

    var objectAttributes = new LinkedHashSet<>(baseAttributes);
    objectAttributes.add(EventNotifier);
    OBJECT_ATTRIBUTES = Collections.unmodifiableSet(objectAttributes);
    OBJECT_MASK = bitmaskOf(objectAttributes);

    var objectTypeAttributes = new LinkedHashSet<>(baseAttributes);
    objectTypeAttributes.add(IsAbstract);
    OBJECT_TYPE_ATTRIBUTES = Collections.unmodifiableSet(objectTypeAttributes);
    OBJECT_TYPE_MASK = bitmaskOf(objectTypeAttributes);

    var referenceTypeAttributes = new LinkedHashSet<>(baseAttributes);
    referenceTypeAttributes.add(IsAbstract);
    referenceTypeAttributes.add(Symmetric);
    referenceTypeAttributes.add(InverseName);
    REFERENCE_TYPE_ATTRIBUTES = Collections.unmodifiableSet(referenceTypeAttributes);
    REFERENCE_TYPE_MASK = bitmaskOf(referenceTypeAttributes);

    var variableAttributes = new LinkedHashSet<>(baseAttributes);
    variableAttributes.add(Value);
    variableAttributes.add(DataType);
    variableAttributes.add(ValueRank);
    variableAttributes.add(ArrayDimensions);
    variableAttributes.add(AccessLevel);
    variableAttributes.add(UserAccessLevel);
    variableAttributes.add(MinimumSamplingInterval);
    variableAttributes.add(Historizing);
    variableAttributes.add(AccessLevelEx);
    VARIABLE_ATTRIBUTES = Collections.unmodifiableSet(variableAttributes);
    VARIABLE_MASK = bitmaskOf(variableAttributes);

    var variableTypeAttributes = new LinkedHashSet<>(baseAttributes);
    variableTypeAttributes.add(Value);
    variableTypeAttributes.add(DataType);
    variableTypeAttributes.add(ValueRank);
    variableTypeAttributes.add(ArrayDimensions);
    variableTypeAttributes.add(IsAbstract);
    VARIABLE_TYPE_ATTRIBUTES = Collections.unmodifiableSet(variableTypeAttributes);
    VARIABLE_TYPE_MASK = bitmaskOf(variableTypeAttributes);

    var viewAttributes = new LinkedHashSet<>(baseAttributes);
    viewAttributes.add(ContainsNoLoops);
    viewAttributes.add(EventNotifier);
    VIEW_ATTRIBUTES = Collections.unmodifiableSet(viewAttributes);
    VIEW_MASK = bitmaskOf(viewAttributes);
  }

  private static long bitmaskOf(Set<AttributeId> attributes) {
    long mask = 0L;
    for (AttributeId attribute : attributes) {
      mask |= 1L << attribute.ordinal();
    }
    return mask;
  }

  private final int id;
  private final UInteger uid;

  AttributeId(int id) {
    this.id = id;
    this.uid = uint(id);
  }

  public final int id() {
    return id;
  }

  public final UInteger uid() {
    return uid;
  }

  public static Optional<AttributeId> from(UInteger attributeId) {
    return from(attributeId.intValue());
  }

  public static Optional<AttributeId> from(int attributeId) {
    AttributeId resolved = fromOrNull(attributeId);
    return resolved != null ? Optional.of(resolved) : Optional.empty();
  }

  /**
   * Resolve {@code attributeId} to an {@link AttributeId}, or return {@code null} if invalid.
   *
   * @param attributeId the unsigned attribute id.
   * @return the matching {@link AttributeId}, or {@code null} if {@code attributeId} is null or
   *     outside the valid range.
   */
  public static @Nullable AttributeId fromOrNull(@Nullable UInteger attributeId) {
    return attributeId != null ? fromOrNull(attributeId.intValue()) : null;
  }

  /**
   * Resolve {@code attributeId} to an {@link AttributeId}, or return {@code null} if invalid.
   *
   * @param attributeId the attribute id.
   * @return the matching {@link AttributeId}, or {@code null} if {@code attributeId} is outside the
   *     valid range.
   */
  public static @Nullable AttributeId fromOrNull(int attributeId) {
    if (attributeId > 0 && attributeId <= ALL.length) {
      return ALL[attributeId - 1];
    } else {
      return null;
    }
  }

  public boolean isEqual(UInteger attributeId) {
    return attributeId != null && isEqual(attributeId.intValue());
  }

  public boolean isEqual(int attributeId) {
    return id == attributeId;
  }

  /**
   * @param attributeId the id to test for validity.
   * @return {@code true} if {@code attributeId} is valid.
   */
  public static boolean isValid(UInteger attributeId) {
    return isValid(attributeId.intValue());
  }

  /**
   * @param attributeId the id to test for validity.
   * @return {@code true} if {@code attributeId} is valid.
   */
  public static boolean isValid(int attributeId) {
    return attributeId > 0 && attributeId <= ALL.length;
  }

  /**
   * Get the set of valid attributes for a {@link
   * org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass}.
   *
   * @param nodeClass the {@link org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass}.
   * @return the set of valid attributes for {@code nodeClass}.
   */
  public static Set<AttributeId> getAttributes(
      org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass nodeClass) {

    return switch (nodeClass) {
      case Object -> OBJECT_ATTRIBUTES;
      case Variable -> VARIABLE_ATTRIBUTES;
      case Method -> METHOD_ATTRIBUTES;
      case ObjectType -> OBJECT_TYPE_ATTRIBUTES;
      case VariableType -> VARIABLE_TYPE_ATTRIBUTES;
      case ReferenceType -> REFERENCE_TYPE_ATTRIBUTES;
      case DataType -> DATA_TYPE_ATTRIBUTES;
      case View -> VIEW_ATTRIBUTES;
      default -> Set.of();
    };
  }

  /**
   * Test whether {@code attributeId} is defined for {@code nodeClass}.
   *
   * @param nodeClass the {@link org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass}.
   * @param attributeId the {@link AttributeId} to test.
   * @return {@code true} if {@code attributeId} is defined for {@code nodeClass}.
   */
  public static boolean isValidForNodeClass(
      org.eclipse.milo.opcua.stack.core.types.enumerated.@Nullable NodeClass nodeClass,
      @Nullable AttributeId attributeId) {

    if (nodeClass == null || attributeId == null) {
      return false;
    }

    long mask =
        switch (nodeClass) {
          case Object -> OBJECT_MASK;
          case Variable -> VARIABLE_MASK;
          case Method -> METHOD_MASK;
          case ObjectType -> OBJECT_TYPE_MASK;
          case VariableType -> VARIABLE_TYPE_MASK;
          case ReferenceType -> REFERENCE_TYPE_MASK;
          case DataType -> DATA_TYPE_MASK;
          case View -> VIEW_MASK;
          default -> 0L;
        };

    return (mask & (1L << attributeId.ordinal())) != 0L;
  }
}
