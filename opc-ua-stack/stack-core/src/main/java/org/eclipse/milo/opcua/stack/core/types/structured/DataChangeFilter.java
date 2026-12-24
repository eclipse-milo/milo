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
import org.eclipse.milo.opcua.stack.core.types.enumerated.DataChangeTrigger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.util.codegen.EqualsBuilder;
import org.eclipse.milo.opcua.stack.core.util.codegen.HashCodeBuilder;
import org.jspecify.annotations.Nullable;

/**
 * @see <a
 *     href="https://reference.opcfoundation.org/v105/Core/docs/Part4/7.22.2">https://reference.opcfoundation.org/v105/Core/docs/Part4/7.22.2</a>
 */
public class DataChangeFilter extends MonitoringFilter implements UaStructuredType {
  public static final ExpandedNodeId TYPE_ID = ExpandedNodeId.parse("i=722");

  public static final ExpandedNodeId BINARY_ENCODING_ID = ExpandedNodeId.parse("i=724");

  public static final ExpandedNodeId XML_ENCODING_ID = ExpandedNodeId.parse("i=723");

  public static final ExpandedNodeId JSON_ENCODING_ID = ExpandedNodeId.parse("i=15294");

  private final @Nullable UaEnumeratedType trigger;

  private final UInteger deadbandType;

  private final Double deadbandValue;

  public DataChangeFilter(DataChangeTrigger trigger, UInteger deadbandType, Double deadbandValue) {
    this((UaEnumeratedType) trigger, deadbandType, deadbandValue);
  }

  private DataChangeFilter(UaEnumeratedType trigger, UInteger deadbandType, Double deadbandValue) {
    this.trigger = trigger;
    this.deadbandType = deadbandType;
    this.deadbandValue = deadbandValue;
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

  /**
   * Returns the known constant, or null if absent or unknown. See {@link #getTriggerValue()} for
   * the number.
   */
  public @Nullable DataChangeTrigger getTrigger() {
    return this.trigger instanceof DataChangeTrigger ? (DataChangeTrigger) this.trigger : null;
  }

  /** Returns the enum field for encoding, including any unknown numbers retained by a subtype. */
  protected @Nullable UaEnumeratedType opcUaEnumTrigger() {
    DataChangeTrigger known = getTrigger();
    return known != null ? known : this.trigger;
  }

  /** Returns the Int32 value, including unknown numbers, or null if absent. */
  public @Nullable Integer getTriggerValue() {
    return EnumValues.number(opcUaEnumTrigger());
  }

  public UInteger getDeadbandType() {
    return deadbandType;
  }

  public Double getDeadbandValue() {
    return deadbandValue;
  }

  @Override
  public boolean equals(Object object) {
    if (this == object) {
      return true;
    } else if (object == null || getClass() != object.getClass()) {
      return false;
    }
    DataChangeFilter that = (DataChangeFilter) object;
    var eqb = new EqualsBuilder();
    eqb.append(opcUaEnumTrigger(), that.opcUaEnumTrigger());
    eqb.append(getDeadbandType(), that.getDeadbandType());
    eqb.append(getDeadbandValue(), that.getDeadbandValue());
    return eqb.build();
  }

  @Override
  public int hashCode() {
    var hcb = new HashCodeBuilder();
    hcb.append(opcUaEnumTrigger());
    hcb.append(getDeadbandType());
    hcb.append(getDeadbandValue());
    return hcb.build();
  }

  @Override
  public String toString() {
    var joiner = new StringJoiner(", ", DataChangeFilter.class.getSimpleName() + "[", "]");
    joiner.add("trigger=" + opcUaEnumTrigger());
    joiner.add("deadbandType=" + getDeadbandType());
    joiner.add("deadbandValue=" + getDeadbandValue());
    return joiner.toString();
  }

  public static StructureDefinition definition(NamespaceTable namespaceTable) {
    return new StructureDefinition(
        new NodeId(0, 724),
        new NodeId(0, 719),
        StructureType.Structure,
        new StructureField[] {
          new StructureField(
              "Trigger",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 717),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "DeadbandType",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 7),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "DeadbandValue",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 11),
              -1,
              null,
              UInteger.valueOf(0),
              false)
        });
  }

  public static final class Codec extends GenericDataTypeCodec<DataChangeFilter> {
    @Override
    public Class<DataChangeFilter> getType() {
      return DataChangeFilter.class;
    }

    @Override
    public DataChangeFilter decodeType(EncodingContext context, UaDecoder decoder) {
      final UaEnumeratedType trigger;
      final UInteger deadbandType;
      final Double deadbandValue;
      trigger =
          EnumValues.decode(
              decoder.decodeEnum("Trigger"),
              DataChangeTrigger::from,
              DataChangeTrigger.TypeInfo.TYPE_ID);
      deadbandType = decoder.decodeUInt32("DeadbandType");
      deadbandValue = decoder.decodeDouble("DeadbandValue");
      return new DataChangeFilter(trigger, deadbandType, deadbandValue);
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, DataChangeFilter value) {
      encoder.encodeEnum("Trigger", value.opcUaEnumTrigger());
      encoder.encodeUInt32("DeadbandType", value.getDeadbandType());
      encoder.encodeDouble("DeadbandValue", value.getDeadbandValue());
    }
  }
}
