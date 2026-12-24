/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.types.DynamicStructType;
import org.eclipse.milo.opcua.sdk.core.types.codec.DynamicStructCodec;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.types.structured.LogRecord;
import org.eclipse.milo.opcua.stack.core.types.structured.NameValuePair;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureField;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Encodes a valid structure with optional fields, sets an EncodingMask bit past its last optional
 * field, and decodes it with a generated codec and with {@link DynamicStructCodec}.
 */
class EncodingMaskUnassignedBitsTest {

  private static final EncodingContext CONTEXT = DefaultEncodingContext.INSTANCE;

  enum Format {
    BINARY,
    JSON_COMPACT,
    XML
  }

  // Part 6 §5.2.7: "Decoders shall report an error if unassigned bits are not 0." Compact JSON
  // follows Binary, since §5.4.7 defines its mask "(see 5.2.7)". Bit 31 must not pass for a
  // negative int.
  @ParameterizedTest(name = "{0}, {1}, bit {2}")
  @MethodSource("unassignedBits")
  void unassignedBitFailsTheDecode(Format format, Sample sample, int bit) {
    UaSerializationException e =
        assertThrows(
            UaSerializationException.class,
            () -> decode(format, sample, sample.mask() | 1L << bit));

    assertEquals(StatusCodes.Bad_DecodingError, e.getStatusCode().getValue());
  }

  static Stream<Arguments> unassignedBits() {
    return Stream.of(Format.BINARY, Format.JSON_COMPACT)
        .flatMap(
            format ->
                Stream.of(LOG_RECORD, TYPE_A)
                    .flatMap(
                        sample ->
                            Stream.of(sample.optionalFields(), 31)
                                .map(bit -> Arguments.of(format, sample, bit))));
  }

  // Part 6 §5.3.6: XML "decoders shall ignore unused bits".
  @ParameterizedTest(name = "{0}, bit {1}")
  @MethodSource("unusedBits")
  void xmlIgnoresUnusedBits(Sample sample, int bit) throws Exception {
    assertEquals(sample.value(), decode(Format.XML, sample, sample.mask() | 1L << bit));
  }

  static Stream<Arguments> unusedBits() {
    return Stream.of(LOG_RECORD, TYPE_A)
        .flatMap(
            sample -> Stream.of(sample.optionalFields(), 31).map(bit -> Arguments.of(sample, bit)));
  }

  // The control for the cases above: a mask with only assigned bits, the last optional field's
  // included, or with none, decodes in every format.
  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("assignedBits")
  void assignedBitsDecode(Format format, Sample sample) throws Exception {
    assertEquals(sample.value(), decode(format, sample, sample.mask()));
  }

  static Stream<Arguments> assignedBits() {
    return Stream.of(Format.values())
        .flatMap(
            format ->
                Stream.of(LOG_RECORD, LOG_RECORD_EMPTY, TYPE_A, TYPE_A_EMPTY)
                    .map(sample -> Arguments.of(format, sample)));
  }

  /** Encodes the sample, replaces the mask its codec wrote with {@code mask}, and decodes it. */
  private static UaStructuredType decode(Format format, Sample sample, long mask) throws Exception {
    return switch (format) {
      case BINARY -> decodeBinary(sample, mask);
      case JSON_COMPACT -> decodeJson(sample, mask);
      case XML -> decodeXml(sample, mask);
    };
  }

