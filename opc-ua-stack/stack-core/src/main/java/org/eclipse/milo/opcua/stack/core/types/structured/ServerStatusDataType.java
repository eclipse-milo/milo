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
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ServerState;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.util.codegen.EqualsBuilder;
import org.eclipse.milo.opcua.stack.core.util.codegen.HashCodeBuilder;
import org.jspecify.annotations.Nullable;

/**
 * @see <a
 *     href="https://reference.opcfoundation.org/v105/Core/docs/Part5/12.10">https://reference.opcfoundation.org/v105/Core/docs/Part5/12.10</a>
 */
public class ServerStatusDataType extends Structure implements UaStructuredType {
  public static final ExpandedNodeId TYPE_ID = ExpandedNodeId.parse("i=862");

  public static final ExpandedNodeId BINARY_ENCODING_ID = ExpandedNodeId.parse("i=864");

  public static final ExpandedNodeId XML_ENCODING_ID = ExpandedNodeId.parse("i=863");

  public static final ExpandedNodeId JSON_ENCODING_ID = ExpandedNodeId.parse("i=15367");

  private final DateTime startTime;

  private final DateTime currentTime;

  private final @Nullable UaEnumeratedType state;

  private final BuildInfo buildInfo;

  private final UInteger secondsTillShutdown;

  private final LocalizedText shutdownReason;

  public ServerStatusDataType(
      DateTime startTime,
      DateTime currentTime,
      ServerState state,
      BuildInfo buildInfo,
      UInteger secondsTillShutdown,
      LocalizedText shutdownReason) {
    this(
        startTime,
        currentTime,
        (UaEnumeratedType) state,
        buildInfo,
        secondsTillShutdown,
        shutdownReason);
  }

  private ServerStatusDataType(
      DateTime startTime,
      DateTime currentTime,
      UaEnumeratedType state,
      BuildInfo buildInfo,
      UInteger secondsTillShutdown,
      LocalizedText shutdownReason) {
    this.startTime = startTime;
    this.currentTime = currentTime;
    this.state = state;
    this.buildInfo = buildInfo;
    this.secondsTillShutdown = secondsTillShutdown;
    this.shutdownReason = shutdownReason;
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

  public DateTime getStartTime() {
    return startTime;
  }

  public DateTime getCurrentTime() {
    return currentTime;
  }

  /**
   * Returns the known constant, or null if absent or unknown. See {@link #getStateValue()} for the
   * number.
   */
  public @Nullable ServerState getState() {
    return this.state instanceof ServerState ? (ServerState) this.state : null;
  }

  /** Returns the enum field for encoding, including any unknown numbers retained by a subtype. */
  protected @Nullable UaEnumeratedType opcUaEnumState() {
    ServerState known = getState();
    return known != null ? known : this.state;
  }

  /** Returns the Int32 value, including unknown numbers, or null if absent. */
  public @Nullable Integer getStateValue() {
    return EnumValues.number(opcUaEnumState());
  }

  public BuildInfo getBuildInfo() {
    return buildInfo;
  }

  public UInteger getSecondsTillShutdown() {
    return secondsTillShutdown;
  }

  public LocalizedText getShutdownReason() {
    return shutdownReason;
  }

  @Override
  public boolean equals(Object object) {
    if (this == object) {
      return true;
    } else if (object == null || getClass() != object.getClass()) {
      return false;
    }
    ServerStatusDataType that = (ServerStatusDataType) object;
    var eqb = new EqualsBuilder();
    eqb.append(getStartTime(), that.getStartTime());
    eqb.append(getCurrentTime(), that.getCurrentTime());
    eqb.append(opcUaEnumState(), that.opcUaEnumState());
    eqb.append(getBuildInfo(), that.getBuildInfo());
    eqb.append(getSecondsTillShutdown(), that.getSecondsTillShutdown());
    eqb.append(getShutdownReason(), that.getShutdownReason());
    return eqb.build();
  }

  @Override
  public int hashCode() {
    var hcb = new HashCodeBuilder();
    hcb.append(getStartTime());
    hcb.append(getCurrentTime());
    hcb.append(opcUaEnumState());
    hcb.append(getBuildInfo());
    hcb.append(getSecondsTillShutdown());
    hcb.append(getShutdownReason());
    return hcb.build();
  }

  @Override
  public String toString() {
    var joiner = new StringJoiner(", ", ServerStatusDataType.class.getSimpleName() + "[", "]");
    joiner.add("startTime=" + getStartTime());
    joiner.add("currentTime=" + getCurrentTime());
    joiner.add("state=" + opcUaEnumState());
    joiner.add("buildInfo=" + getBuildInfo());
    joiner.add("secondsTillShutdown=" + getSecondsTillShutdown());
    joiner.add("shutdownReason=" + getShutdownReason());
    return joiner.toString();
  }

  public static StructureDefinition definition(NamespaceTable namespaceTable) {
    return new StructureDefinition(
        new NodeId(0, 864),
        new NodeId(0, 22),
        StructureType.Structure,
        new StructureField[] {
          new StructureField(
              "StartTime",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 294),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "CurrentTime",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 294),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "State",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 852),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "BuildInfo",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 338),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "SecondsTillShutdown",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 7),
              -1,
              null,
              UInteger.valueOf(0),
              false),
          new StructureField(
              "ShutdownReason",
              LocalizedText.NULL_VALUE,
              new NodeId(0, 21),
              -1,
              null,
              UInteger.valueOf(0),
              false)
        });
  }

  public static final class Codec extends GenericDataTypeCodec<ServerStatusDataType> {
    @Override
    public Class<ServerStatusDataType> getType() {
      return ServerStatusDataType.class;
    }

    @Override
    public ServerStatusDataType decodeType(EncodingContext context, UaDecoder decoder) {
      final DateTime startTime;
      final DateTime currentTime;
      final UaEnumeratedType state;
      final BuildInfo buildInfo;
      final UInteger secondsTillShutdown;
      final LocalizedText shutdownReason;
      startTime = decoder.decodeDateTime("StartTime");
      currentTime = decoder.decodeDateTime("CurrentTime");
      state =
          EnumValues.decode(
              decoder.decodeEnum("State"), ServerState::from, ServerState.TypeInfo.TYPE_ID);
      buildInfo = (BuildInfo) decoder.decodeStruct("BuildInfo", BuildInfo.TYPE_ID);
      secondsTillShutdown = decoder.decodeUInt32("SecondsTillShutdown");
      shutdownReason = decoder.decodeLocalizedText("ShutdownReason");
      return new ServerStatusDataType(
          startTime, currentTime, state, buildInfo, secondsTillShutdown, shutdownReason);
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, ServerStatusDataType value) {
      encoder.encodeDateTime("StartTime", value.getStartTime());
      encoder.encodeDateTime("CurrentTime", value.getCurrentTime());
      encoder.encodeEnum("State", value.opcUaEnumState());
      encoder.encodeStruct("BuildInfo", value.getBuildInfo(), BuildInfo.TYPE_ID);
      encoder.encodeUInt32("SecondsTillShutdown", value.getSecondsTillShutdown());
      encoder.encodeLocalizedText("ShutdownReason", value.getShutdownReason());
    }
  }
}
