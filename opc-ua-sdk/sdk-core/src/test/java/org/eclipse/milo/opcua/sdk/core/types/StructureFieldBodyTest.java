/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core.types;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.digitalpetri.opcua.test.types.ConcreteTestType;
import com.digitalpetri.opcua.test.types.ConcreteTestTypeEx;
import com.digitalpetri.opcua.test.types.StructWithStructureArrayFields;
import com.digitalpetri.opcua.test.types.StructWithStructureScalarFields;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.eclipse.milo.opcua.sdk.core.types.util.DynamicEncodingContext;
import org.eclipse.milo.opcua.sdk.core.types.util.StaticEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonEncoder.Encoding;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaDefaultXmlEncoding;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A dynamic structure holds the values of its Structure fields decoded, so its codec must wrap them
 * again when encoding. Each encoding must get the value in its own format, not as a UA Binary body.
 */
class StructureFieldBodyTest {

  private static final DynamicEncodingContext dynamicContext = new DynamicEncodingContext();
  private static final StaticEncodingContext staticContext = new StaticEncodingContext();

  private static final String NSU = "nsu=https://github.com/digitalpetri/DataTypeTest;";

  private final UaStructuredType[] members = {
    new ConcreteTestType((short) 3, 4.0, "five", true),
    new ConcreteTestTypeEx((short) 6, 7.0, null, false, uint(9)),
    new ConcreteTestType((short) 0, 0.0, null, false)
  };

  private final NodeId typeId = dynamicContext.structWithStructureScalarFields.getNodeId();

  // JSON writes the fields as native bodies (OPC 10000-6 §5.4.2.16), not base64 UA Binary, and
  // both dynamic and generated codecs decode them back.
  @Test
  void jsonWritesStructureFieldsAsNativeBodies() throws Exception {
    DynamicStructType decoded = decodedDynamically();

    String json;
    try (var encoder = new OpcUaJsonEncoder(dynamicContext)) {
      encoder.encodeStruct(null, decoded, typeId);
      json = encoder.getOutputString();
    }

    assertEquals(
        "{\"Struct1\":{\"UaTypeId\":\""
            + NSU
            + "i=3006\",\"Int16Field\":3,\"DoubleField\":4.0,\"StringField\":\"five\","
            + "\"BooleanField\":true},"
            + "\"Struct2\":{\"UaTypeId\":\""
            + NSU
            + "i=3009\",\"Int16Field\":6,\"DoubleField\":7.0,\"UInt32Field\":9},"
            + "\"Struct3\":{\"UaTypeId\":\""
            + NSU
            + "i=3006\"}}",
        json);

    var dynamicDecoder = new OpcUaJsonDecoder(dynamicContext, json);
    assertEquals(decoded, dynamicDecoder.decodeStruct(null, typeId));

    var staticDecoder = new OpcUaJsonDecoder(staticContext, json);
    var decodedStatically =
        assertInstanceOf(
            StructWithStructureScalarFields.class, staticDecoder.decodeStruct(null, typeId));
    assertEquals(members[0], decodedStatically.getStruct1().decode(staticContext));
    assertEquals(members[1], decodedStatically.getStruct2().decode(staticContext));
    assertEquals(members[2], decodedStatically.getStruct3().decode(staticContext));
  }

  // XML writes the fields as XML bodies under their XML encoding ids, as the generated codec writes
  // them when its ExtensionObjects hold XML bodies.
  @Test
  void xmlWritesStructureFieldsAsXmlBodies() throws Exception {
    DynamicStructType decoded = decodedDynamically();

    String xml;
    try (var encoder = new OpcUaXmlEncoder(dynamicContext)) {
      encoder.encodeStruct("StructWithStructureScalarFields", decoded, typeId);
      xml = encoder.getOutputString();
    }

    var withXmlBodies =
        new StructWithStructureScalarFields(
            ExtensionObject.encode(
                staticContext, members[0], OpcUaDefaultXmlEncoding.getInstance()),
            ExtensionObject.encode(
                staticContext, members[1], OpcUaDefaultXmlEncoding.getInstance()),
            ExtensionObject.encode(
                staticContext, members[2], OpcUaDefaultXmlEncoding.getInstance()));
    try (var encoder = new OpcUaXmlEncoder(staticContext)) {
      encoder.encodeStruct("StructWithStructureScalarFields", withXmlBodies, typeId);
      assertEquals(encoder.getOutputString(), xml);
    }

    try (var decoder = new OpcUaXmlDecoder(dynamicContext, xml)) {
      assertEquals(decoded, decoder.decodeStruct(null, typeId));
    }
  }

