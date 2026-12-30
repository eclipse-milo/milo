/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core.dtd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.buffer.Unpooled;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.eclipse.milo.opcua.sdk.core.dtd.generic.Struct;
import org.eclipse.milo.opcua.sdk.core.dtd.generic.StructCodec;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.ServerTable;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.OpcUaEncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.junit.jupiter.api.Test;
import org.opcfoundation.opcua.binaryschema.StructuredType;
import org.opcfoundation.opcua.binaryschema.TypeDictionary;

public class GenericBsdCodecTest extends AbstractBsdCodecTest {

  @Override
  protected BinaryDataTypeCodec createCodec(
      String namespaceUri, NodeId dataTypeId, NodeId encodingId, StructuredType structuredType) {

    return new StructCodec(namespaceUri, dataTypeId, encodingId, structuredType);
  }

  @Test
  public void testFoo() {
    Struct foo = Struct.builder("Foo").addMember("Bar", 0).addMember("Baz", "hello").build();

    BinaryDataTypeCodec codec = getCodec("Foo");

    assertRoundTrip("Foo", foo, codec);
  }

  @Test
  public void testOptionals_AllPresent() {
    Struct optionals =
        Struct.builder("Optionals")
            .addMember("OptionalInt32Specified", 1)
            .addMember("OptionalStringSpecified", 1)
            .addMember("Reserved1", 0)
            .addMember("OptionalInt32", 0)
            .addMember("OptionalString", "hello")
            .build();

    BinaryDataTypeCodec codec = getCodec("Optionals");

    assertRoundTrip("Optionals", optionals, codec);
  }

  @Test
  public void testOptionals_OnePresent() {
    Struct optionals =
        Struct.builder("Optionals")
            .addMember("OptionalInt32Specified", 1)
            .addMember("OptionalStringSpecified", 0)
            .addMember("Reserved1", 0)
            .addMember("OptionalInt32", 0)
            .build();

    BinaryDataTypeCodec codec = getCodec("Optionals");

    assertRoundTrip("Optionals", optionals, codec);
  }

  @Test
  public void testOptionals_NonePresent() {
    Struct optionals =
        Struct.builder("Optionals")
            .addMember("OptionalInt32Specified", 0)
            .addMember("OptionalStringSpecified", 0)
            .addMember("Reserved1", 0)
            .build();

    BinaryDataTypeCodec codec = getCodec("Optionals");

    assertRoundTrip("Optionals", optionals, codec);
  }

  @Test
  public void testArrayContainer() {
    Struct arrayContainer =
        Struct.builder("ArrayContainer")
            .addMember("IntArray", new Integer[] {1, 2, 3})
            .addMember("BitField", 0b10001111)
            .addMember("StringArray", new String[] {"hello", "world"})
            .build();

    BinaryDataTypeCodec codec = getCodec("ArrayContainer");

    assertRoundTrip("ArrayContainer", arrayContainer, codec);
  }

