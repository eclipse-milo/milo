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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import jakarta.xml.bind.JAXBException;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.ServerTable;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.OpcUaEncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeDictionary;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.opcfoundation.opcua.binaryschema.StructuredType;
import org.opcfoundation.opcua.binaryschema.TypeDictionary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class AbstractBsdCodecTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(AbstractBsdCodecTest.class);

  private static final String BSD_CODEC_TEST_NAMESPACE = "https://github.com/eclipse-milo/milo";

  private final DataTypeManager dataTypeManager = new DefaultDataTypeManager();
  private final EncodingManager encodingManager = OpcUaEncodingManager.getInstance();
  private final NamespaceTable namespaceTable = new NamespaceTable();
  private final ServerTable serverTable = new ServerTable();

  private final EncodingContext context =
      new EncodingContext() {

        @Override
        public DataTypeManager getDataTypeManager() {
          return dataTypeManager;
        }

        @Override
        public EncodingManager getEncodingManager() {
          return encodingManager;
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

  @BeforeAll
  void setUp() throws JAXBException {
    new BinaryDataTypeDictionaryInitializer().initialize(namespaceTable, dataTypeManager);

    TypeDictionary typeDictionary =
        BsdParser.parse(
            getClass().getClassLoader().getResourceAsStream("dictionaries/BsdParserTest.bsd.xml"));

    var binaryDictionary = new BinaryDataTypeDictionary(typeDictionary);

    typeDictionary
        .getOpaqueTypeOrEnumeratedTypeOrStructuredType()
        .forEach(typeDescription -> {
          if (typeDescription instanceof StructuredType structuredType) {
            BinaryDataTypeCodec codec =
                createCodec(
                    BSD_CODEC_TEST_NAMESPACE, NodeId.NULL_VALUE, NodeId.NULL_VALUE, structuredType);

            binaryDictionary.registerType(
                new BinaryDataTypeDictionary.BinaryType(
                    structuredType.getName(), NodeId.NULL_VALUE, NodeId.NULL_VALUE, codec));
          }
        });

    dataTypeManager.registerTypeDictionary(binaryDictionary);

    binaryDictionary
        .getTypes()
        .forEach(type ->
            dataTypeManager.registerType(
                type.getDataTypeId(), type.getCodec(), type.getEncodingId(), null, null));
  }

  protected abstract BinaryDataTypeCodec createCodec(
      String namespaceUri, NodeId dataTypeId, NodeId encodingId, StructuredType structuredType);

  protected BinaryDataTypeCodec getCodec(String name) {
    DataTypeDictionary dictionary = dataTypeManager.getTypeDictionary(BSD_CODEC_TEST_NAMESPACE);
    assertNotNull(dictionary);
    DataTypeCodec codec = dictionary.getCodec(name);
    assertNotNull(codec);
    return (BinaryDataTypeCodec) codec;
  }

  protected void assertRoundTrip(String type, Object originalValue, BinaryDataTypeCodec codec) {
    LOGGER.debug("--- assertRoundTrip Type: {} ---", type);

    LOGGER.debug("originalValue:\t{}", originalValue);
    ByteBuf buffer = Unpooled.buffer();
    try {
      codec.encodeBinary(
          context, new OpcUaBinaryEncoder(context).setBuffer(buffer), wrap(type, originalValue));

      LOGGER.debug("encodedValue:\t{}", ByteBufUtil.hexDump(buffer));

      Object decodedValue =
          codec.decodeBinary(context, new OpcUaBinaryDecoder(context).setBuffer(buffer));
      assertEquals(0, buffer.readableBytes(), "decoder must consume the complete structure");
      assertEquals(originalValue.getClass(), unwrap(decodedValue).getClass());
      assertEquals(originalValue, unwrap(decodedValue));
      LOGGER.debug("decodedValue:\t{}", decodedValue);
    } finally {
      buffer.release();
    }
  }

  /** Decode {@code encoded} with {@code codec}, using the default {@link EncodingLimits}. */
  protected void decode(BinaryDataTypeCodec codec, ByteBuf encoded) {
    codec.decodeBinary(context, new OpcUaBinaryDecoder(context).setBuffer(encoded));
  }

  private UaStructuredType wrap(String type, Object value) {
    DataTypeDictionary dictionary = dataTypeManager.getTypeDictionary(BSD_CODEC_TEST_NAMESPACE);
    assertNotNull(dictionary);
    DataTypeDictionary.Type t = dictionary.getType(type);
    assertNotNull(t);
    BsdDataType dataType = new BsdDataType(type, t.getDataTypeId(), t.getEncodingId());
    return new BsdStructWrapper<>(dataType, value);
  }

  private static Object unwrap(Object value) {
    return value instanceof BsdStructWrapper<?> w ? w.object() : value;
  }
}