  // A structure decoded only to be written again must keep the ExtensionObjects in its fields as
  // read. The dynamic codec decodes them eagerly, and the XML decoder fills a body it can't read
  // with defaults, so <foo>bar</foo> under ConcreteTestType's XML encoding id lost its content in
  // JSON. The JSON body must then go back to Binary or XML as a body of that format (OPC 10000-6
  // §5.2.2.15), not as the JSON text under encoding byte 1.
  @ParameterizedTest
  @CsvSource({"COMPACT, Binary", "COMPACT, XML", "VERBOSE, Binary", "VERBOSE, XML"})
  void nestedXmlBodiesSurviveJsonRoundTrip(Encoding mode, String format) throws Exception {
    NodeId xmlEncodingId =
        ConcreteTestType.XML_ENCODING_ID.toNodeIdOrThrow(staticContext.getNamespaceTable());
    var foo = ExtensionObject.of(new XmlElement("<foo>bar</foo>"), xmlEncodingId);
    var generated = new StructWithStructureScalarFields(foo, foo, foo);

    String json;
    try (var encoder = new OpcUaJsonEncoder(dynamicContext)) {
      encoder.setEncoding(mode);
      encoder.encodeExtensionObject(null, ExtensionObject.encode(staticContext, generated));
      json = encoder.getOutputString();
    }

    var decoder = new OpcUaJsonDecoder(dynamicContext, json);
    decoder.setEncoding(mode);
    ExtensionObject read = decoder.decodeExtensionObject(null);

    assertEquals(generated, writeAndRead(format, read).decode(staticContext));
  }

  // The dynamic codec holds a null element of a Structure array as the null ExtensionObject. JSON
  // writes array elements that are null as JSON null in both modes (OPC 10000-6 §5.4.5); it
  // refused this one as an ExtensionObject with an unresolved data type.
  @ParameterizedTest
  @EnumSource(Encoding.class)
  void jsonWritesNullStructureArrayElementsAsNull(Encoding mode) throws Exception {
    ExtensionObject[] withNull = {ExtensionObject.encode(staticContext, members[0]), null};
    var generated = new StructWithStructureArrayFields(withNull, null, null);
    var decoded =
        (DynamicStructType) ExtensionObject.encode(staticContext, generated).decode(dynamicContext);
    NodeId arrayTypeId = dynamicContext.structWithStructureArrayFields.getNodeId();

    String json;
    try (var encoder = new OpcUaJsonEncoder(dynamicContext)) {
      encoder.setEncoding(mode);
      encoder.encodeStruct(null, decoded, arrayTypeId);
      json = encoder.getOutputString();
    }

    var decoder = new OpcUaJsonDecoder(dynamicContext, json);
    decoder.setEncoding(mode);
    var read = (DynamicStructType) decoder.decodeStruct(null, arrayTypeId);
    assertArrayEquals(
        (Object[]) decoded.getMembers().get("Struct1"),
        (Object[]) read.getMembers().get("Struct1"));
  }

  /** Write an ExtensionObject with the Binary or XML encoder, and read it back. */
  private static ExtensionObject writeAndRead(String format, ExtensionObject value)
      throws Exception {

    if (format.equals("Binary")) {
      ByteBuf buffer = Unpooled.buffer();
      new OpcUaBinaryEncoder(dynamicContext).setBuffer(buffer).encodeExtensionObject(value);

      return new OpcUaBinaryDecoder(dynamicContext).setBuffer(buffer).decodeExtensionObject(null);
    } else {
      String xml;
      try (var encoder = new OpcUaXmlEncoder(dynamicContext)) {
        encoder.encodeExtensionObject("Value", value);
        xml = encoder.getOutputString();
      }

      try (var decoder = new OpcUaXmlDecoder(dynamicContext, xml)) {
        return decoder.decodeExtensionObject("Value");
      }
    }
  }

  private DynamicStructType decodedDynamically() {
    var generated =
        new StructWithStructureScalarFields(
            ExtensionObject.encode(staticContext, members[0]),
            ExtensionObject.encode(staticContext, members[1]),
            ExtensionObject.encode(staticContext, members[2]));

    var decoded =
        (DynamicStructType) ExtensionObject.encode(staticContext, generated).decode(dynamicContext);
    assertInstanceOf(DynamicStructType.class, decoded.getMembers().get("Struct1"));

    return decoded;
  }
}
