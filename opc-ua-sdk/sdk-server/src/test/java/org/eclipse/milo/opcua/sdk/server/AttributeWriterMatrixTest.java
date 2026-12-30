/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.junit.jupiter.api.Test;

class AttributeWriterMatrixTest {

  // Validating a Matrix write's ValueRank and ArrayDimensions needs only Matrix.getDimensions(),
  // not a materialized nested array. Unflattening the Matrix during validation allocates a copy of
  // the nested array structure on every write, even when the write is rejected.
  @Test
  void writeMatrixValidatesRankAndDimensionsWithoutUnflattening() {
    UaVariableNode node = variableNode(2, new UInteger[] {uint(2), uint(2)});

    Matrix valid = new NonUnflatteningMatrix(new Integer[] {1, 2, 3, 4}, new int[] {2, 2});
    assertEquals(
        StatusCode.GOOD,
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(valid)),
            null));

    Matrix tooLarge = new NonUnflatteningMatrix(new Integer[] {1, 2, 3, 4, 5, 6}, new int[] {2, 3});
    assertEquals(
        new StatusCode(StatusCodes.Bad_TypeMismatch),
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(tooLarge)),
            null));

    UaVariableNode scalarNode = variableNode(ValueRanks.Scalar, null);
    assertEquals(
        new StatusCode(StatusCodes.Bad_TypeMismatch),
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            scalarNode,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(valid)),
            null));

    UaVariableNode scalarOrOneDimNode = variableNode(ValueRanks.ScalarOrOneDimension, null);
    assertEquals(
        new StatusCode(StatusCodes.Bad_TypeMismatch),
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            scalarOrOneDimNode,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(valid)),
            null));
  }

  private static UaVariableNode variableNode(int valueRank, UInteger[] arrayDimensions) {
    UaVariableNode node = mock(UaVariableNode.class);
    when(node.getNodeClass()).thenReturn(NodeClass.Variable);
    when(node.getAccessLevel()).thenReturn(AccessLevel.toValue(AccessLevel.READ_WRITE));
    when(node.getDataType()).thenReturn(NodeIds.Int32);
    when(node.getValueRank()).thenReturn(valueRank);
    when(node.getArrayDimensions()).thenReturn(arrayDimensions);
    return node;
  }

  private static final class NonUnflatteningMatrix extends Matrix {
    NonUnflatteningMatrix(Object flatArray, int[] dimensions) {
      super(flatArray, dimensions, OpcUaDataType.Int32);
    }

    @Override
    public Object nestedArrayValue() {
      throw new AssertionError("nestedArrayValue() should not be called during validation");
    }
  }
}
