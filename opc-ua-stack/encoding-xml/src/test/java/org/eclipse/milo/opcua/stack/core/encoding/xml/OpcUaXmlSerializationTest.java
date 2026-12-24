/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.xml;

import static org.junit.jupiter.api.Assertions.*;

import java.io.StringReader;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.xml.args.ScalarArguments;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmlunit.builder.DiffBuilder;
import org.xmlunit.diff.Diff;

public class OpcUaXmlSerializationTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(OpcUaXmlSerializationTest.class);

  @MethodSource("stringArguments")
  @ParameterizedTest
  void stringSerialization(String value) throws Exception {
    if (value == null) return;

    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeString("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    String decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeString("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> stringArguments() {
    return Stream.of(
        Arguments.of((String) null),
        Arguments.of(""),
        Arguments.of("hello"),
        Arguments.of("with special chars <>\"'&"),
        Arguments.of("a".repeat(1000)) // very long string
        );
  }

  // Part 6 §5.3.1.6: pre-1970 sub-second DateTime values must serialize to their exact xs:dateTime
  // text and round-trip to the identical 100-ns tick without shifting forward by 1 second.
  @MethodSource("pre1970SubSecondDateTimeArguments")
  @ParameterizedTest
  void pre1970SubSecondDateTimeRoundTrip(DateTime value, String expectedIso8601) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeDateTime("Test", value);
      encoded = encoder.getOutputString();
    }

    Diff diff =
        DiffBuilder.compare("<Test>" + expectedIso8601 + "</Test>")
            .withTest(encoded)
            .ignoreWhitespace()
            .build();

    assertFalse(diff.hasDifferences(), diff.toString());

    DateTime decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));
      decoded = decoder.decodeDateTime("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> pre1970SubSecondDateTimeArguments() {
    return Stream.of(
        Arguments.of(new DateTime(-1L), "1600-12-31T23:59:59.999999900Z"),
        Arguments.of(new DateTime(1L), "1601-01-01T00:00:00.000000100Z"),
        Arguments.of(new DateTime(9_999L), "1601-01-01T00:00:00.000999900Z"),
        Arguments.of(new DateTime(10_000L), "1601-01-01T00:00:00.001Z"),
        Arguments.of(new DateTime(9_999_999L), "1601-01-01T00:00:00.999999900Z"),
        Arguments.of(
            new DateTime(Instant.parse("1969-12-31T23:59:59.500Z")), "1969-12-31T23:59:59.500Z"),
        Arguments.of(
            new DateTime(Instant.parse("1969-12-31T23:59:59.999000100Z")),
            "1969-12-31T23:59:59.999000100Z"),
        Arguments.of(
            new DateTime(Instant.parse("1969-12-31T23:59:59.999999900Z")),
            "1969-12-31T23:59:59.999999900Z"));
  }

  @MethodSource("guidArguments")
  @ParameterizedTest
  void guidSerialization(UUID value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeGuid("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    UUID decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeGuid("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> guidArguments() {
    return Stream.of(Arguments.of(new UUID(0, 0)), Arguments.of(UUID.randomUUID()));
  }

  @MethodSource("byteStringArguments")
  @ParameterizedTest
  void byteStringSerialization(ByteString value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeByteString("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    ByteString decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeByteString("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> byteStringArguments() {
    return Stream.of(
        Arguments.of(ByteString.NULL_VALUE),
        Arguments.of(ByteString.of(new byte[0])),
        Arguments.of(ByteString.of(new byte[] {1, 2, 3})));
  }

  @MethodSource("xmlElementArguments")
  @ParameterizedTest
  void xmlElementSerialization(XmlElement value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeXmlElement("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    XmlElement decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeXmlElement("Test");
    }

    // Null and empty fragments carry distinct values but cannot be compared as XML documents.
    if (value.getFragment() == null || value.getFragment().isEmpty()) {
      assertEquals(value.getFragment(), decoded.getFragment());
      return;
    }

    Diff diff =
        DiffBuilder.compare(value.getFragmentOrEmpty())
            .withTest(decoded.getFragmentOrEmpty())
            .ignoreWhitespace()
            .build();

    assertFalse(diff.hasDifferences(), diff.toString());
  }

  private static Stream<Arguments> xmlElementArguments() {
    return Stream.of(
        Arguments.of(new XmlElement(null)),
        Arguments.of(new XmlElement("")),
        Arguments.of(new XmlElement("<tag>hello</tag>")),
        Arguments.of(new XmlElement("<tag attr=\"value\"/>")));
  }

  @MethodSource("nodeIdArguments")
  @ParameterizedTest
  void nodeIdSerialization(NodeId value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeNodeId("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    NodeId decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeNodeId("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> nodeIdArguments() {
    return Stream.of(
        Arguments.of(new NodeId(0, 0)),
        Arguments.of(new NodeId(1, 123)),
        Arguments.of(new NodeId(2, "string_id")),
        Arguments.of(new NodeId(3, UUID.randomUUID())),
        Arguments.of(new NodeId(4, ByteString.of(new byte[] {1, 2, 3}))));
  }

  @MethodSource("expandedNodeIdArguments")
  @ParameterizedTest
  void expandedNodeIdSerialization(ExpandedNodeId value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeExpandedNodeId("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    ExpandedNodeId decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeExpandedNodeId("Test");
    }

    assertEquals(
        value.absolute(new NamespaceTable()).orElseThrow(),
        decoded.absolute(new NamespaceTable()).orElseThrow());
  }

  private static Stream<Arguments> expandedNodeIdArguments() {
    return Stream.of(
        Arguments.of(ExpandedNodeId.of(0, 0)),
        Arguments.of(ExpandedNodeId.of("urn:test", 123)),
        Arguments.of(ExpandedNodeId.of("urn:test", "string_id")),
        Arguments.of(ExpandedNodeId.of(UUID.randomUUID())));
  }

  @MethodSource("statusCodeArguments")
  @ParameterizedTest
  void statusCodeSerialization(StatusCode value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeStatusCode("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    StatusCode decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeStatusCode("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> statusCodeArguments() {
    return Stream.of(
        Arguments.of(StatusCode.GOOD),
        Arguments.of(new StatusCode(StatusCodes.Bad_UnexpectedError)),
        Arguments.of(new StatusCode(0x12345678)));
  }

  @MethodSource("qualifiedNameArguments")
  @ParameterizedTest
  void qualifiedNameSerialization(QualifiedName value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeQualifiedName("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    QualifiedName decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeQualifiedName("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> qualifiedNameArguments() {
    return Stream.of(
        Arguments.of(new QualifiedName(0, null)),
        Arguments.of(new QualifiedName(0, "")),
        Arguments.of(new QualifiedName(1, "name")));
  }

  @MethodSource("localizedTextArguments")
  @ParameterizedTest
  void localizedTextSerialization(LocalizedText value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeLocalizedText("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    LocalizedText decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeLocalizedText("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> localizedTextArguments() {
    return Stream.of(
        Arguments.of(LocalizedText.NULL_VALUE),
        Arguments.of(new LocalizedText(null, null)),
        Arguments.of(new LocalizedText("en", "text")),
        Arguments.of(new LocalizedText("", "no locale")),
        Arguments.of(new LocalizedText("de", "")));
  }

  @MethodSource("extensionObjectArguments")
  @ParameterizedTest
  void extensionObjectSerialization(ExtensionObject value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeExtensionObject("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    ExtensionObject decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeExtensionObject("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> extensionObjectArguments() {
    return Stream.of(
        Arguments.of(ExtensionObject.of(new XmlElement(null), NodeId.NULL_VALUE)),
        Arguments.of(ExtensionObject.of(new XmlElement("<data>test</data>"), new NodeId(0, 1))));
  }

  @MethodSource("dataValueArguments")
  @ParameterizedTest
  void dataValueSerialization(DataValue value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeDataValue("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    DataValue decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeDataValue("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> dataValueArguments() {
    return ScalarArguments.dataValueArguments()
        .filter(arguments -> arguments.get()[0] != null)
        .map(arguments -> Arguments.of(arguments.get()[0]));
  }

  @MethodSource("variantArguments")
  @ParameterizedTest
  void variantSerialization(Variant value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeVariant("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    Variant decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeVariant("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> variantArguments() {
    return Stream.of(
        Arguments.of(Variant.NULL_VALUE),
        Arguments.of(new Variant(true)),
        Arguments.of(new Variant(123)),
        Arguments.of(new Variant("text")),
        Arguments.of(new Variant(new Integer[] {1, 2, 3})));
  }

  @MethodSource("diagnosticInfoArguments")
  @ParameterizedTest
  void diagnosticInfoSerialization(DiagnosticInfo value) throws Exception {
    String encoded;
    try (var encoder = new OpcUaXmlEncoder(new DefaultEncodingContext())) {
      encoder.encodeDiagnosticInfo("Test", value);
      encoded = encoder.getOutputString();
    }

    LOGGER.debug("value: {}", value);
    LOGGER.debug("encoded: {}", encoded);

    DiagnosticInfo decoded;
    try (var decoder = new OpcUaXmlDecoder(new DefaultEncodingContext())) {
      decoder.setInput(new StringReader(encoded));

      decoded = decoder.decodeDiagnosticInfo("Test");
    }

    assertEquals(value, decoded);
  }

  private static Stream<Arguments> diagnosticInfoArguments() {
    return Stream.of(
        Arguments.of(DiagnosticInfo.NULL_VALUE),
        Arguments.of(new DiagnosticInfo(1, 2, 3, 4, "message", null, null)));
  }
}
