/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class OpcUaJsonDecoderNestingDepthTest {

  private static final EncodingContext UNLIMITED =
      new DefaultEncodingContext() {
        @Override
        public EncodingLimits getEncodingLimits() {
          return new EncodingLimits(
              EncodingLimits.DEFAULT_MAX_CHUNK_SIZE,
              EncodingLimits.DEFAULT_MAX_CHUNK_COUNT,
              EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE,
              Integer.MAX_VALUE);
        }
      };

  // OPC 10000-6 5.1.8 and 5.1.9 require decoders to read at least 100 nesting levels and to refuse
  // more than they support. The JSON decoder counts levels as OpcUaBinaryDecoder does, a Variant,
  // DiagnosticInfo, or structure each, so MaxRecursionDepth levels read and one more doesn't.
  // Counting JSON objects and arrays instead let only 65 Variants through, since each takes two,
  // and let 511 structures through, since each takes one.
  @ParameterizedTest(name = "{0}")
  @MethodSource("nestedValues")
  void nestedToMaxRecursionDepthIsReadAndOneMoreIsNot(
      String kind,
      IntFunction<Object> nested,
      BiConsumer<OpcUaJsonEncoder, Object> encode,
      Consumer<OpcUaJsonDecoder> decode) {

    int maxDepth = EncodingLimits.DEFAULT_MAX_RECURSION_DEPTH;

    decode.accept(decoder(encode, nested.apply(maxDepth)));

    OpcUaJsonDecoder tooDeep = decoder(encode, nested.apply(maxDepth + 1));
    UaSerializationException e =
        assertThrows(UaSerializationException.class, () -> decode.accept(tooDeep));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, e.getStatusCode().value());
  }

  static Stream<Arguments> nestedValues() {
    return Stream.of(
        Arguments.of(
            "Variant",
            (IntFunction<Object>) OpcUaJsonDecoderNestingDepthTest::nestedVariant,
            (BiConsumer<OpcUaJsonEncoder, Object>) (e, v) -> e.encodeVariant(null, (Variant) v),
            (Consumer<OpcUaJsonDecoder>) d -> d.decodeVariant(null)),
        Arguments.of(
            "DiagnosticInfo",
            (IntFunction<Object>) OpcUaJsonDecoderNestingDepthTest::nestedDiagnosticInfo,
            (BiConsumer<OpcUaJsonEncoder, Object>)
                (e, v) -> e.encodeDiagnosticInfo(null, (DiagnosticInfo) v),
            (Consumer<OpcUaJsonDecoder>) d -> d.decodeDiagnosticInfo(null)),
        Arguments.of(
            "Structure",
            (IntFunction<Object>) NestedStructure::levels,
            (BiConsumer<OpcUaJsonEncoder, Object>)
                (e, v) -> e.encodeStruct(null, (NestedStructure) v, NestedStructure.CODEC),
            (Consumer<OpcUaJsonDecoder>) d -> d.decodeStruct(null, NestedStructure.CODEC)));
  }

  private static OpcUaJsonDecoder decoder(
      BiConsumer<OpcUaJsonEncoder, Object> encode, Object value) {

    var encoder = new OpcUaJsonEncoder(UNLIMITED);
    encode.accept(encoder, value);

    return new OpcUaJsonDecoder(DefaultEncodingContext.INSTANCE, encoder.getOutputString());
  }

  /** An Int32 inside one-element Variant arrays, {@code levels} Variants deep in all. */
  private static Variant nestedVariant(int levels) {
    var variant = new Variant(1);
    for (int i = 1; i < levels; i++) {
      variant = new Variant(new Variant[] {variant});
    }
    return variant;
  }

  /** {@code levels} DiagnosticInfos, each the InnerDiagnosticInfo of the one before it. */
  private static DiagnosticInfo nestedDiagnosticInfo(int levels) {
    DiagnosticInfo diagnosticInfo = null;
    for (int i = 0; i < levels; i++) {
      diagnosticInfo = new DiagnosticInfo(-1, -1, -1, -1, "level " + i, null, diagnosticInfo);
    }
    return diagnosticInfo;
  }
}
