/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.api.util;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.server.AccessContext;
import org.eclipse.milo.opcua.sdk.server.AttributeWriter;
import org.eclipse.milo.opcua.sdk.server.model.objects.DataTypeEncodingTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.AttributeObserver;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaServerNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableTypeNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelExType;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

public class AttributeWriterTest extends AbstractClientServerTest {

  private static final int UNDEFINED_VALUE_RANK = -4;
  private static final NodeId OPTION_SET_TYPE_ID = new NodeId(2, "PicosecondsOptionSetType");
  private static final NodeId OPTION_SET_ENCODING_ID =
      new NodeId(2, "PicosecondsOptionSetType.BinaryEncoding");
  private static final DateTime SOURCE_TIME = new DateTime(133_000_000_000_000_000L);
  private static final DateTime SERVER_TIME = new DateTime(133_000_000_010_000_000L);
  private static final UShort SOURCE_PICOS = ushort(123);
  private static final UShort SERVER_PICOS = ushort(456);

  @Test
  void writeNullAllowed() throws Exception {
    StatusCode statusCode =
        client
            .writeValues(
                List.of(new NodeId(2, "AllowNulls")),
                List.of(DataValue.valueOnly(Variant.NULL_VALUE)))
            .get(0);

    assertEquals(StatusCode.GOOD, statusCode);
  }

  @Test
  void writeNullDisallowed() throws Exception {
    StatusCode statusCode =
        client
            .writeValues(
                List.of(new NodeId(2, "DisallowNulls")),
                List.of(DataValue.valueOnly(Variant.NULL_VALUE)))
            .get(0);

    assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
  }

  @Test
  void writeNullNotConfigured() throws Exception {
    // Default behavior when AllowNulls property is not configured is to reject null values.
    StatusCode statusCode =
        client
            .writeValues(
                List.of(new NodeId(2, "AllowNullsNotConfigured")),
                List.of(DataValue.valueOnly(Variant.NULL_VALUE)))
            .get(0);

    assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
  }

  @Test
  void writeByteStringToUByteArray() throws Exception {
    StatusCode statusCode =
        client
            .writeValues(
                List.of(new NodeId(2, "UByteArray")),
                List.of(DataValue.valueOnly(new Variant(ByteString.of(new byte[] {1, 2, 3})))))
            .get(0);

    assertEquals(StatusCode.GOOD, statusCode);
  }

  @Test
  void writeUnsignedIntegerSubtypesToAbstractUInteger() throws Exception {
    for (Object unsignedValue : List.of(ubyte(1), ushort(2), uint(3), ulong(4))) {
      StatusCode statusCode =
          client
              .writeValues(
                  List.of(new NodeId(2, "AbstractUInteger")),
                  List.of(DataValue.valueOnly(new Variant(unsignedValue))))
              .get(0);

      assertEquals(StatusCode.GOOD, statusCode);
    }
  }

  @Test
  void rejectSignedIntegerSubtypesForAbstractUInteger() throws Exception {
    for (Object signedValue : List.of((byte) 1, (short) 2, 3, 4L)) {
      StatusCode statusCode =
          client
              .writeValues(
                  List.of(new NodeId(2, "AbstractUInteger")),
                  List.of(DataValue.valueOnly(new Variant(signedValue))))
              .get(0);

      assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
    }
  }

  @Test
  void writeSignedIntegerSubtypesToAbstractInteger() throws Exception {
    for (Object signedValue : List.of((byte) 1, (short) 2, 3, 4L)) {
      StatusCode statusCode =
          client
              .writeValues(
                  List.of(new NodeId(2, "AbstractInteger")),
                  List.of(DataValue.valueOnly(new Variant(signedValue))))
              .get(0);

      assertEquals(StatusCode.GOOD, statusCode);
    }
  }

  @Test
  void rejectUnsignedIntegerSubtypesForAbstractInteger() throws Exception {
    for (Object unsignedValue : List.of(ubyte(1), ushort(2), uint(3), ulong(4))) {
      StatusCode statusCode =
          client
              .writeValues(
                  List.of(new NodeId(2, "AbstractInteger")),
                  List.of(DataValue.valueOnly(new Variant(unsignedValue))))
              .get(0);

      assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
    }
  }

  @Test
  void writeNumericSubtypesToAbstractNumber() {
    UaServerNode node = getManagedNode("AbstractNumber");

    for (Object number :
        List.of(1.0f, 2.0d, (byte) 3, (short) 4, 5, 6L, ubyte(7), ushort(8), uint(9), ulong(10))) {
      StatusCode statusCode =
          AttributeWriter.writeAttribute(
              AccessContext.INTERNAL,
              node,
              AttributeId.Value,
              DataValue.valueOnly(new Variant(number)),
              null);

      assertEquals(StatusCode.GOOD, statusCode);
    }
  }

  @Test
  void rejectNonBuiltinNumberSubtypesForAbstractNumber() {
    UaServerNode node = getManagedNode("AbstractNumber");

    for (Number number : List.of(BigInteger.ONE, BigDecimal.ONE, new AtomicInteger(1))) {
      StatusCode statusCode =
          AttributeWriter.writeAttribute(
              AccessContext.INTERNAL,
              node,
              AttributeId.Value,
              DataValue.valueOnly(new Variant(number)),
              null);

      assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
    }
  }

