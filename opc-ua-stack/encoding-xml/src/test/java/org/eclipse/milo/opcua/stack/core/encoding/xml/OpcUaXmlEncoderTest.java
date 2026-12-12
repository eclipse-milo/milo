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

import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmlunit.builder.DiffBuilder;
import org.xmlunit.diff.Diff;

class OpcUaXmlEncoderTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(OpcUaXmlEncoderTest.class);

  private static final boolean DEBUG = false;

  EncodingContext context = new DefaultEncodingContext();

  @ParameterizedTest
  @ValueSource(ints = {128, 129})
  void nestedDiagnosticInfo(int depth) throws Exception {
    var nested = createNestedDiagnosticInfo(depth);

    try (var encoder = new OpcUaXmlEncoder(context)) {
      if (depth <= encoder.getEncodingContext().getEncodingLimits().getMaxRecursionDepth()) {
        assertDoesNotThrow(() -> encoder.encodeDiagnosticInfo("Test", nested));
      } else {
        assertThrows(
            UaSerializationException.class, () -> encoder.encodeDiagnosticInfo("Test", nested));
      }
    }
  }

  @Test
  void nullVariant() throws Exception {
    String actual;

    try (var encoder = new OpcUaXmlEncoder(context)) {
      encoder.encodeVariant("Test", Variant.NULL_VALUE);

      actual = encoder.getOutputString();
    }

    var expected =
"""
<Test xmlns:uax="http://opcfoundation.org/UA/2008/02/Types.xsd"
  xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
  <uax:Value xsi:nil="true" />
</Test>
""";

    Diff diff = DiffBuilder.compare(expected).withTest(actual).ignoreWhitespace().build();

    maybePrintXml(diff, expected, actual);

    assertFalse(diff.hasDifferences(), diff.toString());
  }

  // A codec written for UA Binary alone, like dtd-core's BinaryDataTypeCodec, casts the encoder it
  // is given, so it fails in XML with a ClassCastException. A structure it encodes keeps its
  // Default Binary body, which an XML ExtensionObject can also carry.
  @Test
  void wrapsStructureInBinaryWhenItsCodecWritesOnlyBinary() throws Exception {
    var codec = new Range.Codec();
    DataTypeCodec binaryOnly =
        new DataTypeCodec() {
          @Override
          public Class<?> getType() {
            return Range.class;
          }

          @Override
          public UaStructuredType decode(EncodingContext context, UaDecoder decoder) {
            return codec.decode(context, (OpcUaBinaryDecoder) decoder);
          }

          @Override
          public void encode(EncodingContext context, UaEncoder encoder, UaStructuredType value) {
            codec.encode(context, (OpcUaBinaryEncoder) encoder, value);
          }
        };

    var manager = new DefaultDataTypeManager();
    manager.registerType(
        new NodeId(0, 884), binaryOnly, new NodeId(0, 886), new NodeId(0, 885), null);
    var localContext =
        new DefaultEncodingContext() {
          @Override
          public DataTypeManager getDataTypeManager() {
            return manager;
          }
        };

    var range = new Range(5.0, 6.0);
    try (var encoder = new OpcUaXmlEncoder(localContext)) {
      assertEquals(ExtensionObject.encode(localContext, range), encoder.wrapStructure(range));
    }
  }

  /**
   * Prints the expected and actual XML if there are differences or if DEBUG is enabled.
   *
   * @param diff the Diff object containing the differences.
   * @param expected the expected XML string.
   * @param actual the actual XML string.
   */
  static void maybePrintXml(Diff diff, String expected, String actual) {
    if (diff.hasDifferences() || DEBUG) {
      LOGGER.debug("Expected:\n{}", expected);
      LOGGER.debug("Actual:\n{}", actual);
    }
  }

  /**
   * Creates a nested DiagnosticInfo structure with the specified recursion depth.
   *
   * <p>The innermost DiagnosticInfo has no InnerDiagnosticInfo. {@link DiagnosticInfo#NULL_VALUE}
   * there would be written, and counted, as one more level.
   *
   * @param depth the recursion depth for nesting DiagnosticInfo objects.
   * @return a DiagnosticInfo object with nested innerDiagnosticInfo up to the specified depth.
   */
  private static DiagnosticInfo createNestedDiagnosticInfo(int depth) {
    if (depth <= 0) {
      return null;
    }

    return new DiagnosticInfo(
        depth,
        depth * 10,
        depth * 100,
        depth * 1000,
        "Additional info at depth " + depth,
        StatusCode.GOOD,
        createNestedDiagnosticInfo(depth - 1));
  }
}
