/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.sdk.core.types.json;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.StringWriter;
import org.eclipse.milo.opcua.sdk.core.types.DynamicOptionSetType;
import org.eclipse.milo.opcua.sdk.core.types.codec.DynamicCodecFactory;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaXmlEncoder;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.junit.jupiter.api.Test;

/**
 * Part 3 §8.40 names the OptionSet fields {@code Value} and {@code ValidBits}, and Part 6 §5.3.5
 * and §5.4.6 name XML elements and JSON members after them. UA Binary carries no field names, so
 * only these encodings show a wrong name. The dynamic codec once wrote {@code Valid}: its own JSON
 * decoder rejected the output, and its XML decoder returned null for both fields.
 */
class DynamicOptionSetFieldNameTest {

  private static final EncodingContext CONTEXT = DefaultEncodingContext.INSTANCE;

  private static final ByteString VALUE = ByteString.of(new byte[] {0x03, 0x01});
  private static final ByteString VALID_BITS = ByteString.of(new byte[] {0x0F, 0x03});

  private final DataType dataType = optionSetDataType();
  private final DataTypeCodec codec =
      DynamicCodecFactory.create(dataType, mock(DataTypeTree.class));
  private final DynamicOptionSetType optionSet =
      new DynamicOptionSetType(dataType, VALUE, VALID_BITS);

  @Test
  void jsonNamesValueAndValidBitsAndRoundTrips() {
    var writer = new StringWriter();
    new OpcUaJsonEncoder(CONTEXT, writer).encodeStruct(null, optionSet, codec);
    String json = writer.toString();

    assertEquals("{\"Value\":\"AwE=\",\"ValidBits\":\"DwM=\"}", json);

    var decoded =
        (DynamicOptionSetType) new OpcUaJsonDecoder(CONTEXT, json).decodeStruct(null, codec);
    assertEquals(VALUE, decoded.getValue());
    assertEquals(VALID_BITS, decoded.getValidBits());
  }

  @Test
  void xmlNamesValueAndValidBitsAndRoundTrips() throws Exception {
    var writer = new StringWriter();
    new OpcUaXmlEncoder(CONTEXT, writer).encodeStruct("Flags", optionSet, codec);
    String xml = writer.toString();

    assertTrue(xml.contains("<uax:Value>AwE=</uax:Value><uax:ValidBits>DwM=</uax:ValidBits>"), xml);

    try (var decoder = new OpcUaXmlDecoder(CONTEXT, xml)) {
      var decoded = (DynamicOptionSetType) decoder.decodeStruct("Flags", codec);
      assertEquals(VALUE, decoded.getValue());
      assertEquals(VALID_BITS, decoded.getValidBits());
    }
  }

  private static DataType optionSetDataType() {
    var definition =
        new EnumDefinition(
            new EnumField[] {
              new EnumField(0L, null, null, "Bit0"), new EnumField(1L, null, null, "Bit1")
            });

    DataType dataType = mock(DataType.class);
    when(dataType.getNodeId()).thenReturn(new NodeId(0, 99001));
    when(dataType.getBrowseName()).thenReturn(new QualifiedName(0, "Flags"));
    when(dataType.getDataTypeDefinition()).thenReturn(definition);
    return dataType;
  }
}
