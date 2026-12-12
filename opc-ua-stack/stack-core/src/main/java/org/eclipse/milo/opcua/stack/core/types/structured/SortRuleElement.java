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
import org.eclipse.milo.opcua.stack.core.types.enumerated.SortOrderType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.util.codegen.EqualsBuilder;
import org.eclipse.milo.opcua.stack.core.util.codegen.HashCodeBuilder;
import org.jspecify.annotations.Nullable;

/**
 * @see <a
 *     href="https://reference.opcfoundation.org/v105/Core/docs/Part11/6.5.7">https://reference.opcfoundation.org/v105/Core/docs/Part11/6.5.7</a>
 */
public class SortRuleElement extends Structure implements UaStructuredType {
  public static final ExpandedNodeId TYPE_ID = ExpandedNodeId.parse("i=18648");

  public static final ExpandedNodeId BINARY_ENCODING_ID = ExpandedNodeId.parse("i=18650");

  public static final ExpandedNodeId XML_ENCODING_ID = ExpandedNodeId.parse("i=18652");

  public static final ExpandedNodeId JSON_ENCODING_ID = ExpandedNodeId.parse("i=18654");

  private final @Nullable UaEnumeratedType sortOrder;

  private final SimpleAttributeOperand eventField;

  public SortRuleElement(SortOrderType sortOrder, SimpleAttributeOperand eventField) {
    this((UaEnumeratedType) sortOrder, eventField);
  }

  private SortRuleElement(UaEnumeratedType sortOrder, SimpleAttributeOperand eventField) {
    this.sortOrder = sortOrder;
    this.eventField = eventField;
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
   * Returns the known constant, or null if absent or unknown. See {@link #getSortOrderValue()} for
   * the number.
   */
  public @Nullable SortOrderType getSortOrder() {
    return this.sortOrder instanceof SortOrderType ? (SortOrderType) this.sortOrder : null;
  }

  /** Returns the enum field for encoding, including any unknown numbers retained by a subtype. */
  protected @Nullable UaEnumeratedType opcUaEnumSortOrder() {
    SortOrderType known = getSortOrder();
    return known != null ? known : this.sortOrder;
  }

  /** Returns the Int32 value, including unknown numbers, or null if absent. */
  public @Nullable Integer getSortOrderValue() {
    return EnumValues.number(opcUaEnumSortOrder());
  }

  public SimpleAttributeOperand getEventField() {
    return eventField;
  }

  @Override
  public boolean equals(Object object) {
    if (this == object) {
      return true;
    } else if (object == null || getClass() != object.getClass()) {
      return false;
    }
    SortRuleElement that = (SortRuleElement) object;
    var eqb = new EqualsBuilder();
    eqb.append(opcUaEnumSortOrder(), that.opcUaEnumSortOrder());
    eqb.append(getEventField(), that.getEventField());
    return eqb.build();
  }

  @Override
  public int hashCode() {
    var hcb = new HashCodeBuilder();
    hcb.append(opcUaEnumSortOrder());
    hcb.append(getEventField());
    return hcb.build();
  }

  @Override
  public String toString() {
    var joiner = new StringJoiner(", ", SortRuleElement.class.getSimpleName() + "[", "]");
    joiner.add("sortOrder=" + opcUaEnumSortOrder());
    joiner.add("eventField=" + getEventField());
    return joiner.toString();
  }

  public static StructureDefinition definition(NamespaceTable namespaceTable) {
    return new StructureDefinition(
        new NodeId(0, 18650),
        new NodeId(0, 22),
        StructureType.Structure,
        new StructureField[] {
          new StructureField(
              "SortOrder",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 18646),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "EventField",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 601),
              -1,
              null,
              UInteger.valueOf(0),
              false)
        });
  }

  public static final class Codec extends GenericDataTypeCodec<SortRuleElement> {
    @Override
    public Class<SortRuleElement> getType() {
      return SortRuleElement.class;
    }

    @Override
    public SortRuleElement decodeType(EncodingContext context, UaDecoder decoder) {
      final UaEnumeratedType sortOrder;
      final SimpleAttributeOperand eventField;
      sortOrder =
          EnumValues.decode(
              decoder.decodeEnum("SortOrder"), SortOrderType::from, SortOrderType.TypeInfo.TYPE_ID);
      eventField =
          (SimpleAttributeOperand)
              decoder.decodeStruct("EventField", SimpleAttributeOperand.TYPE_ID);
      return new SortRuleElement(sortOrder, eventField);
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, SortRuleElement value) {
      encoder.encodeEnum("SortOrder", value.opcUaEnumSortOrder());
      encoder.encodeStruct("EventField", value.getEventField(), SimpleAttributeOperand.TYPE_ID);
    }
  }
}