  // The length of an array is whatever the message says it is. The codec used to allocate an array
  // of that length before it had read a single element.
  @Test
  public void arrayLengthOverTheEncodingLimitsIsRefused() {
    var encoded = Unpooled.buffer().writeIntLE(EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE + 1);

    var exception =
        assertThrows(
            UaSerializationException.class, () -> decode(getCodec("ArrayContainer"), encoded));

    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, exception.getStatusCode().value());
  }

  @Test
  public void testNestedUaStruct() {
    Struct profilePoint =
        Struct.builder("ProfilePointStruct")
            .addMember("rangeXSpecified", 1)
            .addMember("rangeYSpecified", 0)
            .addMember("Reserved1", 0)
            .addMember("x", 1.0)
            .addMember("y", 2.0)
            .addMember("rangeX", new Range(3.0, 4.0))
            .build();

    BinaryDataTypeCodec codec = getCodec("ProfilePointStruct");

    assertRoundTrip("ProfilePointStruct", profilePoint, codec);
  }

  // Fixed-length BSD fields of zero-field structures consume no input bytes, so both a single large
  // fixed array and nested fixed arrays must be bounded by the per-decode zero-byte element budget,
  // and a fixed Length above Integer.MAX_VALUE must not truncate to a negative int.
  @Test
  public void zeroFieldBsdFixedLengthArraysExceedingBudgetAreRefused() throws Exception {
    String bsd =
        """
        <opc:TypeDictionary DefaultByteOrder="LittleEndian"
                            TargetNamespace="urn:milo:test:zero-byte-bsd"
                            xmlns:opc="http://opcfoundation.org/BinarySchema/"
                            xmlns:tns="urn:milo:test:zero-byte-bsd">
          <opc:StructuredType Name="Empty"/>
          <opc:StructuredType Name="SmallEmptyArray">
            <opc:Field Name="Items" TypeName="tns:Empty" Length="3"/>
          </opc:StructuredType>
          <opc:StructuredType Name="LargeEmptyArray">
            <opc:Field Name="Items" TypeName="tns:Empty" Length="20000"/>
          </opc:StructuredType>
          <opc:StructuredType Name="InnerEmpty">
            <opc:Field Name="Items" TypeName="tns:Empty" Length="200"/>
          </opc:StructuredType>
          <opc:StructuredType Name="OuterEmpty">
            <opc:Field Name="Inners" TypeName="tns:InnerEmpty" Length="200"/>
          </opc:StructuredType>
          <opc:StructuredType Name="OverflowLength">
            <opc:Field Name="Items" TypeName="tns:Empty" Length="3000000000"/>
          </opc:StructuredType>
        </opc:TypeDictionary>
        """;

    TypeDictionary dictionary =
        BsdParser.parse(new ByteArrayInputStream(bsd.getBytes(StandardCharsets.UTF_8)));
    var binaryDictionary = new BinaryDataTypeDictionary(dictionary);
    var dtm = new DefaultDataTypeManager();
    var namespaceTable = new NamespaceTable();
    var serverTable = new ServerTable();

    dictionary
        .getOpaqueTypeOrEnumeratedTypeOrStructuredType()
        .forEach(typeDescription -> {
          if (typeDescription instanceof StructuredType structuredType) {
            BinaryDataTypeCodec codec =
                createCodec(
                    "urn:milo:test:zero-byte-bsd",
                    NodeId.NULL_VALUE,
                    NodeId.NULL_VALUE,
                    structuredType);
            binaryDictionary.registerType(
                new BinaryDataTypeDictionary.BinaryType(
                    structuredType.getName(), NodeId.NULL_VALUE, NodeId.NULL_VALUE, codec));
          }
        });
    dtm.registerTypeDictionary(binaryDictionary);

    EncodingContext localContext =
        new EncodingContext() {
          @Override
          public DataTypeManager getDataTypeManager() {
            return dtm;
          }

          @Override
          public EncodingManager getEncodingManager() {
            return OpcUaEncodingManager.getInstance();
          }

          @Override
          public EncodingLimits getEncodingLimits() {
            return EncodingLimits.DEFAULT;
          }

          @Override
          public NamespaceTable getNamespaceTable() {
            return namespaceTable;
          }

          @Override
          public ServerTable getServerTable() {
            return serverTable;
          }
        };

    BinaryDataTypeCodec largeCodec =
        (BinaryDataTypeCodec) binaryDictionary.getCodec("LargeEmptyArray");
    UaSerializationException largeEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                largeCodec.decodeBinary(
                    localContext,
                    new OpcUaBinaryDecoder(localContext).setBuffer(Unpooled.EMPTY_BUFFER)));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, largeEx.getStatusCode().value());

    BinaryDataTypeCodec outerCodec = (BinaryDataTypeCodec) binaryDictionary.getCodec("OuterEmpty");
    UaSerializationException nestedEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                outerCodec.decodeBinary(
                    localContext,
                    new OpcUaBinaryDecoder(localContext).setBuffer(Unpooled.EMPTY_BUFFER)));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, nestedEx.getStatusCode().value());

    BinaryDataTypeCodec overflowCodec =
        (BinaryDataTypeCodec) binaryDictionary.getCodec("OverflowLength");
    UaSerializationException overflowEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                overflowCodec.decodeBinary(
                    localContext,
                    new OpcUaBinaryDecoder(localContext).setBuffer(Unpooled.EMPTY_BUFFER)));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, overflowEx.getStatusCode().value());

    // Control: a small zero-field fixed array still decodes and encodes on the same thread after
    // refusals, while encoding an over-budget zero-field BSD array is also rejected.
    BinaryDataTypeCodec smallCodec =
        (BinaryDataTypeCodec) binaryDictionary.getCodec("SmallEmptyArray");
    var decoded =
        (BsdStructWrapper<?>)
            smallCodec.decodeBinary(
                localContext,
                new OpcUaBinaryDecoder(localContext).setBuffer(Unpooled.EMPTY_BUFFER));
    var struct = (Struct) decoded.object();
    Object[] items = (Object[]) struct.getMember("Items").getValue();
    assertEquals(3, items.length);

    Object[] overLimitEmptyItems = new Object[16_385];
    Arrays.fill(overLimitEmptyItems, Struct.builder("EmptyStruct").build());
    var largeWrapper =
        new BsdStructWrapper<>(
            decoded.dataType(),
            Struct.builder("LargeEmptyArray").addMember("Items", overLimitEmptyItems).build());
    UaSerializationException encodeLargeEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                largeCodec.encodeBinary(
                    localContext,
                    new OpcUaBinaryEncoder(localContext).setBuffer(Unpooled.buffer()),
                    largeWrapper));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, encodeLargeEx.getStatusCode().value());

    var encodedSmall = Unpooled.buffer();
    try {
      smallCodec.encodeBinary(
          localContext, new OpcUaBinaryEncoder(localContext).setBuffer(encodedSmall), decoded);
      assertEquals(0, encodedSmall.readableBytes());
    } finally {
      encodedSmall.release();
    }
  }
}
