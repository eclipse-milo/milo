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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.digitalpetri.opcua.test.types.ConcreteTestType;
import com.digitalpetri.opcua.test.types.ConcreteTestTypeEx;
import com.digitalpetri.opcua.test.types.StructWithStructureScalarFields;
import org.eclipse.milo.opcua.sdk.core.types.util.DynamicEncodingContext;
import org.eclipse.milo.opcua.sdk.core.types.util.StaticEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaDefaultXmlEncoding;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Test;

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
