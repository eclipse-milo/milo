/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core.types;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.*;

import com.digitalpetri.opcua.test.types.ConcreteTestType;
import com.digitalpetri.opcua.test.types.ConcreteTestTypeEx;
import com.digitalpetri.opcua.test.types.StructWithAbstractArrayFields;
import com.digitalpetri.opcua.test.types.StructWithAbstractMatrixFields;
import com.digitalpetri.opcua.test.types.StructWithAbstractScalarFields;
import com.digitalpetri.opcua.test.types.StructWithBuiltinArrayFields;
import com.digitalpetri.opcua.test.types.StructWithBuiltinArrayFieldsEx;
import com.digitalpetri.opcua.test.types.StructWithBuiltinMatrixFields;
import com.digitalpetri.opcua.test.types.StructWithBuiltinMatrixFieldsEx;
import com.digitalpetri.opcua.test.types.StructWithBuiltinScalarFields;
import com.digitalpetri.opcua.test.types.StructWithBuiltinScalarFieldsEx;
import com.digitalpetri.opcua.test.types.StructWithOptionalArrayFields;
import com.digitalpetri.opcua.test.types.StructWithOptionalScalarFields;
import com.digitalpetri.opcua.test.types.StructWithStructureArrayFields;
import com.digitalpetri.opcua.test.types.StructWithStructureMatrixFields;
import com.digitalpetri.opcua.test.types.StructWithStructureScalarFields;
import com.digitalpetri.opcua.test.types.TestEnumType;
import com.digitalpetri.opcua.test.types.UnionOfArray;
import com.digitalpetri.opcua.test.types.UnionOfMatrix;
import com.digitalpetri.opcua.test.types.UnionOfScalar;
import java.io.StringReader;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.types.DynamicUnionType.UnionValue;
import org.eclipse.milo.opcua.sdk.core.types.codec.DynamicStructCodec;
import org.eclipse.milo.opcua.sdk.core.types.util.AbstractDataType;
import org.eclipse.milo.opcua.sdk.core.types.util.DynamicEncodingContext;
import org.eclipse.milo.opcua.sdk.core.types.util.StaticEncodingContext;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaDefaultXmlEncoding;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelExType;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelType;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.eclipse.milo.opcua.stack.core.types.structured.ThreeDVector;
import org.eclipse.milo.opcua.stack.core.types.structured.XVType;
import org.eclipse.milo.opcua.stack.core.util.Namespaces;
import org.eclipse.milo.opcua.stack.core.util.SecureXmlUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

class DynamicTypeSerializationTest {

  private static final DynamicEncodingContext dynamicEncodingContext = new DynamicEncodingContext();
  private static final StaticEncodingContext staticEncodingContext = new StaticEncodingContext();

  // A dynamic value shares its Java class with other structures. The XML schema also uses
  // ThreeDVector for the BrowseName "3DVector", so encoding the BrowseName alone is insufficient.
  @ParameterizedTest
  @MethodSource("standardStructures")
  void dynamicStructureUsesSchemaElementName(UaStructuredType value, String xmlName)
      throws Exception {
    DynamicEncodingContext context = standardStructureContext();
    var generated = new DefaultEncodingContext();

    ExtensionObject binary = ExtensionObject.encode(generated, value);
    var dynamic = assertInstanceOf(DynamicStructType.class, binary.decode(context));

    var encoding = OpcUaDefaultXmlEncoding.getInstance();
    var xml = assertInstanceOf(ExtensionObject.Xml.class, encoding.encode(context, dynamic));

    Element root =
        SecureXmlUtil.SHARED_DOCUMENT_BUILDER_FACTORY
            .newDocumentBuilder()
            .parse(new InputSource(new StringReader(xml.getBody().getFragmentOrEmpty())))
            .getDocumentElement();

    assertEquals(xmlName, root.getLocalName());
    assertEquals(Namespaces.OPC_UA_XSD, root.getNamespaceURI());
    assertEquals(value.getXmlEncodingId(), xml.getEncodingOrTypeId().expanded());
    assertEquals(value, encoding.decode(generated, xml));
  }

  static Stream<Arguments> standardStructures() {
    return Stream.of(
        Arguments.of(new XVType(1.5, 2.5f), "XVType"),
        Arguments.of(new ThreeDVector(1.0, 2.0, 3.0), "ThreeDVector"));
  }

  private static DynamicEncodingContext standardStructureContext() {
    var context = new DynamicEncodingContext();
    var vector =
        new AbstractDataType(
            NodeIds.ThreeDVector,
            new QualifiedName(0, "3DVector"),
            ThreeDVector.definition(context.namespaceTable),
            false) {
          @Override
          public NodeId getXmlEncodingId() {
            return NodeIds.ThreeDVector_Encoding_DefaultXml;
          }
        };
    context.dataTypeManager.registerType(
        vector.getNodeId(),
        new DynamicStructCodec(vector, context.dataTypeTree),
        NodeIds.ThreeDVector_Encoding_DefaultBinary,
        vector.getXmlEncodingId(),
        null);

    return context;
  }

