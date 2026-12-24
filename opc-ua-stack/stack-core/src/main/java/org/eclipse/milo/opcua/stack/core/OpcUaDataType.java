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

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.IdType;
import org.jspecify.annotations.Nullable;

public enum OpcUaDataType {
  Boolean(1, Boolean.class),
  SByte(2, Byte.class),
  Byte(3, UByte.class),
  Int16(4, Short.class),
  UInt16(5, UShort.class),
  Int32(6, Integer.class),
  UInt32(7, UInteger.class),
  Int64(8, Long.class),
  UInt64(9, ULong.class),
  Float(10, Float.class),
  Double(11, Double.class),
  String(12, String.class),
  DateTime(13, DateTime.class),
  Guid(14, UUID.class),
  ByteString(15, ByteString.class),
  XmlElement(16, XmlElement.class),
  NodeId(17, NodeId.class),
  ExpandedNodeId(18, org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.class),
  StatusCode(19, StatusCode.class),
  QualifiedName(20, QualifiedName.class),
  LocalizedText(21, org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText.class),
  ExtensionObject(22, ExtensionObject.class),
  DataValue(23, org.eclipse.milo.opcua.stack.core.types.builtin.DataValue.class),
  Variant(24, Variant.class),
  DiagnosticInfo(25, org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo.class);

  private final int typeId;
  private final Class<?> backingClass;

  OpcUaDataType(int typeId, Class<?> backingClass) {
    this.typeId = typeId;
    this.backingClass = backingClass;
  }

  public NodeId getNodeId() {
    return new NodeId(0, typeId);
  }

  public int getTypeId() {
    return typeId;
  }

  public Class<?> getBackingClass() {
    return backingClass;
  }

  private static final Map<Class<?>, Integer> TYPE_IDS_BY_BACKING_CLASS;
  private static final OpcUaDataType[] DATA_TYPES_BY_ID_ARRAY = new OpcUaDataType[26];
  private static final Class<?>[] BACKING_CLASSES_BY_ID_ARRAY = new Class<?>[26];
  private static final Map<Integer, Class<?>> PRIMITIVE_BUILTIN_TYPES_INVERSE;

  static {
    Map<Class<?>, Integer> typeIdsByBackingClass = new HashMap<>();

    for (OpcUaDataType dataType : values()) {
      typeIdsByBackingClass.put(dataType.backingClass, dataType.typeId);
      DATA_TYPES_BY_ID_ARRAY[dataType.typeId] = dataType;
      BACKING_CLASSES_BY_ID_ARRAY[dataType.typeId] = dataType.backingClass;
    }

    TYPE_IDS_BY_BACKING_CLASS = Map.copyOf(typeIdsByBackingClass);

    Map<Integer, Class<?>> primitiveBuiltinTypesInverse = new HashMap<>();
    primitiveBuiltinTypesInverse.put(1, boolean.class);
    primitiveBuiltinTypesInverse.put(2, byte.class);
    primitiveBuiltinTypesInverse.put(4, short.class);
    primitiveBuiltinTypesInverse.put(6, int.class);
    primitiveBuiltinTypesInverse.put(8, long.class);
    primitiveBuiltinTypesInverse.put(10, float.class);
    primitiveBuiltinTypesInverse.put(11, double.class);

    PRIMITIVE_BUILTIN_TYPES_INVERSE = Map.copyOf(primitiveBuiltinTypesInverse);
  }

  /**
   * @param backingClass the backing {@link Class} of the builtin type.
   * @return the id of the builtin type backed by {@code backingClass}, or {@code -1} if {@code
   *     backingClass} does not back a builtin type.
   */
  public static int getBuiltinTypeId(Class<?> backingClass) {
    Integer typeId = TYPE_IDS_BY_BACKING_CLASS.get(maybeTransformClass(backingClass));

    return typeId != null ? typeId : -1;
  }

  /**
   * @param typeId the id of the builtin type.
   * @return the {@link Class} backing the builtin type.
   */
  public static @Nullable Class<?> getBackingClass(int typeId) {
    return (typeId >= 1 && typeId <= 25) ? BACKING_CLASSES_BY_ID_ARRAY[typeId] : null;
  }

  public static @Nullable Class<?> getBackingClass(NodeId typeId) {
    if (typeId != null
        && typeId.getNamespaceIndex().intValue() == 0
        && typeId.getIdentifier() instanceof UInteger id) {
      long v = id.longValue();
      return (v >= 1 && v <= 25) ? BACKING_CLASSES_BY_ID_ARRAY[(int) v] : null;
    }
    return null;
  }

  public static @Nullable Class<?> getBackingClass(ExpandedNodeId typeId) {
    if (typeId.isOpcUaNamespace()
        && typeId.getType() == IdType.Numeric
        && typeId.getIdentifier() instanceof Number id) {
      long v = id.longValue();
      return (v >= 1 && v <= 25) ? BACKING_CLASSES_BY_ID_ARRAY[(int) v] : null;
    }

    return null;
  }

  public static @Nullable Class<?> getPrimitiveBackingClass(int typeId) {
    return PRIMITIVE_BUILTIN_TYPES_INVERSE.getOrDefault(typeId, getBackingClass(typeId));
  }

  public static @Nullable OpcUaDataType fromTypeId(int typeId) {
    return (typeId >= 1 && typeId <= 25) ? DATA_TYPES_BY_ID_ARRAY[typeId] : null;
  }

  @Nullable
  public static OpcUaDataType fromBackingClass(Class<?> backingClass) {
    return fromTypeId(getBuiltinTypeId(backingClass));
  }

  @Nullable
  public static OpcUaDataType fromNodeId(NodeId nodeId) {
    if (nodeId != null
        && nodeId.getNamespaceIndex().intValue() == 0
        && nodeId.getIdentifier() instanceof UInteger id) {
      long v = id.longValue();
      return (v >= 1 && v <= 25) ? DATA_TYPES_BY_ID_ARRAY[(int) v] : null;
    }
    return null;
  }

  @Nullable
  public static OpcUaDataType fromNodeId(ExpandedNodeId nodeId) {
    if (nodeId.isOpcUaNamespace() && nodeId.getIdentifier() instanceof UInteger id) {
      long v = id.longValue();
      return (v >= 1 && v <= 25) ? DATA_TYPES_BY_ID_ARRAY[(int) v] : null;
    } else {
      return null;
    }
  }

  public static boolean isBuiltin(int typeId) {
    return typeId >= 1 && typeId <= 25;
  }

  public static boolean isBuiltin(NodeId typeId) {
    return fromNodeId(typeId) != null;
  }

  public static boolean isBuiltin(ExpandedNodeId typeId) {
    return OpcUaDataType.fromNodeId(typeId) != null;
  }

  public static boolean isBuiltin(Class<?> clazz) {
    return TYPE_IDS_BY_BACKING_CLASS.containsKey(maybeTransformClass(clazz));
  }

  private static Class<?> maybeTransformClass(Class<?> clazz) {
    if (clazz.isPrimitive()) {
      if (clazz == boolean.class) {
        return Boolean.class;
      } else if (clazz == byte.class) {
        return Byte.class;
      } else if (clazz == short.class) {
        return Short.class;
      } else if (clazz == int.class) {
        return Integer.class;
      } else if (clazz == long.class) {
        return Long.class;
      } else if (clazz == float.class) {
        return Float.class;
      } else if (clazz == double.class) {
        return Double.class;
      }
    } else {
      if (org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject.class.isAssignableFrom(
          clazz)) {
        return ExtensionObject.class;
      }
    }

    return clazz;
  }
}
