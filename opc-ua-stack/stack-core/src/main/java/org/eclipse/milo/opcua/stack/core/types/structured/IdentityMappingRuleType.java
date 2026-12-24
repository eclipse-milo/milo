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
import org.eclipse.milo.opcua.stack.core.types.enumerated.IdentityCriteriaType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.util.codegen.EqualsBuilder;
import org.eclipse.milo.opcua.stack.core.util.codegen.HashCodeBuilder;
import org.jspecify.annotations.Nullable;

/**
 * @see <a
 *     href="https://reference.opcfoundation.org/v105/Core/docs/Part18/4.4.3">https://reference.opcfoundation.org/v105/Core/docs/Part18/4.4.3</a>
 */
public class IdentityMappingRuleType extends Structure implements UaStructuredType {
  public static final ExpandedNodeId TYPE_ID = ExpandedNodeId.parse("i=15634");

  public static final ExpandedNodeId BINARY_ENCODING_ID = ExpandedNodeId.parse("i=15736");

  public static final ExpandedNodeId XML_ENCODING_ID = ExpandedNodeId.parse("i=15728");

  public static final ExpandedNodeId JSON_ENCODING_ID = ExpandedNodeId.parse("i=15042");

  private final @Nullable UaEnumeratedType criteriaType;

  private final @Nullable String criteria;

  public IdentityMappingRuleType(IdentityCriteriaType criteriaType, @Nullable String criteria) {
    this((UaEnumeratedType) criteriaType, criteria);
  }

  private IdentityMappingRuleType(UaEnumeratedType criteriaType, @Nullable String criteria) {
    this.criteriaType = criteriaType;
    this.criteria = criteria;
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
   * Returns the known constant, or null if absent or unknown. See {@link #getCriteriaTypeValue()}
   * for the number.
   */
  public @Nullable IdentityCriteriaType getCriteriaType() {
    return this.criteriaType instanceof IdentityCriteriaType
        ? (IdentityCriteriaType) this.criteriaType
        : null;
  }

  /** Returns the enum field for encoding, including any unknown numbers retained by a subtype. */
  protected @Nullable UaEnumeratedType opcUaEnumCriteriaType() {
    IdentityCriteriaType known = getCriteriaType();
    return known != null ? known : this.criteriaType;
  }

  /** Returns the Int32 value, including unknown numbers, or null if absent. */
  public @Nullable Integer getCriteriaTypeValue() {
    return EnumValues.number(opcUaEnumCriteriaType());
  }

  public @Nullable String getCriteria() {
    return criteria;
  }

  @Override
  public boolean equals(Object object) {
    if (this == object) {
      return true;
    } else if (object == null || getClass() != object.getClass()) {
      return false;
    }
    IdentityMappingRuleType that = (IdentityMappingRuleType) object;
    var eqb = new EqualsBuilder();
    eqb.append(opcUaEnumCriteriaType(), that.opcUaEnumCriteriaType());
    eqb.append(getCriteria(), that.getCriteria());
    return eqb.build();
  }

  @Override
  public int hashCode() {
    var hcb = new HashCodeBuilder();
    hcb.append(opcUaEnumCriteriaType());
    hcb.append(getCriteria());
    return hcb.build();
  }

  @Override
  public String toString() {
    var joiner = new StringJoiner(", ", IdentityMappingRuleType.class.getSimpleName() + "[", "]");
    joiner.add("criteriaType=" + opcUaEnumCriteriaType());
    joiner.add("criteria='" + getCriteria() + "'");
    return joiner.toString();
  }

  public static StructureDefinition definition(NamespaceTable namespaceTable) {
    return new StructureDefinition(
        new NodeId(0, 15736),
        new NodeId(0, 22),
        StructureType.Structure,
        new StructureField[] {
          new StructureField(
              "CriteriaType",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 15632),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "Criteria",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 12),
              -1,
              null,
              UInteger.valueOf(0),
              false)
        });
  }

  public static final class Codec extends GenericDataTypeCodec<IdentityMappingRuleType> {
    @Override
    public Class<IdentityMappingRuleType> getType() {
      return IdentityMappingRuleType.class;
    }

    @Override
    public IdentityMappingRuleType decodeType(EncodingContext context, UaDecoder decoder) {
      final UaEnumeratedType criteriaType;
      final String criteria;
      criteriaType =
          EnumValues.decode(
              decoder.decodeEnum("CriteriaType"),
              IdentityCriteriaType::from,
              IdentityCriteriaType.TypeInfo.TYPE_ID);
      criteria = decoder.decodeString("Criteria");
      return new IdentityMappingRuleType(criteriaType, criteria);
    }

    @Override
    public void encodeType(
        EncodingContext context, UaEncoder encoder, IdentityMappingRuleType value) {
      encoder.encodeEnum("CriteriaType", value.opcUaEnumCriteriaType());
      encoder.encodeString("Criteria", value.getCriteria());
    }
  }
}