  @Test
  void structWithScalarFields() {
    var struct =
        new StructWithBuiltinScalarFields(
            true,
            (byte) -11,
            ubyte(12),
            (short) -130,
            ushort(140),
            -1500,
            uint(1600),
            -17000L,
            ulong(18000L),
            19.25f,
            20.5d,
            "scalar",
            new DateTime(Instant.parse("2020-01-02T03:04:05Z")),
            UUID.fromString("12345678-1234-5678-9abc-123456789abc"),
            ByteString.of(new byte[] {21, 22}),
            XmlElement.of("<value>23</value>"),
            new NodeId(2, 24),
            new NodeId(3, 25).expanded(),
            new StatusCode(0x80000000L),
            new QualifiedName(4, "qualified"),
            LocalizedText.english("localized"),
            new DataValue(new Variant(26)),
            Variant.ofInt32(27));

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
    assertEquals(
        Set.of(
            "Boolean",
            "SByte",
            "Byte",
            "Int16",
            "UInt16",
            "Int32",
            "UInt32",
            "Int64",
            "UInt64",
            "Float",
            "Double",
            "String",
            "DateTime",
            "Guid",
            "ByteString",
            "XmlElement",
            "NodeId",
            "ExpandedNodeId",
            "StatusCode",
            "QualifiedName",
            "LocalizedText",
            "DataValue",
            "Variant"),
        decoded.getMembers().keySet());

    var members = new LinkedHashMap<String, Object>();
    members.put("Boolean", struct.getBoolean());
    members.put("SByte", struct.getSByte());
    members.put("Byte", struct.getByte());
    members.put("Int16", struct.getInt16());
    members.put("UInt16", struct.getUInt16());
    members.put("Int32", struct.getInt32());
    members.put("UInt32", struct.getUInt32());
    members.put("Int64", struct.getInt64());
    members.put("UInt64", struct.getUInt64());
    members.put("Float", struct.getFloat());
    members.put("Double", struct.getDouble());
    members.put("String", struct.getString());
    members.put("DateTime", struct.getDateTime());
    members.put("Guid", struct.getGuid());
    members.put("ByteString", struct.getByteString());
    members.put("XmlElement", struct.getXmlElement());
    members.put("NodeId", struct.getNodeId());
    members.put("ExpandedNodeId", struct.getExpandedNodeId());
    members.put("StatusCode", struct.getStatusCode());
    members.put("QualifiedName", struct.getQualifiedName());
    members.put("LocalizedText", struct.getLocalizedText());
    members.put("DataValue", struct.getDataValue());
    members.put("Variant", struct.getVariant());
    DynamicStructType expected = new DynamicStructType(decoded.getDataType(), members);

    assertEquals(expected, decoded);
  }

  @Test
  void structWithScalarFieldsEx() {
    var struct =
        new StructWithBuiltinScalarFieldsEx(
            false,
            (byte) 0,
            ubyte(0),
            (short) 0,
            ushort(0),
            0,
            uint(0),
            0L,
            ulong(0L),
            0.0f,
            0.0d,
            "",
            DateTime.MIN_DATE_TIME,
            UUID.fromString("00000000-0000-0000-0000-000000000000"),
            ByteString.of(new byte[] {0}),
            XmlElement.of(""),
            new NodeId(0, 0),
            ExpandedNodeId.NULL_VALUE,
            StatusCode.GOOD,
            new QualifiedName(0, ""),
            LocalizedText.NULL_VALUE,
            new DataValue(new Variant(0)),
            Variant.ofInt32(0),
            0.0,
            ApplicationType.Server,
            TestEnumType.A,
            new XVType(0.0d, 0.0f),
            new ConcreteTestType((short) 0, 0.0, "", false),
            UnionOfScalar.ofBoolean(false),
            UnionOfArray.ofBoolean(new Boolean[] {false, false}),
            AccessLevelType.of(),
            AccessRestrictionType.of(),
            AccessLevelExType.of(),
            ulong(0));

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);

    var members = new LinkedHashMap<String, Object>();
    members.put("Boolean", struct.getBoolean());
    members.put("SByte", struct.getSByte());
    members.put("Byte", struct.getByte());
    members.put("Int16", struct.getInt16());
    members.put("UInt16", struct.getUInt16());
    members.put("Int32", struct.getInt32());
    members.put("UInt32", struct.getUInt32());
    members.put("Int64", struct.getInt64());
    members.put("UInt64", struct.getUInt64());
    members.put("Float", struct.getFloat());
    members.put("Double", struct.getDouble());
    members.put("String", struct.getString());
    members.put("DateTime", struct.getDateTime());
    members.put("Guid", struct.getGuid());
    members.put("ByteString", struct.getByteString());
    members.put("XmlElement", struct.getXmlElement());
    members.put("NodeId", struct.getNodeId());
    members.put("ExpandedNodeId", struct.getExpandedNodeId());
    members.put("StatusCode", struct.getStatusCode());
    members.put("QualifiedName", struct.getQualifiedName());
    members.put("LocalizedText", struct.getLocalizedText());
    members.put("DataValue", struct.getDataValue());
    members.put("Variant", struct.getVariant());
    members.put("Duration", struct.getDuration());

