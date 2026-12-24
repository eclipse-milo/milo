/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.xml;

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
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.KeyValuePair;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class OpcUaXmlDecoderNestingDepthTest {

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
  // more than they support. The XML decoder counts levels as OpcUaBinaryDecoder does, a Variant,
  // DiagnosticInfo, or structure each, so MaxRecursionDepth levels read and one more doesn't.
  // Without a count it read until the stack ran out, and each enclosing Variant wrapped the error
  // once more, so the refusal must also come out as one Bad_EncodingLimitsExceeded, not as
  // Bad_DecodingError. The encoder stops at the same level, so it never writes what the decoder
  // refuses; it used to write one level more.
  @ParameterizedTest(name = "{0}")
  @MethodSource("nestedValues")
  void nestedToMaxRecursionDepthIsWrittenAndReadAndOneMoreIsNot(
      String kind,
      IntFunction<Object> nested,
      BiConsumer<OpcUaXmlEncoder, Object> encode,
      Consumer<OpcUaXmlDecoder> decode)
      throws Exception {

    int maxDepth = EncodingLimits.DEFAULT_MAX_RECURSION_DEPTH;
    EncodingContext defaults = DefaultEncodingContext.INSTANCE;

    String deepest = encode(defaults, encode, nested.apply(maxDepth));
    decode.accept(new OpcUaXmlDecoder(defaults, deepest));

    Object tooDeep = nested.apply(maxDepth + 1);
    assertStatus(StatusCodes.Bad_EncodingLimitsExceeded, () -> encode(defaults, encode, tooDeep));

    var decoder = new OpcUaXmlDecoder(defaults, encode(UNLIMITED, encode, tooDeep));
    assertStatus(StatusCodes.Bad_EncodingLimitsExceeded, () -> decode.accept(decoder));
  }

  // The Default XML encoding wrapped every exception in Bad_EncodingError, so a structure with a
  // field nested past MaxRecursionDepth lost the encoder's Bad_EncodingLimitsExceeded.
  @Test
  void defaultXmlEncodingKeepsTheLimitStatus() {
    Variant tooDeep = nestedVariant(EncodingLimits.DEFAULT_MAX_RECURSION_DEPTH + 1);
    var keyValuePair = new KeyValuePair(new QualifiedName(0, "Key"), tooDeep);

    assertStatus(
        StatusCodes.Bad_EncodingLimitsExceeded,
        () ->
            OpcUaDefaultXmlEncoding.getInstance()
                .encode(DefaultEncodingContext.INSTANCE, keyValuePair));
  }

  static Stream<Arguments> nestedValues() {
    return Stream.of(
        Arguments.of(
            "Variant",
            (IntFunction<Object>) OpcUaXmlDecoderNestingDepthTest::nestedVariant,
            (BiConsumer<OpcUaXmlEncoder, Object>) (e, v) -> e.encodeVariant("Test", (Variant) v),
            (Consumer<OpcUaXmlDecoder>) d -> d.decodeVariant("Test")),
        Arguments.of(
            "DiagnosticInfo",
            (IntFunction<Object>) OpcUaXmlDecoderNestingDepthTest::nestedDiagnosticInfo,
            (BiConsumer<OpcUaXmlEncoder, Object>)
                (e, v) -> e.encodeDiagnosticInfo("Test", (DiagnosticInfo) v),
            (Consumer<OpcUaXmlDecoder>) d -> d.decodeDiagnosticInfo("Test")),
        Arguments.of(
            "Structure",
            (IntFunction<Object>) NestedStructure::levels,
            (BiConsumer<OpcUaXmlEncoder, Object>)
                (e, v) -> e.encodeStruct("Test", (NestedStructure) v, NestedStructure.CODEC),
            (Consumer<OpcUaXmlDecoder>) d -> d.decodeStruct("Test", NestedStructure.CODEC)));
  }

  private static String encode(
      EncodingContext context, BiConsumer<OpcUaXmlEncoder, Object> encode, Object value)
      throws Exception {

    try (var encoder = new OpcUaXmlEncoder(context)) {
      encode.accept(encoder, value);
      return encoder.getOutputString();
    }
  }

  private static void assertStatus(long statusCode, Executable executable) {
    UaSerializationException e = assertThrows(UaSerializationException.class, executable);

    assertEquals(statusCode, e.getStatusCode().value());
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

  /** A structure that nests another of its own type through its Next field. */
  private record NestedStructure(@Nullable NestedStructure next) implements UaStructuredType {

    static final GenericDataTypeCodec<NestedStructure> CODEC = new Codec();

    /** {@code levels} structures, each the Next of the one before it. */
    static NestedStructure levels(int levels) {
      var structure = new NestedStructure(null);
      for (int i = 1; i < levels; i++) {
        structure = new NestedStructure(structure);
      }
      return structure;
    }

    @Override
    public ExpandedNodeId getTypeId() {
      return new NodeId(0, "NestedStructure").expanded();
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    private static final class Codec extends GenericDataTypeCodec<NestedStructure> {

      @Override
      public Class<NestedStructure> getType() {
        return NestedStructure.class;
      }

      @Override
      public NestedStructure decodeType(EncodingContext context, UaDecoder decoder) {
        NestedStructure next = null;
        if (decoder.decodeBoolean("HasNext")) {
          next = (NestedStructure) decoder.decodeStruct("Next", this);
        }
        return new NestedStructure(next);
      }

      @Override
      public void encodeType(EncodingContext context, UaEncoder encoder, NestedStructure value) {
        NestedStructure next = value.next();
        encoder.encodeBoolean("HasNext", next != null);
        if (next != null) {
          encoder.encodeStruct("Next", next, this);
        }
      }
    }
  }
}
