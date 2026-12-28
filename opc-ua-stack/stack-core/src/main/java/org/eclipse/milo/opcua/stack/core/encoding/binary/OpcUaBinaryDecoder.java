/*
 * Copyright (c) 2025 the Eclipse Milo Authors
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

import io.netty.buffer.ByteBuf;
import io.netty.util.ByteProcessor;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.NestingLevels;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.types.UaMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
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
import org.jspecify.annotations.Nullable;

public class OpcUaBinaryDecoder implements UaDecoder {

  private static final Charset CHARSET_UTF8 = StandardCharsets.UTF_8;
  private static final Charset CHARSET_UTF16 = StandardCharsets.UTF_16;

  /**
   * The smallest encoded size of a builtin type value. Every builtin type encodes as at least one
   * byte, so an array of builtin values cannot declare more elements than there are bytes left.
   */
  private static final int MIN_BUILTIN_ELEMENT_SIZE = 1;

  /** The most elements an array is allocated room for before any of them have been decoded. */
  private static final int MAX_INITIAL_ARRAY_CAPACITY = 1024;

  /** The maximum number of dimensions a decoded Matrix or Variant array may declare. */
  static final int MAX_MATRIX_RANK = 32;

  /**
   * Maximum number of zero-byte elements decoded during a single top-level decode operation across
   * nested structures and ExtensionObject bodies.
   */
  static final int MAX_ZERO_BYTE_ELEMENTS = 16_384;

  /** Bytes read per block by fixed-width array decoders. */
  private static final int ARRAY_BLOCK_SIZE = 8192;

  /** Arrays up to this byte size read directly from the buffer without allocating a block array. */
  private static final int SMALL_ARRAY_DIRECT_BYTES = 64;

  /** Minimum byte size before using a single-pass read-only NIO ByteBuffer view. */
  private static final int DIRECT_NIO_ARRAY_BYTES = 256;

  private static final VarHandle SHORT_LE =
      MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle INT_LE =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle LONG_LE =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle FLOAT_LE =
      MethodHandles.byteArrayViewVarHandle(float[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle DOUBLE_LE =
      MethodHandles.byteArrayViewVarHandle(double[].class, ByteOrder.LITTLE_ENDIAN);

  private static final Double DOUBLE_ZERO = 0.0d;
  private static final ExtensionObject NULL_EXTENSION_OBJECT =
      ExtensionObject.of(ByteString.NULL_VALUE, NodeId.NULL_VALUE);

  private static final Boolean[] EMPTY_BOOLEANS = new Boolean[0];
  private static final Byte[] EMPTY_SBYTES = new Byte[0];
  private static final UByte[] EMPTY_BYTES = new UByte[0];
  private static final Short[] EMPTY_INT16S = new Short[0];
  private static final UShort[] EMPTY_UINT16S = new UShort[0];
  private static final Integer[] EMPTY_INT32S = new Integer[0];
  private static final UInteger[] EMPTY_UINT32S = new UInteger[0];
  private static final Long[] EMPTY_INT64S = new Long[0];
  private static final ULong[] EMPTY_UINT64S = new ULong[0];
  private static final Float[] EMPTY_FLOATS = new Float[0];
  private static final Double[] EMPTY_DOUBLES = new Double[0];
  private static final String[] EMPTY_STRINGS = new String[0];
  private static final DateTime[] EMPTY_DATE_TIMES = new DateTime[0];
  private static final UUID[] EMPTY_GUIDS = new UUID[0];
  private static final ByteString[] EMPTY_BYTE_STRINGS = new ByteString[0];
  private static final XmlElement[] EMPTY_XML_ELEMENTS = new XmlElement[0];
  private static final NodeId[] EMPTY_NODE_IDS = new NodeId[0];
  private static final ExpandedNodeId[] EMPTY_EXPANDED_NODE_IDS = new ExpandedNodeId[0];
  private static final StatusCode[] EMPTY_STATUS_CODES = new StatusCode[0];
  private static final QualifiedName[] EMPTY_QUALIFIED_NAMES = new QualifiedName[0];
  private static final LocalizedText[] EMPTY_LOCALIZED_TEXTS = new LocalizedText[0];
  private static final ExtensionObject[] EMPTY_EXTENSION_OBJECTS = new ExtensionObject[0];
  private static final DataValue[] EMPTY_DATA_VALUES = new DataValue[0];
  private static final Variant[] EMPTY_VARIANTS = new Variant[0];
  private static final DiagnosticInfo[] EMPTY_DIAGNOSTIC_INFOS = new DiagnosticInfo[0];

  private ByteBuf buffer;

  private byte @Nullable [] arrayBlockBytes;

  private int currentByte = 0;
  private int bitsRemaining = 0;

  /**
   * Variant and DiagnosticInfo nesting level of the decode in progress, used to bound recursion.
   *
   * <p>Structures are counted by {@link NestingLevels#DECODED_STRUCTURES} instead, per thread,
   * because each ExtensionObject body is decoded by a new decoder.
   *
   * <p>Not synchronized, and does not need to be: a decoder instance is confined to one thread at a
   * time, the same way the mutable {@link #buffer} field is. {@code SerializationQueue} shares an
   * instance behind a task queue that serializes decodes, and the client and server UASC handlers
   * each own a channel-confined instance.
   */
  private int depth = 0;

  private final EncodingContext context;

  public OpcUaBinaryDecoder(EncodingContext context) {
    this.context = context;
  }

  public OpcUaBinaryDecoder setBuffer(ByteBuf buffer) {
    this.buffer = buffer;
    return this;
  }

  @Override
  public EncodingContext getEncodingContext() {
    return context;
  }

  public <T> T[] decodeArray(Supplier<T> read, Class<T> clazz) throws UaSerializationException {
    int length = buffer.readIntLE();

    if (length == -1) {
      return null;
    } else {
      @SuppressWarnings("unchecked")
      IntFunction<T[]> newArray = n -> (T[]) Array.newInstance(clazz, n);

      return decodeArray(length, newArray, read);
    }
  }

  /**
   * Decode {@code length} elements with {@code read} into an array created by {@code newArray}.
   *
   * @param length the number of elements to decode; must be non-negative.
   * @param newArray creates an array of the requested capacity.
   * @param read decodes a single element.
   * @param <T> the element type.
   * @return an array of {@code length} decoded elements.
   * @throws UaSerializationException if {@code length} is negative or exceeds the decoder's
   *     encoding limits or zero-byte element budget.
   */
  public <T> T[] decodeArray(int length, IntFunction<T[]> newArray, Supplier<T> read)
      throws UaSerializationException {
    checkArrayLength(length);
    return decodeBoundedElements(length, newArray, read);
  }

  public int decodeBit() throws UaSerializationException {
    if (bitsRemaining == 0) {
      currentByte = buffer.readUnsignedByte();
      bitsRemaining = 8;
    }

    int bit = currentByte & 1;
    currentByte >>= 1;
    bitsRemaining--;
    return bit;
  }

  public Character decodeCharacter() throws UaSerializationException {
    return (char) (buffer.readUnsignedByte());
  }

  public Character decodeWideChar() throws UaSerializationException {
    return buffer.readChar();
  }

  public String decodeUtf8NullTerminatedString() throws UaSerializationException {
    return decodeNullTerminatedString(CHARSET_UTF8);
  }

  public String decodeUtf8CharArray() throws UaSerializationException {
    return decodeLengthPrefixedString(CHARSET_UTF8);
  }

  public String decodeUtf16NullTerminatedString() throws UaSerializationException {
    return decodeNullTerminatedString(CHARSET_UTF16);
  }

  public String decodeUtf16CharArray() throws UaSerializationException {
    return decodeLengthPrefixedString(CHARSET_UTF16);
  }

  public Boolean decodeBoolean() throws UaSerializationException {
    return buffer.readBoolean();
  }

  public Byte decodeSByte() throws UaSerializationException {
    return buffer.readByte();
  }

  public UByte decodeByte() throws UaSerializationException {
    return ubyte(buffer.readUnsignedByte());
  }

  public Short decodeInt16() throws UaSerializationException {
    return buffer.readShortLE();
  }

  public UShort decodeUInt16() throws UaSerializationException {
    return ushort(buffer.readUnsignedShortLE());
  }

  public Integer decodeInt32() throws UaSerializationException {
    return buffer.readIntLE();
  }

  public UInteger decodeUInt32() throws UaSerializationException {
    return uint(buffer.readUnsignedIntLE());
  }

  public Long decodeInt64() throws UaSerializationException {
    return buffer.readLongLE();
  }

  public ULong decodeUInt64() throws UaSerializationException {
    return ulong(buffer.readLongLE());
  }

  public Float decodeFloat() throws UaSerializationException {
    return buffer.readFloatLE();
  }

  private static Double boxDouble(double value) {
    return Double.doubleToRawLongBits(value) == 0L ? DOUBLE_ZERO : Double.valueOf(value);
  }

  public Double decodeDouble() throws UaSerializationException {
    return boxDouble(buffer.readDoubleLE());
  }

  public DateTime decodeDateTime() throws UaSerializationException {
    long utcTime = buffer.readLongLE();
    return utcTime == 0L ? DateTime.MIN_VALUE : new DateTime(utcTime);
  }

  public ByteString decodeByteString() throws UaSerializationException {
    int length = buffer.readIntLE();

    if (length == -1) {
      return ByteString.NULL_VALUE;
    } else {
      checkArrayLength(length);
      checkRemainingBytes(length, Byte.BYTES);

      byte[] bs = new byte[length];
      buffer.readBytes(bs);
      return new ByteString(bs);
    }
  }

  public UUID decodeGuid() throws UaSerializationException {
    long part1 = buffer.readUnsignedIntLE();
    long part2 = buffer.readUnsignedShortLE();
    long part3 = buffer.readUnsignedShortLE();
    long part4 = buffer.readLong(); // intentionally Big Endian

    long msb = (part1 << 32) | (part2 << 16) | part3;

    return new UUID(msb, part4);
  }

  public XmlElement decodeXmlElement() throws UaSerializationException {
    ByteString byteString = decodeByteString();
    byte[] bs = byteString.bytes();

    if (bs == null) {
      return new XmlElement(null);
    } else {
      String fragment = new String(bs, StandardCharsets.UTF_8);
      return new XmlElement(fragment);
    }
  }

  public DataValue decodeDataValue() throws UaSerializationException {
    int mask = buffer.readByte() & 0xFF;

    Variant value = ((mask & 0x01) != 0) ? decodeVariant() : Variant.NULL_VALUE;
    StatusCode status = ((mask & 0x02) != 0) ? decodeStatusCode() : StatusCode.GOOD;
    DateTime sourceTime = ((mask & 0x04) != 0) ? decodeDateTime() : DateTime.MIN_VALUE;
    UShort sourcePicoseconds = ((mask & 0x10) != 0) ? decodeUInt16() : null;
    DateTime serverTime = ((mask & 0x08) != 0) ? decodeDateTime() : DateTime.MIN_VALUE;
    UShort serverPicoseconds = ((mask & 0x20) != 0) ? decodeUInt16() : null;

    return new DataValue(
        value, status, sourceTime, sourcePicoseconds, serverTime, serverPicoseconds);
  }

  public DiagnosticInfo decodeDiagnosticInfo() throws UaSerializationException {
    if (depth >= context.getEncodingLimits().getMaxRecursionDepth()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded,
          "max recursion depth exceeded: " + context.getEncodingLimits().getMaxRecursionDepth());
    }

    depth++;
    try {
      int mask = buffer.readByte();

      if (mask == 0) {
        return null;
      } else {
        int symbolicId = ((mask & 0x01) == 0x01) ? buffer.readIntLE() : -1;
        int namespaceUri = ((mask & 0x02) == 0x02) ? buffer.readIntLE() : -1;
        // Part 6 §5.2.2.12: Locale is encoded before LocalizedText.
        int locale = ((mask & 0x08) == 0x08) ? buffer.readIntLE() : -1;
        int localizedText = ((mask & 0x04) == 0x04) ? buffer.readIntLE() : -1;
        String additionalInfo = ((mask & 0x10) == 0x10) ? decodeString() : null;
        StatusCode innerStatusCode = ((mask & 0x20) == 0x20) ? decodeStatusCode() : null;
        DiagnosticInfo innerDiagnosticInfo =
            ((mask & 0x40) == 0x40) ? decodeDiagnosticInfo() : null;

        return new DiagnosticInfo(
            namespaceUri,
            symbolicId,
            locale,
            localizedText,
            additionalInfo,
            innerStatusCode,
            innerDiagnosticInfo);
      }
    } finally {
      depth--;
    }
  }

  public ExpandedNodeId decodeExpandedNodeId() throws UaSerializationException {
    int flags = buffer.getByte(buffer.readerIndex());

    NodeId nodeId = decodeNodeId();

    String namespaceUri = null;
    UInteger serverIndex = UInteger.MIN;

    if ((flags & 0x80) == 0x80) {
      namespaceUri = decodeString();
    }

    if ((flags & 0x40) == 0x40) {
      serverIndex = decodeUInt32();
    }

    ExpandedNodeId.ServerReference server = ExpandedNodeId.ServerReference.of(serverIndex);

    ExpandedNodeId.NamespaceReference namespace;
    if (namespaceUri == null) {
      namespace = ExpandedNodeId.NamespaceReference.of(nodeId.getNamespaceIndex());
    } else {
      namespace = ExpandedNodeId.NamespaceReference.of(namespaceUri);
    }

    return new ExpandedNodeId(server, namespace, nodeId.getIdentifier());
  }

  public ExtensionObject decodeExtensionObject() throws UaSerializationException {
    int readerIndex = buffer.readerIndex();
    if (buffer.readableBytes() >= 3
        && buffer.getByte(readerIndex) == 0
        && buffer.getByte(readerIndex + 1) == 0
        && buffer.getByte(readerIndex + 2) == 0) {
      buffer.readerIndex(readerIndex + 3);
      return NULL_EXTENSION_OBJECT;
    }

    NodeId encodingTypeId = decodeNodeId();
    int encoding = buffer.readByte();

    if (encoding == 0) {
      return ExtensionObject.of(ByteString.NULL_VALUE, encodingTypeId);
    } else if (encoding == 1) {
      ByteString byteString = decodeByteString();

      return ExtensionObject.of(byteString, encodingTypeId);
    } else if (encoding == 2) {
      XmlElement xmlElement = decodeXmlElement();

      return ExtensionObject.of(xmlElement, encodingTypeId);
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "unknown ExtensionObject encoding: " + encoding);
    }
  }

  public LocalizedText decodeLocalizedText() throws UaSerializationException {
    int mask = buffer.readByte();

    String locale = null;
    String text = null;

    if ((mask & 1) == 1) {
      locale = decodeString();
    }

    if ((mask & 2) == 2) {
      text = decodeString();
    }

    return new LocalizedText(locale, text);
  }

  public NodeId decodeNodeId() throws UaSerializationException {
    int format = buffer.readByte() & 0x0F;

    if (format == 0x00) {
      /* Two-byte format */
      int id = buffer.readUnsignedByte();
      return id == 0 ? NodeId.NULL_NUMERIC : new NodeId(UShort.MIN, uint(id));
    } else if (format == 0x01) {
      /* Four-byte format */
      return new NodeId(ushort(buffer.readUnsignedByte()), uint(buffer.readUnsignedShortLE()));
    } else if (format == 0x02) {
      /* Numeric format */
      return new NodeId(decodeUInt16(), decodeUInt32());
    } else if (format == 0x03) {
      /* String format */
      return new NodeId(decodeUInt16(), decodeString());
    } else if (format == 0x04) {
      /* Guid format */
      return new NodeId(decodeUInt16(), decodeGuid());
    } else if (format == 0x05) {
      /* Opaque format */
      UShort ns = decodeUInt16();
      ByteString bs = decodeByteString();
      return (ns.intValue() == 0 && bs.isNull()) ? NodeId.NULL_OPAQUE : new NodeId(ns, bs);
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "invalid NodeId format: " + format);
    }
  }

  public QualifiedName decodeQualifiedName() throws UaSerializationException {
    UShort namespaceIndex = decodeUInt16();
    String name = decodeString();

    // invalid QualifiedNames become "null" QualifiedNames
    if (name != null && name.length() > 512) {
      name = null;
    }

    if (name == null && namespaceIndex.intValue() == 0) {
      return QualifiedName.NULL_VALUE;
    }

    return new QualifiedName(namespaceIndex, name);
  }

  public StatusCode decodeStatusCode() throws UaSerializationException {
    long value = buffer.readUnsignedIntLE();
    return value == 0L ? StatusCode.GOOD : new StatusCode(value);
  }

  public String decodeString() throws UaSerializationException {
    return decodeLengthPrefixedString(CHARSET_UTF8);
  }

  public Variant decodeVariant() throws UaSerializationException {
    if (depth >= context.getEncodingLimits().getMaxRecursionDepth()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded,
          "max recursion depth exceeded: " + context.getEncodingLimits().getMaxRecursionDepth());
    }

    depth++;
    try {
      int encodingMask = buffer.readByte();

      if (encodingMask == 0) {
        return Variant.NULL_VALUE;
      } else {
        int typeId = encodingMask & 0x3F;
        boolean dimensionsEncoded = (encodingMask & 0x40) == 0x40;
        boolean arrayEncoded = (encodingMask & 0x80) == 0x80;

        // Part 6 §5.2.2.16: type ids 26 through 31 are reserved for future builtin types. Decoders
        // shall accept them and assume the value is a ByteString or an array of ByteStrings.
        if (typeId >= 26 && typeId <= 31) {
          typeId = OpcUaDataType.ByteString.getTypeId();
        }

        if (arrayEncoded) {
          int length = buffer.readIntLE();

          if (length == -1) {
            if (dimensionsEncoded) {
              // consume ArrayDimensions so the read position stays aligned
              decodeDimensions();
            }
            return Variant.NULL_VALUE;
          } else {
            checkArrayLength(length);
            checkRemainingBytes(length, MIN_BUILTIN_ELEMENT_SIZE);

            Object flatArray = decodeBuiltinTypeArray(typeId, length);

            if (!dimensionsEncoded) {
              return new Variant(flatArray);
            }

            int[] dimensions = decodeDimensions();

            if (dimensions.length > 0) {
              int dimensionsLength = calculateMatrixLength(dimensions, false);
              if (dimensionsLength != length) {
                throw new UaSerializationException(
                    StatusCodes.Bad_DecodingError,
                    String.format(
                        "matrix dimensions do not match array length (dimensionsLength=%s,"
                            + " arrayLength=%s)",
                        dimensionsLength, length));
              }
            }

            Object value =
                dimensions.length > 1
                    ? new Matrix(flatArray, dimensions, OpcUaDataType.fromTypeId(typeId))
                    : flatArray;

            return new Variant(value);
          }
        } else {
          Object value = decodeBuiltinType(typeId);

          return new Variant(value);
        }
      }
    } finally {
      depth--;
    }
  }

  @Nullable
  private String decodeLengthPrefixedString(Charset charset) {
    int length = buffer.readIntLE();

    if (length == -1) {
      return null;
    } else {
      if (length > context.getEncodingLimits().getMaxMessageSize()) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            String.format(
                "string length exceeds max message size (length=%s, max=%s)",
                length, context.getEncodingLimits().getMaxMessageSize()));
      }

      checkRemainingBytes(length, Byte.BYTES);

      String str = buffer.toString(buffer.readerIndex(), length, charset);
      buffer.skipBytes(length);
      return str;
    }
  }

  private String decodeNullTerminatedString(Charset charset) {
    int indexOfNull = buffer.forEachByte(ByteProcessor.FIND_NUL);

    if (indexOfNull == -1) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "null terminator not found");
    }

    int index = buffer.readerIndex();
    int length = indexOfNull - index;
    String str = buffer.toString(index, length, charset);
    buffer.skipBytes(length + 1);

    return str;
  }

  private int[] decodeDimensions() {
    int length = buffer.readIntLE();

    if (length == -1) {
      return new int[0];
    } else {
      checkArrayLength(length);
      checkRemainingBytes(length, Integer.BYTES);
      checkMatrixRank(length);

      int[] is = new int[length];
      for (int i = 0; i < length; i++) {
        is[i] = buffer.readIntLE();
      }
      return is;
    }
  }

  private Object decodeBuiltinType(int typeId) throws UaSerializationException {
    return switch (typeId) {
      case 1 -> decodeBoolean();
      case 2 -> decodeSByte();
      case 3 -> decodeByte();
      case 4 -> decodeInt16();
      case 5 -> decodeUInt16();
      case 6 -> decodeInt32();
      case 7 -> decodeUInt32();
      case 8 -> decodeInt64();
      case 9 -> decodeUInt64();
      case 10 -> decodeFloat();
      case 11 -> decodeDouble();
      case 12 -> decodeString();
      case 13 -> decodeDateTime();
      case 14 -> decodeGuid();
      case 15 -> decodeByteString();
      case 16 -> decodeXmlElement();
      case 17 -> decodeNodeId();
      case 18 -> decodeExpandedNodeId();
      case 19 -> decodeStatusCode();
      case 20 -> decodeQualifiedName();
      case 21 -> decodeLocalizedText();
      case 22 -> decodeExtensionObject();
      case 23 -> decodeDataValue();
      case 24 -> decodeVariant();
      case 25 -> decodeDiagnosticInfo();
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "unknown builtin type: " + typeId);
    };
  }

  /**
   * Decode {@code length} elements of the builtin type identified by {@code typeId} into a new
   * array.
   *
   * <p>The component type of the returned array is the builtin type's backing class, i.e. the same
   * {@link Class} that {@link OpcUaDataType#getBackingClass(int)} reports for {@code typeId}.
   * Callers rely on this: {@link Matrix} and {@link Variant} both derive their DataType from the
   * component type, including when the array is empty.
   *
   * @param typeId the id of the builtin type to decode.
   * @param length the number of elements to decode.
   * @return an array of {@code length} decoded elements.
   * @throws UaSerializationException if {@code typeId} is not a builtin type id.
   */
  private Object decodeBuiltinTypeArray(int typeId, int length) throws UaSerializationException {
    return switch (typeId) {
      case 1 -> decodeBooleanArrayElements(length);
      case 2 -> decodeSByteArrayElements(length);
      case 3 -> decodeByteArrayElements(length);
      case 4 -> decodeInt16ArrayElements(length);
      case 5 -> decodeUInt16ArrayElements(length);
      case 6 -> decodeInt32ArrayElements(length);
      case 7 -> decodeUInt32ArrayElements(length);
      case 8 -> decodeInt64ArrayElements(length);
      case 9 -> decodeUInt64ArrayElements(length);
      case 10 -> decodeFloatArrayElements(length);
      case 11 -> decodeDoubleArrayElements(length);
      case 12 ->
          decodeVariableArrayElements(length, EMPTY_STRINGS, String[]::new, this::decodeString);
      case 13 -> decodeDateTimeArrayElements(length);
      case 14 -> decodeVariableArrayElements(length, EMPTY_GUIDS, UUID[]::new, this::decodeGuid);
      case 15 ->
          decodeVariableArrayElements(
              length, EMPTY_BYTE_STRINGS, ByteString[]::new, this::decodeByteString);
      case 16 ->
          decodeVariableArrayElements(
              length, EMPTY_XML_ELEMENTS, XmlElement[]::new, this::decodeXmlElement);
      case 17 ->
          decodeVariableArrayElements(length, EMPTY_NODE_IDS, NodeId[]::new, this::decodeNodeId);
      case 18 ->
          decodeVariableArrayElements(
              length, EMPTY_EXPANDED_NODE_IDS, ExpandedNodeId[]::new, this::decodeExpandedNodeId);
      case 19 -> decodeStatusCodeArrayElements(length);
      case 20 ->
          decodeVariableArrayElements(
              length, EMPTY_QUALIFIED_NAMES, QualifiedName[]::new, this::decodeQualifiedName);
      case 21 ->
          decodeVariableArrayElements(
              length, EMPTY_LOCALIZED_TEXTS, LocalizedText[]::new, this::decodeLocalizedText);
      case 22 ->
          decodeVariableArrayElements(
              length, EMPTY_EXTENSION_OBJECTS, ExtensionObject[]::new, this::decodeExtensionObject);
      case 23 -> decodeDataValueArrayElements(length);
      case 24 -> decodeVariantArrayElements(length);
      case 25 -> decodeDiagnosticInfoArrayElements(length);
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "unknown builtin type: " + typeId);
    };
  }

  private byte[] arrayBlockBytes() {
    byte[] bytes = arrayBlockBytes;
    if (bytes == null) {
      bytes = new byte[ARRAY_BLOCK_SIZE];
      arrayBlockBytes = bytes;
    }
    return bytes;
  }

  private int readArrayLength() throws UaSerializationException {
    int length = buffer.readIntLE();
    if (length != -1) {
      checkArrayLength(length);
    }
    return length;
  }

  private Boolean[] decodeBooleanArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Byte.BYTES);
    if (length == 0) return EMPTY_BOOLEANS;
    Boolean[] values = new Boolean[length];
    if (length <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = buffer.readBoolean();
      }
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    for (int offset = 0; offset < length; ) {
      int count = Math.min(ARRAY_BLOCK_SIZE, length - offset);
      buffer.readBytes(bytes, 0, count);
      for (int i = 0; i < count; i++) {
        values[offset + i] = bytes[i] != 0;
      }
      offset += count;
    }
    return values;
  }

  private Byte[] decodeSByteArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Byte.BYTES);
    if (length == 0) return EMPTY_SBYTES;
    Byte[] values = new Byte[length];
    if (length <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = buffer.readByte();
      }
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    for (int offset = 0; offset < length; ) {
      int count = Math.min(ARRAY_BLOCK_SIZE, length - offset);
      buffer.readBytes(bytes, 0, count);
      for (int i = 0; i < count; i++) {
        values[offset + i] = bytes[i];
      }
      offset += count;
    }
    return values;
  }

  private UByte[] decodeByteArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Byte.BYTES);
    if (length == 0) return EMPTY_BYTES;
    UByte[] values = new UByte[length];
    if (length <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = ubyte(buffer.readUnsignedByte());
      }
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    for (int offset = 0; offset < length; ) {
      int count = Math.min(ARRAY_BLOCK_SIZE, length - offset);
      buffer.readBytes(bytes, 0, count);
      for (int i = 0; i < count; i++) {
        values[offset + i] = ubyte(bytes[i] & 0xFF);
      }
      offset += count;
    }
    return values;
  }

  private Short[] decodeInt16ArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Short.BYTES);
    if (length == 0) return EMPTY_INT16S;
    Short[] values = new Short[length];
    int byteLength = length << 1;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = buffer.readShortLE();
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        values[i] = nio.getShort(base + (i << 1));
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Short.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 1);
      for (int i = 0; i < count; i++) {
        values[offset + i] = (short) SHORT_LE.get(bytes, i << 1);
      }
      offset += count;
    }
    return values;
  }

  private UShort[] decodeUInt16ArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Short.BYTES);
    if (length == 0) return EMPTY_UINT16S;
    UShort[] values = new UShort[length];
    int byteLength = length << 1;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = ushort(buffer.readUnsignedShortLE());
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        values[i] = ushort(nio.getShort(base + (i << 1)) & 0xFFFF);
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Short.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 1);
      for (int i = 0; i < count; i++) {
        values[offset + i] = ushort(((short) SHORT_LE.get(bytes, i << 1)) & 0xFFFF);
      }
      offset += count;
    }
    return values;
  }

  private Integer[] decodeInt32ArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Integer.BYTES);
    if (length == 0) return EMPTY_INT32S;
    Integer[] values = new Integer[length];
    int byteLength = length << 2;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = buffer.readIntLE();
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        values[i] = nio.getInt(base + (i << 2));
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Integer.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 2);
      for (int i = 0; i < count; i++) {
        values[offset + i] = (int) INT_LE.get(bytes, i << 2);
      }
      offset += count;
    }
    return values;
  }

  private UInteger[] decodeUInt32ArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Integer.BYTES);
    if (length == 0) return EMPTY_UINT32S;
    UInteger[] values = new UInteger[length];
    int byteLength = length << 2;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = uint(buffer.readUnsignedIntLE());
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        values[i] = uint(nio.getInt(base + (i << 2)) & 0xFFFFFFFFL);
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Integer.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 2);
      for (int i = 0; i < count; i++) {
        values[offset + i] = uint(((int) INT_LE.get(bytes, i << 2)) & 0xFFFFFFFFL);
      }
      offset += count;
    }
    return values;
  }

  private Long[] decodeInt64ArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Long.BYTES);
    if (length == 0) return EMPTY_INT64S;
    Long[] values = new Long[length];
    int byteLength = length << 3;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = buffer.readLongLE();
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        values[i] = nio.getLong(base + (i << 3));
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Long.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 3);
      for (int i = 0; i < count; i++) {
        values[offset + i] = (long) LONG_LE.get(bytes, i << 3);
      }
      offset += count;
    }
    return values;
  }

  private ULong[] decodeUInt64ArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Long.BYTES);
    if (length == 0) return EMPTY_UINT64S;
    ULong[] values = new ULong[length];
    int byteLength = length << 3;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = ulong(buffer.readLongLE());
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        values[i] = ulong(nio.getLong(base + (i << 3)));
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Long.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 3);
      for (int i = 0; i < count; i++) {
        values[offset + i] = ulong((long) LONG_LE.get(bytes, i << 3));
      }
      offset += count;
    }
    return values;
  }

  private Float[] decodeFloatArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Float.BYTES);
    if (length == 0) return EMPTY_FLOATS;
    Float[] values = new Float[length];
    int byteLength = length << 2;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = buffer.readFloatLE();
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        values[i] = nio.getFloat(base + (i << 2));
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Float.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 2);
      for (int i = 0; i < count; i++) {
        values[offset + i] = (float) FLOAT_LE.get(bytes, i << 2);
      }
      offset += count;
    }
    return values;
  }

  private Double[] decodeDoubleArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Double.BYTES);
    if (length == 0) return EMPTY_DOUBLES;
    Double[] values = new Double[length];
    int byteLength = length << 3;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = boxDouble(buffer.readDoubleLE());
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        values[i] = boxDouble(nio.getDouble(base + (i << 3)));
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Double.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 3);
      for (int i = 0; i < count; i++) {
        values[offset + i] = boxDouble((double) DOUBLE_LE.get(bytes, i << 3));
      }
      offset += count;
    }
    return values;
  }

  private DateTime[] decodeDateTimeArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Long.BYTES);
    if (length == 0) return EMPTY_DATE_TIMES;
    DateTime[] values = new DateTime[length];
    int byteLength = length << 3;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        long utc = buffer.readLongLE();
        values[i] = utc == 0L ? DateTime.MIN_VALUE : new DateTime(utc);
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        long utc = nio.getLong(base + (i << 3));
        values[i] = utc == 0L ? DateTime.MIN_VALUE : new DateTime(utc);
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Long.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 3);
      for (int i = 0; i < count; i++) {
        long utc = (long) LONG_LE.get(bytes, i << 3);
        values[offset + i] = utc == 0L ? DateTime.MIN_VALUE : new DateTime(utc);
      }
      offset += count;
    }
    return values;
  }

  private StatusCode[] decodeStatusCodeArrayElements(int length) throws UaSerializationException {
    checkRemainingBytes(length, Integer.BYTES);
    if (length == 0) return EMPTY_STATUS_CODES;
    if (length == 1) {
      return new StatusCode[] {decodeStatusCode()};
    }
    StatusCode[] values = new StatusCode[length];
    int byteLength = length << 2;
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        values[i] = decodeStatusCode();
      }
      return values;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && buffer.nioBufferCount() == 1) {
      int readerIndex = buffer.readerIndex();
      ByteBuffer nio = buffer.nioBuffer(readerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        int raw = nio.getInt(base + (i << 2));
        values[i] = raw == 0 ? StatusCode.GOOD : new StatusCode(raw & 0xFFFFFFFFL);
      }
      buffer.readerIndex(readerIndex + byteLength);
      return values;
    }
    byte[] bytes = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Integer.BYTES;
    for (int offset = 0; offset < length; ) {
      int count = Math.min(perBlock, length - offset);
      buffer.readBytes(bytes, 0, count << 2);
      for (int i = 0; i < count; i++) {
        int raw = (int) INT_LE.get(bytes, i << 2);
        values[offset + i] = raw == 0 ? StatusCode.GOOD : new StatusCode(raw & 0xFFFFFFFFL);
      }
      offset += count;
    }
    return values;
  }

  private DataValue[] decodeDataValueArrayElements(int length) throws UaSerializationException {
    if (length == 0) return EMPTY_DATA_VALUES;
    if (length == 1) return new DataValue[] {decodeDataValue()};
    DataValue[] values = new DataValue[Math.min(length, MAX_INITIAL_ARRAY_CAPACITY)];
    for (int i = 0; i < length; i++) {
      if (i == values.length) {
        values = Arrays.copyOf(values, (int) Math.min(length, 2L * values.length));
      }
      values[i] = decodeDataValue();
    }
    return values;
  }

  private Variant[] decodeVariantArrayElements(int length) throws UaSerializationException {
    if (length == 0) return EMPTY_VARIANTS;
    if (length == 1) return new Variant[] {decodeVariant()};
    Variant[] values = new Variant[Math.min(length, MAX_INITIAL_ARRAY_CAPACITY)];
    for (int i = 0; i < length; i++) {
      if (i == values.length) {
        values = Arrays.copyOf(values, (int) Math.min(length, 2L * values.length));
      }
      values[i] = decodeVariant();
    }
    return values;
  }

  private DiagnosticInfo[] decodeDiagnosticInfoArrayElements(int length)
      throws UaSerializationException {
    if (length == 0) return EMPTY_DIAGNOSTIC_INFOS;
    if (length == 1) return new DiagnosticInfo[] {decodeDiagnosticInfo()};
    DiagnosticInfo[] values = new DiagnosticInfo[Math.min(length, MAX_INITIAL_ARRAY_CAPACITY)];
    for (int i = 0; i < length; i++) {
      if (i == values.length) {
        values = Arrays.copyOf(values, (int) Math.min(length, 2L * values.length));
      }
      values[i] = decodeDiagnosticInfo();
    }
    return values;
  }

  private static <T> T[] decodeVariableArrayElements(
      int length, T[] empty, IntFunction<T[]> newArray, Supplier<T> decodeElement) {
    if (length == 0) {
      return empty;
    }
    return decodeElements(length, newArray, decodeElement);
  }

  @Override
  public Boolean decodeBoolean(String field) throws UaSerializationException {
    return decodeBoolean();
  }

  @Override
  public Byte decodeSByte(String field) throws UaSerializationException {
    return decodeSByte();
  }

  @Override
  public Short decodeInt16(String field) throws UaSerializationException {
    return decodeInt16();
  }

  @Override
  public Integer decodeInt32(String field) throws UaSerializationException {
    return decodeInt32();
  }

  @Override
  public Long decodeInt64(String field) throws UaSerializationException {
    return decodeInt64();
  }

  @Override
  public UByte decodeByte(String field) throws UaSerializationException {
    return decodeByte();
  }

  @Override
  public UShort decodeUInt16(String field) throws UaSerializationException {
    return decodeUInt16();
  }

  @Override
  public UInteger decodeUInt32(String field) throws UaSerializationException {
    return decodeUInt32();
  }

  @Override
  public ULong decodeUInt64(String field) throws UaSerializationException {
    return decodeUInt64();
  }

  @Override
  public Float decodeFloat(String field) throws UaSerializationException {
    return decodeFloat();
  }

  @Override
  public Double decodeDouble(String field) throws UaSerializationException {
    return decodeDouble();
  }

  @Override
  public String decodeString(String field) throws UaSerializationException {
    return decodeString();
  }

  @Override
  public DateTime decodeDateTime(String field) throws UaSerializationException {
    return decodeDateTime();
  }

  @Override
  public UUID decodeGuid(String field) throws UaSerializationException {
    return decodeGuid();
  }

  @Override
  public ByteString decodeByteString(String field) throws UaSerializationException {
    return decodeByteString();
  }

  @Override
  public XmlElement decodeXmlElement(String field) throws UaSerializationException {
    return decodeXmlElement();
  }

  @Override
  public NodeId decodeNodeId(String field) throws UaSerializationException {
    return decodeNodeId();
  }

  @Override
  public ExpandedNodeId decodeExpandedNodeId(String field) throws UaSerializationException {
    return decodeExpandedNodeId();
  }

  @Override
  public StatusCode decodeStatusCode(String field) throws UaSerializationException {
    return decodeStatusCode();
  }

  @Override
  public QualifiedName decodeQualifiedName(String field) throws UaSerializationException {
    return decodeQualifiedName();
  }

  @Override
  public LocalizedText decodeLocalizedText(String field) throws UaSerializationException {
    return decodeLocalizedText();
  }

  @Override
  public ExtensionObject decodeExtensionObject(String field) throws UaSerializationException {
    return decodeExtensionObject();
  }

  @Override
  public DataValue decodeDataValue(String field) throws UaSerializationException {
    return decodeDataValue();
  }

  @Override
  public Variant decodeVariant(String field) throws UaSerializationException {
    return decodeVariant();
  }

  @Override
  public DiagnosticInfo decodeDiagnosticInfo(String field) throws UaSerializationException {
    return decodeDiagnosticInfo();
  }

  @Override
  public UaMessageType decodeMessage(String field) throws UaSerializationException {
    NodeId encodingId = decodeNodeId();

    DataTypeCodec codec = context.getDataTypeManager().getCodec(encodingId);

    if (codec != null) {
      return (UaMessageType) decodeNested(codec);
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "no codec registered: " + encodingId);
    }
  }

  @Override
  public Integer decodeEnum(String field) {
    return decodeInt32(field);
  }

  @Override
  public UaStructuredType decodeStruct(String field, NodeId dataTypeId)
      throws UaSerializationException {

    DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

    if (codec != null) {
      return decodeNested(codec);
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "no codec registered: " + dataTypeId);
    }
  }

  @Override
  public UaStructuredType decodeStruct(String field, ExpandedNodeId dataTypeId)
      throws UaSerializationException {

    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(() ->
                new UaSerializationException(
                    StatusCodes.Bad_DecodingError, "namespace not registered: " + dataTypeId));

    return decodeStruct(field, localDataTypeId);
  }

  @Override
  public UaStructuredType decodeStruct(String field, DataTypeCodec codec)
      throws UaSerializationException {

    return decodeNested(codec);
  }

  /**
   * Decode a structure one nesting level deeper, refusing it past MaxRecursionDepth.
   *
   * <p>The level is counted per thread, so nesting through ExtensionObject bodies, each decoded by
   * a new decoder, adds up.
   */
  private UaStructuredType decodeNested(DataTypeCodec codec) throws UaSerializationException {
    int previous = NestingLevels.DECODED_STRUCTURES.enter(context);
    try {
      int previousBudgetScope = ZeroByteElementBudget.enter();
      try {
        return codec.decode(context, this);
      } finally {
        ZeroByteElementBudget.exit(previousBudgetScope);
      }
    } finally {
      NestingLevels.DECODED_STRUCTURES.exit(previous);
    }
  }

  @Override
  public Boolean @Nullable [] decodeBooleanArray(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeBooleanArrayElements(length);
  }

  @Override
  public Byte @Nullable [] decodeSByteArray(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeSByteArrayElements(length);
  }

  @Override
  public Short @Nullable [] decodeInt16Array(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeInt16ArrayElements(length);
  }

  @Override
  public Integer @Nullable [] decodeInt32Array(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeInt32ArrayElements(length);
  }

  @Override
  public Long @Nullable [] decodeInt64Array(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeInt64ArrayElements(length);
  }

  @Override
  public UByte @Nullable [] decodeByteArray(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeByteArrayElements(length);
  }

  @Override
  public UShort @Nullable [] decodeUInt16Array(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeUInt16ArrayElements(length);
  }

  @Override
  public UInteger @Nullable [] decodeUInt32Array(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeUInt32ArrayElements(length);
  }

  @Override
  public ULong @Nullable [] decodeUInt64Array(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeUInt64ArrayElements(length);
  }

  @Override
  public Float @Nullable [] decodeFloatArray(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeFloatArrayElements(length);
  }

  @Override
  public Double @Nullable [] decodeDoubleArray(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeDoubleArrayElements(length);
  }

  @Override
  public String @Nullable [] decodeStringArray(String field) throws UaSerializationException {
    return decodeBuiltinArray(EMPTY_STRINGS, String[]::new, this::decodeString);
  }

  @Override
  public DateTime @Nullable [] decodeDateTimeArray(String field) throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeDateTimeArrayElements(length);
  }

  @Override
  public UUID @Nullable [] decodeGuidArray(String field) throws UaSerializationException {
    return decodeBuiltinArray(EMPTY_GUIDS, UUID[]::new, this::decodeGuid);
  }

  @Override
  public ByteString @Nullable [] decodeByteStringArray(String field)
      throws UaSerializationException {
    return decodeBuiltinArray(EMPTY_BYTE_STRINGS, ByteString[]::new, this::decodeByteString);
  }

  @Override
  public XmlElement @Nullable [] decodeXmlElementArray(String field)
      throws UaSerializationException {
    return decodeBuiltinArray(EMPTY_XML_ELEMENTS, XmlElement[]::new, this::decodeXmlElement);
  }

  @Override
  public NodeId @Nullable [] decodeNodeIdArray(String field) throws UaSerializationException {
    return decodeBuiltinArray(EMPTY_NODE_IDS, NodeId[]::new, this::decodeNodeId);
  }

  @Override
  public ExpandedNodeId @Nullable [] decodeExpandedNodeIdArray(String field)
      throws UaSerializationException {
    return decodeBuiltinArray(
        EMPTY_EXPANDED_NODE_IDS, ExpandedNodeId[]::new, this::decodeExpandedNodeId);
  }

  @Override
  public StatusCode @Nullable [] decodeStatusCodeArray(String field)
      throws UaSerializationException {
    int length = readArrayLength();
    return length == -1 ? null : decodeStatusCodeArrayElements(length);
  }

  @Override
  public QualifiedName @Nullable [] decodeQualifiedNameArray(String field)
      throws UaSerializationException {
    return decodeBuiltinArray(
        EMPTY_QUALIFIED_NAMES, QualifiedName[]::new, this::decodeQualifiedName);
  }

  @Override
  public LocalizedText @Nullable [] decodeLocalizedTextArray(String field)
      throws UaSerializationException {
    return decodeBuiltinArray(
        EMPTY_LOCALIZED_TEXTS, LocalizedText[]::new, this::decodeLocalizedText);
  }

  @Override
  public ExtensionObject @Nullable [] decodeExtensionObjectArray(String field)
      throws UaSerializationException {
    return decodeBuiltinArray(
        EMPTY_EXTENSION_OBJECTS, ExtensionObject[]::new, this::decodeExtensionObject);
  }

  @Override
  public DataValue @Nullable [] decodeDataValueArray(String field) throws UaSerializationException {
    int length = readArrayLength();
    if (length == -1) {
      return null;
    }
    checkRemainingBytes(length, MIN_BUILTIN_ELEMENT_SIZE);
    return decodeDataValueArrayElements(length);
  }

  @Override
  public Variant @Nullable [] decodeVariantArray(String field) throws UaSerializationException {
    int length = readArrayLength();
    if (length == -1) {
      return null;
    }
    checkRemainingBytes(length, MIN_BUILTIN_ELEMENT_SIZE);
    return decodeVariantArrayElements(length);
  }

  @Override
  public DiagnosticInfo @Nullable [] decodeDiagnosticInfoArray(String field)
      throws UaSerializationException {
    int length = readArrayLength();
    if (length == -1) {
      return null;
    }
    checkRemainingBytes(length, MIN_BUILTIN_ELEMENT_SIZE);
    return decodeDiagnosticInfoArrayElements(length);
  }

  @Override
  public Integer @Nullable [] decodeEnumArray(String field) throws UaSerializationException {
    return decodeInt32Array(field);
  }

  @Override
  public UaStructuredType @Nullable [] decodeStructArray(String field, NodeId dataTypeId)
      throws UaSerializationException {

    int length = buffer.readIntLE();

    if (length == -1) {
      return null;
    } else {
      checkArrayLength(length);

      DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

      if (codec == null) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "no codec registered: " + dataTypeId);
      }

      // No remaining-bytes check: a structure with no fields encodes as zero bytes.
      if (length == 0) {
        return (UaStructuredType[]) Array.newInstance(codec.getType(), 0);
      }

      // The elements are siblings, so they share one nesting level, entered once for the array.
      int previous = NestingLevels.DECODED_STRUCTURES.enter(context);
      try {
        return decodeBoundedElements(
            length,
            n -> (UaStructuredType[]) Array.newInstance(codec.getType(), n),
            () -> codec.decode(context, this));
      } finally {
        NestingLevels.DECODED_STRUCTURES.exit(previous);
      }
    }
  }

  @Override
  public UaStructuredType @Nullable [] decodeStructArray(String field, ExpandedNodeId dataTypeId)
      throws UaSerializationException {
    NodeId dataTypeNodeId = dataTypeId.toNodeId(context.getNamespaceTable()).orElse(null);

    if (dataTypeNodeId != null) {
      return decodeStructArray(field, dataTypeNodeId);
    } else {
      if (dataTypeId.isLocal()) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "namespace not registered: " + dataTypeId.namespace());
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "ExpandedNodeId not local: " + dataTypeId);
      }
    }
  }

  private void checkArrayLength(int length) throws UaSerializationException {
    if (length < 0) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError,
          String.format("array length must not be negative (length=%s)", length));
    }

    if (length > context.getEncodingLimits().getMaxMessageSize()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded,
          String.format(
              "array length exceeds max message size (length=%s, max=%s)",
              length, context.getEncodingLimits().getMaxMessageSize()));
    }
  }

  /**
   * Check that the bytes left to read can hold {@code length} elements of at least {@code
   * elementSize} bytes each.
   *
   * <p>Call this before allocating anything sized by a length read from the message. Only use it
   * where the elements follow immediately and have a known minimum size; structures can encode as
   * zero bytes, so structure arrays are not checked this way.
   */
  private void checkRemainingBytes(int length, int elementSize) throws UaSerializationException {
    long required = (long) length * elementSize;

    if (required > buffer.readableBytes()) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError,
          String.format(
              "length exceeds remaining bytes (length=%s, required=%s, remaining=%s)",
              length, required, buffer.readableBytes()));
    }
  }

  /**
   * Read an array length, then decode that many builtin elements with {@code decodeElement}.
   *
   * @return the decoded array, or {@code null} if the encoded length is -1.
   */
  private <T> T @Nullable [] decodeBuiltinArray(
      T[] empty, IntFunction<T[]> newArray, Supplier<T> decodeElement)
      throws UaSerializationException {

    int length = buffer.readIntLE();

    if (length == -1) {
      return null;
    } else if (length == 0) {
      return empty;
    } else {
      checkArrayLength(length);
      checkRemainingBytes(length, MIN_BUILTIN_ELEMENT_SIZE);

      return decodeElements(length, newArray, decodeElement);
    }
  }

  private long bitPosition() {
    return ((long) buffer.readerIndex() << 3) - bitsRemaining;
  }

  private <T> T[] decodeBoundedElements(
      int length, IntFunction<T[]> newArray, Supplier<T> decodeElement)
      throws UaSerializationException {

    if (length == 0) {
      return newArray.apply(0);
    }

    int previousBudgetScope = ZeroByteElementBudget.enter();
    try {
      T[] values = newArray.apply(Math.min(length, MAX_INITIAL_ARRAY_CAPACITY));

      for (int i = 0; i < length; i++) {
        long positionBefore = bitPosition();
        T element = decodeElement.get();

        if (bitPosition() == positionBefore) {
          ZeroByteElementBudget.record(context);
        }

        if (i == values.length) {
          values = Arrays.copyOf(values, (int) Math.min(length, 2L * values.length));
        }

        values[i] = element;
      }

      return values;
    } finally {
      ZeroByteElementBudget.exit(previousBudgetScope);
    }
  }

  /**
   * Decode {@code length} elements with {@code decodeElement} into an array created by {@code
   * newArray}.
   *
   * <p>The array starts with room for at most {@link #MAX_INITIAL_ARRAY_CAPACITY} elements and
   * grows as elements are decoded, so a length that the message does not back with elements never
   * allocates more than that up front. Nested arrays, such as a Variant array of Variant arrays,
   * would otherwise each hold their full declared length at once.
   *
   * @return an array of exactly {@code length} elements, with the component type of {@code
   *     newArray}'s arrays.
   */
  private static <T> T[] decodeElements(
      int length, IntFunction<T[]> newArray, Supplier<T> decodeElement) {

    T[] values = newArray.apply(Math.min(length, MAX_INITIAL_ARRAY_CAPACITY));

    for (int i = 0; i < length; i++) {
      if (i == values.length) {
        values = Arrays.copyOf(values, (int) Math.min(length, 2L * values.length));
      }

      values[i] = decodeElement.get();
    }

    return values;
  }

  private static void checkMatrixRank(int rank) throws UaSerializationException {
    if (rank > MAX_MATRIX_RANK) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded,
          String.format("matrix rank exceeds max rank (rank=%s, max=%s)", rank, MAX_MATRIX_RANK));
    }
  }

  private int calculateMatrixLength(int[] dimensions, boolean allowEmpty)
      throws UaSerializationException {

    checkMatrixRank(dimensions.length);

    int zeros = 0;

    for (int dimension : dimensions) {
      if (dimension < 0) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError,
            String.format("matrix dimension must not be negative (dimension=%s)", dimension));
      }

      if (dimension == 0) {
        if (!allowEmpty) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError,
              String.format("matrix dimension must be positive (dimension=%s)", dimension));
        }
        zeros++;
      }
    }

    if (zeros > 0) {
      if (zeros != dimensions.length) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError,
            String.format(
                "matrix dimensions must be all zero or all positive (dimensions=%s)",
                Arrays.toString(dimensions)));
      }
      return 0;
    }

    int maxMessageSize = context.getEncodingLimits().getMaxMessageSize();
    long length = 1L;

    for (int dimension : dimensions) {
      if (dimension > maxMessageSize) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            String.format(
                "matrix dimension exceeds max message size (dimension=%s, max=%s)",
                dimension, maxMessageSize));
      }

      length *= dimension;

      if (length > maxMessageSize) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            String.format(
                "matrix length exceeds max message size (dimensions=%s, max=%s)",
                Arrays.toString(dimensions), maxMessageSize));
      }
    }

    return (int) length;
  }

  @Override
  public Matrix decodeMatrix(String field, OpcUaDataType dataType) throws UaSerializationException {
    int[] dimensions = decodeMatrixDimensions();
    if (dimensions == null) return Matrix.ofNull();

    int length = calculateMatrixLength(dimensions, true);
    checkRemainingBytes(length, MIN_BUILTIN_ELEMENT_SIZE);

    Object flatArray = decodeBuiltinTypeArray(dataType.getTypeId(), length);

    return new Matrix(flatArray, dimensions, dataType);
  }

  @Override
  public Matrix decodeEnumMatrix(String field) throws UaSerializationException {
    return decodeMatrix(field, OpcUaDataType.Int32);
  }

  @Override
  public Matrix decodeStructMatrix(String field, NodeId dataTypeId)
      throws UaSerializationException {
    int[] dimensions = decodeMatrixDimensions();
    if (dimensions == null) return Matrix.ofNull();

    int length = calculateMatrixLength(dimensions, true);

    DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

    if (codec == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "no codec registered: " + dataTypeId);
    }

    // Kept as Object[]: DataTypeCodec.getType() is unbounded, so generic codecs may report a
    // component type that is not a UaStructuredType (the encoder supports such matrices too).
    // No remaining-bytes check: a structure with no fields encodes as zero bytes.
    Object[] flatArray;
    if (length == 0) {
      flatArray = (Object[]) Array.newInstance(codec.getType(), 0);
    } else {
      // The elements are siblings, so they share one nesting level, entered once for the matrix.
      int previous = NestingLevels.DECODED_STRUCTURES.enter(context);
      try {
        flatArray =
            decodeBoundedElements(
                length,
                n -> (Object[]) Array.newInstance(codec.getType(), n),
                () -> codec.decode(context, this));
      } finally {
        NestingLevels.DECODED_STRUCTURES.exit(previous);
      }
    }

    return new Matrix(flatArray, dimensions, OpcUaDataType.ExtensionObject, dataTypeId.expanded());
  }

  @Override
  public Matrix decodeStructMatrix(String field, ExpandedNodeId dataTypeId)
      throws UaSerializationException {
    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(() ->
                new UaSerializationException(
                    StatusCodes.Bad_DecodingError,
                    "decodeStructMatrix: namespace not registered: " + dataTypeId));

    return decodeStructMatrix(field, localDataTypeId);
  }

  private int @Nullable [] decodeMatrixDimensions() {
    int length = buffer.readIntLE();

    if (length == -1) {
      return null;
    } else {
      checkArrayLength(length);

      // Part 6 §5.2.5, Table 28: the number of dimensions shall be at least 2. Matrix requires the
      // same, so reject the count here before any values are read.
      if (length < 2) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError,
            String.format("matrix must have at least 2 dimensions (dimensions=%s)", length));
      }

      checkRemainingBytes(length, Integer.BYTES);
      checkMatrixRank(length);

      int[] dimensions = new int[length];
      for (int i = 0; i < length; i++) {
        dimensions[i] = buffer.readIntLE();
      }

      return dimensions;
    }
  }

  /**
   * Per-thread counter for decoded elements that consume no input bytes or bits.
   *
   * <p>The counter is scoped to the outermost decode operation on the current thread so nested
   * structure arrays, fixed-length BSD arrays, and ExtensionObject bodies decoded inline share one
   * cumulative budget. Leaving the outermost scope resets the count so reused threads never retain
   * stale state.
   */
  private static final class ZeroByteElementBudget {

    // state[0] = active decode scope depth, state[1] = cumulative zero-byte elements in scope
    private static final ThreadLocal<int[]> STATE = ThreadLocal.withInitial(() -> new int[2]);

    static int enter() {
      int[] state = STATE.get();
      int previous = state[0];
      state[0] = previous + 1;
      return previous;
    }

    static void exit(int previous) {
      int[] state = STATE.get();
      state[0] = previous;
      if (previous == 0) {
        state[1] = 0;
      }
    }

    static void record(EncodingContext context) throws UaSerializationException {
      int limit = Math.min(context.getEncodingLimits().getMaxMessageSize(), MAX_ZERO_BYTE_ELEMENTS);
      int[] state = STATE.get();
      int count = ++state[1];

      if (count > limit) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            "zero-byte structure element count exceeds limit: " + limit);
      }
    }
  }
}