    // Ideally we wouldn't just grab the same value decoded since it's the object we're testing but
    // these are difficult to construct right now without easy access to a corresponding DataType
    // for each field.
    members.put(
        "ApplicationType",
        new DynamicEnumType(
            DynamicEncodingContext.APPLICATION_TYPE_DATA_TYPE, ApplicationType.Server.getValue()));
    members.put("TestEnumType", new DynamicEnumType(dynamicEncodingContext.testEnumType, 0));
    members.put("XVType", decoded.getMembers().get("XVType"));
    members.put("ConcreteTestType", decoded.getMembers().get("ConcreteTestType"));
    members.put(
        "UnionOfScalar",
        DynamicUnionType.newInstance(
            dynamicEncodingContext.unionOfScalar, new UnionValue("Boolean", false)));
    members.put("UnionOfArray", decoded.getMembers().get("UnionOfArray"));
    members.put("OptionSetUI8", decoded.getMembers().get("OptionSetUI8"));
    members.put("OptionSetUI16", decoded.getMembers().get("OptionSetUI16"));
    members.put("OptionSetUI32", decoded.getMembers().get("OptionSetUI32"));
    members.put("OptionSetUI64", decoded.getMembers().get("OptionSetUI64"));

    DynamicStructType expected = new DynamicStructType(decoded.getDataType(), members);

