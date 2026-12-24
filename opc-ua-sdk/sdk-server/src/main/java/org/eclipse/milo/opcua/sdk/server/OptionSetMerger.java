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

import java.util.Arrays;
import java.util.BitSet;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.ServerTable;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Applies a written OptionSet structure to the value a Variable holds, as OPC 10000-3 §8.40, Table
 * 32 requires: "new value = (value & validBits) | (current value & ~validBits)".
 *
 * <p>A written value whose {@code ValidBits} differ in size from its {@code Value}, or set a bit
 * the DataType doesn't define, is refused with {@code Bad_OutOfRange}. The stored {@code ValidBits}
 * are the bits the DataType defines, so a Read reports "which bits in the bit mask have a meaning".
 * When the DataType defines no bits the server can find, nothing is refused for undefined bits, and
 * the stored {@code ValidBits} are those of the written and the current value together.
 *
 * <p>OptionSet subtypes add no fields, so every OptionSet is read and rebuilt as its {@code Value}
 * and {@code ValidBits}, in the written value's own encoding, whether or not the server has a codec
 * for its DataType. A missing current value, or one the server can't read, counts as all zeros. A
 * written value shorter than the current one selects none of the current value's further bytes, so
 * they are kept.
 */
@NullMarked
final class OptionSetMerger {

  private static final OptionSetCodec CODEC = new OptionSetCodec();

  private OptionSetMerger() {}

  /**
   * Merge a written OptionSet value into the current one.
   *
   * @param server the server.
   * @param dataTypeId the Variable's DataType, an OptionSet subtype.
   * @param written the value being written: a scalar, an array, or a Matrix of OptionSets.
   * @param current the Variable's current value. Array and Matrix elements are merged with the
   *     current element at the same index or coordinates, or with zero where there is none; an
   *     element identical to it is kept as it is, so an IndexRange write merges only the elements
   *     it supplies.
   * @return the value to store.
   * @throws UaException with {@code Bad_OutOfRange} if a written element's {@code ValidBits} are
   *     invalid, or {@code Bad_TypeMismatch} if an element can't be read as an OptionSet.
   */
  static @Nullable Object merge(
      OpcUaServer server, NodeId dataTypeId, @Nullable Object written, @Nullable Object current)
      throws UaException {

    if (written instanceof ExtensionObject xo) {
      ExtensionObject currentElement = current instanceof ExtensionObject c ? c : null;

      return mergeElement(server, dataTypeId, xo, currentElement);
    } else if (written instanceof ExtensionObject[] elements) {
      Object[] currentElements = current instanceof Object[] c ? c : new Object[0];

      return mergeElements(server, dataTypeId, elements, currentElements);
    } else if (written instanceof Matrix matrix
        && matrix.getElements() instanceof ExtensionObject[] elements) {

      int[] dimensions = matrix.getDimensions();
      Object[] currentElements = currentAtSameCoordinates(dimensions, current);

      return new Matrix(mergeElements(server, dataTypeId, elements, currentElements), dimensions);
    } else {
      return written;
    }
  }

  /**
   * Get, for each position of a Matrix with {@code dimensions}, the element of {@code current} at
   * the same coordinates, or {@code null} where {@code current} has none.
   */
  private static Object[] currentAtSameCoordinates(int[] dimensions, @Nullable Object current) {
    if (!(current instanceof Matrix matrix)
        || !(matrix.getElements() instanceof Object[] elements)
        || matrix.getDimensions().length != dimensions.length) {
      return new Object[0];
    }

    int[] currentDimensions = matrix.getDimensions();
    Object[] aligned = new Object[Arrays.stream(dimensions).reduce(1, (a, b) -> a * b)];

    for (int i = 0; i < aligned.length; i++) {
      // Elements are flattened row-major: the last coordinate varies fastest.
      int remainder = i;
      int currentIndex = 0;
      int stride = 1;
      boolean inside = true;

      for (int d = dimensions.length - 1; d >= 0 && inside; d--) {
        int coordinate = remainder % dimensions[d];
        remainder /= dimensions[d];

        inside = coordinate < currentDimensions[d];
        currentIndex += coordinate * stride;
        stride *= currentDimensions[d];
      }

      if (inside) {
        aligned[i] = elements[currentIndex];
      }
    }

    return aligned;
  }

  private static ExtensionObject[] mergeElements(
      OpcUaServer server, NodeId dataTypeId, ExtensionObject[] written, Object[] current)
      throws UaException {

    ExtensionObject[] merged = written.clone();

    for (int i = 0; i < written.length; i++) {
      Object currentElement = i < current.length ? current[i] : null;

      if (written[i] != null && written[i] != currentElement) {
        merged[i] =
            mergeElement(
                server,
                dataTypeId,
                written[i],
                currentElement instanceof ExtensionObject c ? c : null);
      }
    }

    return merged;
  }