  @Test
  void writeBuiltinValueToBaseDataType() {
    UaServerNode node = getManagedNode("BaseDataType");

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant("anything")),
            null);

    assertEquals(StatusCode.GOOD, statusCode);
  }

  @Test
  void writeAnythingToBaseDataType() {
    UaServerNode node = getManagedNode("VariantDataType");

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(BigDecimal.ONE)),
            null);

    assertEquals(StatusCode.GOOD, statusCode);
  }

  @Test
  void writeIntegerToEnumerationSubtype() throws Exception {
    StatusCode statusCode =
        client
            .writeValues(
                List.of(new NodeId(2, "ApplicationTypeEnum")),
                List.of(DataValue.valueOnly(new Variant(1))))
            .get(0);

    assertEquals(StatusCode.GOOD, statusCode);
  }

  @Test
  void rejectNonIntegerForEnumerationSubtype() throws Exception {
    StatusCode statusCode =
        client
            .writeValues(
                List.of(new NodeId(2, "ApplicationTypeEnum")),
                List.of(DataValue.valueOnly(new Variant("not an enum"))))
            .get(0);

    assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
  }

  @Test
  void writeCustomDataTypeAddedAfterDataTypeTreeIsBuilt() {
    server.getDataTypeTree();

    NodeId dataTypeId = new NodeId(2, "LateUInt32Subtype");

    testNamespace.configure((context, nodeManager) -> {
      var dataTypeNode =
          new UaDataTypeNode(
              context,
              dataTypeId,
              new QualifiedName(2, "LateUInt32Subtype"),
              LocalizedText.english("LateUInt32Subtype"),
              LocalizedText.NULL_VALUE,
              uint(0),
              uint(0),
              false);

      dataTypeNode.addReference(
          new Reference(
              dataTypeId,
              NodeIds.HasSubtype,
              NodeIds.UInt32.expanded(),
              Reference.Direction.INVERSE));

      nodeManager.addNode(dataTypeNode);

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "LateUInt32SubtypeValue"));
            b.setBrowseName(new QualifiedName(2, "LateUInt32SubtypeValue"));
            b.setDisplayName(LocalizedText.english("LateUInt32SubtypeValue"));
            b.setDataType(dataTypeId);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });
    });

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            getManagedNode("LateUInt32SubtypeValue"),
            AttributeId.Value,
            DataValue.valueOnly(new Variant(uint(42))),
            null);

    assertEquals(StatusCode.GOOD, statusCode);
  }

  // Variant accepts primitive arrays such as double[] (Variant.ofDoubleArray), and server code can
  // write them through AttributeWriter. They hold the same builtin type as the boxed form, so they
  // must pass the DataType check rather than fail it as Bad_TypeMismatch.
  @Test
  void writePrimitiveArrayToVariableOfMatchingDataType() {
    UaVariableNode node =
        (UaVariableNode) getManagedNode(doubleVariableName(ValueRanks.OneOrMoreDimensions));
    Variant value = Variant.ofDoubleArray(new double[] {1.0, 2.0});

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL, node, AttributeId.Value, DataValue.valueOnly(value), null);

    assertEquals(StatusCode.GOOD, statusCode);
    assertInstanceOf(double[].class, node.getValue().value().value(), "stored representation");
  }

  // The primitive elements of a Matrix take the same DataType check as a one-dimensional array.
  @Test
  void writePrimitiveMatrixToVariableOfMatchingDataType() {
    UaServerNode node = getManagedNode("Int32Matrix");
    var matrix = new Matrix(new int[][] {{1, 2}, {3, 4}});

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(matrix)),
            null);

    assertEquals(StatusCode.GOOD, statusCode);

    DataValue stored = (DataValue) node.getAttribute(AccessContext.INTERNAL, AttributeId.Value);
    assertEquals(new Variant(matrix), stored.value());
  }

  // Server code can store a primitive array with setValue. A client's IndexRange Write is decoded
  // as a boxed array and merged into a copy of the stored array, which keeps the primitive form,
  // so the merged value must pass the same DataType check.
  @Test
  void indexRangeWriteIntoStoredPrimitiveArrayUpdatesTheElement() throws Exception {
    UaVariableNode node =
        (UaVariableNode) getManagedNode(doubleVariableName(ValueRanks.OneOrMoreDimensions));
    node.setValue(new DataValue(Variant.ofDoubleArray(new double[] {1.0, 2.0, 3.0})));

    StatusCode statusCode =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        node.getNodeId(),
                        AttributeId.Value.uid(),
                        "1",
                        DataValue.valueOnly(new Variant(new Double[] {9.0})))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];

    assertEquals(StatusCode.GOOD, statusCode);
    double[] stored = assertInstanceOf(double[].class, node.getValue().value().value());
    assertArrayEquals(new double[] {1.0, 9.0, 3.0}, stored);
  }

  // Control for the cases above: a primitive array of another builtin type is still rejected.
  @Test
  void rejectPrimitiveArrayOfAnotherDataType() {
    UaServerNode node = getManagedNode(doubleVariableName(ValueRanks.OneOrMoreDimensions));
    Variant value = Variant.ofInt32Array(new int[] {1, 2});

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL, node, AttributeId.Value, DataValue.valueOnly(value), null);

    assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
  }

  // Part 6 5.2.2.16: an empty Matrix is written as an empty array with no ArrayDimensions, so a
  // conforming client's empty value for a rank-2 Variable arrives with no rank of its own. Storing
  // it as a Matrix keeps the node's value consistent with its declared ValueRank.
  @Test
  void writeEmptyArrayToMatrixVariableStoresMatrixOfDeclaredRank() {
    UaServerNode node = getManagedNode("Int32Matrix");

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(new Integer[0])),
            null);

    assertEquals(StatusCode.GOOD, statusCode);

    DataValue stored = (DataValue) node.getAttribute(AccessContext.INTERNAL, AttributeId.Value);
    Matrix matrix = assertInstanceOf(Matrix.class, stored.value().value());

    assertArrayEquals(new int[] {0, 0}, matrix.getDimensions());
    assertEquals(0, ((Integer[]) matrix.getElements()).length);
  }

  // Control for the case above: only an empty value carries no rank, so a populated
  // one-dimensional array must still be rejected for ValueRank 2.
  @Test
  void rejectNonEmptyOneDimensionalArrayForMatrixVariable() {
    UaServerNode node = getManagedNode("Int32Matrix");

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(new Integer[] {1, 2})),
            null);

    assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
  }

  // Part 6 §5.1.9: an Attribute that accepts a null value also accepts an empty Variant and vice
  // versa. A null Matrix written by server code is checked against AllowNulls like an empty Variant
  // instead of being unwrapped as an array.
  @Test
  void rejectNullMatrixWhereNullsAreNotAllowed() {
    UaServerNode node = getManagedNode("Int32Matrix");

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(Matrix.ofNull())),
            null);

    assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
  }

  // Storing an accepted null Matrix as an empty Variant gives later reads and IndexRange writes a
  // plain null, the same value a Binary client's null Matrix arrives as.
  @Test
  void writeNullMatrixWhereNullsAreAllowedStoresNullValue() {
    UaVariableNode node = (UaVariableNode) getManagedNode("NullableInt32Matrix");

    StatusCode statusCode =
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.Value,
            DataValue.valueOnly(new Variant(Matrix.ofNull())),
            null);

    assertEquals(StatusCode.GOOD, statusCode);
    assertEquals(Variant.NULL_VALUE, node.getValue().value());
  }

  // Part 4 §7.38.2: Bad_IndexRangeNoData is the result when no data exists within the range, and a
  // null Matrix stored by server code holds no data.
  @Test
  void indexRangeWriteToStoredNullMatrixReturnsIndexRangeNoData() throws Exception {
    UaVariableNode node = (UaVariableNode) getManagedNode("NullableInt32Matrix");
    node.setValue(new DataValue(new Variant(Matrix.ofNull())));

    StatusCode statusCode =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        node.getNodeId(),
                        AttributeId.Value.uid(),
                        "0:1,0:1",
                        DataValue.valueOnly(
                            new Variant(new Matrix(new Integer[][] {{1, 2}, {3, 4}}))))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];

    assertEquals(new StatusCode(StatusCodes.Bad_IndexRangeNoData), statusCode);
  }

  // Part 4 §7.38.2: Bad_IndexRangeNoData is the result when no data exists within the range, and a
  // null Matrix stored by server code holds no data.
  @Test
  void indexRangeReadOfStoredNullMatrixReturnsIndexRangeNoData() throws Exception {
    UaVariableNode node = (UaVariableNode) getManagedNode("NullableInt32Matrix");
    node.setValue(new DataValue(new Variant(Matrix.ofNull())));

    DataValue value =
        client
            .readAsync(
                0.0,
                TimestampsToReturn.Neither,
                List.of(
                    new ReadValueId(
                        node.getNodeId(),
                        AttributeId.Value.uid(),
                        "0:1,0:1",
                        QualifiedName.NULL_VALUE)))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];

    assertEquals(new StatusCode(StatusCodes.Bad_IndexRangeNoData), value.statusCode());
  }

  /**
   * Part 3 §5.6.2: ValueRank declares whether a Variable's value is a scalar or an array, and how
   * many dimensions an array has. A written value of another shape must be rejected and leave the
   * stored value unchanged, or server code that relies on the declared shape fails later.
   */
  @ParameterizedTest(name = "ValueRank {0} rejects {1}")
  @MethodSource("mismatchedShapes")
  void rejectValueWhoseShapeDoesNotMatchValueRank(int valueRank, String shape, Variant value)
      throws Exception {

    NodeId nodeId = new NodeId(2, doubleVariableName(valueRank));
    Variant before = getStoredValue(valueRank);

    StatusCode statusCode =
        client.writeValues(List.of(nodeId), List.of(DataValue.valueOnly(value))).get(0);

    assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
    assertEquals(before, getStoredValue(valueRank), "stored value changed");
  }

  static Stream<Arguments> mismatchedShapes() {
    return Stream.of(
        Arguments.of(ValueRanks.Scalar, "array", new Variant(new Double[] {1.0, 2.0})),
        Arguments.of(ValueRanks.Scalar, "empty array", new Variant(new Double[0])),
        Arguments.of(ValueRanks.Scalar, "matrix", new Variant(doubleMatrix())),
        Arguments.of(ValueRanks.OneOrMoreDimensions, "scalar", new Variant(1.0)),
        Arguments.of(ValueRanks.ScalarOrOneDimension, "matrix", new Variant(doubleMatrix())),
        // Part 3 defines no ValueRank below -3, so no value matches one.
        Arguments.of(UNDEFINED_VALUE_RANK, "scalar", new Variant(1.0)),
        Arguments.of(UNDEFINED_VALUE_RANK, "empty array", new Variant(new Double[0])));
  }

  // Control for the case above: every shape a ValueRank allows is still accepted and stored.
  @ParameterizedTest(name = "ValueRank {0} accepts {1}")
  @MethodSource("matchingShapes")
  void writeValueWhoseShapeMatchesValueRank(int valueRank, String shape, Variant value)
      throws Exception {

    NodeId nodeId = new NodeId(2, doubleVariableName(valueRank));

    StatusCode statusCode =
        client.writeValues(List.of(nodeId), List.of(DataValue.valueOnly(value))).get(0);

    assertEquals(StatusCode.GOOD, statusCode);
    assertEquals(value, getStoredValue(valueRank));
  }

  static Stream<Arguments> matchingShapes() {
    return Stream.of(
        Arguments.of(ValueRanks.Scalar, "scalar", new Variant(1.0)),
        Arguments.of(ValueRanks.OneOrMoreDimensions, "array", new Variant(new Double[] {1.0, 2.0})),
        Arguments.of(ValueRanks.OneOrMoreDimensions, "matrix", new Variant(doubleMatrix())),
        Arguments.of(ValueRanks.ScalarOrOneDimension, "scalar", new Variant(1.0)),
        Arguments.of(
            ValueRanks.ScalarOrOneDimension, "array", new Variant(new Double[] {1.0, 2.0})),
        Arguments.of(ValueRanks.Any, "scalar", new Variant(1.0)),
        Arguments.of(ValueRanks.Any, "array", new Variant(new Double[] {1.0, 2.0})),
        Arguments.of(ValueRanks.Any, "matrix", new Variant(doubleMatrix())));
  }

  private static Matrix doubleMatrix() {
    return new Matrix(new Double[][] {{1.0, 2.0}, {3.0, 4.0}});
  }

  private static String doubleVariableName(int valueRank) {
    return "DoubleValueRank" + valueRank;
  }

  private Variant getStoredValue(int valueRank) {
    UaVariableNode node = (UaVariableNode) getManagedNode(doubleVariableName(valueRank));

    return node.getValue().value();
  }

  @Test
  void writeValue_VariableNode_SuccessAndFailure() throws Exception {
    StatusCode ok =
        client
            .writeValues(
                List.of(new NodeId(2, "ReadWriteVariable")),
                List.of(DataValue.valueOnly(new Variant(42))))
            .get(0);
    assertEquals(StatusCode.GOOD, ok);

    StatusCode fail =
        client
            .writeValues(
                List.of(new NodeId(2, "ReadOnlyVariable")),
                List.of(DataValue.valueOnly(new Variant(7))))
            .get(0);
    assertEquals(new StatusCode(StatusCodes.Bad_NotWritable), fail);
  }

  @Test
  void writeValue_VariableTypeNode_SuccessAndFailure() throws Exception {
    StatusCode ok =
        client
            .writeValues(
                List.of(new NodeId(2, "ReadWriteVariableType")),
                List.of(DataValue.valueOnly(new Variant(123))))
            .get(0);
    assertEquals(StatusCode.GOOD, ok);

    StatusCode fail =
        client
            .writeValues(
                List.of(new NodeId(2, "ReadOnlyVariableType")),
                List.of(DataValue.valueOnly(new Variant(456))))
            .get(0);
    assertEquals(new StatusCode(StatusCodes.Bad_NotWritable), fail);
  }

  @Test
  void writeNonValueAttributeUnwrapsDataValue() throws Exception {
    LocalizedText displayName = LocalizedText.english("UpdatedDisplayName");

    StatusCode statusCode =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        new NodeId(2, "WritableDisplayName"),
                        AttributeId.DisplayName.uid(),
                        null,
                        DataValue.valueOnly(new Variant(displayName)))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];

    assertEquals(StatusCode.GOOD, statusCode);
    assertEquals(
        displayName,
        getManagedNode("WritableDisplayName")
            .getAttribute(AccessContext.INTERNAL, AttributeId.DisplayName));
  }

  @Test
  void rejectNonValueAttributeTypeMismatch() throws Exception {
    StatusCode statusCode =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        new NodeId(2, "WritableDisplayName"),
                        AttributeId.DisplayName.uid(),
                        null,
                        DataValue.valueOnly(new Variant("not a LocalizedText")))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];

    assertEquals(new StatusCode(StatusCodes.Bad_TypeMismatch), statusCode);
  }

  @Test
  void writeNonValueArrayAttributeUnwrapsDataValue() throws Exception {
    UInteger[] arrayDimensions = new UInteger[] {uint(3)};

    StatusCode statusCode =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        new NodeId(2, "WritableArrayDimensions"),
                        AttributeId.ArrayDimensions.uid(),
                        null,
                        DataValue.valueOnly(new Variant(arrayDimensions)))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];

    assertEquals(StatusCode.GOOD, statusCode);
    assertArrayEquals(
        arrayDimensions,
        (UInteger[])
            getManagedNode("WritableArrayDimensions")
                .getAttribute(AccessContext.INTERNAL, AttributeId.ArrayDimensions));
  }

  @Test
  void writeNonValueOptionSetAttributeConvertsBackingType() throws Exception {
    UInteger accessLevelEx = uint(3);

    StatusCode statusCode =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        new NodeId(2, "WritableAccessLevelEx"),
                        AttributeId.AccessLevelEx.uid(),
                        null,
                        DataValue.valueOnly(new Variant(accessLevelEx)))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];

    assertEquals(StatusCode.GOOD, statusCode);

    AccessLevelExType value =
        (AccessLevelExType)
            getManagedNode("WritableAccessLevelEx")
                .getAttribute(AccessContext.INTERNAL, AttributeId.AccessLevelEx);

    assertEquals(accessLevelEx, value.getValue());
  }

  @BeforeAll
  void configure() {
    testNamespace.configure((context, nodeManager) -> {
      UaVariableNode allowNulls =
          UaVariableNode.build(
              context,
              b -> {
                b.setNodeId(new NodeId(2, "AllowNulls"));
                b.setBrowseName(new QualifiedName(2, "AllowNulls"));
                b.setDisplayName(LocalizedText.english("AllowNulls"));
                b.setDataType(NodeIds.String);
                b.setAccessLevel(AccessLevel.READ_WRITE);
                b.setUserAccessLevel(AccessLevel.READ_WRITE);
                return b.buildAndAdd();
              });

      allowNulls.setAllowNulls(true);

      UaVariableNode disallowNulls =
          UaVariableNode.build(
              context,
              b -> {
                b.setNodeId(new NodeId(2, "DisallowNulls"));
                b.setBrowseName(new QualifiedName(2, "DisallowNulls"));
                b.setDisplayName(LocalizedText.english("DisallowNulls"));
                b.setDataType(NodeIds.String);
                b.setAccessLevel(AccessLevel.READ_WRITE);
                b.setUserAccessLevel(AccessLevel.READ_WRITE);
                return b.buildAndAdd();
              });

      disallowNulls.setAllowNulls(false);

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "AllowNullsNotConfigured"));
            b.setBrowseName(new QualifiedName(2, "AllowNullsNotConfigured"));
            b.setDisplayName(LocalizedText.english("AllowNullsNotConfigured"));
            b.setDataType(NodeIds.String);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "UByteArray"));
            b.setBrowseName(new QualifiedName(2, "UByteArray"));
            b.setDisplayName(LocalizedText.english("UByteArray"));
            b.setDataType(NodeIds.Byte);
            b.setValueRank(ValueRanks.OneDimension);
            b.setArrayDimensions(new UInteger[] {UInteger.valueOf(0)});
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "Int32Matrix"));
            b.setBrowseName(new QualifiedName(2, "Int32Matrix"));
            b.setDisplayName(LocalizedText.english("Int32Matrix"));
            b.setDataType(NodeIds.Int32);
            b.setValueRank(2);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode nullableInt32Matrix =
          UaVariableNode.build(
              context,
              b -> {
                b.setNodeId(new NodeId(2, "NullableInt32Matrix"));
                b.setBrowseName(new QualifiedName(2, "NullableInt32Matrix"));
                b.setDisplayName(LocalizedText.english("NullableInt32Matrix"));
                b.setDataType(NodeIds.Int32);
                b.setValueRank(2);
                b.setAccessLevel(AccessLevel.READ_WRITE);
                b.setUserAccessLevel(AccessLevel.READ_WRITE);
                return b.buildAndAdd();
              });

      nullableInt32Matrix.setAllowNulls(true);

      for (int valueRank :
          List.of(
              ValueRanks.ScalarOrOneDimension,
              ValueRanks.Any,
              ValueRanks.Scalar,
              ValueRanks.OneOrMoreDimensions,
              UNDEFINED_VALUE_RANK)) {

        UaVariableNode.build(
            context,
            b -> {
              b.setNodeId(new NodeId(2, doubleVariableName(valueRank)));
              b.setBrowseName(new QualifiedName(2, doubleVariableName(valueRank)));
              b.setDisplayName(LocalizedText.english(doubleVariableName(valueRank)));
              b.setDataType(NodeIds.Double);
              b.setValueRank(valueRank);
              b.setAccessLevel(AccessLevel.READ_WRITE);
              b.setUserAccessLevel(AccessLevel.READ_WRITE);
              return b.buildAndAdd();
            });
      }

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "ReadWriteVariable"));
            b.setBrowseName(new QualifiedName(2, "ReadWriteVariable"));
            b.setDisplayName(LocalizedText.english("ReadWriteVariable"));
            b.setDataType(NodeIds.Int32);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "WritableDisplayName"));
            b.setBrowseName(new QualifiedName(2, "WritableDisplayName"));
            b.setDisplayName(LocalizedText.english("WritableDisplayName"));
            b.setDataType(NodeIds.Int32);
            b.setWriteMask(UInteger.valueOf(WriteMask.DisplayName.getValue()));
            b.setUserWriteMask(UInteger.valueOf(WriteMask.DisplayName.getValue()));
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "WritableArrayDimensions"));
            b.setBrowseName(new QualifiedName(2, "WritableArrayDimensions"));
            b.setDisplayName(LocalizedText.english("WritableArrayDimensions"));
            b.setDataType(NodeIds.Int32);
            b.setValueRank(ValueRanks.OneDimension);
            b.setArrayDimensions(new UInteger[] {UInteger.valueOf(0)});
            b.setWriteMask(UInteger.valueOf(WriteMask.ArrayDimensions.getValue()));
            b.setUserWriteMask(UInteger.valueOf(WriteMask.ArrayDimensions.getValue()));
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "WritableAccessLevelEx"));
            b.setBrowseName(new QualifiedName(2, "WritableAccessLevelEx"));
            b.setDisplayName(LocalizedText.english("WritableAccessLevelEx"));
            b.setDataType(NodeIds.Int32);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            b.setAccessLevelEx(new AccessLevelExType(uint(0)));
            b.setWriteMask(UInteger.valueOf(WriteMask.AccessLevelEx.getValue()));
            b.setUserWriteMask(UInteger.valueOf(WriteMask.AccessLevelEx.getValue()));
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "AbstractNumber"));
            b.setBrowseName(new QualifiedName(2, "AbstractNumber"));
            b.setDisplayName(LocalizedText.english("AbstractNumber"));
            b.setDataType(NodeIds.Number);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "AbstractUInteger"));
            b.setBrowseName(new QualifiedName(2, "AbstractUInteger"));
            b.setDisplayName(LocalizedText.english("AbstractUInteger"));
            b.setDataType(NodeIds.UInteger);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "AbstractInteger"));
            b.setBrowseName(new QualifiedName(2, "AbstractInteger"));
            b.setDisplayName(LocalizedText.english("AbstractInteger"));
            b.setDataType(NodeIds.Integer);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "ReadOnlyVariable"));
            b.setBrowseName(new QualifiedName(2, "ReadOnlyVariable"));
            b.setDisplayName(LocalizedText.english("ReadOnlyVariable"));
            b.setDataType(NodeIds.Int32);
            b.setAccessLevel(AccessLevel.READ_ONLY);
            // allow the service call to reach AttributeWriter
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "ApplicationTypeEnum"));
            b.setBrowseName(new QualifiedName(2, "ApplicationTypeEnum"));
            b.setDisplayName(LocalizedText.english("ApplicationTypeEnum"));
            b.setDataType(NodeIds.ApplicationType);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "BaseDataType"));
            b.setBrowseName(new QualifiedName(2, "BaseDataType"));
            b.setDisplayName(LocalizedText.english("BaseDataType"));
            b.setDataType(NodeIds.BaseDataType);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "VariantDataType"));
            b.setBrowseName(new QualifiedName(2, "VariantDataType"));
            b.setDisplayName(LocalizedText.english("VariantDataType"));
            b.setDataType(OpcUaDataType.Variant.getNodeId());
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });

      UaVariableTypeNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "ReadWriteVariableType"));
            b.setBrowseName(new QualifiedName(2, "ReadWriteVariableType"));
            b.setDisplayName(LocalizedText.english("ReadWriteVariableType"));
            b.setDataType(NodeIds.Int32);
            b.setWriteMask(UInteger.valueOf(WriteMask.ValueForVariableType.getValue()));
            b.setUserWriteMask(UInteger.valueOf(WriteMask.ValueForVariableType.getValue()));
            return b.buildAndAdd();
          });

      UaVariableTypeNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "ReadOnlyVariableType"));
            b.setBrowseName(new QualifiedName(2, "ReadOnlyVariableType"));
            b.setDisplayName(LocalizedText.english("ReadOnlyVariableType"));
            b.setDataType(NodeIds.Int32);
            b.setWriteMask(UInteger.valueOf(0));
            b.setUserWriteMask(UInteger.valueOf(0));
            return b.buildAndAdd();
          });

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "WritableRolePermissions"));
            b.setBrowseName(new QualifiedName(2, "WritableRolePermissions"));
            b.setDisplayName(LocalizedText.english("WritableRolePermissions"));
            b.setDataType(NodeIds.Int32);
            b.setWriteMask(UInteger.valueOf(WriteMask.RolePermissions.getValue()));
            b.setUserWriteMask(UInteger.valueOf(WriteMask.RolePermissions.getValue()));
            return b.buildAndAdd();
          });

      var optionSetDefinition =
          new EnumDefinition(
              new EnumField[] {
                new EnumField(0L, LocalizedText.english("Bit0"), LocalizedText.NULL_VALUE, "Bit0"),
                new EnumField(1L, LocalizedText.english("Bit1"), LocalizedText.NULL_VALUE, "Bit1"),
                new EnumField(2L, LocalizedText.english("Bit2"), LocalizedText.NULL_VALUE, "Bit2")
              });

      var optionSetTypeNode =
          new UaDataTypeNode(
              context,
              OPTION_SET_TYPE_ID,
              new QualifiedName(2, "PicosecondsOptionSetType"),
              LocalizedText.english("PicosecondsOptionSetType"),
              LocalizedText.NULL_VALUE,
              uint(0),
              uint(0),
              null,
              null,
              null,
              false,
              optionSetDefinition);
      optionSetTypeNode.addReference(
          new Reference(
              OPTION_SET_TYPE_ID,
              NodeIds.HasSubtype,
              NodeIds.OptionSet.expanded(),
              Reference.Direction.INVERSE));
      nodeManager.addNode(optionSetTypeNode);

      var optionSetEncodingNode =
          new DataTypeEncodingTypeNode(
              context,
              OPTION_SET_ENCODING_ID,
              DataTypeEncoding.BINARY_ENCODING_NAME,
              LocalizedText.english(DataTypeEncoding.BINARY_ENCODING_NAME.name()),
              LocalizedText.NULL_VALUE,
              uint(0),
              uint(0),
              null,
              null,
              null);
      optionSetEncodingNode.addReference(
          new Reference(
              OPTION_SET_ENCODING_ID,
              NodeIds.HasTypeDefinition,
              NodeIds.DataTypeEncodingType.expanded(),
              Reference.Direction.FORWARD));
      optionSetEncodingNode.addReference(
          new Reference(
              OPTION_SET_ENCODING_ID,
              NodeIds.HasEncoding,
              OPTION_SET_TYPE_ID.expanded(),
              Reference.Direction.INVERSE));
      nodeManager.addNode(optionSetEncodingNode);

      UaVariableNode.build(
          context,
          b -> {
            b.setNodeId(new NodeId(2, "WritableOptionSet"));
            b.setBrowseName(new QualifiedName(2, "WritableOptionSet"));
            b.setDisplayName(LocalizedText.english("WritableOptionSet"));
            b.setDataType(OPTION_SET_TYPE_ID);
            b.setAccessLevel(AccessLevel.READ_WRITE);
            b.setUserAccessLevel(AccessLevel.READ_WRITE);
            return b.buildAndAdd();
          });
    });
  }

  // OPC 10000-3 §5.2.9: writing an empty RolePermissions array removes the Node's override (stored
  // as null), while writing null ExtensionObject elements is rejected with Bad_TypeMismatch.
  @Test
  void writeEmptyRolePermissionsClearsOverride() throws Exception {
    NodeId nodeId = new NodeId(2, "WritableRolePermissions");
    UaServerNode node = getManagedNode("WritableRolePermissions");
    var override =
        new RolePermissionType[] {
          new RolePermissionType(
              NodeIds.WellKnownRole_Anonymous,
              PermissionType.of(
                  PermissionType.Field.Browse,
                  PermissionType.Field.Read,
                  PermissionType.Field.ReadRolePermissions,
                  PermissionType.Field.WriteRolePermissions))
        };

    // Set an explicit override through the Write service.
    StatusCode setStatus =
        client.write(
                List.of(
                    new WriteValue(
                        nodeId,
                        AttributeId.RolePermissions.uid(),
                        null,
                        DataValue.valueOnly(new Variant(override)))))
            .getResults()[0];
    assertEquals(StatusCode.GOOD, setStatus);
    assertArrayEquals(override, node.getRolePermissions());

    // Clear the override by writing an empty RolePermissionType[0] through the Write service.
    StatusCode clearStatus =
        client.write(
                List.of(
                    new WriteValue(
                        nodeId,
                        AttributeId.RolePermissions.uid(),
                        null,
                        DataValue.valueOnly(new Variant(new RolePermissionType[0])))))
            .getResults()[0];
    assertEquals(StatusCode.GOOD, clearStatus);
    assertNull(node.getRolePermissions());

    // OPC 10000-3 §5.2.9: reading RolePermissions on a writable node with no override returns
    // Good with an empty array rather than Bad_AttributeIdInvalid, while non-writable nodes with
    // no override still return Bad_AttributeIdInvalid.
    DataValue clearedRead =
        client.read(
                0.0,
                TimestampsToReturn.Neither,
                List.of(
                    new ReadValueId(
                        nodeId, AttributeId.RolePermissions.uid(), null, QualifiedName.NULL_VALUE)))
            .getResults()[0];
    assertEquals(StatusCode.GOOD, clearedRead.statusCode());
    assertArrayEquals(new ExtensionObject[0], (ExtensionObject[]) clearedRead.value().value());

    DataValue nonWritableRead =
        client.read(
                0.0,
                TimestampsToReturn.Neither,
                List.of(
                    new ReadValueId(
                        new NodeId(2, "ReadWriteVariable"),
                        AttributeId.RolePermissions.uid(),
                        null,
                        QualifiedName.NULL_VALUE)))
            .getResults()[0];
    assertEquals(new StatusCode(StatusCodes.Bad_AttributeIdInvalid), nonWritableRead.statusCode());

    // Direct AttributeWriter call with RolePermissionType[0] also normalizes to null, while a null
    // ExtensionObject element is rejected with Bad_TypeMismatch.
    assertEquals(
        StatusCode.GOOD,
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.RolePermissions,
            DataValue.valueOnly(new Variant(override)),
            null));
    assertArrayEquals(override, node.getRolePermissions());

    assertEquals(
        StatusCode.GOOD,
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.RolePermissions,
            DataValue.valueOnly(new Variant(new RolePermissionType[0])),
            null));
    assertNull(node.getRolePermissions());

    assertEquals(
        new StatusCode(StatusCodes.Bad_TypeMismatch),
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            node,
            AttributeId.RolePermissions,
            DataValue.valueOnly(new Variant(new ExtensionObject[] {null})),
            null));
  }

  // Part 4 §5.11.4.2 and §7.11.1: a Write must keep client-specified SourceTimestamp,
  // ServerTimestamp, and their paired picoseconds. AttributeWriter used to rebuild the DataValue
  // with the 4-argument constructor on the main path and in three value-converting steps
  // (OptionSet merge, ByteString-to-Byte[], and empty array-to-Matrix), dropping picoseconds.
  @ParameterizedTest(name = "{0}")
  @MethodSource("picosecondPreservingWritePaths")
  void writeValuePreservesPicosecondsAcrossAllPaths(
      String path,
      String nodeName,
      Variant initialValue,
      Variant writtenValue,
      Consumer<Variant> verifyStoredValue)
      throws Exception {

    UaVariableNode node = (UaVariableNode) getManagedNode(nodeName);
    if (initialValue != null) {
      node.setValue(DataValue.valueOnly(initialValue));
    }

    DataValue stored =
        writeViaClientAndCapture(
            node,
            new DataValue(
                writtenValue,
                StatusCode.GOOD,
                SOURCE_TIME,
                SOURCE_PICOS,
                SERVER_TIME,
                SERVER_PICOS));

    verifyStoredValue.accept(stored.value());
    assertPreservedTimestampsAndPicoseconds(stored, path);
  }

  static Stream<Arguments> picosecondPreservingWritePaths() {
    return Stream.of(
        Arguments.of(
            "plain write",
            "ReadWriteVariable",
            null,
            new Variant(42),
            (Consumer<Variant>) v -> assertEquals(new Variant(42), v)),
        Arguments.of(
            "OptionSet merge",
            "WritableOptionSet",
            Variant.ofExtensionObject(optionSet(0x05, 0x07)),
            Variant.ofExtensionObject(optionSet(0x00, 0x01)),
            (Consumer<Variant>)
                v ->
                    assertEquals(
                        optionSet(0x04, 0x07).getBody(),
                        assertInstanceOf(ExtensionObject.class, v.value()).getBody(),
                        "OptionSet bits merged")),
        Arguments.of(
            "ByteString to UByte[] conversion",
            "UByteArray",
            null,
            new Variant(ByteString.of(new byte[] {1, 2, 3})),
            (Consumer<Variant>)
                v ->
                    assertArrayEquals(
                        new UByte[] {ubyte(1), ubyte(2), ubyte(3)},
                        assertInstanceOf(UByte[].class, v.value()),
                        "ByteString converted to UByte[]")),
        Arguments.of(
            "empty array to Matrix conversion",
            "Int32Matrix",
            null,
            new Variant(new Integer[0]),
            (Consumer<Variant>)
                v -> {
                  Matrix matrix = assertInstanceOf(Matrix.class, v.value());
                  assertArrayEquals(new int[] {0, 0}, matrix.getDimensions());
                }));
  }

  // Part 4 §7.11.1: sourcePicoseconds refines sourceTimestamp. When a Write omits sourceTimestamp
  // (null over the wire or DateTime.NULL_VALUE directly) and the server fills current time, any
  // supplied sourcePicoseconds must be cleared while serverTimestamp and serverPicoseconds stay
  // intact.
  @ParameterizedTest(name = "{0}")
  @MethodSource("omittedTimestampRepresentations")
  void writeValueClearsSourcePicosecondsWhenSourceTimeIsOmitted(
      String description, DateTime omittedSourceTime, boolean viaClient) throws Exception {

    UaVariableNode node = (UaVariableNode) getManagedNode("ReadWriteVariable");
    var toWrite =
        new DataValue(
            new Variant(99),
            StatusCode.GOOD,
            omittedSourceTime,
            SOURCE_PICOS,
            SERVER_TIME,
            SERVER_PICOS);

    DataValue stored =
        viaClient ? writeViaClientAndCapture(node, toWrite) : writeDirectAndCapture(node, toWrite);

    assertNotNull(stored.sourceTime());
    assertTrue(stored.sourceTime().isNotNull(), "server should fill omitted sourceTime");
    assertNull(
        stored.sourcePicoseconds(), "sourcePicoseconds must be cleared when sourceTime is omitted");
    assertEquals(SERVER_TIME, stored.serverTime());
    assertEquals(SERVER_PICOS, stored.serverPicoseconds());
  }

  // Part 4 §7.11.1: serverPicoseconds refines serverTimestamp. When a Write omits serverTimestamp
  // (null over the wire or DateTime.NULL_VALUE directly) and the server fills current time, any
  // supplied serverPicoseconds must be cleared while sourceTimestamp and sourcePicoseconds stay
  // intact.
  @ParameterizedTest(name = "{0}")
  @MethodSource("omittedTimestampRepresentations")
  void writeValueClearsServerPicosecondsWhenServerTimeIsOmitted(
      String description, DateTime omittedServerTime, boolean viaClient) throws Exception {

    UaVariableNode node = (UaVariableNode) getManagedNode("ReadWriteVariable");
    var toWrite =
        new DataValue(
            new Variant(99),
            StatusCode.GOOD,
            SOURCE_TIME,
            SOURCE_PICOS,
            omittedServerTime,
            SERVER_PICOS);

    DataValue stored =
        viaClient ? writeViaClientAndCapture(node, toWrite) : writeDirectAndCapture(node, toWrite);

    assertEquals(SOURCE_TIME, stored.sourceTime());
    assertEquals(SOURCE_PICOS, stored.sourcePicoseconds());
    assertNotNull(stored.serverTime());
    assertTrue(stored.serverTime().isNotNull(), "server should fill omitted serverTime");
    assertNull(
        stored.serverPicoseconds(), "serverPicoseconds must be cleared when serverTime is omitted");
  }

  static Stream<Arguments> omittedTimestampRepresentations() {
    return Stream.of(
        Arguments.of("null via client", null, true),
        Arguments.of("DateTime.NULL_VALUE direct", DateTime.NULL_VALUE, false));
  }

  private static void assertPreservedTimestampsAndPicoseconds(DataValue stored, String path) {
    assertEquals(SOURCE_TIME, stored.sourceTime(), path + ": sourceTime");
    assertEquals(SOURCE_PICOS, stored.sourcePicoseconds(), path + ": sourcePicoseconds");
    assertEquals(SERVER_TIME, stored.serverTime(), path + ": serverTime");
    assertEquals(SERVER_PICOS, stored.serverPicoseconds(), path + ": serverPicoseconds");
  }

  private static ExtensionObject optionSet(int value, int validBits) {
    byte[] body = {1, 0, 0, 0, (byte) value, 1, 0, 0, 0, (byte) validBits};

    return ExtensionObject.of(ByteString.of(body), OPTION_SET_ENCODING_ID);
  }

  private DataValue writeViaClientAndCapture(UaVariableNode node, DataValue toWrite)
      throws Exception {
    return captureWrite(
        node, () -> client.writeValues(List.of(node.getNodeId()), List.of(toWrite)).get(0));
  }

  private DataValue writeDirectAndCapture(UaVariableNode node, DataValue toWrite) throws Exception {
    return captureWrite(
        node,
        () ->
            AttributeWriter.writeAttribute(
                AccessContext.INTERNAL, node, AttributeId.Value, toWrite, null));
  }

  @FunctionalInterface
  private interface WriteOperation {
    StatusCode execute() throws Exception;
  }

  private DataValue captureWrite(UaVariableNode node, WriteOperation operation) throws Exception {
    var written = new AtomicReference<DataValue>();
    AttributeObserver observer =
        (n, attributeId, value) -> {
          if (attributeId == AttributeId.Value) {
            written.set((DataValue) value);
          }
        };

    node.addAttributeObserver(observer);
    try {
      assertEquals(StatusCode.GOOD, operation.execute());
      DataValue captured = written.get();
      assertNotNull(captured, "AttributeObserver should observe the written DataValue");
      return captured;
    } finally {
      node.removeAttributeObserver(observer);
    }
  }

  private UaServerNode getManagedNode(String identifier) {
    return (UaServerNode)
        server.getAddressSpaceManager().getManagedNode(new NodeId(2, identifier)).orElseThrow();
  }
}
