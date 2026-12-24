/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.types.structured;

import java.lang.reflect.Array;
import java.util.Arrays;
import java.util.function.IntFunction;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.types.UaEnumeratedType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.jspecify.annotations.Nullable;

/** Keeps the typed array or Matrix and a fallback only for elements without a known constant. */
record EnumValues<T>(T known, UaEnumeratedType[] unknown) {
  static UaEnumeratedType decode(
      Integer number, IntFunction<UaEnumeratedType> lookup, ExpandedNodeId typeId) {
    if (number == null) return null;
    UaEnumeratedType known = lookup.apply(number);
    return known != null ? known : new Unknown(typeId, number);
  }

  static <E extends UaEnumeratedType> EnumValues<E[]> decodeArray(
      Object elements, IntFunction<E> lookup, IntFunction<E[]> allocate, ExpandedNodeId typeId) {
    if (elements == null) return null;
    E[] known = allocate.apply(Array.getLength(elements));
    UaEnumeratedType[] unknown = null;
    for (int i = 0; i < known.length; i++) {
      Object element = Array.get(elements, i);
      Integer number = (Integer) (element instanceof Variant v ? v.getValue() : element);
      if (number != null) {
        known[i] = lookup.apply(number);
        if (known[i] == null) {
          if (unknown == null) unknown = new UaEnumeratedType[known.length];
          unknown[i] = new Unknown(typeId, number);
        }
      }
    }
    return new EnumValues<>(known, unknown);
  }

  static <E extends UaEnumeratedType> EnumValues<Matrix> decodeMatrix(
      Matrix matrix, IntFunction<E> lookup, IntFunction<E[]> allocate, ExpandedNodeId typeId) {
    if (matrix == null || matrix.isNull()) return null;
    var array = decodeArray(matrix.getElements(), lookup, allocate, typeId);
    var known = new Matrix(array.known(), matrix.getDimensions(), OpcUaDataType.Int32);
    return new EnumValues<>(known, array.unknown());
  }

  static <T> EnumValues<T> of(T known) {
    return known == null ? null : new EnumValues<>(known, null);
  }

  static UaEnumeratedType[] merge(Object[] known, EnumValues<?> decoded) {
    if (known == null) return null;
    var unknown = decoded == null ? null : decoded.unknown;
    boolean hasFallback = unknown != null && unknown.length == known.length;
    if (!hasFallback && known instanceof UaEnumeratedType[] typed) return typed;
    var merged = Arrays.copyOf(known, known.length, UaEnumeratedType[].class);
    if (hasFallback) {
      for (int i = 0; i < merged.length; i++) {
        if (merged[i] == null) merged[i] = unknown[i];
      }
    }
    return merged;
  }

  static Matrix merge(Matrix known, EnumValues<Matrix> decoded) {
    if (known == null || known.isNull() || decoded == null || decoded.unknown == null) return known;
    var elements = merge((Object[]) known.getElements(), decoded);
    return new Matrix(elements, known.getDimensions(), OpcUaDataType.Int32);
  }

  static Integer number(UaEnumeratedType value) {
    return value == null ? null : value.getValue();
  }

  static Integer[] numbers(Object[] values) {
    if (values == null) return null;
    Integer[] numbers = new Integer[values.length];
    for (int i = 0; i < values.length; i++) {
      Object value = values[i];
      numbers[i] = value instanceof UaEnumeratedType e ? number(e) : (Integer) value;
    }
    return numbers;
  }

  static Matrix numbers(Matrix matrix) {
    if (matrix == null || matrix.isNull()) return matrix;
    var elements = numbers((Object[]) matrix.getElements());
    return new Matrix(elements, matrix.getDimensions().clone(), OpcUaDataType.Int32);
  }

  private record Unknown(ExpandedNodeId getTypeId, int getValue) implements UaEnumeratedType {
    @Override
    public @Nullable String getName() {
      return null;
    }

    @Override
    public String toString() {
      return Integer.toString(getValue);
    }
  }
}
