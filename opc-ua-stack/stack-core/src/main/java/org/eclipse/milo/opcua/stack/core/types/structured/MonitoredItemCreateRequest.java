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
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.util.codegen.EqualsBuilder;
import org.eclipse.milo.opcua.stack.core.util.codegen.HashCodeBuilder;
import org.jspecify.annotations.Nullable;

/**
 * @see <a
 *     href="https://reference.opcfoundation.org/v105/Core/docs/Part4/5.13.2/#5.13.2.2">https://reference.opcfoundation.org/v105/Core/docs/Part4/5.13.2/#5.13.2.2</a>
 */
public class MonitoredItemCreateRequest extends Structure implements UaStructuredType {
  public static final ExpandedNodeId TYPE_ID = ExpandedNodeId.parse("i=743");

  public static final ExpandedNodeId BINARY_ENCODING_ID = ExpandedNodeId.parse("i=745");

  public static final ExpandedNodeId XML_ENCODING_ID = ExpandedNodeId.parse("i=744");

  public static final ExpandedNodeId JSON_ENCODING_ID = ExpandedNodeId.parse("i=15321");

  private final ReadValueId itemToMonitor;

  private final @Nullable UaEnumeratedType monitoringMode;

  private final MonitoringParameters requestedParameters;

  public MonitoredItemCreateRequest(
      ReadValueId itemToMonitor,
      MonitoringMode monitoringMode,
      MonitoringParameters requestedParameters) {
    this(itemToMonitor, (UaEnumeratedType) monitoringMode, requestedParameters);
  }

  private MonitoredItemCreateRequest(
      ReadValueId itemToMonitor,
      UaEnumeratedType monitoringMode,
      MonitoringParameters requestedParameters) {
    this.itemToMonitor = itemToMonitor;
    this.monitoringMode = monitoringMode;
    this.requestedParameters = requestedParameters;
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

  public ReadValueId getItemToMonitor() {
    return itemToMonitor;
  }

  /**
   * Returns the known constant, or null if absent or unknown. See {@link #getMonitoringModeValue()}
   * for the number.
   */
  public @Nullable MonitoringMode getMonitoringMode() {
    return this.monitoringMode instanceof MonitoringMode
        ? (MonitoringMode) this.monitoringMode
        : null;
  }

  /** Returns the enum field for encoding, including any unknown numbers retained by a subtype. */
  protected @Nullable UaEnumeratedType opcUaEnumMonitoringMode() {
    MonitoringMode known = getMonitoringMode();
    return known != null ? known : this.monitoringMode;
  }

  /** Returns the Int32 value, including unknown numbers, or null if absent. */
  public @Nullable Integer getMonitoringModeValue() {
    return EnumValues.number(opcUaEnumMonitoringMode());
  }

  public MonitoringParameters getRequestedParameters() {
    return requestedParameters;
  }

  @Override
  public boolean equals(Object object) {
    if (this == object) {
      return true;
    } else if (object == null || getClass() != object.getClass()) {
      return false;
    }
    MonitoredItemCreateRequest that = (MonitoredItemCreateRequest) object;
    var eqb = new EqualsBuilder();
    eqb.append(getItemToMonitor(), that.getItemToMonitor());
    eqb.append(opcUaEnumMonitoringMode(), that.opcUaEnumMonitoringMode());
    eqb.append(getRequestedParameters(), that.getRequestedParameters());
    return eqb.build();
  }

  @Override
  public int hashCode() {
    var hcb = new HashCodeBuilder();
    hcb.append(getItemToMonitor());
    hcb.append(opcUaEnumMonitoringMode());
    hcb.append(getRequestedParameters());
    return hcb.build();
  }

  @Override
  public String toString() {
    var joiner =
        new StringJoiner(", ", MonitoredItemCreateRequest.class.getSimpleName() + "[", "]");
    joiner.add("itemToMonitor=" + getItemToMonitor());
    joiner.add("monitoringMode=" + opcUaEnumMonitoringMode());
    joiner.add("requestedParameters=" + getRequestedParameters());
    return joiner.toString();
  }

  public static StructureDefinition definition(NamespaceTable namespaceTable) {
    return new StructureDefinition(
        new NodeId(0, 745),
        new NodeId(0, 22),
        StructureType.Structure,
        new StructureField[] {
          new StructureField(
              "ItemToMonitor",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 626),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "MonitoringMode",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 716),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "RequestedParameters",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 740),
              -1,
              null,
              UInteger.valueOf(0),
              false)
        });
  }

  public static final class Codec extends GenericDataTypeCodec<MonitoredItemCreateRequest> {
    @Override
    public Class<MonitoredItemCreateRequest> getType() {
      return MonitoredItemCreateRequest.class;
    }

    @Override
    public MonitoredItemCreateRequest decodeType(EncodingContext context, UaDecoder decoder) {
      final ReadValueId itemToMonitor;
      final UaEnumeratedType monitoringMode;
      final MonitoringParameters requestedParameters;
      itemToMonitor = (ReadValueId) decoder.decodeStruct("ItemToMonitor", ReadValueId.TYPE_ID);
      monitoringMode =
          EnumValues.decode(
              decoder.decodeEnum("MonitoringMode"),
              MonitoringMode::from,
              MonitoringMode.TypeInfo.TYPE_ID);
      requestedParameters =
          (MonitoringParameters)
              decoder.decodeStruct("RequestedParameters", MonitoringParameters.TYPE_ID);
      return new MonitoredItemCreateRequest(itemToMonitor, monitoringMode, requestedParameters);
    }

    @Override
    public void encodeType(
        EncodingContext context, UaEncoder encoder, MonitoredItemCreateRequest value) {
      encoder.encodeStruct("ItemToMonitor", value.getItemToMonitor(), ReadValueId.TYPE_ID);
      encoder.encodeEnum("MonitoringMode", value.opcUaEnumMonitoringMode());
      encoder.encodeStruct(
          "RequestedParameters", value.getRequestedParameters(), MonitoringParameters.TYPE_ID);
    }
  }
}
