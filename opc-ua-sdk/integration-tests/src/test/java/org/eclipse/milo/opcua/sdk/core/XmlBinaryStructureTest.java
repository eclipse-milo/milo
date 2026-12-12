/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.dtd.BinaryDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaDefaultXmlEncoding;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.XmlDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.eclipse.milo.opcua.stack.core.types.structured.XVType;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class XmlBinaryStructureTest {
  private final DataTypeManager manager = new DefaultDataTypeManager();
  private final EncodingContext context =
      new DefaultEncodingContext() {
        @Override
        public DataTypeManager getDataTypeManager() {
          return manager;
        }
      };

  // The dictionary codec casts its encoder to OpcUaBinaryEncoder even when registered under
  // both ids. Part 6 §5.3.1.16 allows a Binary body in XML with the Binary encoding id.
  @ParameterizedTest(name = "{0}")
  @MethodSource("binaryStructures")
  void writesBinaryBodiesInXmlVariants(
      String name, DataTypeCodec codec, @Nullable NodeId xmlId, Variant variant) throws Exception {
    manager.registerType(NodeIds.Range, codec, NodeIds.Range_Encoding_DefaultBinary, xmlId, null);

    String xml;
    try (var encoder = new OpcUaXmlEncoder(context)) {
      encoder.encodeVariant("Test", variant);
      xml = encoder.getOutputString();
    }

    assertTrue(xml.contains("<uax:Identifier>i=886</uax:Identifier>"), xml);
    assertTrue(xml.contains("<uax:ByteString>AAAAAAAA8D8AAAAAAAAAQA==</uax:ByteString>"), xml);

    try (var decoder = new OpcUaXmlDecoder(context, xml)) {
      Object decoded = decoder.decodeVariant("Test").value();
      assertEquals(variant, new Variant(ExtensionObject.decodeValue(context, decoded)));
    }
  }

  // A caller that explicitly requests XML may depend on the XML encoding id and body format.
  @Test
  void explicitXmlEncodingRejectsBinaryOnlyCodec() {
    manager.registerType(
        NodeIds.Range,
        BinaryDataTypeCodec.from(new Range.Codec()),
        NodeIds.Range_Encoding_DefaultBinary,
        NodeIds.Range_Encoding_DefaultXml,
        null);

    var failure =
        assertThrows(
            UaSerializationException.class,
            () ->
                ExtensionObject.encode(
                    context, new Range(1.0, 2.0), OpcUaDefaultXmlEncoding.getInstance()));
    assertEquals(StatusCodes.Bad_EncodingError, failure.getStatusCode().getValue());
  }

  // A wrong value cast inside an XML codec must surface even if a Binary retry would succeed.
  @Test
  void xmlCodecErrorsAreNotRetriedInBinary() throws Exception {
    manager.registerType(
        NodeIds.Range, new Range.Codec(), NodeIds.Range_Encoding_DefaultBinary, null, null);
    manager.registerType(
        NodeIds.Range, new XVType.Codec(), null, NodeIds.Range_Encoding_DefaultXml, null);

    try (var encoder = new OpcUaXmlEncoder(context)) {
      var failure =
          assertThrows(
              UaSerializationException.class,
              () -> encoder.encodeVariant("Test", new Variant(new Range(1.0, 2.0))));
      assertEquals(StatusCodes.Bad_EncodingError, failure.getStatusCode().getValue());
      assertInstanceOf(ClassCastException.class, failure.getCause());
    }
  }

  private static Stream<Arguments> binaryStructures() {
    DataTypeCodec binary = BinaryDataTypeCodec.from(new Range.Codec());
    var first = new Range(1.0, 2.0);
    var second = new Range(3.0, 4.0);

    return Stream.of(
        Arguments.of(
            "scalar, both ids", binary, NodeIds.Range_Encoding_DefaultXml, new Variant(first)),
        Arguments.of(
            "array, only Binary registered",
            new Range.Codec(),
            null,
            new Variant(new Range[] {first, second})),
        Arguments.of(
            "matrix, wrapped Binary codec",
            new XmlDataTypeCodec(binary, Map.of()),
            NodeIds.Range_Encoding_DefaultXml,
            new Variant(Matrix.ofStruct(new Range[][] {{first, second}}))));
  }
}
