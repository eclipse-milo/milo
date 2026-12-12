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
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.util.codegen.EqualsBuilder;
import org.eclipse.milo.opcua.stack.core.util.codegen.HashCodeBuilder;
import org.jspecify.annotations.Nullable;

/**
 * @see <a
 *     href="https://reference.opcfoundation.org/v105/Core/docs/Part3/8.48">https://reference.opcfoundation.org/v105/Core/docs/Part3/8.48</a>
 */
public class StructureDefinition extends DataTypeDefinition implements UaStructuredType {
  public static final ExpandedNodeId TYPE_ID = ExpandedNodeId.parse("i=99");

  public static final ExpandedNodeId BINARY_ENCODING_ID = ExpandedNodeId.parse("i=122");

  public static final ExpandedNodeId XML_ENCODING_ID = ExpandedNodeId.parse("i=14798");

  public static final ExpandedNodeId JSON_ENCODING_ID = ExpandedNodeId.parse("i=15066");

  private final NodeId defaultEncodingId;

  private final NodeId baseDataType;

  private final @Nullable UaEnumeratedType structureType;

  private final StructureField @Nullable [] fields;

  public StructureDefinition(
      NodeId defaultEncodingId,
      NodeId baseDataType,
      StructureType structureType,
      StructureField @Nullable [] fields) {
    this(defaultEncodingId, baseDataType, (UaEnumeratedType) structureType, fields);
  }

  private StructureDefinition(
      NodeId defaultEncodingId,
      NodeId baseDataType,
      UaEnumeratedType structureType,
      StructureField @Nullable [] fields) {
    this.defaultEncodingId = defaultEncodingId;
    this.baseDataType = baseDataType;
    this.structureType = structureType;
    this.fields = fields;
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

  public NodeId getDefaultEncodingId() {
    return defaultEncodingId;
  }

  public NodeId getBaseDataType() {
    return baseDataType;
  }

  /**
   * Returns the known constant, or null if absent or unknown. See {@link #getStructureTypeValue()}
   * for the number.
   */
  public @Nullable StructureType getStructureType() {
    return this.structureType instanceof StructureType ? (StructureType) this.structureType : null;
  }

  /** Returns the enum field for encoding, including any unknown numbers retained by a subtype. */
  protected @Nullable UaEnumeratedType opcUaEnumStructureType() {
    StructureType known = getStructureType();
    return known != null ? known : this.structureType;
  }

  /** Returns the Int32 value, including unknown numbers, or null if absent. */
  public @Nullable Integer getStructureTypeValue() {
    return EnumValues.number(opcUaEnumStructureType());
  }

  public StructureField @Nullable [] getFields() {
    return fields;
  }

  @Override
  public boolean equals(Object object) {
    if (this == object) {
      return true;
    } else if (object == null || getClass() != object.getClass()) {
      return false;
    }
    StructureDefinition that = (StructureDefinition) object;
    var eqb = new EqualsBuilder();
    eqb.append(getDefaultEncodingId(), that.getDefaultEncodingId());
    eqb.append(getBaseDataType(), that.getBaseDataType());
    eqb.append(opcUaEnumStructureType(), that.opcUaEnumStructureType());
    eqb.append(getFields(), that.getFields());
    return eqb.build();
  }

  @Override
  public int hashCode() {
    var hcb = new HashCodeBuilder();
    hcb.append(getDefaultEncodingId());
    hcb.append(getBaseDataType());
    hcb.append(opcUaEnumStructureType());
    hcb.append(getFields());
    return hcb.build();
  }

  @Override
  public String toString() {
    var joiner = new StringJoiner(", ", StructureDefinition.class.getSimpleName() + "[", "]");
    joiner.add("defaultEncodingId=" + getDefaultEncodingId());
    joiner.add("baseDataType=" + getBaseDataType());
    joiner.add("structureType=" + opcUaEnumStructureType());
    joiner.add("fields=" + java.util.Arrays.toString(getFields()));
    return joiner.toString();
  }

  public static StructureDefinition definition(NamespaceTable namespaceTable) {
    return new StructureDefinition(
        new NodeId(0, 122),
        new NodeId(0, 97),
        StructureType.Structure,
        new StructureField[] {
          new StructureField(
              "DefaultEncodingId",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 17),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "BaseDataType",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 17),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "StructureType",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 98),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "Fields",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 101),
              1,
              null,
              UInteger.valueOf(0),
              false)
        });
  }

  public static final class Codec extends GenericDataTypeCodec<StructureDefinition> {
    @Override
    public Class<StructureDefinition> getType() {
      return StructureDefinition.class;
    }

    @Override
    public StructureDefinition decodeType(EncodingContext context, UaDecoder decoder) {
      final NodeId defaultEncodingId;
      final NodeId baseDataType;
      final UaEnumeratedType structureType;
      final StructureField[] fields;
      defaultEncodingId = decoder.decodeNodeId("DefaultEncodingId");
      baseDataType = decoder.decodeNodeId("BaseDataType");
      structureType =
          EnumValues.decode(
              decoder.decodeEnum("StructureType"),
              StructureType::from,
              StructureType.TypeInfo.TYPE_ID);
      fields = (StructureField[]) decoder.decodeStructArray("Fields", StructureField.TYPE_ID);
      return new StructureDefinition(defaultEncodingId, baseDataType, structureType, fields);
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, StructureDefinition value) {
      encoder.encodeNodeId("DefaultEncodingId", value.getDefaultEncodingId());
      encoder.encodeNodeId("BaseDataType", value.getBaseDataType());
      encoder.encodeEnum("StructureType", value.opcUaEnumStructureType());
      encoder.encodeStructArray("Fields", value.getFields(), StructureField.TYPE_ID);
    }
  }
}