  private static ExtensionObject mergeElement(
      OpcUaServer server,
      NodeId dataTypeId,
      ExtensionObject written,
      @Nullable ExtensionObject current)
      throws UaException {

    if (written.isNull()) {
      return written;
    }

    DataTypeEncoding encoding = ValueContentValidator.encodingOf(server, written);
    OptionSetFields fields;
    try {
      fields = decode(server, encoding, written);
    } catch (UaSerializationException | ClassCastException e) {
      throw new UaException(StatusCodes.Bad_TypeMismatch, e);
    }

    byte[] value = fields.value().bytesOrEmpty();
    byte[] validBits = fields.validBits().bytesOrEmpty();

    // Table 32: "A Server shall return the StatusCode BadOutOfRange if it receives a different
    // array size."
    if (validBits.length != value.length) {
      throw new UaException(StatusCodes.Bad_OutOfRange, "ValidBits and Value differ in size");
    }

    NodeId valueTypeId = ValueContentValidator.dataTypeOf(server, written);
    if (valueTypeId == null) {
      valueTypeId = dataTypeId;
    }

    OptionSetFields currentFields = current != null ? decodeOrNull(server, current) : null;
    byte[] currentValue =
        currentFields != null ? currentFields.value().bytesOrEmpty() : new byte[0];

    int length = Math.max(value.length, currentValue.length);

    BitSet defined = ValueContentValidator.definedOptionSetBits(server, valueTypeId, length * 8);

    // Table 32: "A Server shall return the StatusCode BadOutOfRange if it receives validBits with
    // a bit set to 1 which it does not consider a valid bit and shall not apply any bit changes."
    if (defined != null) {
      BitSet undefined = BitSet.valueOf(validBits);
      undefined.andNot(defined);
      if (!undefined.isEmpty()) {
        throw new UaException(
            StatusCodes.Bad_OutOfRange, "ValidBits set undefined bit " + undefined.nextSetBit(0));
      }
    }

    // Bytes past the end of the written value or the current one count as zeros.
    byte[] selected = Arrays.copyOf(validBits, length);
    byte[] requested = Arrays.copyOf(value, length);
    byte[] previous = Arrays.copyOf(currentValue, length);

    byte[] mergedValue = new byte[length];
    for (int i = 0; i < length; i++) {
      mergedValue[i] = (byte) ((requested[i] & selected[i]) | (previous[i] & ~selected[i]));
    }

    byte[] meaningfulBits;
    if (defined != null) {
      meaningfulBits = Arrays.copyOf(defined.toByteArray(), length);
    } else {
      byte[] currentValidBits =
          currentFields != null ? currentFields.validBits().bytesOrEmpty() : new byte[0];

      meaningfulBits = Arrays.copyOf(currentValidBits, length);
      for (int i = 0; i < validBits.length; i++) {
        meaningfulBits[i] |= validBits[i];
      }
    }

    var merged =
        new OptionSetFields(
            ByteString.of(mergedValue),
            ByteString.of(meaningfulBits),
            written.getEncodingOrTypeId(),
            typeName(server, valueTypeId));

    try {
      return encoding.encode(contextFor(server, merged.id()), merged);
    } catch (UaSerializationException e) {
      throw new UaException(StatusCodes.Bad_TypeMismatch, e);
    }
  }

  private static @Nullable OptionSetFields decodeOrNull(OpcUaServer server, ExtensionObject xo) {
    if (xo.isNull()) {
      return null;
    }

    try {
      return decode(server, ValueContentValidator.encodingOf(server, xo), xo);
    } catch (UaException | UaSerializationException | ClassCastException e) {
      return null;
    }
  }

  private static OptionSetFields decode(
      OpcUaServer server, DataTypeEncoding encoding, ExtensionObject xo) {

    return (OptionSetFields) encoding.decode(contextFor(server, xo.getEncodingOrTypeId()), xo);
  }

  private static String typeName(OpcUaServer server, NodeId dataTypeId) {
    DataType dataType = server.getDataTypeTree().getDataType(dataTypeId);

    return dataType != null ? dataType.getBrowseName().name() : "OptionSet";
  }

  /**
   * Get an EncodingContext like the server's, whose DataTypeManager reads and writes the structure
   * {@code id} identifies as {@link OptionSetFields}.
   */
  private static EncodingContext contextFor(OpcUaServer server, NodeId id) {
    EncodingContext serverContext = server.getEncodingContext();

    DataTypeManager dataTypeManager = new DefaultDataTypeManager();
    dataTypeManager.registerType(id, CODEC, null, null, null);

    return new EncodingContext() {
      @Override
      public DataTypeManager getDataTypeManager() {
        return dataTypeManager;
      }

      @Override
      public EncodingManager getEncodingManager() {
        return serverContext.getEncodingManager();
      }

      @Override
      public EncodingLimits getEncodingLimits() {
        return serverContext.getEncodingLimits();
      }

      @Override
      public NamespaceTable getNamespaceTable() {
        return serverContext.getNamespaceTable();
      }

      @Override
      public ServerTable getServerTable() {
        return serverContext.getServerTable();
      }

      @Override
      public Map<String, String> getXmlNamespaceUris() {
        return serverContext.getXmlNamespaceUris();
      }
    };
  }

  /**
   * The fields of any OptionSet, identified by the encoding or type id {@code id} its encoding
   * uses.
   */
  private record OptionSetFields(ByteString value, ByteString validBits, NodeId id, String name)
      implements UaStructuredType {

    @Override
    public ExpandedNodeId getTypeId() {
      return id.expanded();
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return id.expanded();
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return id.expanded();
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return id.expanded();
    }

    @Override
    public String getTypeName() {
      return name;
    }
  }

  private static final class OptionSetCodec extends GenericDataTypeCodec<OptionSetFields> {

    @Override
    public Class<OptionSetFields> getType() {
      return OptionSetFields.class;
    }

    @Override
    public OptionSetFields decodeType(EncodingContext context, UaDecoder decoder) {
      ByteString value = decoder.decodeByteString("Value");
      ByteString validBits = decoder.decodeByteString("ValidBits");

      return new OptionSetFields(
          value != null ? value : ByteString.NULL_VALUE,
          validBits != null ? validBits : ByteString.NULL_VALUE,
          NodeId.NULL_VALUE,
          "");
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, OptionSetFields value) {
      encoder.encodeByteString("Value", value.value());
      encoder.encodeByteString("ValidBits", value.validBits());
    }
  }
}