    assertEquals(expected, decoded);
  }

  @Test
  void structWithArrayFields() {
    var struct =
        new StructWithBuiltinArrayFields(
            new Boolean[] {false, false},
            new Byte[] {0, 0},
            new UByte[] {ubyte(0), ubyte(0)},
            new Short[] {0, 0},
            new UShort[] {ushort(0), ushort(0)},
            new Integer[] {-31, 32},
            new UInteger[] {uint(0), uint(0)},
            new Long[] {0L, 0L},
            new ULong[] {ulong(0L), ulong(0L)},
            new Float[] {0.0f, 0.0f},
            new Double[] {0.0d, 0.0d},
            new String[] {"first", "second"},
            new DateTime[] {DateTime.MIN_DATE_TIME, DateTime.MIN_DATE_TIME},
            new UUID[] {
              UUID.fromString("00000000-0000-0000-0000-000000000000"),
              UUID.fromString("00000000-0000-0000-0000-000000000000")
            },
            new ByteString[] {ByteString.of(new byte[] {0}), ByteString.of(new byte[] {0})},
            new XmlElement[] {XmlElement.of(""), XmlElement.of("")},
            new NodeId[] {new NodeId(0, 0), new NodeId(0, 0)},
            new ExpandedNodeId[] {ExpandedNodeId.NULL_VALUE, ExpandedNodeId.NULL_VALUE},
            new StatusCode[] {StatusCode.GOOD, StatusCode.GOOD},
            new QualifiedName[] {new QualifiedName(0, ""), new QualifiedName(0, "")},
            new LocalizedText[] {LocalizedText.NULL_VALUE, LocalizedText.NULL_VALUE},
            new DataValue[] {new DataValue(new Variant(0)), new DataValue(new Variant(0))},
            new Variant[] {Variant.ofInt32(0), Variant.ofInt32(0)});

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
    assertEquals(
        Set.of(
            "Boolean",
            "SByte",
            "Byte",
            "Int16",
            "UInt16",
            "Int32",
            "UInt32",
            "Int64",
            "UInt64",
            "Float",
            "Double",
            "String",
            "DateTime",
            "Guid",
            "ByteString",
            "XmlElement",
            "NodeId",
            "ExpandedNodeId",
            "StatusCode",
            "QualifiedName",
            "LocalizedText",
            "DataValue",
            "Variant"),
        decoded.getMembers().keySet());
    assertMember(decoded, "Int32", struct.getInt32());
    assertMember(decoded, "String", struct.getString());
  }

  @Test
  void structWithArrayFieldsEx() {
    var struct =
        new StructWithBuiltinArrayFieldsEx(
            new Boolean[] {false, false},
            new Byte[] {0, 0},
            new UByte[] {ubyte(0), ubyte(0)},
            new Short[] {0, 0},
            new UShort[] {ushort(0), ushort(0)},
            new Integer[] {0, 0},
            new UInteger[] {uint(0), uint(0)},
            new Long[] {0L, 0L},
            new ULong[] {ulong(0L), ulong(0L)},
            new Float[] {0.0f, 0.0f},
            new Double[] {0.0d, 0.0d},
            new String[] {"", ""},
            new DateTime[] {DateTime.MIN_DATE_TIME, DateTime.MIN_DATE_TIME},
            new UUID[] {
              UUID.fromString("00000000-0000-0000-0000-000000000000"),
              UUID.fromString("00000000-0000-0000-0000-000000000000")
            },
            new ByteString[] {ByteString.of(new byte[] {0}), ByteString.of(new byte[] {0})},
            new XmlElement[] {XmlElement.of(""), XmlElement.of("")},
            new NodeId[] {new NodeId(0, 0), new NodeId(0, 0)},
            new ExpandedNodeId[] {ExpandedNodeId.NULL_VALUE, ExpandedNodeId.NULL_VALUE},
            new StatusCode[] {StatusCode.GOOD, StatusCode.GOOD},
            new QualifiedName[] {new QualifiedName(0, ""), new QualifiedName(0, "")},
            new LocalizedText[] {LocalizedText.NULL_VALUE, LocalizedText.NULL_VALUE},
            new DataValue[] {new DataValue(new Variant(0)), new DataValue(new Variant(0))},
            new Variant[] {Variant.ofInt32(0), Variant.ofInt32(0)},
            new Double[] {0.0, 0.0},
            new ApplicationType[] {ApplicationType.Server, ApplicationType.Client},
            new TestEnumType[] {TestEnumType.A, TestEnumType.B},
            new XVType[] {new XVType(0.0d, 0.0f), new XVType(0.0d, 0.0f)},
            new ConcreteTestType[] {
              new ConcreteTestType((short) 0, 0.0, "", false),
              new ConcreteTestType((short) 0, 0.0, "", false)
            },
            new UnionOfScalar[] {UnionOfScalar.ofBoolean(false), UnionOfScalar.ofByte(ubyte(0))},
            new UnionOfArray[] {
              UnionOfArray.ofBoolean(new Boolean[] {false, false}),
              UnionOfArray.ofSByte(new Byte[] {0, 0})
            },
            new AccessLevelType[] {AccessLevelType.of(), AccessLevelType.of()},
            new AccessRestrictionType[] {AccessRestrictionType.of(), AccessRestrictionType.of()},
            new AccessLevelExType[] {AccessLevelExType.of(), AccessLevelExType.of()},
            new ULong[] {ulong(0L), ulong(0L)});

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
  }

  @Test
  void structWithAbstractScalarFields() {
    var struct =
        new StructWithAbstractScalarFields(
            0,
            new ConcreteTestType((short) 0, 0.0, "", false),
            new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0)));

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
  }

  @Test
  void structWithAbstractArrayFields() {
    var struct =
        new StructWithAbstractArrayFields(
            new Integer[] {0, 0},
            new ConcreteTestType[] {
              new ConcreteTestType((short) 0, 0.0, "", false),
              new ConcreteTestType((short) 0, 0.0, "", false)
            },
            new ConcreteTestTypeEx[] {
              new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0)),
              new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0))
            });

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
  }

  @Test
  void structWithAbstractMatrixFields() {
    var struct =
        new StructWithAbstractMatrixFields(
            Matrix.ofInt32(new Integer[][] {{0, 0}, {0, 0}}),
            Matrix.ofStruct(
                new ConcreteTestType[][] {
                  {
                    new ConcreteTestType((short) 0, 0.0, "", false),
                    new ConcreteTestType((short) 0, 0.0, "", false)
                  },
                  {
                    new ConcreteTestType((short) 0, 0.0, "", false),
                    new ConcreteTestType((short) 0, 0.0, "", false)
                  }
                }),
            Matrix.ofStruct(
                new ConcreteTestTypeEx[][] {
                  {
                    new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0)),
                    new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0))
                  },
                  {
                    new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0)),
                    new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0))
                  }
                }));

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
  }

  @ParameterizedTest
  @MethodSource("structWithOptionalScalarFieldsProvider")
  void structWithOptionalScalarFields(StructWithOptionalScalarFields struct) {
    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
    assertMember(decoded, "String", struct.getString());
    assertOptionalMember(decoded, "OptionalString", struct.getOptionalString());
    assertMember(decoded, "Int32", struct.getInt32());
    assertOptionalMember(decoded, "OptionalInt32", struct.getOptionalInt32());
    assertMember(decoded, "Duration", struct.getDuration());
    assertOptionalMember(decoded, "OptionalDuration", struct.getOptionalDuration());
    assertEquals(
        struct.getOptionalConcreteTestType() != null,
        decoded.getMembers().containsKey("OptionalConcreteTestType"));
  }

  @ParameterizedTest
  @MethodSource("structWithOptionalArrayFieldsProvider")
  void structWithOptionalArrayFields(StructWithOptionalArrayFields struct) {
    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
    assertMember(decoded, "String", struct.getString());
    assertOptionalMember(decoded, "OptionalString", struct.getOptionalString());
    assertMember(decoded, "Int32", struct.getInt32());
    assertOptionalMember(decoded, "OptionalInt32", struct.getOptionalInt32());
    assertMember(decoded, "Duration", struct.getDuration());
    assertOptionalMember(decoded, "OptionalDuration", struct.getOptionalDuration());
    assertEquals(
        struct.getOptionalConcreteTestType() != null,
        decoded.getMembers().containsKey("OptionalConcreteTestType"));
  }

  @Test
  void structWithMatrixFields() {
    var struct =
        new StructWithBuiltinMatrixFields(
            Matrix.ofBoolean(new Boolean[][] {{false, false}, {false, false}}),
            Matrix.ofSByte(new Byte[][] {{0, 0}, {0, 0}}),
            Matrix.ofByte(new UByte[][] {{ubyte(0), ubyte(0)}, {ubyte(0), ubyte(0)}}),
            Matrix.ofInt16(new Short[][] {{0, 0}, {0, 0}}),
            Matrix.ofUInt16(new UShort[][] {{ushort(0), ushort(0)}, {ushort(0), ushort(0)}}),
            Matrix.ofInt32(new Integer[][] {{-31, 32}, {33, -34}}),
            Matrix.ofUInt32(new UInteger[][] {{uint(0), uint(0)}, {uint(0), uint(0)}}),
            Matrix.ofInt64(new Long[][] {{0L, 0L}, {0L, 0L}}),
            Matrix.ofUInt64(new ULong[][] {{ulong(0L), ulong(0L)}, {ulong(0L), ulong(0L)}}),
            Matrix.ofFloat(new Float[][] {{0.0f, 0.0f}, {0.0f, 0.0f}}),
            Matrix.ofDouble(new Double[][] {{0.0d, 0.0d}, {0.0d, 0.0d}}),
            Matrix.ofString(new String[][] {{"north", "east"}, {"south", "west"}}),
            Matrix.ofDateTime(
                new DateTime[][] {
                  {DateTime.MIN_DATE_TIME, DateTime.MIN_DATE_TIME},
                  {DateTime.MIN_DATE_TIME, DateTime.MIN_DATE_TIME}
                }),
            Matrix.ofGuid(
                new UUID[][] {
                  {
                    UUID.fromString("00000000-0000-0000-0000-000000000000"),
                    UUID.fromString("00000000-0000-0000-0000-000000000000")
                  },
                  {
                    UUID.fromString("00000000-0000-0000-0000-000000000000"),
                    UUID.fromString("00000000-0000-0000-0000-000000000000")
                  }
                }),
            Matrix.ofByteString(
                new ByteString[][] {
                  {ByteString.of(new byte[] {0}), ByteString.of(new byte[] {0})},
                  {ByteString.of(new byte[] {0}), ByteString.of(new byte[] {0})}
                }),
            Matrix.ofXmlElement(
                new XmlElement[][] {
                  {XmlElement.of(""), XmlElement.of("")},
                  {XmlElement.of(""), XmlElement.of("")}
                }),
            Matrix.ofNodeId(
                new NodeId[][] {
                  {new NodeId(0, 0), new NodeId(0, 0)},
                  {new NodeId(0, 0), new NodeId(0, 0)}
                }),
            Matrix.ofExpandedNodeId(
                new ExpandedNodeId[][] {
                  {ExpandedNodeId.NULL_VALUE, ExpandedNodeId.NULL_VALUE},
                  {ExpandedNodeId.NULL_VALUE, ExpandedNodeId.NULL_VALUE}
                }),
            Matrix.ofStatusCode(
                new StatusCode[][] {
                  {StatusCode.GOOD, StatusCode.GOOD},
                  {StatusCode.GOOD, StatusCode.GOOD}
                }),
            Matrix.ofQualifiedName(
                new QualifiedName[][] {
                  {new QualifiedName(0, ""), new QualifiedName(0, "")},
                  {new QualifiedName(0, ""), new QualifiedName(0, "")}
                }),
            Matrix.ofLocalizedText(
                new LocalizedText[][] {
                  {LocalizedText.NULL_VALUE, LocalizedText.NULL_VALUE},
                  {LocalizedText.NULL_VALUE, LocalizedText.NULL_VALUE}
                }),
            Matrix.ofDataValue(
                new DataValue[][] {
                  {new DataValue(new Variant(0)), new DataValue(new Variant(0))},
                  {new DataValue(new Variant(0)), new DataValue(new Variant(0))}
                }),
            Matrix.ofVariant(
                new Variant[][] {
                  {Variant.ofInt32(0), Variant.ofInt32(0)},
                  {Variant.ofInt32(0), Variant.ofInt32(0)}
                }));

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
    assertEquals(
        Set.of(
            "Boolean",
            "SByte",
            "Byte",
            "Int16",
            "UInt16",
            "Int32",
            "UInt32",
            "Int64",
            "UInt64",
            "Float",
            "Double",
            "String",
            "DateTime",
            "Guid",
            "ByteString",
            "XmlElement",
            "NodeId",
            "ExpandedNodeId",
            "StatusCode",
            "QualifiedName",
            "LocalizedText",
            "DataValue",
            "Variant"),
        decoded.getMembers().keySet());
    assertMember(decoded, "Int32", struct.getInt32());
    assertMember(decoded, "String", struct.getString());
  }

  @Test
  void structWithMatrixFieldsEx() {
    var struct =
        new StructWithBuiltinMatrixFieldsEx(
            Matrix.ofBoolean(new Boolean[][] {{false, false}, {false, false}}),
            Matrix.ofSByte(new Byte[][] {{0, 0}, {0, 0}}),
            Matrix.ofByte(new UByte[][] {{ubyte(0), ubyte(0)}, {ubyte(0), ubyte(0)}}),
            Matrix.ofInt16(new Short[][] {{0, 0}, {0, 0}}),
            Matrix.ofUInt16(new UShort[][] {{ushort(0), ushort(0)}, {ushort(0), ushort(0)}}),
            Matrix.ofInt32(new Integer[][] {{0, 0}, {0, 0}}),
            Matrix.ofUInt32(new UInteger[][] {{uint(0), uint(0)}, {uint(0), uint(0)}}),
            Matrix.ofInt64(new Long[][] {{0L, 0L}, {0L, 0L}}),
            Matrix.ofUInt64(new ULong[][] {{ulong(0L), ulong(0L)}, {ulong(0L), ulong(0L)}}),
            Matrix.ofFloat(new Float[][] {{0.0f, 0.0f}, {0.0f, 0.0f}}),
            Matrix.ofDouble(new Double[][] {{0.0d, 0.0d}, {0.0d, 0.0d}}),
            Matrix.ofString(new String[][] {{"", ""}, {"", ""}}),
            Matrix.ofDateTime(
                new DateTime[][] {
                  {DateTime.MIN_DATE_TIME, DateTime.MIN_DATE_TIME},
                  {DateTime.MIN_DATE_TIME, DateTime.MIN_DATE_TIME}
                }),
            Matrix.ofGuid(
                new UUID[][] {
                  {
                    UUID.fromString("00000000-0000-0000-0000-000000000000"),
                    UUID.fromString("00000000-0000-0000-0000-000000000000")
                  },
                  {
                    UUID.fromString("00000000-0000-0000-0000-000000000000"),
                    UUID.fromString("00000000-0000-0000-0000-000000000000")
                  }
                }),
            Matrix.ofByteString(
                new ByteString[][] {
                  {ByteString.of(new byte[] {0}), ByteString.of(new byte[] {0})},
                  {ByteString.of(new byte[] {0}), ByteString.of(new byte[] {0})}
                }),
            Matrix.ofXmlElement(
                new XmlElement[][] {
                  {XmlElement.of(""), XmlElement.of("")},
                  {XmlElement.of(""), XmlElement.of("")}
                }),
            Matrix.ofNodeId(
                new NodeId[][] {
                  {new NodeId(0, 0), new NodeId(0, 0)},
                  {new NodeId(0, 0), new NodeId(0, 0)}
                }),
            Matrix.ofExpandedNodeId(
                new ExpandedNodeId[][] {
                  {ExpandedNodeId.NULL_VALUE, ExpandedNodeId.NULL_VALUE},
                  {ExpandedNodeId.NULL_VALUE, ExpandedNodeId.NULL_VALUE}
                }),
            Matrix.ofStatusCode(
                new StatusCode[][] {
                  {StatusCode.GOOD, StatusCode.GOOD},
                  {StatusCode.GOOD, StatusCode.GOOD}
                }),
            Matrix.ofQualifiedName(
                new QualifiedName[][] {
                  {new QualifiedName(0, ""), new QualifiedName(0, "")},
                  {new QualifiedName(0, ""), new QualifiedName(0, "")}
                }),
            Matrix.ofLocalizedText(
                new LocalizedText[][] {
                  {LocalizedText.NULL_VALUE, LocalizedText.NULL_VALUE},
                  {LocalizedText.NULL_VALUE, LocalizedText.NULL_VALUE}
                }),
            Matrix.ofDataValue(
                new DataValue[][] {
                  {new DataValue(new Variant(0)), new DataValue(new Variant(0))},
                  {new DataValue(new Variant(0)), new DataValue(new Variant(0))}
                }),
            Matrix.ofVariant(
                new Variant[][] {
                  {Variant.ofInt32(0), Variant.ofInt32(0)},
                  {Variant.ofInt32(0), Variant.ofInt32(0)}
                }),
            Matrix.ofDouble(new Double[][] {{0.0, 0.0}, {0.0, 0.0}}),
            Matrix.ofEnum(
                new ApplicationType[][] {
                  {ApplicationType.Server, ApplicationType.Client},
                  {ApplicationType.Server, ApplicationType.Client}
                }),
            Matrix.ofEnum(
                new TestEnumType[][] {
                  {TestEnumType.A, TestEnumType.B},
                  {TestEnumType.A, TestEnumType.B}
                }),
            Matrix.ofStruct(
                new XVType[][] {
                  {new XVType(0.0d, 0.0f), new XVType(0.0d, 0.0f)},
                  {new XVType(0.0d, 0.0f), new XVType(0.0d, 0.0f)}
                }),
            Matrix.ofStruct(
                new ConcreteTestType[][] {
                  {
                    new ConcreteTestType((short) 0, 0.0, "", false),
                    new ConcreteTestType((short) 0, 0.0, "", false)
                  },
                  {
                    new ConcreteTestType((short) 0, 0.0, "", false),
                    new ConcreteTestType((short) 0, 0.0, "", false)
                  }
                }),
            Matrix.ofStruct(
                new UnionOfScalar[][] {
                  {UnionOfScalar.ofBoolean(false), UnionOfScalar.ofByte(ubyte(0))},
                  {UnionOfScalar.ofBoolean(false), UnionOfScalar.ofByte(ubyte(0))}
                }),
            Matrix.ofStruct(
                new UnionOfArray[][] {
                  {
                    UnionOfArray.ofBoolean(new Boolean[] {false, false}),
                    UnionOfArray.ofSByte(new Byte[] {0, 0})
                  },
                  {
                    UnionOfArray.ofBoolean(new Boolean[] {false, false}),
                    UnionOfArray.ofSByte(new Byte[] {0, 0})
                  }
                }),
            Matrix.ofOptionSetUI(
                new AccessLevelType[][] {
                  {AccessLevelType.of(), AccessLevelType.of()},
                  {AccessLevelType.of(), AccessLevelType.of()}
                }),
            Matrix.ofOptionSetUI(
                new AccessRestrictionType[][] {
                  {AccessRestrictionType.of(), AccessRestrictionType.of()},
                  {AccessRestrictionType.of(), AccessRestrictionType.of()}
                }),
            Matrix.ofOptionSetUI(
                new AccessLevelExType[][] {
                  {AccessLevelExType.of(), AccessLevelExType.of()},
                  {AccessLevelExType.of(), AccessLevelExType.of()}
                }),
            Matrix.ofUInt64(new ULong[][] {{ulong(0), ulong(0)}, {ulong(0), ulong(0)}}));

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
  }

  @Test
  void structWithStructureScalarFields() {
    var struct =
        new StructWithStructureScalarFields(
            ExtensionObject.encode(staticEncodingContext, new XVType(0.0d, 0.0f)),
            ExtensionObject.encode(
                staticEncodingContext, new ConcreteTestType((short) 0, 0.0, "", false)),
            ExtensionObject.encode(
                staticEncodingContext, new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0))));

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
  }

  @Test
  void eagerExtensionObjectDecodeHonorsMaxRecursionDepth() {
    var limitedEncodingContext =
        new DynamicEncodingContext() {
          @Override
          public EncodingLimits getEncodingLimits() {
            return new EncodingLimits(8196, 1, 65535, 4);
          }
        };

    ExtensionObject encoded1 = nestedStructWithStructureScalarFields(8);

    DynamicStructType decoded = (DynamicStructType) encoded1.decode(limitedEncodingContext);
    Object value = decoded.getMembers().get("Struct1");

    // The outermost structure is the first of MaxRecursionDepth structure levels, so one fewer
    // nested level is decoded eagerly and the next stays an ExtensionObject.
    int maxDepth = limitedEncodingContext.getEncodingLimits().getMaxRecursionDepth();
    for (int i = 0; i < maxDepth - 1; i++) {
      DynamicStructType nested = assertInstanceOf(DynamicStructType.class, value);
      value = nested.getMembers().get("Struct1");
    }

    assertInstanceOf(ExtensionObject.class, value);
  }

  @Test
  void structWithStructureArrayFields() {
    var xo1 = ExtensionObject.encode(staticEncodingContext, new XVType(0.0d, 0.0f));
    var xo2 =
        ExtensionObject.encode(
            staticEncodingContext, new ConcreteTestType((short) 0, 0.0, "", false));
    var xo3 =
        ExtensionObject.encode(
            staticEncodingContext, new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0)));
    var struct =
        new StructWithStructureArrayFields(
            new ExtensionObject[] {xo1, xo1},
            new ExtensionObject[] {xo2, xo2},
            new ExtensionObject[] {xo3, xo3});

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
  }

  @Test
  void structWithStructureMatrixFields() {
    var xo1 = ExtensionObject.encode(staticEncodingContext, new XVType(0.0d, 0.0f));
    var xo2 =
        ExtensionObject.encode(
            staticEncodingContext, new ConcreteTestType((short) 0, 0.0, "", false));
    var xo3 =
        ExtensionObject.encode(
            staticEncodingContext, new ConcreteTestTypeEx((short) 0, 0.0, "", false, uint(0)));
    var struct =
        new StructWithStructureMatrixFields(
            Matrix.ofExtensionObject(new ExtensionObject[][] {{xo1, xo1}, {xo1, xo1}}),
            Matrix.ofExtensionObject(new ExtensionObject[][] {{xo2, xo2}, {xo2, xo2}}),
            Matrix.ofExtensionObject(new ExtensionObject[][] {{xo3, xo3}, {xo3, xo3}}));

    var encoded1 = ExtensionObject.encode(staticEncodingContext, struct);
    DynamicStructType decoded = (DynamicStructType) encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
  }

  @ParameterizedTest
  @MethodSource("unionOfScalarProvider")
  void unionOfScalar(UnionOfScalar union) {
    var encoded1 = ExtensionObject.encode(staticEncodingContext, union);
    UaStructuredType decoded = encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
    String member =
        union.isBoolean() ? "Boolean" : union.isSByte() ? "SByte" : union.isByte() ? "Byte" : null;
    Object value =
        union.isBoolean()
            ? union.getBoolean()
            : union.isSByte() ? union.getSByte() : union.isByte() ? union.getByte() : null;
    var dynamicUnion = assertInstanceOf(DynamicUnionType.class, decoded);
    assertEquals(member != null, dynamicUnion.getValue().isPresent());
    if (member != null) {
      var actual = dynamicUnion.getValue().orElseThrow();
      assertEquals(member, actual.fieldName());
      assertTrue(Objects.deepEquals(value, actual.fieldValue()), "active union value");
    }
  }

  @ParameterizedTest
  @MethodSource("unionOfArrayProvider")
  void unionOfArray(UnionOfArray union) {
    var encoded1 = ExtensionObject.encode(staticEncodingContext, union);
    UaStructuredType decoded = encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
    String member =
        union.isBoolean() ? "Boolean" : union.isSByte() ? "SByte" : union.isByte() ? "Byte" : null;
    Object value =
        union.isBoolean()
            ? union.getBoolean()
            : union.isSByte() ? union.getSByte() : union.isByte() ? union.getByte() : null;
    var dynamicUnion = assertInstanceOf(DynamicUnionType.class, decoded);
    assertEquals(member != null, dynamicUnion.getValue().isPresent());
    if (member != null) {
      var actual = dynamicUnion.getValue().orElseThrow();
      assertEquals(member, actual.fieldName());
      assertTrue(Objects.deepEquals(value, actual.fieldValue()), "active union value");
    }
  }

  @ParameterizedTest
  @MethodSource("unionOfMatrixProvider")
  void unionOfMatrix(UnionOfMatrix union) {
    var encoded1 = ExtensionObject.encode(staticEncodingContext, union);
    UaStructuredType decoded = encoded1.decode(dynamicEncodingContext);
    var encoded2 = ExtensionObject.encode(dynamicEncodingContext, decoded);

    assertEquals(encoded1, encoded2);
    String member =
        union.isBoolean() ? "Boolean" : union.isSByte() ? "SByte" : union.isByte() ? "Byte" : null;
    Object value =
        union.isBoolean()
            ? union.getBoolean()
            : union.isSByte() ? union.getSByte() : union.isByte() ? union.getByte() : null;
    var dynamicUnion = assertInstanceOf(DynamicUnionType.class, decoded);
    assertEquals(member != null, dynamicUnion.getValue().isPresent());
    if (member != null) {
      var actual = dynamicUnion.getValue().orElseThrow();
      assertEquals(member, actual.fieldName());
      assertTrue(Objects.deepEquals(value, actual.fieldValue()), "active union value");
    }
  }

  private ExtensionObject nestedStructWithStructureScalarFields(int depth) {
    ExtensionObject leaf = ExtensionObject.encode(staticEncodingContext, new XVType(0.0d, 0.0f));
    ExtensionObject nested = depth > 0 ? nestedStructWithStructureScalarFields(depth - 1) : leaf;

    return ExtensionObject.encode(
        staticEncodingContext, new StructWithStructureScalarFields(nested, leaf, leaf));
  }

  private static Stream<Arguments> structWithOptionalScalarFieldsProvider() {
    return Stream.of(
        // An omitted earlier optional field must not shift a later field's wire mask bit.
        Arguments.of(
            new StructWithOptionalScalarFields(
                "required",
                null,
                1,
                7,
                2.0,
                null,
                new ConcreteTestType((short) 0, 0.0, "", false),
                null)),
        Arguments.of(
            new StructWithOptionalScalarFields(
                "required",
                "present",
                1,
                null,
                2.0,
                3.0,
                new ConcreteTestType((short) 0, 0.0, "", false),
                null)),
        Arguments.of(
            new StructWithOptionalScalarFields(
                "",
                "",
                0,
                0,
                0.0,
                0.0,
                new ConcreteTestType((short) 0, 0.0, "", false),
                new ConcreteTestType((short) 0, 0.0, "", false))),
        Arguments.of(
            new StructWithOptionalScalarFields(
                "",
                null,
                0,
                null,
                0.0,
                null,
                new ConcreteTestType((short) 0, 0.0, "", false),
                null)));
  }

  private static Stream<Arguments> structWithOptionalArrayFieldsProvider() {
    return Stream.of(
        // Sparse optional arrays use the same mask positions as the declared field order.
        Arguments.of(
            new StructWithOptionalArrayFields(
                new Integer[] {1},
                null,
                new String[] {"required"},
                new String[] {"present"},
                new Double[] {2.0},
                null,
                new ConcreteTestType[0],
                null)),
        Arguments.of(
            new StructWithOptionalArrayFields(
                new Integer[] {0, 0},
                new Integer[] {0, 0},
                new String[] {"", ""},
                new String[] {"", ""},
                new Double[] {0.0, 0.0},
                new Double[] {0.0, 0.0},
                new ConcreteTestType[] {
                  new ConcreteTestType((short) 0, 0.0, "", false),
                  new ConcreteTestType((short) 0, 0.0, "", false)
                },
                new ConcreteTestType[] {
                  new ConcreteTestType((short) 0, 0.0, "", false),
                  new ConcreteTestType((short) 0, 0.0, "", false)
                })),
        Arguments.of(
            new StructWithOptionalArrayFields(
                new Integer[] {0, 0},
                null,
                new String[] {"", ""},
                null,
                new Double[] {0.0, 0.0},
                null,
                new ConcreteTestType[] {
                  new ConcreteTestType((short) 0, 0.0, "", false),
                  new ConcreteTestType((short) 0, 0.0, "", false)
                },
                null)));
  }

  private static Stream<Arguments> unionOfScalarProvider() {
    return Stream.of(
        Arguments.of(UnionOfScalar.ofBoolean(true)),
        Arguments.of(UnionOfScalar.ofSByte((byte) -42)),
        Arguments.of(UnionOfScalar.ofByte(ubyte(43))),
        Arguments.of(UnionOfScalar.ofNull()));
  }

  private static Stream<Arguments> unionOfArrayProvider() {
    return Stream.of(
        Arguments.of(UnionOfArray.ofSByte(new Byte[] {-42, 43})),
        Arguments.of(UnionOfArray.ofBoolean(new Boolean[] {true, false})),
        Arguments.of(UnionOfArray.ofNull()));
  }

  private static Stream<Arguments> unionOfMatrixProvider() {
    return Stream.of(
        Arguments.of(UnionOfMatrix.ofSByte(Matrix.ofSByte(new Byte[][] {{-42, 43}, {44, -45}}))),
        Arguments.of(
            UnionOfMatrix.ofBoolean(
                Matrix.ofBoolean(new Boolean[][] {{true, false}, {false, true}}))),
        Arguments.of(UnionOfMatrix.ofNull()));
  }

  private static void assertMember(DynamicStructType decoded, String name, Object expected) {
    assertTrue(decoded.getMembers().containsKey(name), "missing field " + name);
    Object actual = decoded.getMembers().get(name);
    if (expected instanceof Matrix matrix) {
      var decodedMatrix = assertInstanceOf(Matrix.class, actual);
      assertArrayEquals(
          matrix.getDimensions(), decodedMatrix.getDimensions(), name + " dimensions");
      assertTrue(
          Objects.deepEquals(matrix.getElements(), decodedMatrix.getElements()),
          name + " elements");
    } else {
      assertTrue(Objects.deepEquals(expected, actual), name + " value");
    }
  }

  private static void assertOptionalMember(
      DynamicStructType decoded, String name, Object expected) {
    assertEquals(expected != null, decoded.getMembers().containsKey(name), name + " presence");
    if (expected != null) assertMember(decoded, name, expected);
  }
}
