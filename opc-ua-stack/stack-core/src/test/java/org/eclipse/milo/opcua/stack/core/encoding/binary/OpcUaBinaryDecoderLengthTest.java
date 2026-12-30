/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.binary;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.DiscoveryConfiguration;
import org.eclipse.milo.opcua.stack.core.types.structured.XVType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Lengths read from an OPC UA Binary message describe data that should follow in the same message.
 * The decoder must not size an allocation from a length the remaining bytes cannot hold, and must
 * not let nested arrays each reserve their full length before any element is decoded.
 */
class OpcUaBinaryDecoderLengthTest {

  private static final EncodingContext CONTEXT = DefaultEncodingContext.INSTANCE;

  private static final int VARIANT_ARRAY = OpcUaDataType.Variant.getTypeId() | 0x80;

  // Each case declares a length larger than the bytes that follow it. Every element of a builtin
  // array, and every byte of a ByteString or String, takes at least one byte, so each must fail as
  // a decoding error before the decoder reads past the end of the buffer.
  static Stream<Arguments> lengthsBeyondRemainingBytes() {
    return Stream.of(
        lengthCase(
            "Variant array",
            b -> {
              b.writeByte(VARIANT_ARRAY);
              b.writeIntLE(2_000_000);
            },
            OpcUaBinaryDecoder::decodeVariant),
        lengthCase(
            "Variant ArrayDimensions",
            b -> {
              b.writeByte(OpcUaDataType.Int32.getTypeId() | 0x80 | 0x40);
              b.writeIntLE(0);
              b.writeIntLE(1_000);
            },
            OpcUaBinaryDecoder::decodeVariant),
        lengthCase(
            "Int32 array",
            b -> {
              b.writeIntLE(1_000);
              b.writeIntLE(1);
            },
            d -> d.decodeInt32Array(null)),
        lengthCase(
            "Variant field array", b -> b.writeIntLE(2_000_000), d -> d.decodeVariantArray(null)),
        lengthCase(
            "Matrix elements",
            b -> {
              b.writeIntLE(2);
              b.writeIntLE(1_000);
              b.writeIntLE(1_000);
            },
            d -> d.decodeMatrix(null, OpcUaDataType.Variant)),
        lengthCase(
            "Matrix dimensions",
            b -> b.writeIntLE(1_000),
            d -> d.decodeMatrix(null, OpcUaDataType.Int32)),
        lengthCase(
            "ByteString",
            b -> {
              b.writeIntLE(1_000);
              b.writeByte(0);
            },
            OpcUaBinaryDecoder::decodeByteString),
        lengthCase(
            "String",
            b -> {
              b.writeIntLE(1_000);
              b.writeByte('a');
            },
            OpcUaBinaryDecoder::decodeString));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("lengthsBeyondRemainingBytes")
  void lengthBeyondRemainingBytesIsDecodingError(
      String name, ByteBuf buffer, Function<OpcUaBinaryDecoder, ?> decode) {

    OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(CONTEXT).setBuffer(buffer);

    UaSerializationException ex =
        assertThrows(UaSerializationException.class, () -> decode.apply(decoder));

    assertEquals(new StatusCode(StatusCodes.Bad_DecodingError), ex.getStatusCode());
  }

  // A Variant array of Variant arrays, each claiming as many elements as there are bytes left,
  // passes every remaining-bytes check. If each level allocated its full length up front, the 64
  // levels below would hold 64 arrays of about 256K references when the innermost element fails.
  // The arrays must grow with the elements actually decoded instead.
  @Test
  void nestedArraysDoNotAllocateTheirDeclaredLengthsUpFront() {
    int depth = 64;
    int messageSize = 256 * 1024;

    ByteBuf buffer = Unpooled.buffer(messageSize);
    for (int i = 0; i < depth; i++) {
      buffer.writeByte(VARIANT_ARRAY);
      buffer.writeIntLE(messageSize - buffer.writerIndex() - Integer.BYTES);
    }
    // 0x3F is a scalar Variant with an unknown builtin type id, so the innermost element fails.
    while (buffer.writerIndex() < messageSize) {
      buffer.writeByte(0x3F);
    }

    OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(CONTEXT).setBuffer(buffer);

    long allocated =
        allocatedBytesDuring(
            () -> assertThrows(UaSerializationException.class, decoder::decodeVariant));

    // Up-front allocation would take about 64 MiB here.
    assertTrue(
        allocated < 8 * 1024 * 1024,
        "allocated " + allocated + " bytes decoding a " + messageSize + " byte message");
  }

  // Structure array elements do not have a minimum size: a structure with no fields encodes as no
  // bytes at all (Part 6 §5.2.6). An array of them may declare more elements than bytes remain.
  @Test
  void zeroFieldStructArrayMayDeclareMoreElementsThanRemainingBytes() {
    ByteBuf buffer = Unpooled.buffer();
    buffer.writeIntLE(3);

    UaStructuredType[] values =
        new OpcUaBinaryDecoder(CONTEXT)
            .setBuffer(buffer)
            .decodeStructArray(null, localId(DiscoveryConfiguration.TYPE_ID));

    assertNotNull(values);
    assertEquals(3, values.length);
    assertInstanceOf(DiscoveryConfiguration[].class, values);
  }

  // Same as above, for a Matrix of structures, where the dimensions precede the elements.
  @Test
  void zeroFieldStructMatrixMayDeclareMoreElementsThanRemainingBytes() {
    ByteBuf buffer = Unpooled.buffer();
    buffer.writeIntLE(2);
    buffer.writeIntLE(2);
    buffer.writeIntLE(3);

    Matrix matrix =
        new OpcUaBinaryDecoder(CONTEXT)
            .setBuffer(buffer)
            .decodeStructMatrix(null, localId(DiscoveryConfiguration.TYPE_ID));

    assertArrayEquals(new int[] {2, 3}, matrix.getDimensions());
    assertInstanceOf(DiscoveryConfiguration[].class, matrix.getElements());
    assertEquals(6, ((Object[]) matrix.getElements()).length);
  }

  // Zero-field structure arrays skip remaining-bytes checks, so a per-decode element budget must
  // bound how many zero-byte elements can be decoded from a small payload. After a refusal, the
  // thread's budget must be reset so subsequent decodes on the same thread succeed.
  @Test
  void zeroFieldStructArrayExceedingBudgetIsRefused() {
    NodeId discoveryConfigId = localId(DiscoveryConfiguration.TYPE_ID);

    ByteBuf overBudget = Unpooled.buffer();
    overBudget.writeIntLE(100_000);

    UaSerializationException ex =
        assertThrows(
            UaSerializationException.class,
            () ->
                new OpcUaBinaryDecoder(CONTEXT)
                    .setBuffer(overBudget)
                    .decodeStructArray(null, discoveryConfigId));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, ex.getStatusCode().value());

    ByteBuf small = Unpooled.buffer();
    small.writeIntLE(3);
    UaStructuredType[] decoded =
        new OpcUaBinaryDecoder(CONTEXT).setBuffer(small).decodeStructArray(null, discoveryConfigId);
    assertNotNull(decoded);
    assertEquals(3, decoded.length);
  }

