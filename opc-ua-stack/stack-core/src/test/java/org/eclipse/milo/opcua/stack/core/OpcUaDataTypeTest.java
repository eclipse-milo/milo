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

import static org.junit.jupiter.api.Assertions.*;

import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class OpcUaDataTypeTest {

  @Test
  void fromBackingClass() {
    for (OpcUaDataType dataType : OpcUaDataType.values()) {
      Class<?> backingClass = dataType.getBackingClass();
      OpcUaDataType fromBackingClass = OpcUaDataType.fromBackingClass(backingClass);

      assertEquals(
          dataType,
          fromBackingClass,
          "%s should return %s".formatted(backingClass.getName(), dataType));
    }
  }

  @Test
  void fromTypeId() {
    for (OpcUaDataType dataType : OpcUaDataType.values()) {
      assertEquals(
          dataType,
          OpcUaDataType.fromTypeId(dataType.getTypeId()),
          "type id %d should return %s".formatted(dataType.getTypeId(), dataType));
    }
  }

  // The binary and JSON decoders pass the type id read from a Matrix on the wire straight in, and
  // build the Matrix with whatever comes back, so an id outside the builtin range must be null
  // rather than throw or resolve to a neighbouring type.
  @ParameterizedTest
  @ValueSource(ints = {0, 26, -1, Integer.MIN_VALUE, Integer.MAX_VALUE})
  void fromTypeIdReturnsNullForUnknownIds(int typeId) {
    assertNull(OpcUaDataType.fromTypeId(typeId));
  }

  @ParameterizedTest
  @MethodSource("extensionObjectSubtypeBackingClasses")
  void fromBackingClassExtensionObjects(Class<?> clazz) {
    assertEquals(
        OpcUaDataType.ExtensionObject,
        OpcUaDataType.fromBackingClass(clazz),
        "%s should return OpcUaDataType.ExtensionObject".formatted(clazz.getName()));
  }

  @Test
  void isBuiltinAndGetBuiltinTypeIdHandleStandardPrimitiveSubtypeAndNonBuiltin() {
    assertTrue(OpcUaDataType.isBuiltin(String.class));
    assertEquals(OpcUaDataType.String.getTypeId(), OpcUaDataType.getBuiltinTypeId(String.class));

    assertTrue(OpcUaDataType.isBuiltin(int.class));
    assertEquals(OpcUaDataType.Int32.getTypeId(), OpcUaDataType.getBuiltinTypeId(int.class));

    assertTrue(OpcUaDataType.isBuiltin(ExtensionObject.Binary.class));
    assertEquals(
        OpcUaDataType.ExtensionObject.getTypeId(),
        OpcUaDataType.getBuiltinTypeId(ExtensionObject.Binary.class));

    // Callers branch on a -1 sentinel (Variant.getDataTypeId, OpcUaBinaryEncoder.encodeVariant), so
    // an unknown class must return -1 rather than throwing on an unboxed null.
    assertFalse(OpcUaDataType.isBuiltin(Object.class));
    assertEquals(-1, OpcUaDataType.getBuiltinTypeId(Object.class));
    assertFalse(OpcUaDataType.isBuiltin(java.util.List.class));
    assertEquals(-1, OpcUaDataType.getBuiltinTypeId(java.util.List.class));
  }

  private static Stream<Class<?>> extensionObjectSubtypeBackingClasses() {
    return Stream.of(
        ExtensionObject.Binary.class, ExtensionObject.Xml.class, ExtensionObject.Json.class);
  }
}
