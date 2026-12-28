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

import io.netty.buffer.ByteBuf;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.NestingLevels;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaEnumeratedType;
import org.eclipse.milo.opcua.stack.core.types.UaMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.NamespaceReference;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.NamespaceReference.NamespaceIndex;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.NamespaceReference.NamespaceUri;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.ServerReference;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.ServerReference.ServerIndex;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.ServerReference.ServerUri;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.OptionSetUI16;
import org.eclipse.milo.opcua.stack.core.types.builtin.OptionSetUI32;
import org.eclipse.milo.opcua.stack.core.types.builtin.OptionSetUI64;
import org.eclipse.milo.opcua.stack.core.types.builtin.OptionSetUI8;
import org.eclipse.milo.opcua.stack.core.types.builtin.OptionSetUInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.IdType;
import org.eclipse.milo.opcua.stack.core.util.ArrayUtil;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

public class OpcUaBinaryEncoder implements UaEncoder {

  private static final Charset CHARSET_UTF8 = StandardCharsets.UTF_8;
  private static final Charset CHARSET_UTF16 = StandardCharsets.UTF_16;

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

  private ByteBuf buffer;

  private int currentByte;
  private int bitCount;

  private byte @Nullable [] arrayBlockBytes;

  private final EncodingContext context;

  public OpcUaBinaryEncoder(EncodingContext context) {
    this.context = context;
  }

  public OpcUaBinaryEncoder setBuffer(ByteBuf buffer) {
    this.buffer = buffer;
    return this;
  }

  @Override
  public EncodingContext getEncodingContext() {
    return context;
  }

  public <T> void encodeArray(T[] values, Consumer<T> write) throws UaSerializationException {
    if (values == null) {
      buffer.writeIntLE(-1);
    } else {
      if (values.length > context.getEncodingLimits().getMaxMessageSize()) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded, "array length exceeds max message size");
      }

      encodeInt32(values.length);