  // Same per-decode zero-byte element budget applies to decodeStructMatrix.
  @Test
  void zeroFieldStructMatrixExceedingBudgetIsRefused() {
    NodeId discoveryConfigId = localId(DiscoveryConfiguration.TYPE_ID);

    ByteBuf buffer = Unpooled.buffer();
    buffer.writeIntLE(2);
    buffer.writeIntLE(200);
    buffer.writeIntLE(200);

    UaSerializationException ex =
        assertThrows(
            UaSerializationException.class,
            () ->
                new OpcUaBinaryDecoder(CONTEXT)
                    .setBuffer(buffer)
                    .decodeStructMatrix(null, discoveryConfigId));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, ex.getStatusCode().value());
  }

  // The zero-byte element budget must accumulate across nested structure arrays and across
  // ExtensionObject bodies decoded inline on the same thread, so many small inner arrays cannot
  // bypass the limit together.
  @Test
  void nestedZeroFieldStructArraysShareBudgetAcrossMessageAndExtensionObjects() {
    EncodingContext nestedContext = contextWithZeroFieldContainers();

    ByteBuf directNested = Unpooled.buffer();
    directNested.writeIntLE(200);
    for (int i = 0; i < 200; i++) {
      directNested.writeIntLE(200);
    }

    UaSerializationException directEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                new OpcUaBinaryDecoder(nestedContext)
                    .setBuffer(directNested)
                    .decodeStructArray(null, ZeroFieldContainer.TYPE_ID));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, directEx.getStatusCode().value());

    ByteBuf body = Unpooled.buffer(4);
    body.writeIntLE(200);
    byte[] bodyBytes = new byte[4];
    body.readBytes(bodyBytes);
    ExtensionObject wrappedBody =
        ExtensionObject.of(ByteString.of(bodyBytes), ZeroFieldContainer.BINARY_ENCODING_ID);

    ByteBuf extensionObjectNested = Unpooled.buffer();
    extensionObjectNested.writeIntLE(200);
    var encoder = new OpcUaBinaryEncoder(nestedContext).setBuffer(extensionObjectNested);
    for (int i = 0; i < 200; i++) {
      encoder.encodeExtensionObject(wrappedBody);
    }

    UaSerializationException xoEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                new OpcUaBinaryDecoder(nestedContext)
                    .setBuffer(extensionObjectNested)
                    .decodeStructArray(null, WrappedZeroFieldContainer.TYPE_ID));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, xoEx.getStatusCode().value());
  }

  // Arrays longer than the decoder's initial capacity grow while their elements are decoded. The
  // result must still hold every element in order, with the builtin backing class as its
  // component type, and the decoder must stop exactly at the end of the array.
  @Test
  void largeVariantArrayDecodesEveryElement() {
    int length = 10_000;

    ByteBuf buffer = Unpooled.buffer();
    buffer.writeByte(OpcUaDataType.Int32.getTypeId() | 0x80);
    buffer.writeIntLE(length);
    for (int i = 0; i < length; i++) {
      buffer.writeIntLE(i);
    }
    buffer.writeIntLE(-42);

    OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(CONTEXT).setBuffer(buffer);
    Variant variant = decoder.decodeVariant();

    Integer[] values = assertInstanceOf(Integer[].class, variant.value());
    assertEquals(length, values.length);
    for (int i = 0; i < length; i++) {
      assertEquals(i, values[i], "element " + i);
    }
    assertEquals(-42, decoder.decodeInt32(), "decoder did not stop at the end of the array");
  }

  // Same as above, through a structure array whose component type comes from the codec. Using
  // 20,000 elements (above MAX_ZERO_BYTE_ELEMENTS) also verifies that structures consuming input
  // bytes are not counted against the zero-byte element budget.
  @Test
  void largeStructArrayDecodesEveryElement() {
    int length = 20_000;

    ByteBuf buffer = Unpooled.buffer();
    buffer.writeIntLE(length);
    for (int i = 0; i < length; i++) {
      buffer.writeDoubleLE(i);
      buffer.writeFloatLE(-i);
    }
    buffer.writeIntLE(-42);

    OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(CONTEXT).setBuffer(buffer);
    UaStructuredType[] values = decoder.decodeStructArray(null, localId(XVType.TYPE_ID));

    XVType[] xvs = assertInstanceOf(XVType[].class, values);
    assertEquals(length, xvs.length);
    for (int i = 0; i < length; i++) {
      assertEquals(new XVType((double) i, (float) -i), xvs[i], "element " + i);
    }
    assertEquals(-42, decoder.decodeInt32(), "decoder did not stop at the end of the array");
  }

  private static Arguments lengthCase(
      String name, Consumer<ByteBuf> write, Function<OpcUaBinaryDecoder, ?> decode) {

    ByteBuf buffer = Unpooled.buffer();
    write.accept(buffer);

    return Arguments.of(name, buffer, decode);
  }

  // OpcUaBinaryEncoder enforces the same cumulative zero-byte structure element budget as the
  // decoder across direct arrays, matrices, nested struct arrays, and inline ExtensionObjects so
  // encoded messages are not rejected by peers.
  @Test
  void zeroByteStructureArrayBudgetIsEnforcedByEncoder() {
    int limit = OpcUaBinaryDecoder.MAX_ZERO_BYTE_ELEMENTS;
    DiscoveryConfiguration[] overLimit = new DiscoveryConfiguration[limit + 1];
    Arrays.fill(overLimit, new DiscoveryConfiguration());

    UaSerializationException arrayEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                new OpcUaBinaryEncoder(CONTEXT)
                    .setBuffer(Unpooled.buffer())
                    .encodeStructArray("Items", overLimit, DiscoveryConfiguration.TYPE_ID));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, arrayEx.getStatusCode().value());

    DiscoveryConfiguration[] overLimitMatrix = new DiscoveryConfiguration[129 * 129];
    Arrays.fill(overLimitMatrix, new DiscoveryConfiguration());
    UaSerializationException matrixEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                new OpcUaBinaryEncoder(CONTEXT)
                    .setBuffer(Unpooled.buffer())
                    .encodeStructMatrix(
                        "Matrix",
                        new Matrix(overLimitMatrix, new int[] {129, 129}),
                        DiscoveryConfiguration.TYPE_ID));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, matrixEx.getStatusCode().value());

    EncodingContext nestedContext = contextWithZeroFieldContainers();
    DiscoveryConfiguration[] chunk = new DiscoveryConfiguration[100];
    Arrays.fill(chunk, new DiscoveryConfiguration());

    ZeroFieldContainer[] nestedOverLimit = new ZeroFieldContainer[200];
    Arrays.fill(nestedOverLimit, new ZeroFieldContainer(chunk));
    UaSerializationException nestedEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                new OpcUaBinaryEncoder(nestedContext)
                    .setBuffer(Unpooled.buffer())
                    .encodeStructArray("Containers", nestedOverLimit, ZeroFieldContainer.TYPE_ID));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, nestedEx.getStatusCode().value());

    WrappedZeroFieldContainer[] wrappedOverLimit = new WrappedZeroFieldContainer[200];
    Arrays.fill(wrappedOverLimit, new WrappedZeroFieldContainer(new ZeroFieldContainer(chunk)));
    UaSerializationException wrappedEx =
        assertThrows(
            UaSerializationException.class,
            () ->
                new OpcUaBinaryEncoder(nestedContext)
                    .setBuffer(Unpooled.buffer())
                    .encodeStructArray(
                        "Wrapped", wrappedOverLimit, WrappedZeroFieldContainer.TYPE_ID));
    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, wrappedEx.getStatusCode().value());

    // Control: exactly MAX_ZERO_BYTE_ELEMENTS still encodes and round-trips on the same thread
    // after earlier refusals.
    DiscoveryConfiguration[] atLimit = new DiscoveryConfiguration[limit];
    Arrays.fill(atLimit, new DiscoveryConfiguration());
    ByteBuf buffer = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(CONTEXT)
          .setBuffer(buffer)
          .encodeStructArray("Items", atLimit, DiscoveryConfiguration.TYPE_ID);
      DiscoveryConfiguration[] decoded =
          (DiscoveryConfiguration[])
              new OpcUaBinaryDecoder(CONTEXT)
                  .setBuffer(buffer)
                  .decodeStructArray("Items", DiscoveryConfiguration.TYPE_ID);
      assertEquals(limit, decoded.length);
    } finally {
      buffer.release();
    }
  }

  private static NodeId localId(ExpandedNodeId id) {
    return id.toNodeId(CONTEXT.getNamespaceTable()).orElseThrow();
  }

  private static EncodingContext contextWithZeroFieldContainers() {
    DataTypeManager dtm = DefaultDataTypeManager.createAndInitialize(new NamespaceTable());
    dtm.registerType(
        ZeroFieldContainer.TYPE_ID,
        new ZeroFieldContainer.Codec(),
        ZeroFieldContainer.BINARY_ENCODING_ID,
        null,
        null);
    dtm.registerType(
        WrappedZeroFieldContainer.TYPE_ID,
        new WrappedZeroFieldContainer.Codec(),
        WrappedZeroFieldContainer.BINARY_ENCODING_ID,
        null,
        null);

    return new DefaultEncodingContext() {
      @Override
      public DataTypeManager getDataTypeManager() {
        return dtm;
      }
    };
  }

  private record ZeroFieldContainer(DiscoveryConfiguration[] items) implements UaStructuredType {

    static final NodeId TYPE_ID = new NodeId(1, "ZeroFieldContainer");
    static final NodeId BINARY_ENCODING_ID = new NodeId(1, "ZeroFieldContainer.Binary");

    @Override
    public ExpandedNodeId getTypeId() {
      return TYPE_ID.expanded();
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return BINARY_ENCODING_ID.expanded();
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    static final class Codec extends GenericDataTypeCodec<ZeroFieldContainer> {

      @Override
      public Class<ZeroFieldContainer> getType() {
        return ZeroFieldContainer.class;
      }

      @Override
      public ZeroFieldContainer decodeType(EncodingContext context, UaDecoder decoder) {
        var items =
            (DiscoveryConfiguration[])
                decoder.decodeStructArray("Items", DiscoveryConfiguration.TYPE_ID);
        return new ZeroFieldContainer(items);
      }

      @Override
      public void encodeType(EncodingContext context, UaEncoder encoder, ZeroFieldContainer value) {
        encoder.encodeStructArray("Items", value.items(), DiscoveryConfiguration.TYPE_ID);
      }
    }
  }

  private record WrappedZeroFieldContainer(ZeroFieldContainer inner) implements UaStructuredType {

    static final NodeId TYPE_ID = new NodeId(1, "WrappedZeroFieldContainer");
    static final NodeId BINARY_ENCODING_ID = new NodeId(1, "WrappedZeroFieldContainer.Binary");

    @Override
    public ExpandedNodeId getTypeId() {
      return TYPE_ID.expanded();
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return BINARY_ENCODING_ID.expanded();
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    static final class Codec extends GenericDataTypeCodec<WrappedZeroFieldContainer> {

      @Override
      public Class<WrappedZeroFieldContainer> getType() {
        return WrappedZeroFieldContainer.class;
      }

      @Override
      public WrappedZeroFieldContainer decodeType(EncodingContext context, UaDecoder decoder) {
        ExtensionObject xo = decoder.decodeExtensionObject("Inner");
        var inner = (ZeroFieldContainer) xo.decode(context);
        return new WrappedZeroFieldContainer(inner);
      }

      @Override
      public void encodeType(
          EncodingContext context, UaEncoder encoder, WrappedZeroFieldContainer value) {
        encoder.encodeExtensionObject("Inner", ExtensionObject.encode(context, value.inner()));
      }
    }
  }

  /** Returns the bytes this thread allocated while running {@code action}. */
  private static long allocatedBytesDuring(Runnable action) {
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    assumeTrue(
        threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
        "per-thread allocation counters are not available");

    long before = threads.getCurrentThreadAllocatedBytes();
    action.run();
    return threads.getCurrentThreadAllocatedBytes() - before;
  }
}
