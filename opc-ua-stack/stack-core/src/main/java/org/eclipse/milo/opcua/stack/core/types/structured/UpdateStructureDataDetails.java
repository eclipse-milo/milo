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

import java.util.StringJoiner;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaEnumeratedType;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.PerformUpdateType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.util.codegen.EqualsBuilder;
import org.eclipse.milo.opcua.stack.core.util.codegen.HashCodeBuilder;
import org.jspecify.annotations.Nullable;

/**
 * @see <a
 *     href="https://reference.opcfoundation.org/v105/Core/docs/Part11/6.9.3/#6.9.3.1">https://reference.opcfoundation.org/v105/Core/docs/Part11/6.9.3/#6.9.3.1</a>
 */
public class UpdateStructureDataDetails extends HistoryUpdateDetails implements UaStructuredType {
  public static final ExpandedNodeId TYPE_ID = ExpandedNodeId.parse("i=11295");

  public static final ExpandedNodeId BINARY_ENCODING_ID = ExpandedNodeId.parse("i=11300");

  public static final ExpandedNodeId XML_ENCODING_ID = ExpandedNodeId.parse("i=11296");

  public static final ExpandedNodeId JSON_ENCODING_ID = ExpandedNodeId.parse("i=15281");

  private final NodeId nodeId;

  private final @Nullable UaEnumeratedType performInsertReplace;

  private final DataValue @Nullable [] updateValues;

  public UpdateStructureDataDetails(
      NodeId nodeId, PerformUpdateType performInsertReplace, DataValue @Nullable [] updateValues) {
    this(nodeId, (UaEnumeratedType) performInsertReplace, updateValues);
  }

  private UpdateStructureDataDetails(
      NodeId nodeId, UaEnumeratedType performInsertReplace, DataValue @Nullable [] updateValues) {
    this.nodeId = nodeId;
    this.performInsertReplace = performInsertReplace;
    this.updateValues = updateValues;
  }

  @Override
  public ExpandedNodeId getTypeId() {
    return TYPE_ID;
  }

  @Override
  public ExpandedNodeId getBinaryEncodingId() {
    return BINARY_ENCODING_ID;
  }

  @Override
  public ExpandedNodeId getXmlEncodingId() {
    return XML_ENCODING_ID;
  }

  @Override
  public ExpandedNodeId getJsonEncodingId() {
    return JSON_ENCODING_ID;
  }

  public NodeId getNodeId() {
    return nodeId;
  }

  /**
   * Returns the known constant, or null if absent or unknown. See {@link
   * #getPerformInsertReplaceValue()} for the number.
   */
  public @Nullable PerformUpdateType getPerformInsertReplace() {
    return this.performInsertReplace instanceof PerformUpdateType
        ? (PerformUpdateType) this.performInsertReplace
        : null;
  }

  /** Returns the enum field for encoding, including any unknown numbers retained by a subtype. */
  protected @Nullable UaEnumeratedType opcUaEnumPerformInsertReplace() {
    PerformUpdateType known = getPerformInsertReplace();
    return known != null ? known : this.performInsertReplace;
  }

  /** Returns the Int32 value, including unknown numbers, or null if absent. */
  public @Nullable Integer getPerformInsertReplaceValue() {
    return EnumValues.number(opcUaEnumPerformInsertReplace());
  }

  public DataValue @Nullable [] getUpdateValues() {
    return updateValues;
  }

  @Override
  public boolean equals(Object object) {
    if (this == object) {
      return true;
    } else if (object == null || getClass() != object.getClass()) {
      return false;
    }
    UpdateStructureDataDetails that = (UpdateStructureDataDetails) object;
    var eqb = new EqualsBuilder();
    eqb.append(getNodeId(), that.getNodeId());
    eqb.append(opcUaEnumPerformInsertReplace(), that.opcUaEnumPerformInsertReplace());
    eqb.append(getUpdateValues(), that.getUpdateValues());
    return eqb.build();
  }

  @Override
  public int hashCode() {
    var hcb = new HashCodeBuilder();
    hcb.append(getNodeId());
    hcb.append(opcUaEnumPerformInsertReplace());
    hcb.append(getUpdateValues());
    return hcb.build();
  }

  @Override
  public String toString() {
    var joiner =
        new StringJoiner(", ", UpdateStructureDataDetails.class.getSimpleName() + "[", "]");
    joiner.add("nodeId=" + getNodeId());
    joiner.add("performInsertReplace=" + opcUaEnumPerformInsertReplace());
    joiner.add("updateValues=" + java.util.Arrays.toString(getUpdateValues()));
    return joiner.toString();
  }

  public static StructureDefinition definition(NamespaceTable namespaceTable) {
    return new StructureDefinition(
        new NodeId(0, 11300),
        new NodeId(0, 677),
        StructureType.Structure,
        new StructureField[] {
          new StructureField(
              "NodeId",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 17),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "PerformInsertReplace",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 11293),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "UpdateValues",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 23),
              1,
              null,
              UInteger.valueOf(0),
              false)
        });
  }

  public static final class Codec extends GenericDataTypeCodec<UpdateStructureDataDetails> {
    @Override
    public Class<UpdateStructureDataDetails> getType() {
      return UpdateStructureDataDetails.class;
    }

    @Override
    public UpdateStructureDataDetails decodeType(EncodingContext context, UaDecoder decoder) {
      final NodeId nodeId;
      final UaEnumeratedType performInsertReplace;
      final DataValue[] updateValues;
      nodeId = decoder.decodeNodeId("NodeId");
      performInsertReplace =
          EnumValues.decode(
              decoder.decodeEnum("PerformInsertReplace"),
              PerformUpdateType::from,
              PerformUpdateType.TypeInfo.TYPE_ID);
      updateValues = decoder.decodeDataValueArray("UpdateValues");
      return new UpdateStructureDataDetails(nodeId, performInsertReplace, updateValues);
    }

    @Override
    public void encodeType(
        EncodingContext context, UaEncoder encoder, UpdateStructureDataDetails value) {
      encoder.encodeNodeId("NodeId", value.getNodeId());
      encoder.encodeEnum("PerformInsertReplace", value.opcUaEnumPerformInsertReplace());
      encoder.encodeDataValueArray("UpdateValues", value.getUpdateValues());
    }
  }
}