  private static UaStructuredType decodeBinary(Sample sample, long mask) {
    ByteBuf buffer = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(CONTEXT)
          .setBuffer(buffer)
          .encodeStruct(null, sample.value(), sample.codec());

      // The mask is the body's first UInt32.
      assertEquals(sample.mask(), buffer.getUnsignedIntLE(0));
      buffer.setIntLE(0, (int) mask);

      return new OpcUaBinaryDecoder(CONTEXT).setBuffer(buffer).decodeStruct(null, sample.codec());
    } finally {
      buffer.release();
    }
  }

  private static UaStructuredType decodeJson(Sample sample, long mask) throws Exception {
    String json;
    try (var encoder = new OpcUaJsonEncoder(CONTEXT)) {
      encoder.encodeStruct(null, sample.value(), sample.codec());
      json = encoder.getOutputString();
    }

    json = withMask(json, "\"EncodingMask\":%d,", sample.mask(), mask);

    return new OpcUaJsonDecoder(CONTEXT, json).decodeStruct(null, sample.codec());
  }

  private static UaStructuredType decodeXml(Sample sample, long mask) throws Exception {
    String xml;
    try (var encoder = new OpcUaXmlEncoder(CONTEXT)) {
      encoder.encodeStruct("Value", sample.value(), sample.codec());
      xml = encoder.getOutputString();
    }

    xml = withMask(xml, "EncodingMask>%d<", sample.mask(), mask);

    try (var decoder = new OpcUaXmlDecoder(CONTEXT, xml)) {
      return decoder.decodeStruct("Value", sample.codec());
    }
  }

  /** Replaces the encoded mask, written in {@code form}, with {@code mask}. */
  private static String withMask(String encoded, String form, long encodedMask, long mask) {
    if (mask == encodedMask) {
      return encoded;
    }

    String target = String.format(Locale.ROOT, form, encodedMask);
    assertTrue(encoded.contains(target), target + " not found in " + encoded);

    return encoded.replace(target, String.format(Locale.ROOT, form, mask));
  }

  /** A valid value, the mask its codec writes for it, and its number of optional fields. */
  private record Sample(
      String name, DataTypeCodec codec, UaStructuredType value, long mask, int optionalFields) {

    @Override
    public String toString() {
      return name;
    }
  }

  // LogRecord is the one standard structure with optional fields; its five assign bits 0 to 4.
  // SourceName (bit 2) and AdditionalData (bit 4, the last) are present.
  private static final Sample LOG_RECORD =
      new Sample(
          "LogRecord (generated)",
          new LogRecord.Codec(),
          logRecord("source", new NameValuePair[0]),
          0b10100,
          5);

  private static final Sample LOG_RECORD_EMPTY =
      new Sample(
          "LogRecord (generated), no optional fields",
          new LogRecord.Codec(),
          logRecord(null, null),
          0,
          5);

  // TypeA from Part 6 §5.2.7: X, optional O1, Y, optional O2, assigning bits 0 and 1. O2 (bit 1,
  // the last) is present.
  private static final DataType TYPE_A_TYPE =
      dataType(
          field("X", NodeIds.Int32, false),
          field("O1", NodeIds.Int32, true),
          field("Y", NodeIds.SByte, false),
          field("O2", NodeIds.Int32, true));

  private static final Sample TYPE_A =
      new Sample("TypeA (DynamicStructCodec)", typeACodec(), typeA(3), 0b10, 2);

  private static final Sample TYPE_A_EMPTY =
      new Sample("TypeA (DynamicStructCodec), no optional fields", typeACodec(), typeA(null), 0, 2);

  private static LogRecord logRecord(String sourceName, NameValuePair[] additionalData) {
    return new LogRecord(
        DateTime.NULL_VALUE,
        UShort.MIN,
        null,
        null,
        sourceName,
        LocalizedText.english("event"),
        null,
        additionalData);
  }

  private static DynamicStructCodec typeACodec() {
    return new DynamicStructCodec(TYPE_A_TYPE, mock(DataTypeTree.class));
  }

  private static DynamicStructType typeA(Integer o2) {
    var members = new LinkedHashMap<String, Object>();
    members.put("X", 1);
    members.put("Y", (byte) 2);
    if (o2 != null) {
      members.put("O2", o2);
    }
    return new DynamicStructType(TYPE_A_TYPE, members);
  }

  private static DataType dataType(StructureField... fields) {
    DataType dataType = mock(DataType.class);
    when(dataType.getNodeId()).thenReturn(new NodeId(0, "TypeA"));
    when(dataType.getBrowseName()).thenReturn(new QualifiedName(0, "TypeA"));
    when(dataType.getDataTypeDefinition())
        .thenReturn(
            new StructureDefinition(
                NodeId.NULL_VALUE,
                NodeIds.Structure,
                StructureType.StructureWithOptionalFields,
                fields));
    return dataType;
  }

  private static StructureField field(String name, NodeId dataType, boolean optional) {
    return new StructureField(
        name, LocalizedText.NULL_VALUE, dataType, -1, null, uint(0), optional);
  }
}
