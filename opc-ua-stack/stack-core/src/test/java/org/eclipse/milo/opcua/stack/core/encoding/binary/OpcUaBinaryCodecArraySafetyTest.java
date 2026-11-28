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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledHeapByteBuf;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OpcUaBinaryCodecArraySafetyTest {

  private static final int[] SIZES = {0, 1, 2, 16, 64, 256, 2048};

  @Test
  void copyingNioBufferDoesNotLoseEncodedArrayData() {
    // Custom ByteBuf whose nioBuffer() returns a defensive copy (allowed by Netty's contract)
    // and exposes neither a backing array nor a native memory address.
    ByteBuf copyingBuf =
        new UnpooledHeapByteBuf(ByteBufAllocator.DEFAULT, 256, Integer.MAX_VALUE) {
          @Override
          public boolean hasArray() {
            return false;
          }

          @Override
          public boolean hasMemoryAddress() {
            return false;
          }

          @Override
          public int nioBufferCount() {
            return 1;
          }

          @Override
          public ByteBuffer nioBuffer(int index, int length) {
            byte[] copy = new byte[length];
            getBytes(index, copy);
            return ByteBuffer.wrap(copy);
          }
        };

    try {
      Integer[] ints = new Integer[512];
      Double[] doubles = new Double[512];
      for (int i = 0; i < 512; i++) {
        ints[i] = i * 31 - 1000;
        doubles[i] = i * 1.25;
      }

      OpcUaBinaryEncoder encoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);
      encoder.setBuffer(copyingBuf);
      encoder.encodeInt32Array("ints", ints);
      encoder.encodeDoubleArray("doubles", doubles);
      encoder.encodeVariant(new Variant(new int[] {1, 2, 3, 4, 5, 6, 7, 8}));

      byte[] encoded = new byte[copyingBuf.readableBytes()];
      copyingBuf.getBytes(copyingBuf.readerIndex(), encoded);

      OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
      decoder.setBuffer(Unpooled.wrappedBuffer(encoded));
      assertArrayEquals(ints, decoder.decodeInt32Array("ints"));
      assertArrayEquals(doubles, decoder.decodeDoubleArray("doubles"));
      assertArrayEquals(
          new Integer[] {1, 2, 3, 4, 5, 6, 7, 8}, (Integer[]) decoder.decodeVariant().value());
    } finally {
      copyingBuf.release();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"heap", "direct", "sliced", "composite", "bigEndian"})
  void fixedWidthArraysRoundTripAcrossBufferKindsAndSizes(String kind) {
    for (int size : SIZES) {
      Short[] int16s = new Short[size];
      UShort[] uint16s = new UShort[size];
      Integer[] int32s = new Integer[size];
      UInteger[] uint32s = new UInteger[size];
      Long[] int64s = new Long[size];
      ULong[] uint64s = new ULong[size];
      Float[] floats = new Float[size];
      Double[] doubles = new Double[size];
      DateTime[] dateTimes = new DateTime[size];
      StatusCode[] statusCodes = new StatusCode[size];
      UByte[] ubytes = new UByte[size];

      for (int i = 0; i < size; i++) {
        int16s[i] = (short) (i - 100);
        uint16s[i] = ushort(i & 0xFFFF);
        int32s[i] = i * 7 - 500;
        uint32s[i] = uint(i);
        int64s[i] = i * 1_000_000_000L - 5000L;
        uint64s[i] = ulong(i * 17L);
        floats[i] = i * 0.5f;
        doubles[i] = (i == 0) ? -0.0d : (i == 1 ? 0.0d : i * 0.25d);
        dateTimes[i] =
            (i % 2 == 0) ? DateTime.MIN_VALUE : new DateTime(132_000_000_000_000_000L + i);
        statusCodes[i] = (i % 2 == 0) ? StatusCode.GOOD : new StatusCode(0x8000_0000L + i);
        ubytes[i] = ubyte(i & 0xFF);
      }

      ByteBuf buf = allocateBuffer(kind);
      try {
        OpcUaBinaryEncoder encoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);
        encoder.setBuffer(buf);
        encoder.encodeInt16Array("a", int16s);
        encoder.encodeUInt16Array("b", uint16s);
        encoder.encodeInt32Array("c", int32s);
        encoder.encodeUInt32Array("d", uint32s);
        encoder.encodeInt64Array("e", int64s);
        encoder.encodeUInt64Array("f", uint64s);
        encoder.encodeFloatArray("g", floats);
        encoder.encodeDoubleArray("h", doubles);
        encoder.encodeDateTimeArray("i", dateTimes);
        encoder.encodeStatusCodeArray("j", statusCodes);
        encoder.encodeByteArray("k", ubytes);

        ByteBuf decodeBuf = kind.equals("composite") ? splitIntoComposite(buf) : buf;
        try {
          OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
          decoder.setBuffer(decodeBuf);
          assertArrayEquals(int16s, decoder.decodeInt16Array("a"));
          assertArrayEquals(uint16s, decoder.decodeUInt16Array("b"));
          assertArrayEquals(int32s, decoder.decodeInt32Array("c"));
          assertArrayEquals(uint32s, decoder.decodeUInt32Array("d"));
          assertArrayEquals(int64s, decoder.decodeInt64Array("e"));
          assertArrayEquals(uint64s, decoder.decodeUInt64Array("f"));
          assertArrayEquals(floats, decoder.decodeFloatArray("g"));
          Double[] decodedDoubles = decoder.decodeDoubleArray("h");
          assertArrayEquals(doubles, decodedDoubles);
          if (size >= 2) {
            assertEquals(
                Double.doubleToRawLongBits(-0.0d), Double.doubleToRawLongBits(decodedDoubles[0]));
            assertEquals(
                Double.doubleToRawLongBits(0.0d), Double.doubleToRawLongBits(decodedDoubles[1]));
          }
          assertArrayEquals(dateTimes, decoder.decodeDateTimeArray("i"));
          assertArrayEquals(statusCodes, decoder.decodeStatusCodeArray("j"));
          assertArrayEquals(ubytes, decoder.decodeByteArray("k"));
        } finally {
          if (decodeBuf != buf) {
            decodeBuf.release();
          }
        }
      } finally {
        buf.release();
      }
    }
  }

  @Test
  void decodeNullExtensionObjectAndNegativeZeroDouble() {
    ByteBuf buf = Unpooled.buffer();
    try {
      OpcUaBinaryEncoder encoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);
      encoder.setBuffer(buf);
      encoder.encodeExtensionObject(ExtensionObject.of(ByteString.NULL_VALUE, NodeId.NULL_VALUE));
      encoder.encodeDouble(-0.0d);
      encoder.encodeDouble(0.0d);
      encoder.encodeDouble(0.0d);

      OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
      decoder.setBuffer(buf);

      ExtensionObject xo = decoder.decodeExtensionObject();
      assertSame(ExtensionObject.of(ByteString.NULL_VALUE, NodeId.NULL_VALUE), xo);
      assertEquals(
          Double.doubleToRawLongBits(-0.0d), Double.doubleToRawLongBits(decoder.decodeDouble()));
      Double firstZero = decoder.decodeDouble();
      Double secondZero = decoder.decodeDouble();
      assertEquals(Double.doubleToRawLongBits(0.0d), Double.doubleToRawLongBits(firstZero));
      assertSame(firstZero, secondZero, "positive zero should reuse cached Double instance");
    } finally {
      buf.release();
    }
  }

  @Test
  void decodeDoubleArrayReusesPositiveZeroCacheAcrossAllPaths() {
    Double firstScalarZero;
    ByteBuf scalarBuf = Unpooled.buffer();
    try {
      OpcUaBinaryEncoder encoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);
      encoder.setBuffer(scalarBuf);
      encoder.encodeDouble(0.0d);
      OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
      decoder.setBuffer(scalarBuf);
      firstScalarZero = decoder.decodeDouble();
    } finally {
      scalarBuf.release();
    }

    for (String kind : new String[] {"heap", "direct", "composite"}) {
      for (int size : new int[] {4, 512}) {
        Double[] input = new Double[size];
        input[0] = -0.0d;
        for (int i = 1; i < size; i++) {
          input[i] = (i % 2 == 0) ? 0.0d : (double) i;
        }
        ByteBuf buf = allocateBuffer(kind);
        try {
          OpcUaBinaryEncoder encoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);
          encoder.setBuffer(buf);
          encoder.encodeDoubleArray("d", input);

          ByteBuf decodeBuf = kind.equals("composite") ? splitIntoComposite(buf) : buf;
          try {
            OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
            decoder.setBuffer(decodeBuf);
            Double[] decoded = decoder.decodeDoubleArray("d");
            assertEquals(Double.doubleToRawLongBits(-0.0d), Double.doubleToRawLongBits(decoded[0]));
            assertSame(
                firstScalarZero,
                decoded[2],
                "positive zero in " + kind + " size=" + size + " should reuse DOUBLE_ZERO");
          } finally {
            if (decodeBuf != buf) {
              decodeBuf.release();
            }
          }
        } finally {
          buf.release();
        }
      }
    }
  }

  @Test
  void encodeEmptyStructArraySucceedsWithoutRegisteredCodec() {
    ByteBuf buf = Unpooled.buffer();
    try {
      OpcUaBinaryEncoder encoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);
      encoder.setBuffer(buf);
      NodeId unregisteredType = new NodeId(99, "UnregisteredStruct");

      encoder.encodeStructArray("empty", new UaStructuredType[0], unregisteredType);

      assertEquals(4, buf.readableBytes());
      assertEquals(0, buf.readIntLE());
    } finally {
      buf.release();
    }
  }

  @SuppressWarnings("deprecation")
  private static ByteBuf allocateBuffer(String kind) {
    Supplier<ByteBuf> factory =
        switch (kind) {
          case "heap", "composite" -> () -> Unpooled.buffer(256);
          case "direct" -> () -> Unpooled.directBuffer(256);
          case "sliced" ->
              () -> {
                ByteBuf base = Unpooled.buffer(256 * 1024);
                base.writeInt(0x12345678);
                ByteBuf slice = base.slice(4, base.capacity() - 4).writerIndex(0);
                return slice;
              };
          case "bigEndian" -> () -> Unpooled.buffer(256).order(ByteOrder.BIG_ENDIAN);
          default -> throw new IllegalArgumentException(kind);
        };
    return factory.get();
  }

  private static ByteBuf splitIntoComposite(ByteBuf source) {
    CompositeByteBuf composite = Unpooled.compositeBuffer();
    int remaining = source.readableBytes();
    int chunkSize = 113; // intentionally not aligned to 2/4/8 byte boundaries
    int offset = source.readerIndex();
    while (remaining > 0) {
      int len = Math.min(chunkSize, remaining);
      ByteBuf chunk = Unpooled.buffer(len);
      chunk.writeBytes(source, offset, len);
      composite.addComponent(true, chunk);
      offset += len;
      remaining -= len;
    }
    return composite;
  }
}