      encodeBoundedElements(values.length, i -> write.accept(values[i]));
    }
  }

  /**
   * Encode the elements of {@code values} without writing a length prefix, enforcing the encoder's
   * array length limit and zero-byte element budget.
   *
   * @param values the elements to encode.
   * @param write encodes a single element.
   * @param <T> the element type.
   * @throws UaSerializationException if the array length exceeds {@code maxMessageSize} or
   *     cumulative zero-byte elements exceed the encoder's budget.
   */
  public <T> void encodeArrayElements(T[] values, Consumer<T> write)
      throws UaSerializationException {

    if (values.length > context.getEncodingLimits().getMaxMessageSize()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded, "array length exceeds max message size");
    }

    encodeBoundedElements(values.length, i -> write.accept(values[i]));
  }

  public void encodeBit(int value) throws UaSerializationException {
    currentByte = currentByte | ((value & 1) << bitCount);
    bitCount++;

    if (bitCount == 8) {
      buffer.writeByte(currentByte);
      currentByte = 0;
      bitCount = 0;
    }
  }

  public void encodeBoolean(Boolean value) throws UaSerializationException {
    if (value == null) {
      buffer.writeBoolean(false);
    } else {
      buffer.writeBoolean(value);
    }
  }

  public void encodeSByte(Byte value) throws UaSerializationException {
    if (value == null) {
      buffer.writeByte(0);
    } else {
      buffer.writeByte(value);
    }
  }

  public void encodeByte(UByte value) throws UaSerializationException {
    if (value == null) {
      buffer.writeByte(0);
    } else {
      buffer.writeByte(value.intValue());
    }
  }

  public void encodeInt16(Short value) throws UaSerializationException {
    if (value == null) {
      buffer.writeShortLE(0);
    } else {
      buffer.writeShortLE(value);
    }
  }

  public void encodeUInt16(UShort value) throws UaSerializationException {
    if (value == null) {
      buffer.writeShortLE(0);
    } else {
      buffer.writeShortLE(value.intValue());
    }
  }

  public void encodeInt32(Integer value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(0);
    } else {
      buffer.writeIntLE(value);
    }
  }

  public void encodeUInt32(UInteger value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(0);
    } else {
      buffer.writeIntLE(value.intValue());
    }
  }

  public void encodeInt64(Long value) throws UaSerializationException {
    if (value == null) {
      buffer.writeLongLE(0L);
    } else {
      buffer.writeLongLE(value);
    }
  }

  public void encodeUInt64(ULong value) throws UaSerializationException {
    if (value == null) {
      buffer.writeLongLE(0L);
    } else {
      buffer.writeLongLE(value.longValue());
    }
  }

  public void encodeFloat(Float value) throws UaSerializationException {
    if (value == null) {
      buffer.writeFloatLE(0f);
    } else {
      buffer.writeFloatLE(value);
    }
  }

  public void encodeDouble(Double value) throws UaSerializationException {
    if (value == null) {
      buffer.writeDoubleLE(0d);
    } else {
      buffer.writeDoubleLE(value);
    }
  }

  public void encodeCharacter(Character value) throws UaSerializationException {
    buffer.writeByte(value & 0xFF);
  }

  public void encodeWideChar(Character value) throws UaSerializationException {
    buffer.writeChar(value);
  }

  public void encodeUtf8NullTerminatedString(String value) throws UaSerializationException {
    if (value != null) {
      byte[] bytes = value.getBytes(CHARSET_UTF8);
      for (byte b : bytes) {
        buffer.writeByte(b);
        if (b == 0) return;
      }
    }
    buffer.writeByte(0);
  }

  public void encodeUtf8CharArray(String value) throws UaSerializationException {
    if (value == null) {
      encodeInt32(-1);
    } else {
      encodeLengthPrefixedString(value, CHARSET_UTF8);
    }
  }

  public void encodeUtf16NullTerminatedString(String value) throws UaSerializationException {
    if (value == null) {
      buffer.writeByte(0);
    } else {
      for (int i = 0; i < value.length(); i++) {
        int c = value.codePointAt(i);
        buffer.writeChar(c);
        if (c == 0) return;
      }
      buffer.writeChar(0);
    }
  }

  public void encodeUtf16CharArray(String value) throws UaSerializationException {
    if (value == null) {
      encodeInt32(-1);
    } else {
      encodeLengthPrefixedString(value, CHARSET_UTF16);
    }
  }

  public void encodeDateTime(DateTime value) throws UaSerializationException {
    if (value == null) {
      buffer.writeLongLE(0L);
    } else {
      buffer.writeLongLE(value.getUtcTime());
    }
  }

  public void encodeByteString(ByteString value) throws UaSerializationException {
    if (value == null || value.isNull()) {
      buffer.writeIntLE(-1);
    } else {
      byte[] bytes = value.bytes();

      assert (bytes != null);

      if (bytes.length > context.getEncodingLimits().getMaxMessageSize()) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            String.format(
                "ByteString length exceeds max message size (length=%s, max=%s)",
                bytes.length, context.getEncodingLimits().getMaxMessageSize()));
      }

      buffer.writeIntLE(bytes.length);
      buffer.writeBytes(bytes);
    }
  }

  public void encodeGuid(UUID value) throws UaSerializationException {
    if (value == null) {
      buffer.writeZero(16);
    } else {
      long msb = value.getMostSignificantBits();
      long lsb = value.getLeastSignificantBits();

      buffer.writeIntLE((int) (msb >>> 32));
      buffer.writeShortLE((int) (msb >>> 16) & 0xFFFF);
      buffer.writeShortLE((int) (msb) & 0xFFFF);

      buffer.writeLong(lsb); // intentionally Big Endian
    }
  }

  // region OPC Built-in Types

  public void encodeXmlElement(XmlElement value) throws UaSerializationException {
    if (value == null || value.isNull()) {
      buffer.writeIntLE(-1);
    } else {
      encodeByteString(new ByteString(value.fragment().getBytes(StandardCharsets.UTF_8)));
    }
  }

  public void encodeDataValue(DataValue value) throws UaSerializationException {
    if (value == null) {
      buffer.writeByte(0);
    } else {
      int mask = 0x00;

      Variant variant = value.value();
      StatusCode statusCode = value.statusCode();
      DateTime sourceTime = value.sourceTime();
      DateTime serverTime = value.serverTime();
      UShort sourcePicoseconds = value.sourcePicoseconds();
      UShort serverPicoseconds = value.serverPicoseconds();

      if (variant.isNotNull()) {
        mask |= 0x01;
      }

      if (statusCode != null && statusCode.getValue() != 0L) {
        mask |= 0x02;
      }

      if (sourceTime != null && sourceTime != DateTime.MIN_VALUE && sourceTime.getUtcTime() != 0L) {
        mask |= 0x04;
      }

      if (serverTime != null && serverTime != DateTime.MIN_VALUE && serverTime.getUtcTime() != 0L) {
        mask |= 0x08;
      }

      if (sourcePicoseconds != null && sourcePicoseconds.intValue() != 0) {
        mask |= 0x10;
      }

      if (serverPicoseconds != null && serverPicoseconds.intValue() != 0) {
        mask |= 0x20;
      }

      buffer.writeByte(mask);

      // Value
      if ((mask & 0x01) == 0x01) {
        encodeVariant(variant);
      }

      // StatusCode
      if ((mask & 0x02) == 0x02) {
        encodeStatusCode(statusCode);
      }

      // SourceTimestamp and SourcePicoseconds
      if ((mask & 0x04) == 0x04) {
        buffer.writeLongLE(sourceTime.getUtcTime());
      }
      if ((mask & 0x10) == 0x10) {
        buffer.writeShortLE(sourcePicoseconds.intValue());
      }

      // ServerTimestamp and ServerPicoseconds
      if ((mask & 0x08) == 0x08) {
        buffer.writeLongLE(serverTime.getUtcTime());
      }
      if ((mask & 0x20) == 0x20) {
        buffer.writeShortLE(serverPicoseconds.intValue());
      }
    }
  }

  public void encodeDiagnosticInfo(DiagnosticInfo value) throws UaSerializationException {
    int previous = NestingLevels.ENCODED_VALUES.enter(context);
    try {
      writeDiagnosticInfo(value);
    } finally {
      NestingLevels.ENCODED_VALUES.exit(previous);
    }
  }

  private void writeDiagnosticInfo(DiagnosticInfo value) throws UaSerializationException {
    if (value == null) {
      buffer.writeByte(0);
    } else {
      int mask = 0x7F;

      if (value.symbolicId() == -1) mask ^= 0x01;
      if (value.namespaceUri() == -1) mask ^= 0x02;
      if (value.localizedText() == -1) mask ^= 0x04;
      if (value.locale() == -1) mask ^= 0x08;
      if (value.additionalInfo() == null || value.additionalInfo().isEmpty()) mask ^= 0x10;
      if (value.innerStatusCode() == null) mask ^= 0x20;
      if (value.innerDiagnosticInfo() == null) mask ^= 0x40;

      buffer.writeByte(mask);

      if ((mask & 0x01) == 0x01) encodeInt32(value.symbolicId());
      if ((mask & 0x02) == 0x02) encodeInt32(value.namespaceUri());
      // Part 6 §5.2.2.12: Locale is encoded before LocalizedText.
      if ((mask & 0x08) == 0x08) encodeInt32(value.locale());
      if ((mask & 0x04) == 0x04) encodeInt32(value.localizedText());
      if ((mask & 0x10) == 0x10) encodeString(value.additionalInfo());
      if ((mask & 0x20) == 0x20) encodeStatusCode(value.innerStatusCode());
      if ((mask & 0x40) == 0x40) encodeDiagnosticInfo(value.innerDiagnosticInfo());
    }
  }

  public void encodeExpandedNodeId(ExpandedNodeId value) throws UaSerializationException {
    if (value == null) value = ExpandedNodeId.NULL_VALUE;

    int namespaceIndex = 0;
    String namespaceUri = null;
    NamespaceReference namespace = value.namespace();
    if (namespace instanceof NamespaceUri uri) {
      namespaceUri = uri.namespaceUri();
    } else if (value.namespace() instanceof NamespaceIndex index) {
      namespaceIndex = index.namespaceIndex().intValue();
    }

    UInteger serverIndex = UInteger.MIN;
    ServerReference server = value.server();
    if (server instanceof ServerIndex index) {
      serverIndex = index.serverIndex();
    } else if (server instanceof ServerUri uri) {
      serverIndex = context.getServerTable().getIndex(uri.serverUri());
      if (serverIndex == null) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingError,
            "server uri not found in server table: " + uri.serverUri());
      }
    }

    int flags = 0;
    if (namespaceUri != null && !namespaceUri.isEmpty()) {
      flags |= 0x80;
    }
    if (serverIndex.longValue() > 0) {
      flags |= 0x40;
    }

    if (value.getType() == IdType.Numeric) {
      UInteger identifier = (UInteger) value.getIdentifier();
      long idv = identifier.longValue();

      if (namespaceIndex == 0 && idv >= 0 && idv <= 255) {
        /* Two-byte format */
        buffer.writeByte(flags);
        buffer.writeByte((int) idv);
      } else if (namespaceIndex >= 0 && namespaceIndex <= 255 && idv <= 65535) {
        /* Four-byte format */
        buffer.writeByte(0x01 | flags);
        buffer.writeByte(namespaceIndex);
        buffer.writeShortLE((int) idv);
      } else {
        /* Numeric format */
        buffer.writeByte(0x02 | flags);
        buffer.writeShortLE(namespaceIndex);
        buffer.writeIntLE((int) idv);
      }
    } else if (value.getType() == IdType.String) {
      String identifier = (String) value.getIdentifier();

      buffer.writeByte(0x03 | flags);
      buffer.writeShortLE(namespaceIndex);
      encodeString(identifier);
    } else if (value.getType() == IdType.Guid) {
      UUID identifier = (UUID) value.getIdentifier();

      buffer.writeByte(0x04 | flags);
      buffer.writeShortLE(namespaceIndex);
      encodeGuid(identifier);
    } else if (value.getType() == IdType.Opaque) {
      ByteString identifier = (ByteString) value.getIdentifier();

      buffer.writeByte(0x05 | flags);
      buffer.writeShortLE(namespaceIndex);
      encodeByteString(identifier);
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "invalid identifier: " + value.getIdentifier());
    }

    if (namespaceUri != null && !namespaceUri.isEmpty()) {
      encodeString(namespaceUri);
    }

    if (serverIndex.longValue() > 0) {
      encodeUInt32(serverIndex);
    }
  }

  public void encodeExtensionObject(ExtensionObject value) throws UaSerializationException {
    if (value == null || value.isNull()) {
      encodeNodeId(NodeId.NULL_VALUE);
      buffer.writeByte(0); // No body is encoded
    } else {
      if (value instanceof ExtensionObject.Binary xo) {
        encodeNodeId(xo.getEncodingOrTypeId());
        buffer.writeByte(1); // Body is binary encoded
        encodeByteString(xo.getBody());
      } else if (value instanceof ExtensionObject.Xml xo) {
        encodeNodeId(xo.getEncodingOrTypeId());
        buffer.writeByte(2);
        encodeXmlElement(xo.getBody());
      } else if (value instanceof ExtensionObject.Json xo) {
        encodeNodeId(xo.getEncodingOrTypeId());
        buffer.writeByte(1);
        encodeByteString(ByteString.of(xo.getBody().getBytes(StandardCharsets.UTF_8)));
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingError, "unknown ExtensionObject type: " + value.getClass());
      }
    }
  }

  public void encodeLocalizedText(LocalizedText value) throws UaSerializationException {
    if (value == null) value = LocalizedText.NULL_VALUE;

    String locale = value.locale();
    String text = value.text();

    int mask = 1 | 2;
    if (locale == null || locale.isEmpty()) {
      mask ^= 1;
    }
    if (text == null || text.isEmpty()) {
      mask ^= 2;
    }

    buffer.writeByte(mask);

    if (locale != null && !locale.isEmpty()) {
      encodeString(locale);
    }
    if (text != null && !text.isEmpty()) {
      encodeString(text);
    }
  }

  public void encodeNodeId(NodeId value) throws UaSerializationException {
    if (value == null) value = NodeId.NULL_VALUE;

    int namespaceIndex = value.getNamespaceIndex().intValue();

    if (value.getType() == IdType.Numeric) {
      UInteger identifier = (UInteger) value.getIdentifier();
      long idv = identifier.longValue();

      if (namespaceIndex == 0 && idv >= 0 && idv <= 255) {
        /* Two-byte format */
        buffer.writeByte(0x00);
        buffer.writeByte((int) idv);
      } else if (namespaceIndex >= 0 && namespaceIndex <= 255 && idv <= 65535) {
        /* Four-byte format */
        buffer.writeByte(0x01);
        buffer.writeByte(namespaceIndex);
        buffer.writeShortLE((int) idv);
      } else {
        /* Numeric format */
        buffer.writeByte(0x02);
        buffer.writeShortLE(namespaceIndex);
        buffer.writeIntLE((int) idv);
      }
    } else if (value.getType() == IdType.String) {
      String identifier = (String) value.getIdentifier();

      buffer.writeByte(0x03);
      buffer.writeShortLE(namespaceIndex);
      encodeString(identifier);
    } else if (value.getType() == IdType.Guid) {
      UUID identifier = (UUID) value.getIdentifier();

      buffer.writeByte(0x04);
      buffer.writeShortLE(namespaceIndex);
      encodeGuid(identifier);
    } else if (value.getType() == IdType.Opaque) {
      ByteString identifier = (ByteString) value.getIdentifier();

      buffer.writeByte(0x05);
      buffer.writeShortLE(namespaceIndex);
      encodeByteString(identifier);
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "invalid identifier: " + value.getIdentifier());
    }
  }

  public void encodeQualifiedName(QualifiedName value) throws UaSerializationException {
    if (value == null) value = QualifiedName.NULL_VALUE;

    encodeUInt16(value.namespaceIndex());
    encodeString(value.name());
  }

  public void encodeString(String value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      encodeLengthPrefixedString(value, CHARSET_UTF8);
    }
  }

  public void encodeStatusCode(StatusCode value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(0);
    } else {
      buffer.writeIntLE((int) value.value());
    }
  }

  public void encodeVariant(Variant variant) throws UaSerializationException {
    // Counted per thread: a structure in the Variant is written by a new encoder, as an
    // ExtensionObject, before the Variant is done.
    int previous = NestingLevels.ENCODED_VALUES.enter(context);
    try {
      writeVariant(variant);
    } finally {
      NestingLevels.ENCODED_VALUES.exit(previous);
    }
  }

  private void writeVariant(Variant variant) throws UaSerializationException {
    Object value = variant.value();

    if (value == null) {
      buffer.writeByte(0);
    } else if (value instanceof Integer v) {
      buffer.writeByte(6);
      buffer.writeIntLE(v);
    } else if (value instanceof Double v) {
      buffer.writeByte(11);
      buffer.writeDoubleLE(v);
    } else if (value instanceof Boolean v) {
      buffer.writeByte(1);
      buffer.writeBoolean(v);
    } else if (value instanceof Float v) {
      buffer.writeByte(10);
      buffer.writeFloatLE(v);
    } else if (value instanceof String v) {
      buffer.writeByte(12);
      encodeString(v);
    } else if (value instanceof Long v) {
      buffer.writeByte(8);
      buffer.writeLongLE(v);
    } else if (value instanceof UInteger v) {
      buffer.writeByte(7);
      buffer.writeIntLE((int) v.longValue());
    } else if (value instanceof Short v) {
      buffer.writeByte(4);
      buffer.writeShortLE(v);
    } else if (value instanceof UShort v) {
      buffer.writeByte(5);
      buffer.writeShortLE(v.intValue());
    } else if (value instanceof Byte v) {
      buffer.writeByte(2);
      buffer.writeByte(v);
    } else if (value instanceof UByte v) {
      buffer.writeByte(3);
      buffer.writeByte(v.intValue());
    } else if (value instanceof ULong v) {
      buffer.writeByte(9);
      buffer.writeLongLE(v.longValue());
    } else {
      boolean structure = false;
      boolean enumeration = false;
      boolean optionSet = false;
      Class<?> valueClass;

      if (value instanceof Matrix matrix) {
        Object elements = matrix.getElements();
        if (elements == null) {
          buffer.writeByte(0);
          return;
        }
        valueClass = getClass(elements);
      } else {
        valueClass = getClass(value);
      }

      if (UaStructuredType.class.isAssignableFrom(valueClass)) {
        valueClass = ExtensionObject.class;
        structure = true;
      } else if (UaEnumeratedType.class.isAssignableFrom(valueClass)) {
        valueClass = Integer.class;
        enumeration = true;
      } else if (OptionSetUInteger.class.isAssignableFrom(valueClass)) {
        // Derived from the element class rather than from value, which for an array or a Matrix is
        // the container and not an OptionSetUInteger. This also resolves empty arrays, where there
        // is no element to inspect.
        valueClass = optionSetBackingClass(valueClass);
        optionSet = true;
      }

      int typeId = OpcUaDataType.getBuiltinTypeId(valueClass);

      if (typeId == -1) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingError, "not a built-in type: " + valueClass.getName());
      }

      if (value.getClass().isArray() || value instanceof Matrix) {
        if (value.getClass().isArray()) {
          int length = Array.getLength(value);
          checkArrayLength(length);

          buffer.writeByte(typeId | 0x80);
          buffer.writeIntLE(length);

          if (isPlainBuiltinArray(typeId, value)) {
            encodeBuiltinTypeArray(typeId, value, length);
          } else {
            for (int i = 0; i < length; i++) {
              Object o = Array.get(value, i);

              encodeValue(o, typeId, structure, enumeration, optionSet);
            }
          }
        } else {
          int[] dimensions = ((Matrix) value).getDimensions();
          checkMatrixRank(dimensions.length);
          Object elements = ((Matrix) value).getElements();
          int length = Array.getLength(elements);
          checkArrayLength(length);

          // OPC 10000-6, 5.2.2.16: ArrayDimensions is only present when there are at least two
          // dimensions and every dimension is greater than 0, and ArrayLength is 0 when any
          // dimension is not. An empty Matrix is therefore written as an empty one-dimensional
          // array; a Matrix with elements must have at least two positive dimensions.
          boolean encodeDimensions = dimensions.length > 1 && allDimensionsPositive(dimensions);

          if (!encodeDimensions && length != 0) {
            throw new UaSerializationException(
                StatusCodes.Bad_EncodingError,
                String.format(
                    "matrix has %s elements but invalid dimensions %s",
                    length, Arrays.toString(dimensions)));
          }

          buffer.writeByte(typeId | (encodeDimensions ? 0xC0 : 0x80));
          buffer.writeIntLE(length);

          if (isPlainBuiltinArray(typeId, elements)) {
            encodeBuiltinTypeArray(typeId, elements, length);
          } else {
            for (int i = 0; i < length; i++) {
              Object o = Array.get(elements, i);

              encodeValue(o, typeId, structure, enumeration, optionSet);
            }
          }

          if (encodeDimensions) {
            encodeInt32(dimensions.length);
            for (int dimension : dimensions) {
              encodeInt32(dimension);
            }
          }
        }
      } else {
        buffer.writeByte(typeId);

        encodeValue(value, typeId, structure, enumeration, optionSet);
      }
    }
  }

  // endregion

  private void encodeValue(
      Object value, int typeId, boolean structure, boolean enumeration, boolean optionSet) {
    if (structure) {
      UaStructuredType struct = (UaStructuredType) value;

      ExtensionObject extensionObject =
          struct != null ? ExtensionObject.encode(context, struct) : null;

      encodeBuiltinType(typeId, extensionObject);
    } else if (enumeration) {
      encodeBuiltinType(typeId, ((UaEnumeratedType) value).getValue());
    } else if (optionSet) {
      encodeBuiltinType(typeId, ((OptionSetUInteger<?>) value).getValue());
    } else {
      encodeBuiltinType(typeId, value);
    }
  }

  private void encodeBuiltinType(int typeId, Object value) throws UaSerializationException {
    switch (typeId) {
      case 1 -> encodeBoolean(null, (Boolean) value);
      case 2 -> encodeSByte((Byte) value);
      case 3 -> encodeByte((UByte) value);
      case 4 -> encodeInt16((Short) value);
      case 5 -> encodeUInt16((UShort) value);
      case 6 -> encodeInt32((Integer) value);
      case 7 -> encodeUInt32((UInteger) value);
      case 8 -> encodeInt64((Long) value);
      case 9 -> encodeUInt64((ULong) value);
      case 10 -> encodeFloat((Float) value);
      case 11 -> encodeDouble((Double) value);
      case 12 -> encodeString((String) value);
      case 13 -> encodeDateTime((DateTime) value);
      case 14 -> encodeGuid((UUID) value);
      case 15 -> encodeByteString((ByteString) value);
      case 16 -> encodeXmlElement((XmlElement) value);
      case 17 -> encodeNodeId((NodeId) value);
      case 18 -> encodeExpandedNodeId((ExpandedNodeId) value);
      case 19 -> encodeStatusCode((StatusCode) value);
      case 20 -> encodeQualifiedName((QualifiedName) value);
      case 21 -> encodeLocalizedText((LocalizedText) value);
      case 22 -> encodeExtensionObject((ExtensionObject) value);
      case 23 -> encodeDataValue((DataValue) value);
      case 24 -> encodeVariant((Variant) value);
      case 25 -> encodeDiagnosticInfo((DiagnosticInfo) value);
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_EncodingError, "unknown builtin type: " + typeId);
    }
  }

  /** Bytes converted per block by fixed-width array encoders. */
  private static final int ARRAY_BLOCK_SIZE = 8192;

  /** Arrays up to this byte size write directly to the buffer without allocating a block array. */
  private static final int SMALL_ARRAY_DIRECT_BYTES = 64;

  /** Minimum byte size before writing directly into a verified backing array or direct buffer. */
  private static final int DIRECT_NIO_ARRAY_BYTES = 256;

  private byte[] arrayBlockBytes() {
    byte[] bytes = arrayBlockBytes;
    if (bytes == null) {
      bytes = new byte[ARRAY_BLOCK_SIZE];
      arrayBlockBytes = bytes;
    }
    return bytes;
  }

  /**
   * Netty's {@link ByteBuf#nioBuffer(int, int)} may return a copy for custom/wrapped buffers. Only
   * write directly into the NIO view when the buffer guarantees live backing storage via either a
   * backing {@code byte[]} ({@link ByteBuf#hasArray()}) or a native memory address ({@link
   * ByteBuf#hasMemoryAddress()}).
   */
  private static boolean canWriteDirectNio(ByteBuf buffer) {
    return !buffer.isReadOnly()
        && buffer.nioBufferCount() == 1
        && (buffer.hasArray() || buffer.hasMemoryAddress());
  }

  private void checkArrayLength(int length) throws UaSerializationException {
    if (length > context.getEncodingLimits().getMaxMessageSize()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded, "array length exceeds max message size");
    }
  }

  /**
   * Test whether {@code array} holds the builtin type identified by {@code typeId} directly, in
   * either its boxed or its primitive representation.
   *
   * <p>False for arrays that need per-element conversion before encoding: arrays of {@link
   * UaStructuredType}, {@link UaEnumeratedType}, or {@link OptionSetUInteger}, and arrays typed as
   * a supertype or subtype of the builtin's backing class.
   *
   * @param typeId the id of the builtin type being encoded.
   * @param array the array to test.
   * @return {@code true} if {@link #encodeBuiltinTypeArray} can encode {@code array}.
   */
  private static boolean isPlainBuiltinArray(int typeId, Object array) {
    Class<?> componentType = array.getClass().getComponentType();

    return componentType != null
        && (componentType == OpcUaDataType.getBackingClass(typeId)
            || componentType == OpcUaDataType.getPrimitiveBackingClass(typeId));
  }

  private static boolean allDimensionsPositive(int[] dimensions) {
    for (int dimension : dimensions) {
      if (dimension <= 0) return false;
    }
    return true;
  }

  /**
   * Encode the first {@code length} elements of {@code array} as the builtin type identified by
   * {@code typeId}.
   *
   * <p>Only valid when {@link #isPlainBuiltinArray} holds for {@code typeId} and {@code array}; the
   * casts below rely on it. Both representations of a builtin type are accepted, e.g. Int32 values
   * may arrive as {@code Integer[]} or as {@code int[]}.
   *
   * @param typeId the id of the builtin type to encode.
   * @param array the array holding the elements to encode.
   * @param length the number of elements to encode.
   */
  private void encodeBuiltinTypeArray(int typeId, Object array, int length)
      throws UaSerializationException {

    switch (typeId) {
      case 1 -> {
        if (array instanceof boolean[] values) {
          encodePrimitiveBooleanArrayElements(values, length);
        } else {
          encodeBooleanArrayElements((Boolean[]) array, length);
        }
      }
      case 2 -> {
        if (array instanceof byte[] values) {
          buffer.writeBytes(values, 0, length);
        } else {
          encodeSByteArrayElements((Byte[]) array, length);
        }
      }
      case 3 -> encodeByteArrayElements((UByte[]) array, length);
      case 4 -> {
        if (array instanceof short[] values) {
          encodePrimitiveInt16ArrayElements(values, length);
        } else {
          encodeInt16ArrayElements((Short[]) array, length);
        }
      }
      case 5 -> encodeUInt16ArrayElements((UShort[]) array, length);
      case 6 -> {
        if (array instanceof int[] values) {
          encodePrimitiveInt32ArrayElements(values, length);
        } else {
          encodeInt32ArrayElements((Integer[]) array, length);
        }
      }
      case 7 -> encodeUInt32ArrayElements((UInteger[]) array, length);
      case 8 -> {
        if (array instanceof long[] values) {
          encodePrimitiveInt64ArrayElements(values, length);
        } else {
          encodeInt64ArrayElements((Long[]) array, length);
        }
      }
      case 9 -> encodeUInt64ArrayElements((ULong[]) array, length);
      case 10 -> {
        if (array instanceof float[] values) {
          encodePrimitiveFloatArrayElements(values, length);
        } else {
          encodeFloatArrayElements((Float[]) array, length);
        }
      }
      case 11 -> {
        if (array instanceof double[] values) {
          encodePrimitiveDoubleArrayElements(values, length);
        } else {
          encodeDoubleArrayElements((Double[]) array, length);
        }
      }
      case 12 -> {
        String[] values = (String[]) array;
        for (int i = 0; i < length; i++) encodeString(values[i]);
      }
      case 13 -> encodeDateTimeArrayElements((DateTime[]) array, length);
      case 14 -> {
        UUID[] values = (UUID[]) array;
        for (int i = 0; i < length; i++) encodeGuid(values[i]);
      }
      case 15 -> {
        ByteString[] values = (ByteString[]) array;
        for (int i = 0; i < length; i++) encodeByteString(values[i]);
      }
      case 16 -> {
        XmlElement[] values = (XmlElement[]) array;
        for (int i = 0; i < length; i++) encodeXmlElement(values[i]);
      }
      case 17 -> {
        NodeId[] values = (NodeId[]) array;
        for (int i = 0; i < length; i++) encodeNodeId(values[i]);
      }
      case 18 -> {
        ExpandedNodeId[] values = (ExpandedNodeId[]) array;
        for (int i = 0; i < length; i++) encodeExpandedNodeId(values[i]);
      }
      case 19 -> encodeStatusCodeArrayElements((StatusCode[]) array, length);
      case 20 -> {
        QualifiedName[] values = (QualifiedName[]) array;
        for (int i = 0; i < length; i++) encodeQualifiedName(values[i]);
      }
      case 21 -> {
        LocalizedText[] values = (LocalizedText[]) array;
        for (int i = 0; i < length; i++) encodeLocalizedText(values[i]);
      }
      case 22 -> {
        ExtensionObject[] values = (ExtensionObject[]) array;
        for (int i = 0; i < length; i++) encodeExtensionObject(values[i]);
      }
      case 23 -> {
        DataValue[] values = (DataValue[]) array;
        for (int i = 0; i < length; i++) encodeDataValue(values[i]);
      }
      case 24 -> {
        Variant[] values = (Variant[]) array;
        for (int i = 0; i < length; i++) encodeVariant(values[i]);
      }
      case 25 -> {
        DiagnosticInfo[] values = (DiagnosticInfo[]) array;
        for (int i = 0; i < length; i++) encodeDiagnosticInfo(values[i]);
      }
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_EncodingError, "unknown builtin type: " + typeId);
    }
  }

  private void encodePrimitiveBooleanArrayElements(boolean[] values, int length) {
    if (length == 0) return;
    buffer.ensureWritable(length);
    if (length <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) buffer.writeBoolean(values[i]);
      return;
    }
    byte[] block = arrayBlockBytes();
    for (int from = 0; from < length; ) {
      int count = Math.min(ARRAY_BLOCK_SIZE, length - from);
      for (int i = 0; i < count; i++) {
        block[i] = values[from + i] ? (byte) 1 : (byte) 0;
      }
      buffer.writeBytes(block, 0, count);
      from += count;
    }
  }

  private void encodeBooleanArrayElements(Boolean[] values, int length) {
    if (length == 0) return;
    buffer.ensureWritable(length);
    if (length <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) buffer.writeBoolean(Boolean.TRUE.equals(values[i]));
      return;
    }
    byte[] block = arrayBlockBytes();
    for (int from = 0; from < length; ) {
      int count = Math.min(ARRAY_BLOCK_SIZE, length - from);
      for (int i = 0; i < count; i++) {
        block[i] = Boolean.TRUE.equals(values[from + i]) ? (byte) 1 : (byte) 0;
      }
      buffer.writeBytes(block, 0, count);
      from += count;
    }
  }

  private void encodeSByteArrayElements(Byte[] values, int length) {
    if (length == 0) return;
    buffer.ensureWritable(length);
    if (length <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        Byte v = values[i];
        buffer.writeByte(v == null ? 0 : v);
      }
      return;
    }
    byte[] block = arrayBlockBytes();
    for (int from = 0; from < length; ) {
      int count = Math.min(ARRAY_BLOCK_SIZE, length - from);
      for (int i = 0; i < count; i++) {
        Byte v = values[from + i];
        block[i] = v == null ? 0 : v;
      }
      buffer.writeBytes(block, 0, count);
      from += count;
    }
  }

  private void encodeByteArrayElements(UByte[] values, int length) {
    if (length == 0) return;
    buffer.ensureWritable(length);
    if (length <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        UByte v = values[i];
        buffer.writeByte(v == null ? 0 : v.intValue());
      }
      return;
    }
    byte[] block = arrayBlockBytes();
    for (int from = 0; from < length; ) {
      int count = Math.min(ARRAY_BLOCK_SIZE, length - from);
      for (int i = 0; i < count; i++) {
        UByte v = values[from + i];
        block[i] = v == null ? 0 : (byte) v.intValue();
      }
      buffer.writeBytes(block, 0, count);
      from += count;
    }
  }

  private void encodePrimitiveInt16ArrayElements(short[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Short.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) buffer.writeShortLE(values[i]);
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      buffer
          .nioBuffer(writerIndex, byteLength)
          .order(ByteOrder.LITTLE_ENDIAN)
          .asShortBuffer()
          .put(values, 0, length);
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Short.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        SHORT_LE.set(block, i << 1, values[from + i]);
      }
      buffer.writeBytes(block, 0, count << 1);
      from += count;
    }
  }

  private void encodeInt16ArrayElements(Short[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Short.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        Short v = values[i];
        buffer.writeShortLE(v == null ? 0 : v.shortValue());
      }
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        Short v = values[i];
        nio.putShort(base + (i << 1), v == null ? (short) 0 : v.shortValue());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Short.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        Short v = values[from + i];
        SHORT_LE.set(block, i << 1, v == null ? (short) 0 : v.shortValue());
      }
      buffer.writeBytes(block, 0, count << 1);
      from += count;
    }
  }

  private void encodeUInt16ArrayElements(UShort[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Short.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        UShort v = values[i];
        buffer.writeShortLE(v == null ? 0 : v.intValue());
      }
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        UShort v = values[i];
        nio.putShort(base + (i << 1), v == null ? (short) 0 : (short) v.intValue());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Short.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        UShort v = values[from + i];
        SHORT_LE.set(block, i << 1, v == null ? (short) 0 : (short) v.intValue());
      }
      buffer.writeBytes(block, 0, count << 1);
      from += count;
    }
  }

  private void encodePrimitiveInt32ArrayElements(int[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Integer.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) buffer.writeIntLE(values[i]);
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      buffer
          .nioBuffer(writerIndex, byteLength)
          .order(ByteOrder.LITTLE_ENDIAN)
          .asIntBuffer()
          .put(values, 0, length);
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Integer.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        INT_LE.set(block, i << 2, values[from + i]);
      }
      buffer.writeBytes(block, 0, count << 2);
      from += count;
    }
  }

  private void encodeInt32ArrayElements(Integer[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Integer.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        Integer v = values[i];
        buffer.writeIntLE(v == null ? 0 : v.intValue());
      }
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        Integer v = values[i];
        nio.putInt(base + (i << 2), v == null ? 0 : v.intValue());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Integer.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        Integer v = values[from + i];
        INT_LE.set(block, i << 2, v == null ? 0 : v.intValue());
      }
      buffer.writeBytes(block, 0, count << 2);
      from += count;
    }
  }

  private void encodeUInt32ArrayElements(UInteger[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Integer.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        UInteger v = values[i];
        buffer.writeIntLE(v == null ? 0 : v.intValue());
      }
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        UInteger v = values[i];
        nio.putInt(base + (i << 2), v == null ? 0 : v.intValue());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Integer.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        UInteger v = values[from + i];
        INT_LE.set(block, i << 2, v == null ? 0 : v.intValue());
      }
      buffer.writeBytes(block, 0, count << 2);
      from += count;
    }
  }

  private void encodePrimitiveInt64ArrayElements(long[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Long.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) buffer.writeLongLE(values[i]);
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      buffer
          .nioBuffer(writerIndex, byteLength)
          .order(ByteOrder.LITTLE_ENDIAN)
          .asLongBuffer()
          .put(values, 0, length);
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Long.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        LONG_LE.set(block, i << 3, values[from + i]);
      }
      buffer.writeBytes(block, 0, count << 3);
      from += count;
    }
  }

  private void encodeInt64ArrayElements(Long[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Long.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        Long v = values[i];
        buffer.writeLongLE(v == null ? 0L : v.longValue());
      }
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        Long v = values[i];
        nio.putLong(base + (i << 3), v == null ? 0L : v.longValue());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Long.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        Long v = values[from + i];
        LONG_LE.set(block, i << 3, v == null ? 0L : v.longValue());
      }
      buffer.writeBytes(block, 0, count << 3);
      from += count;
    }
  }

  private void encodeUInt64ArrayElements(ULong[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Long.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        ULong v = values[i];
        buffer.writeLongLE(v == null ? 0L : v.longValue());
      }
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        ULong v = values[i];
        nio.putLong(base + (i << 3), v == null ? 0L : v.longValue());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Long.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        ULong v = values[from + i];
        LONG_LE.set(block, i << 3, v == null ? 0L : v.longValue());
      }
      buffer.writeBytes(block, 0, count << 3);
      from += count;
    }
  }

  private void encodePrimitiveFloatArrayElements(float[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Float.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) buffer.writeFloatLE(values[i]);
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      buffer
          .nioBuffer(writerIndex, byteLength)
          .order(ByteOrder.LITTLE_ENDIAN)
          .asFloatBuffer()
          .put(values, 0, length);
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Float.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        FLOAT_LE.set(block, i << 2, values[from + i]);
      }
      buffer.writeBytes(block, 0, count << 2);
      from += count;
    }
  }

  private void encodeFloatArrayElements(Float[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Float.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        Float v = values[i];
        buffer.writeFloatLE(v == null ? 0f : v.floatValue());
      }
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        Float v = values[i];
        nio.putFloat(base + (i << 2), v == null ? 0f : v.floatValue());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Float.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        Float v = values[from + i];
        FLOAT_LE.set(block, i << 2, v == null ? 0f : v.floatValue());
      }
      buffer.writeBytes(block, 0, count << 2);
      from += count;
    }
  }

  private void encodePrimitiveDoubleArrayElements(double[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Double.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) buffer.writeDoubleLE(values[i]);
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      buffer
          .nioBuffer(writerIndex, byteLength)
          .order(ByteOrder.LITTLE_ENDIAN)
          .asDoubleBuffer()
          .put(values, 0, length);
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Double.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        DOUBLE_LE.set(block, i << 3, values[from + i]);
      }
      buffer.writeBytes(block, 0, count << 3);
      from += count;
    }
  }

  private void encodeDoubleArrayElements(Double[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Double.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) {
        Double v = values[i];
        buffer.writeDoubleLE(v == null ? 0d : v.doubleValue());
      }
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        Double v = values[i];
        nio.putDouble(base + (i << 3), v == null ? 0d : v.doubleValue());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Double.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        Double v = values[from + i];
        DOUBLE_LE.set(block, i << 3, v == null ? 0d : v.doubleValue());
      }
      buffer.writeBytes(block, 0, count << 3);
      from += count;
    }
  }

  private void encodeDateTimeArrayElements(DateTime[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Long.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) encodeDateTime(values[i]);
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        DateTime v = values[i];
        nio.putLong(base + (i << 3), v == null ? 0L : v.getUtcTime());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Long.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        DateTime v = values[from + i];
        LONG_LE.set(block, i << 3, v == null ? 0L : v.getUtcTime());
      }
      buffer.writeBytes(block, 0, count << 3);
      from += count;
    }
  }

  private void encodeStatusCodeArrayElements(StatusCode[] values, int length) {
    if (length == 0) return;
    int byteLength = Math.multiplyExact(length, Integer.BYTES);
    buffer.ensureWritable(byteLength);
    if (byteLength <= SMALL_ARRAY_DIRECT_BYTES) {
      for (int i = 0; i < length; i++) encodeStatusCode(values[i]);
      return;
    }
    if (byteLength >= DIRECT_NIO_ARRAY_BYTES && canWriteDirectNio(buffer)) {
      int writerIndex = buffer.writerIndex();
      ByteBuffer nio = buffer.nioBuffer(writerIndex, byteLength).order(ByteOrder.LITTLE_ENDIAN);
      int base = nio.position();
      for (int i = 0; i < length; i++) {
        StatusCode v = values[i];
        nio.putInt(base + (i << 2), v == null ? 0 : (int) v.value());
      }
      buffer.writerIndex(writerIndex + byteLength);
      return;
    }
    byte[] block = arrayBlockBytes();
    int perBlock = ARRAY_BLOCK_SIZE / Integer.BYTES;
    for (int from = 0; from < length; ) {
      int count = Math.min(perBlock, length - from);
      for (int i = 0; i < count; i++) {
        StatusCode v = values[from + i];
        INT_LE.set(block, i << 2, v == null ? 0 : (int) v.value());
      }
      buffer.writeBytes(block, 0, count << 2);
      from += count;
    }
  }

  private Class<?> getClass(@NonNull Object o) {
    if (o.getClass().isArray()) {
      return ArrayUtil.getType(o);
    } else {
      return o.getClass();
    }
  }

  /**
   * Resolve the unsigned integer class an {@link OptionSetUInteger} is encoded as.
   *
   * <p>Derived from the class hierarchy rather than from an instance so that arrays, Matrices, and
   * empty arrays all resolve without an element to inspect.
   *
   * @param optionSetClass the {@link OptionSetUInteger} subclass.
   * @return the backing class the option set is encoded as.
   * @throws UaSerializationException if {@code optionSetClass} has no OptionSetUI8/16/32/64
   *     ancestor.
   */
  private static Class<?> optionSetBackingClass(Class<?> optionSetClass) {
    if (OptionSetUI8.class.isAssignableFrom(optionSetClass)) return UByte.class;
    if (OptionSetUI16.class.isAssignableFrom(optionSetClass)) return UShort.class;
    if (OptionSetUI32.class.isAssignableFrom(optionSetClass)) return UInteger.class;
    if (OptionSetUI64.class.isAssignableFrom(optionSetClass)) return ULong.class;

    throw new UaSerializationException(
        StatusCodes.Bad_EncodingError,
        "no OptionSetUI8/16/32/64 ancestor for " + optionSetClass.getName());
  }

  private void encodeLengthPrefixedString(String value, Charset charset)
      throws UaSerializationException {
    byte[] bytes = value.getBytes(charset);
    int length = bytes.length;

    if (length > context.getEncodingLimits().getMaxMessageSize()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded,
          String.format(
              "string length exceeds max message size (length=%s, max=%s)",
              length, context.getEncodingLimits().getMaxMessageSize()));
    }

    encodeInt32(length);
    buffer.writeBytes(bytes);
  }

  @Override
  public void encodeBoolean(String field, Boolean value) throws UaSerializationException {
    encodeBoolean(value);
  }

  @Override
  public void encodeSByte(String field, Byte value) throws UaSerializationException {
    encodeSByte(value);
  }

  @Override
  public void encodeInt16(String field, Short value) throws UaSerializationException {
    encodeInt16(value);
  }

  @Override
  public void encodeInt32(String field, Integer value) throws UaSerializationException {
    encodeInt32(value);
  }

  @Override
  public void encodeInt64(String field, Long value) throws UaSerializationException {
    encodeInt64(value);
  }

  @Override
  public void encodeByte(String field, UByte value) throws UaSerializationException {
    encodeByte(value);
  }

  @Override
  public void encodeUInt16(String field, UShort value) throws UaSerializationException {
    encodeUInt16(value);
  }

  @Override
  public void encodeUInt32(String field, UInteger value) throws UaSerializationException {
    encodeUInt32(value);
  }

  @Override
  public void encodeUInt64(String field, ULong value) throws UaSerializationException {
    encodeUInt64(value);
  }

  @Override
  public void encodeFloat(String field, Float value) throws UaSerializationException {
    encodeFloat(value);
  }

  @Override
  public void encodeDouble(String field, Double value) throws UaSerializationException {
    encodeDouble(value);
  }

  @Override
  public void encodeString(String field, String value) throws UaSerializationException {
    encodeString(value);
  }

  @Override
  public void encodeDateTime(String field, DateTime value) throws UaSerializationException {
    encodeDateTime(value);
  }

  @Override
  public void encodeGuid(String field, UUID value) throws UaSerializationException {
    encodeGuid(value);
  }

  @Override
  public void encodeByteString(String field, ByteString value) throws UaSerializationException {
    encodeByteString(value);
  }

  @Override
  public void encodeXmlElement(String field, XmlElement value) throws UaSerializationException {
    encodeXmlElement(value);
  }

  @Override
  public void encodeNodeId(String field, NodeId value) throws UaSerializationException {
    encodeNodeId(value);
  }

  @Override
  public void encodeExpandedNodeId(String field, ExpandedNodeId value)
      throws UaSerializationException {
    encodeExpandedNodeId(value);
  }

  @Override
  public void encodeStatusCode(String field, StatusCode value) throws UaSerializationException {
    encodeStatusCode(value);
  }

  @Override
  public void encodeQualifiedName(String field, QualifiedName value)
      throws UaSerializationException {
    encodeQualifiedName(value);
  }

  @Override
  public void encodeLocalizedText(String field, LocalizedText value)
      throws UaSerializationException {
    encodeLocalizedText(value);
  }

  @Override
  public void encodeExtensionObject(String field, ExtensionObject value)
      throws UaSerializationException {
    encodeExtensionObject(value);
  }

  @Override
  public void encodeDataValue(String field, DataValue value) throws UaSerializationException {
    encodeDataValue(value);
  }

  @Override
  public void encodeVariant(String field, Variant value) throws UaSerializationException {
    encodeVariant(value);
  }

  @Override
  public void encodeDiagnosticInfo(String field, DiagnosticInfo value)
      throws UaSerializationException {
    encodeDiagnosticInfo(value);
  }

  @Override
  public void encodeMessage(String field, UaMessageType message) throws UaSerializationException {
    ExpandedNodeId xBinaryEncodingId = message.getBinaryEncodingId();

    NodeId encodingId =
        xBinaryEncodingId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(() ->
                new UaSerializationException(
                    StatusCodes.Bad_EncodingError,
                    "namespace not registered: " + xBinaryEncodingId.namespace()));

    DataTypeCodec codec = context.getDataTypeManager().getCodec(encodingId);

    if (codec == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "no codec registered: " + encodingId);
    }

    encodeNodeId(encodingId);

    encodeNested(codec, message);
  }

  @Override
  public void encodeEnum(String field, UaEnumeratedType value) {
    encodeInt32(field, value.getValue());
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {

    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(() ->
                new UaSerializationException(
                    StatusCodes.Bad_EncodingError, "namespace not not registered: " + dataTypeId));

    encodeStruct(field, value, localDataTypeId);
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, NodeId dataTypeId)
      throws UaSerializationException {

    try {
      DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

      if (codec == null) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingError, "no codec registered: " + dataTypeId);
      }

      encodeNested(codec, value);
    } catch (ClassCastException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, DataTypeCodec codec)
      throws UaSerializationException {

    encodeNested(codec, value);
  }

  /**
   * Encode a structure one nesting level deeper, refusing it past MaxRecursionDepth.
   *
   * <p>The level is counted per thread, so nesting through ExtensionObject bodies, each encoded by
   * a new encoder, adds up.
   */
  private void encodeNested(DataTypeCodec codec, UaStructuredType value)
      throws UaSerializationException {

    int previous = NestingLevels.ENCODED_STRUCTURES.enter(context);
    try {
      int previousBudgetScope = ZeroByteElementBudget.enter();
      try {
        codec.encode(context, this, value);
      } finally {
        ZeroByteElementBudget.exit(previousBudgetScope);
      }
    } finally {
      NestingLevels.ENCODED_STRUCTURES.exit(previous);
    }
  }

  @Override
  public void encodeBooleanArray(String field, Boolean[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeBooleanArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeSByteArray(String field, Byte[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeSByteArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeInt16Array(String field, Short[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeInt16ArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeInt32Array(String field, Integer[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeInt32ArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeInt64Array(String field, Long[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeInt64ArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeByteArray(String field, UByte[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeByteArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeUInt16Array(String field, UShort[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeUInt16ArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeUInt32Array(String field, UInteger[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeUInt32ArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeUInt64Array(String field, ULong[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeUInt64ArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeFloatArray(String field, Float[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeFloatArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeDoubleArray(String field, Double[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeDoubleArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeStringArray(String field, String[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (String s : value) encodeString(s);
    }
  }

  @Override
  public void encodeDateTimeArray(String field, DateTime[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeDateTimeArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeGuidArray(String field, UUID[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (UUID uuid : value) encodeGuid(uuid);
    }
  }

  @Override
  public void encodeByteStringArray(String field, ByteString[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (ByteString bs : value) encodeByteString(bs);
    }
  }

  @Override
  public void encodeXmlElementArray(String field, XmlElement[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (XmlElement xe : value) encodeXmlElement(xe);
    }
  }

  @Override
  public void encodeNodeIdArray(String field, NodeId[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (NodeId nodeId : value) encodeNodeId(nodeId);
    }
  }

  @Override
  public void encodeExpandedNodeIdArray(String field, ExpandedNodeId[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (ExpandedNodeId xni : value) encodeExpandedNodeId(xni);
    }
  }

  @Override
  public void encodeStatusCodeArray(String field, StatusCode[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      encodeStatusCodeArrayElements(value, value.length);
    }
  }

  @Override
  public void encodeQualifiedNameArray(String field, QualifiedName[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (QualifiedName qn : value) encodeQualifiedName(qn);
    }
  }

  @Override
  public void encodeLocalizedTextArray(String field, LocalizedText[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (LocalizedText lt : value) encodeLocalizedText(lt);
    }
  }

  @Override
  public void encodeExtensionObjectArray(String field, ExtensionObject[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (ExtensionObject xo : value) encodeExtensionObject(xo);
    }
  }

  @Override
  public void encodeDataValueArray(String field, DataValue[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (DataValue dv : value) encodeDataValue(dv);
    }
  }

  @Override
  public void encodeVariantArray(String field, Variant[] value) throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (Variant v : value) encodeVariant(v);
    }
  }

  @Override
  public void encodeDiagnosticInfoArray(String field, DiagnosticInfo[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (DiagnosticInfo di : value) encodeDiagnosticInfo(di);
    }
  }

  @Override
  public void encodeEnumArray(String field, UaEnumeratedType[] value)
      throws UaSerializationException {
    if (value == null) {
      buffer.writeIntLE(-1);
    } else {
      checkArrayLength(value.length);
      buffer.writeIntLE(value.length);
      for (UaEnumeratedType enumValue : value) {
        buffer.writeIntLE(enumValue.getValue());
      }
    }
  }

  @Override
  public void encodeStructArray(String field, UaStructuredType[] values, NodeId dataTypeId)
      throws UaSerializationException {

    if (values == null) {
      buffer.writeIntLE(-1);
    } else if (values.length == 0) {
      buffer.writeIntLE(0);
    } else {
      checkArrayLength(values.length);

      DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

      if (codec == null) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingError, "no codec registered: " + dataTypeId);
      }

      buffer.writeIntLE(values.length);

      // The elements are siblings, so they share one nesting level, entered once for the array.
      int previous = NestingLevels.ENCODED_STRUCTURES.enter(context);
      try {
        encodeBoundedElements(values.length, i -> codec.encode(context, this, values[i]));
      } catch (ClassCastException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        NestingLevels.ENCODED_STRUCTURES.exit(previous);
      }
    }
  }

  @Override
  public void encodeStructArray(String field, UaStructuredType[] value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {

    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(() ->
                new UaSerializationException(
                    StatusCodes.Bad_EncodingError, "no codec registered: " + dataTypeId));

    encodeStructArray(field, value, localDataTypeId);
  }

  @Override
  public void encodeMatrix(String field, Matrix value) throws UaSerializationException {
    if (value == null || value.isNull()) {
      buffer.writeIntLE(-1);
      return;
    }

    Object elements = value.getElements();
    int[] dimensions = value.getDimensions();
    assert dimensions.length > 1;
    checkMatrixRank(dimensions.length);

    boolean allPositive = allDimensionsPositive(dimensions);
    if (!allPositive && Array.getLength(elements) != 0) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          String.format(
              "matrix has %s elements but invalid dimensions %s",
              Array.getLength(elements), Arrays.toString(dimensions)));
    }

    buffer.writeIntLE(dimensions.length);
    for (int d : dimensions) {
      buffer.writeIntLE(allPositive ? d : 0);
    }

    if (allPositive) {
      int length = Array.getLength(elements);
      assert length == Arrays.stream(dimensions).reduce(1, (left, right) -> left * right);

      int typeId =
          value.getDataType().orElseThrow().getTypeId(); // won't throw, we checked for null

      if (isPlainBuiltinArray(typeId, elements)) {
        encodeBuiltinTypeArray(typeId, elements, length);
      } else {
        for (int i = 0; i < length; i++) {
          Object o = Array.get(elements, i);

          encodeValue(
              o,
              typeId,
              o instanceof UaStructuredType,
              o instanceof UaEnumeratedType,
              o instanceof OptionSetUInteger);
        }
      }
    }
  }

  @Override
  public void encodeEnumMatrix(String field, Matrix value) throws UaSerializationException {
    if (value == null || value.isNull()) {
      buffer.writeIntLE(-1);
      return;
    }

    Object elements = value.getElements();
    int[] dimensions = value.getDimensions();
    assert dimensions.length > 1;
    checkMatrixRank(dimensions.length);

    boolean allPositive = allDimensionsPositive(dimensions);
    if (!allPositive && Array.getLength(elements) != 0) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          String.format(
              "matrix has %s elements but invalid dimensions %s",
              Array.getLength(elements), Arrays.toString(dimensions)));
    }

    buffer.writeIntLE(dimensions.length);
    for (int d : dimensions) {
      buffer.writeIntLE(allPositive ? d : 0);
    }

    if (allPositive) {
      int length = Array.getLength(elements);
      assert length == Arrays.stream(dimensions).reduce(1, (left, right) -> left * right);

      // Object[] covers both UaEnumeratedType[] and the Object[] built by generic codecs.
      Object[] values = (Object[]) elements;
      for (int i = 0; i < length; i++) {
        encodeEnum(null, (UaEnumeratedType) values[i]);
      }
    }
  }

  @Override
  public void encodeStructMatrix(String field, Matrix value, NodeId dataTypeId)
      throws UaSerializationException {

    if (value == null || value.isNull()) {
      buffer.writeIntLE(-1);
      return;
    }

    Object elements = value.getElements();
    int[] dimensions = value.getDimensions();
    assert dimensions.length > 1;
    checkMatrixRank(dimensions.length);

    boolean allPositive = allDimensionsPositive(dimensions);
    if (!allPositive && Array.getLength(elements) != 0) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          String.format(
              "matrix has %s elements but invalid dimensions %s",
              Array.getLength(elements), Arrays.toString(dimensions)));
    }

    if (!allPositive) {
      buffer.writeIntLE(dimensions.length);
      for (int i = 0; i < dimensions.length; i++) {
        buffer.writeIntLE(0);
      }
      return;
    }

    int length = Array.getLength(elements);
    assert length == Arrays.stream(dimensions).reduce(1, (left, right) -> left * right);
    checkArrayLength(length);

    DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);
    if (codec == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "no codec registered: " + dataTypeId);
    }

    buffer.writeIntLE(dimensions.length);
    for (int d : dimensions) {
      buffer.writeIntLE(d);
    }

    // Object[] covers both UaStructuredType[] and the Object[] built by generic codecs.
    Object[] values = (Object[]) elements;
    int previous = NestingLevels.ENCODED_STRUCTURES.enter(context);
    try {
      encodeBoundedElements(length, i -> codec.encode(context, this, (UaStructuredType) values[i]));
    } catch (ClassCastException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    } finally {
      NestingLevels.ENCODED_STRUCTURES.exit(previous);
    }
  }

  @Override
  public void encodeStructMatrix(String field, Matrix value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {
    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(() ->
                new UaSerializationException(
                    StatusCodes.Bad_EncodingError,
                    "encodeStructArray: namespace not registered: " + dataTypeId));

    encodeStructMatrix(field, value, localDataTypeId);
  }

  private static void checkMatrixRank(int rank) throws UaSerializationException {
    if (rank > OpcUaBinaryDecoder.MAX_MATRIX_RANK) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded,
          "matrix dimension count exceeds max rank: "
              + rank
              + " > "
              + OpcUaBinaryDecoder.MAX_MATRIX_RANK);
    }
  }

  private long bitPosition() {
    return ((long) buffer.writerIndex() << 3) + bitCount;
  }

  private void encodeBoundedElements(int length, IntConsumer encodeAt)
      throws UaSerializationException {

    if (length == 0) {
      return;
    }

    int previousBudgetScope = ZeroByteElementBudget.enter();
    try {
      for (int i = 0; i < length; i++) {
        long positionBefore = bitPosition();
        encodeAt.accept(i);

        if (bitPosition() == positionBefore) {
          ZeroByteElementBudget.record(context);
        }
      }
    } finally {
      ZeroByteElementBudget.exit(previousBudgetScope);
    }
  }

  /**
   * Per-thread counter for encoded elements that produce no output bytes or bits.
   *
   * <p>Mirrors {@code OpcUaBinaryDecoder.ZeroByteElementBudget} so the encoder refuses values that
   * the decoder will reject with {@link StatusCodes#Bad_EncodingLimitsExceeded}.
   */
  private static final class ZeroByteElementBudget {

    // state[0] = active encode scope depth, state[1] = cumulative zero-byte elements in scope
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
      int limit =
          Math.min(
              context.getEncodingLimits().getMaxMessageSize(),
              OpcUaBinaryDecoder.MAX_ZERO_BYTE_ELEMENTS);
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
