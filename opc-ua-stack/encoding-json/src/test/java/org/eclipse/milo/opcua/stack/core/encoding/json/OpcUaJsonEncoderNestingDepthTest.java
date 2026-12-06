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
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.KeyValuePair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class OpcUaJsonEncoderNestingDepthTest {

  // The JSON encoder must not write what the JSON decoder refuses: MaxRecursionDepth levels of
  // Variant, DiagnosticInfo, or structure are written and read back, and one more is refused, as
  // OpcUaBinaryEncoder does. Without a limit the encoder wrote 129 levels and overflowed the stack
  // around 2,000. The refused encode runs first, so the round trip also checks that a refusal
  // leaves the encoder reusable at the right depth.
  @ParameterizedTest(name = "{0}")
  @MethodSource("nestedValues")
  void nestedToMaxRecursionDepthIsWrittenAndOneMoreIsRefused(
      String kind,
      IntFunction<Object> nested,
      BiConsumer<OpcUaJsonEncoder, Object> encode,
      Function<OpcUaJsonDecoder, Object> decode) {

    int maxDepth = EncodingLimits.DEFAULT_MAX_RECURSION_DEPTH;
    var encoder = new OpcUaJsonEncoder(DefaultEncodingContext.INSTANCE);

    Object tooDeep = nested.apply(maxDepth + 1);
    UaSerializationException e =
        assertThrows(UaSerializationException.class, () -> encode.accept(encoder, tooDeep));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, e.getStatusCode().value());

    encoder.reset();

    Object deepest = nested.apply(maxDepth);
    encode.accept(encoder, deepest);

    var decoder = new OpcUaJsonDecoder(DefaultEncodingContext.INSTANCE, encoder.getOutputString());
    assertEquals(deepest, decode.apply(decoder));
  }

  // A refusal must reach callers as Bad_EncodingLimitsExceeded from every entry point. Closing a
  // Matrix's JSON object in a finally block threw IllegalStateException over it, and the Default
  // JSON encoding rewrapped it as Bad_EncodingError.
  @Test
  void refusalKeepsItsStatusThroughMatrixAndDefaultJsonEncoding() {
    Variant tooDeep = nestedVariant(EncodingLimits.DEFAULT_MAX_RECURSION_DEPTH + 1);

    var encoder = new OpcUaJsonEncoder(DefaultEncodingContext.INSTANCE);
    var matrix = new Matrix(new Variant[] {tooDeep}, new int[] {1, 1}, OpcUaDataType.Variant);
    UaSerializationException fromMatrix =
        assertThrows(UaSerializationException.class, () -> encoder.encodeMatrix(null, matrix));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, fromMatrix.getStatusCode().value());

    var keyValuePair = new KeyValuePair(new QualifiedName(0, "Key"), tooDeep);
    UaSerializationException fromDefaultEncoding =
        assertThrows(
            UaSerializationException.class,
            () ->
                OpcUaDefaultJsonEncoding.getInstance()
                    .encode(DefaultEncodingContext.INSTANCE, keyValuePair));
    assertEquals(
        StatusCodes.Bad_EncodingLimitsExceeded, fromDefaultEncoding.getStatusCode().value());
  }

  static Stream<Arguments> nestedValues() {
    return Stream.of(
        Arguments.of(
            "Variant",
            (IntFunction<Object>) OpcUaJsonEncoderNestingDepthTest::nestedVariant,
            (BiConsumer<OpcUaJsonEncoder, Object>) (e, v) -> e.encodeVariant(null, (Variant) v),
            (Function<OpcUaJsonDecoder, Object>) d -> d.decodeVariant(null)),
        Arguments.of(
            "DiagnosticInfo",
            (IntFunction<Object>) OpcUaJsonEncoderNestingDepthTest::nestedDiagnosticInfo,
            (BiConsumer<OpcUaJsonEncoder, Object>)
                (e, v) -> e.encodeDiagnosticInfo(null, (DiagnosticInfo) v),
            (Function<OpcUaJsonDecoder, Object>) d -> d.decodeDiagnosticInfo(null)),
        Arguments.of(
            "Structure",
            (IntFunction<Object>) NestedStructure::levels,
            (BiConsumer<OpcUaJsonEncoder, Object>)
                (e, v) -> e.encodeStruct(null, (NestedStructure) v, NestedStructure.CODEC),
            (Function<OpcUaJsonDecoder, Object>) d -> d.decodeStruct(null, NestedStructure.CODEC)));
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
