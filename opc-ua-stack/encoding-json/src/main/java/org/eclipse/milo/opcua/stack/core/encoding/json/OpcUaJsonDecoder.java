/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.json;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaRuntimeException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.NestingLevels;
import org.eclipse.milo.opcua.stack.core.encoding.Transcoding;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonEncoder.Encoding;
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
import org.eclipse.milo.opcua.stack.core.util.UriUtil;
import org.jspecify.annotations.Nullable;

/**
 * Decodes OPC UA JSON values, including unordered COMPACT structures.
 *
 * <p>Structure members and buffered Variant/ExtensionObject bodies reject duplicate names. Unread
 * structure members are rejected; built-in value decoders retain their unknown-field rules. Input
 * is bounded in UTF-16 code units by the context's maximum message size (or the default message
 * size when unlimited). Structures, Variants, and DiagnosticInfos may nest as deep as the maximum
 * recursion depth, counted as {@code OpcUaBinaryDecoder} counts them.
 */
public class OpcUaJsonDecoder implements UaDecoder {

  private Encoding encoding = Encoding.COMPACT;

  private String peekedNextName = null;
  private JsonObject structureFields;
  private boolean structureFieldSelected;

  /**
   * The Variants and DiagnosticInfos being decoded, each nested in the one before it. Structures
   * are counted per thread by {@link NestingLevels#DECODED_STRUCTURES}, because each
   * ExtensionObject body is decoded by a new decoder.
   */
  private int depth = 0;

  JsonReader jsonReader;
  EncodingContext context;

  public OpcUaJsonDecoder(EncodingContext context) {
    this(context, "");
  }

  public OpcUaJsonDecoder(EncodingContext context, String s) {
    this(context, new StringReader(s));
  }

  public OpcUaJsonDecoder(EncodingContext context, Reader reader) {
    this.context = context;
    this.jsonReader = JsonValueBuffer.newReader(reader, context.getEncodingLimits());
  }

  @Override
  public EncodingContext getEncodingContext() {
    return context;
  }

  /**
   * Selects the representation read by this decoder; COMPACT is the default.
   *
   * <p>VERBOSE derives optional masks and union selectors from member names supplied by codecs
   * through {@link #decodeEncodingMask} and {@link #decodeSwitchField}. Select the mode before
   * decoding a value. Resetting the input retains the selected mode. RawData type inference is not
   * supported.
   *
   * @param encoding the JSON encoding used by the input.
   */
  public void setEncoding(Encoding encoding) {
    this.encoding = Objects.requireNonNull(encoding);
  }

  public void reset(Reader reader) {
    jsonReader = JsonValueBuffer.newReader(reader, context.getEncodingLimits());
    peekedNextName = null;
    structureFields = null;
    structureFieldSelected = false;
  }

  @Override
  public Boolean decodeBoolean(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return false;
        }
      }

      if (jsonReader.peek() == JsonToken.BOOLEAN) {
        return jsonReader.nextBoolean();
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readBoolean: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Byte decodeSByte(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return (byte) 0;
        }
      }

      if (jsonReader.peek() == JsonToken.NUMBER) {
        int value = jsonReader.nextInt();
        if (value < Byte.MIN_VALUE || value > Byte.MAX_VALUE) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "readSByte: value out of range: " + value);
        }
        return (byte) value;
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readSByte: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Short decodeInt16(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return (short) 0;
        }
      }

      if (jsonReader.peek() == JsonToken.NUMBER) {
        int value = jsonReader.nextInt();
        if (value < Short.MIN_VALUE || value > Short.MAX_VALUE) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "readInt16: value out of range: " + value);
        }
        return (short) value;
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readInt16: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Integer decodeInt32(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return 0;
        }
      }

      if (jsonReader.peek() == JsonToken.NUMBER) {
        return jsonReader.nextInt();
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readInt32: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Long decodeInt64(String field) throws UaSerializationException {
    // Int64 and UInt64 values shall be formatted as a decimal number
    // encoded as a JSON string (See the XML encoding of 64-bit values
    // described in 5.3.1.3).

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return 0L;
        }
      }

      if (jsonReader.peek() == JsonToken.STRING) {
        try {
          return Long.valueOf(jsonReader.nextString());
        } catch (NumberFormatException e) {
          throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
        }
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readInt64: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public UByte decodeByte(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return UByte.MIN;
        }
      }

      if (jsonReader.peek() == JsonToken.NUMBER) {
        return ubyte(jsonReader.nextInt());
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readByte: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public UShort decodeUInt16(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return UShort.MIN;
        }
      }

      if (jsonReader.peek() == JsonToken.NUMBER) {
        return ushort(jsonReader.nextInt());
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readUInt16: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public UInteger decodeUInt32(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return UInteger.MIN;
        }
      }

      if (jsonReader.peek() == JsonToken.NUMBER) {
        return uint(jsonReader.nextLong());
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readUInt32: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public UInteger decodeEncodingMask(String... optionalFieldNames) throws UaSerializationException {
    if (encoding == Encoding.COMPACT) {
      // Part 6 §5.4.7 defines the JSON mask "(see 5.2.7)", so unassigned bits fail as in Binary.
      return UaDecoder.super.decodeEncodingMask(optionalFieldNames);
    }
    if (optionalFieldNames.length > 32) {
      throw new IllegalArgumentException("An encoding mask supports at most 32 optional fields");
    }
    requireStructureHeader();
    long mask = 0L;
    for (int i = 0; i < optionalFieldNames.length; i++) {
      if (structureFields.has(optionalFieldNames[i])) {
        mask |= 1L << i;
      }
    }
    return uint(mask);
  }

  @Override
  public UInteger decodeSwitchField(String... fieldNames) throws UaSerializationException {
    if (encoding == Encoding.COMPACT) {
      return UaDecoder.super.decodeSwitchField(fieldNames);
    }
    requireStructureHeader();
    int selector = 0;
    for (int i = 0; i < fieldNames.length; i++) {
      if (structureFields.has(fieldNames[i])) {
        if (selector != 0) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "Union contains more than one member");
        }
        selector = i + 1;
      }
    }
    return uint(selector);
  }

  private void requireStructureHeader() {
    if (structureFields == null || structureFieldSelected) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "Decode structure headers before reading members");
    }
  }

  @Override
  public ULong decodeUInt64(String field) throws UaSerializationException {
    // Int64 and UInt64 values shall be formatted as a decimal number
    // encoded as a JSON string (See the XML encoding of 64-bit values
    // described in 5.3.1.3).

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return ULong.MIN;
        }
      }

      if (jsonReader.peek() == JsonToken.STRING) {
        try {
          return ULong.valueOf(jsonReader.nextString());
        } catch (NumberFormatException e) {
          throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
        }
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readUInt64: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Float decodeFloat(String field) throws UaSerializationException {
    // Normal Float and Double values shall be encoded as a JSON number.
    // Special floating-point numbers such as positive infinity (INF),
    // negative infinity (-INF) and not-a-number (NaN) shall be
    // represented by the values "Infinity", "-Infinity" and "NaN" encoded
    // as a JSON string.

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return 0.0f;
        }
      }

      return switch (jsonReader.peek()) {
        case NUMBER -> (float) jsonReader.nextDouble();
        case STRING -> {
          String s = jsonReader.nextString();
          yield switch (s) {
            case "Infinity" -> Float.POSITIVE_INFINITY;
            case "-Infinity" -> Float.NEGATIVE_INFINITY;
            case "NaN" -> Float.NaN;
            default ->
                throw new UaSerializationException(
                    StatusCodes.Bad_DecodingError, "readFloat: unexpected string value: " + s);
          };
        }
        default ->
            throw new UaSerializationException(
                StatusCodes.Bad_DecodingError, "readFloat: unexpected token: " + jsonReader.peek());
      };
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Double decodeDouble(String field) throws UaSerializationException {
    // Normal Float and Double values shall be encoded as a JSON number.
    // Special floating-point numbers such as positive infinity (INF),
    // negative infinity (-INF) and not-a-number (NaN) shall be
    // represented by the values "Infinity", "-Infinity" and "NaN" encoded
    // as a JSON string.

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return 0.0;
        }
      }

      return switch (jsonReader.peek()) {
        case NUMBER -> jsonReader.nextDouble();
        case STRING -> {
          String s = jsonReader.nextString();
          yield switch (s) {
            case "Infinity" -> Double.POSITIVE_INFINITY;
            case "-Infinity" -> Double.NEGATIVE_INFINITY;
            case "NaN" -> Double.NaN;
            default ->
                throw new UaSerializationException(
                    StatusCodes.Bad_DecodingError, "readDouble: unexpected string value: " + s);
          };
        }
        default ->
            throw new UaSerializationException(
                StatusCodes.Bad_DecodingError,
                "readDouble: unexpected token: " + jsonReader.peek());
      };
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public String decodeString(String field) throws UaSerializationException {
    // String values shall be encoded as JSON strings.
    // Any characters which are not allowed in JSON strings are escaped
    // using the rules defined in RFC 7159.

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return null;
        }
      }

      if (jsonReader.peek() == JsonToken.STRING) {
        return jsonReader.nextString();
      } else if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return null;
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readString: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public DateTime decodeDateTime(String field) throws UaSerializationException {
    // DateTime values shall be formatted as specified by ISO 8601:2004
    // and encoded as a JSON string.
    // DateTime values which exceed the minimum or maximum values supported
    // on a platform shall be encoded as "0001-01-01T00:00:00Z" or
    // "9999-12-31T23:59:59Z" respectively. During decoding, these values
    // shall be converted to the minimum or maximum values supported on the
    // platform.

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return DateTime.MIN_VALUE;
        }
      }

      if (jsonReader.peek() == JsonToken.STRING) {
        String s = jsonReader.nextString();
        try {
          Instant instant = Instant.parse(s);

          if (instant.isBefore(DateTime.MIN_ISO_8601_INSTANT)) {
            return DateTime.MIN_DATE_TIME;
          } else if (instant.isAfter(DateTime.MAX_ISO_8601_INSTANT)) {
            return DateTime.MAX_DATE_TIME;
          } else {
            return new DateTime(instant);
          }
        } catch (DateTimeParseException e) {
          throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
        }
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readDateTime: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public UUID decodeGuid(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return null;
        }
      }

      if (jsonReader.peek() == JsonToken.STRING) {
        String s = jsonReader.nextString();

        return UUID.fromString(s);
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readGuid: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public ByteString decodeByteString(String field) throws UaSerializationException {
    // ByteString values shall be formatted as a Base64 text and encoded as
    // a JSON string.
    // Any characters which are not allowed in JSON strings are escaped
    // using the rules defined in RFC 7159.

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return null;
        }
      }

      if (jsonReader.peek() == JsonToken.STRING) {
        String s = jsonReader.nextString();
        byte[] bs = Base64.getDecoder().decode(s);

        return ByteString.of(bs);
      } else if (jsonReader.peek() == JsonToken.NULL) {
        // ByteString is nullable (OPC 10000-6 Table 1); JSON null is a NULL ByteString.
        jsonReader.nextNull();
        return ByteString.NULL_VALUE;
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError,
            "readByteString: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public XmlElement decodeXmlElement(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return null;
        }
      }

      if (jsonReader.peek() == JsonToken.STRING) {
        String s = jsonReader.nextString();

        return new XmlElement(s);
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError,
            "readXmlElement: unexpected token: " + jsonReader.peek());
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public NodeId decodeNodeId(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return NodeId.NULL_VALUE;
        }
      }

      String id = jsonReader.nextString();
      ExpandedNodeId xni = ExpandedNodeId.parse(id);
      return xni.toNodeId(getEncodingContext().getNamespaceTable()).orElse(new NodeId(0, id));
    } catch (UaSerializationException e) {
      throw e;
    } catch (Exception e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public ExpandedNodeId decodeExpandedNodeId(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return ExpandedNodeId.NULL_VALUE;
        }
      }

      return ExpandedNodeId.parse(jsonReader.nextString());
    } catch (UaSerializationException e) {
      throw e;
    } catch (IOException
        | IllegalStateException
        | IllegalArgumentException
        | UaRuntimeException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public StatusCode decodeStatusCode(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return StatusCode.GOOD;
        }
      }

      JsonToken token = jsonReader.peek();
      if (token == JsonToken.NUMBER) {
        long value = jsonReader.nextLong();

        return new StatusCode(value);
      } else if (token == JsonToken.BEGIN_OBJECT) {
        long code = 0L;

        jsonReader.beginObject();
        while (jsonReader.peek() == JsonToken.NAME) {
          String nextName = nextName();
          if (nextName == null) continue;

          switch (nextName) {
            case "Code":
              code = jsonReader.nextLong();
              break;
            case "Symbol":
              // Symbol is informational only — the numeric Code is authoritative.
              jsonReader.nextString();
              break;
            default:
              jsonReader.skipValue();
              break;
          }
        }
        jsonReader.endObject();

        return new StatusCode(code);
      } else if (token == JsonToken.NULL) {
        jsonReader.nextNull();
        return StatusCode.GOOD;
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readStatusCode: unexpected token: " + token);
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public QualifiedName decodeQualifiedName(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return QualifiedName.NULL_VALUE;
        }
      }

      if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return QualifiedName.NULL_VALUE;
      }

      String s = jsonReader.nextString();

      if (s == null || s.isEmpty()) {
        return QualifiedName.NULL_VALUE;
      }

      if (s.startsWith("nsu=")) {
        int sep = s.indexOf(";");
        if (sep < 0) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError,
              "readQualifiedName: malformed 'nsu=' value (missing ';'): " + s);
        }
        String uri = UriUtil.unescape(s.substring(4, sep));
        String name = s.substring(sep + 1);
        UShort index = context.getNamespaceTable().getIndex(uri);

        if (index == null) {
          index = UShort.MIN;
          name = s;
        }

        return new QualifiedName(index, name);
      } else {
        return parseQualifiedNameWithoutUri(s);
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  /**
   * Parse a QualifiedName string that does not use the {@code nsu=} form.
   *
   * <p>Part 6 §5.1.12, Table 7 defines {@code <short-index> ":" <name>}, where {@code
   * <short-index>} is one or more ASCII digits. Names in namespace 0 may not start with that
   * prefix, so a string without it is a namespace 0 name. Part 6 §5.4.2.14 permits this form when
   * the encoder cannot map the NamespaceIndex to a URI, and requires the decoder to pass the index
   * through, so the index is not checked against the NamespaceTable.
   *
   * @param s the non-empty QualifiedName string.
   * @return the decoded QualifiedName.
   * @throws UaSerializationException if the {@code <short-index>} is outside the UInt16 range.
   */
  private static QualifiedName parseQualifiedNameWithoutUri(String s) {
    int colon = 0;
    while (colon < s.length() && s.charAt(colon) >= '0' && s.charAt(colon) <= '9') {
      colon++;
    }

    if (colon == 0 || colon == s.length() || s.charAt(colon) != ':') {
      return new QualifiedName(0, s);
    }

    int index = 0;
    for (int i = 0; i < colon; i++) {
      index = index * 10 + (s.charAt(i) - '0');

      if (index > UShort.MAX_VALUE) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readQualifiedName: namespace index out of range: " + s);
      }
    }

    return new QualifiedName(index, s.substring(colon + 1));
  }

  @Override
  public LocalizedText decodeLocalizedText(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return LocalizedText.NULL_VALUE;
        }
      }

      if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return LocalizedText.NULL_VALUE;
      }

      jsonReader.beginObject();

      String locale = null;
      String text = null;

      while (jsonReader.peek() == JsonToken.NAME) {
        String nextName = nextName();
        if (nextName == null) continue;

        switch (nextName) {
          case "Locale":
            locale = jsonReader.nextString();
            break;
          case "Text":
            text = jsonReader.nextString();
            break;
          default:
            throw new UaSerializationException(
                StatusCodes.Bad_DecodingError, "readLocalizedText: unexpected field: " + nextName);
        }
      }

      jsonReader.endObject();

      return new LocalizedText(locale, text);
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public ExtensionObject decodeExtensionObject(String field) throws UaSerializationException {
    ExtensionObject value = readExtensionObject(field);

    if (encoding == Encoding.VERBOSE && value instanceof ExtensionObject.Json json) {
      return compactBody(json);
    } else {
      return value;
    }
  }

  /**
   * Hold a VERBOSE native body in the COMPACT form that {@link ExtensionObject#decode} reads. The
   * body is decoded with its DataType's codec and written again; a body this context can't decode
   * is kept as it was read. A VERBOSE encoder writes the COMPACT form again in VERBOSE.
   */
  private ExtensionObject compactBody(ExtensionObject.Json value) {
    NodeId typeId = value.getEncodingOrTypeId();
    DataTypeCodec codec = context.getDataTypeManager().getCodec(typeId);

    if (codec == null) {
      return value;
    }

    var decoder = new OpcUaJsonDecoder(context, value.getBody());
    decoder.setEncoding(Encoding.VERBOSE);

    try (var encoder = new OpcUaJsonEncoder(context)) {
      UaStructuredType decoded = Transcoding.decode(() -> decoder.decodeStruct(null, codec));
      encoder.encodeStruct(null, decoded, codec);

      return ExtensionObject.of(encoder.getOutputString(), typeId);
    } catch (Exception e) {
      // Decoding the body later reports why it can't be read.
      return value;
    }
  }

  private ExtensionObject readExtensionObject(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return null;
        }
      }

      if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return null;
      }

      JsonElement value = JsonValueBuffer.read(jsonReader, context.getEncodingLimits());
      if (!value.isJsonObject()) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "Expected ExtensionObject object");
      }
      JsonObject object = value.getAsJsonObject();
      if (object.isEmpty()) return null;

      JsonElement type = object.remove("UaTypeId");
      if (type == null || !type.isJsonPrimitive() || !type.getAsJsonPrimitive().isString()) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "ExtensionObject UaTypeId must be a NodeId string");
      }
      NodeId typeId = new OpcUaJsonDecoder(context, type.toString()).decodeNodeId(null);
      if (typeId.isNull()) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "ExtensionObject UaTypeId is null");
      }

      JsonElement bodyEncoding = object.remove("UaEncoding");
      if (bodyEncoding == null) {
        // UaBody is an ordinary native field here. Never unwrap an older Milo envelope.
        return ExtensionObject.of(object.toString(), typeId);
      }
      if (!bodyEncoding.isJsonPrimitive() || !bodyEncoding.getAsJsonPrimitive().isNumber()) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "ExtensionObject UaEncoding must be 1 or 2");
      }
      int bodyFormat = bodyEncoding.getAsBigDecimal().intValueExact();
      if (bodyFormat != 1 && bodyFormat != 2) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "Unsupported ExtensionObject UaEncoding: " + bodyFormat);
      }
      JsonElement body = object.remove("UaBody");
      if (!object.isEmpty()
          || body == null
          || (!body.isJsonNull()
              && (!body.isJsonPrimitive() || !body.getAsJsonPrimitive().isString()))) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "Invalid Binary/XML ExtensionObject envelope");
      }
      NodeId encodingId =
          bodyFormat == 1
              ? context.getDataTypeManager().getBinaryEncodingId(typeId)
              : context.getDataTypeManager().getXmlEncodingId(typeId);
      if (encodingId == null || encodingId.isNull()) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "ExtensionObject encoding is unresolved: " + typeId);
      }
      byte[] bytes = body.isJsonNull() ? null : Base64.getDecoder().decode(body.getAsString());
      if (bodyFormat == 1) {
        return ExtensionObject.of(ByteString.of(bytes), encodingId);
      }
      String xml =
          bytes == null
              ? null
              : StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      return ExtensionObject.of(new XmlElement(xml), encodingId);
    } catch (IOException
        | IllegalStateException
        | IllegalArgumentException
        | ArithmeticException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public DataValue decodeDataValue(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return DataValue.newValue().build();
        }
      }

      // Part 6, 5.1.2: a null DataValue has all fields set to their defaults.
      if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return DataValue.newValue().build();
      }

      jsonReader.beginObject();

      // Part 6, 5.4.2.18: the Variant fields share the DataValue object.
      var variantFields = new VariantFields();
      DataValue.Builder b = DataValue.newValue();

      while (jsonReader.peek() == JsonToken.NAME) {
        String nextName = nextName();
        if (nextName == null || readVariantField(nextName, variantFields)) continue;

        switch (nextName) {
          case "Status":
            b.setStatus(decodeStatusCode(null));
            break;

          case "SourceTimestamp":
            b.setSourceTime(decodeDateTime(null));
            break;

          case "SourcePicoseconds":
            b.setSourcePicoseconds(decodeUInt16(null));
            break;

          case "ServerTimestamp":
            b.setServerTime(decodeDateTime(null));
            break;

          case "ServerPicoseconds":
            b.setServerPicoseconds(decodeUInt16(null));
            break;
        }
      }

      jsonReader.endObject();

      // The binary encoding reads a DataValue's Variant only when it has one, and counts it then.
      if (variantFields.body != null) {
        enterNestedValue();
        try {
          b.setValue(readVariant(variantFields));
        } finally {
          depth--;
        }
      }

      return b.build();
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Variant decodeVariant(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return Variant.NULL_VALUE;
        }
      }

      enterNestedValue();
      try {
        if (jsonReader.peek() == JsonToken.NULL) {
          jsonReader.nextNull();
          return Variant.NULL_VALUE;
        }

        jsonReader.beginObject();

        var fields = new VariantFields();

        while (jsonReader.peek() == JsonToken.NAME) {
          String nextName = nextName();
          if (nextName == null) continue;

          readVariantField(nextName, fields);
        }

        jsonReader.endObject();

        return readVariant(fields);
      } finally {
        depth--;
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  /** The Variant fields of a JSON object, collected in any order before the body is decoded. */
  private static final class VariantFields {
    int typeId = 0;
    JsonElement body = null;
    int[] dimensions = null;
  }

  /**
   * Read the value of {@code name} into {@code fields} if it names a Variant field.
   *
   * @return {@code true} if the value was consumed.
   */
  private boolean readVariantField(String name, VariantFields fields) throws IOException {
    switch (name) {
      case "UaType":
      case "Type":
        fields.typeId = jsonReader.nextInt();
        return true;
      case "Value":
      case "Body":
        fields.body = JsonValueBuffer.read(jsonReader, context.getEncodingLimits());
        return true;
      case "Dimensions":
        var dims = new ArrayList<Integer>();
        jsonReader.beginArray();
        while (jsonReader.peek() == JsonToken.NUMBER) {
          dims.add(jsonReader.nextInt());
        }
        jsonReader.endArray();
        fields.dimensions = new int[dims.size()];
        for (int i = 0; i < dims.size(); i++) {
          fields.dimensions[i] = dims.get(i);
        }
        return true;
      default:
        return false;
    }
  }

  private Variant readVariant(VariantFields fields) throws IOException {
    JsonElement bodyElement = fields.body;
    int typeId = fields.typeId;
    int[] dimensions = fields.dimensions;

    if (bodyElement == null) {
      return Variant.NULL_VALUE;
    } else if (typeId == 0) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "Variant Value requires a UaType");
    } else if (dimensions == null) {
      // scalar or one-dimensional array value
      JsonReader reader = jsonReader;
      try {
        jsonReader = JsonValueBuffer.newReader(bodyElement, context.getEncodingLimits());

        if (bodyElement.isJsonArray()) {
          var elements = new ArrayList<>();
          jsonReader.beginArray();
          while (jsonReader.peek() != JsonToken.END_ARRAY) {
            elements.add(readBuiltinTypeValue(null, typeId));
          }
          jsonReader.endArray();
          Object value =
              Array.newInstance(OpcUaDataType.getPrimitiveBackingClass(typeId), elements.size());
          for (int i = 0; i < elements.size(); i++) {
            Array.set(value, i, elements.get(i));
          }
          return new Variant(value);
        } else {
          Object value = readBuiltinTypeValue(null, typeId);
          return new Variant(value);
        }
      } finally {
        jsonReader = reader;
      }
    } else {
      // multi-dimensional array value
      JsonReader reader = jsonReader;
      try {
        jsonReader = JsonValueBuffer.newReader(bodyElement, context.getEncodingLimits());

        var elements = new ArrayList<>();
        jsonReader.beginArray();
        while (jsonReader.peek() != JsonToken.END_ARRAY) {
          elements.add(readBuiltinTypeValue(null, typeId));
        }
        jsonReader.endArray();

        Object flatArray =
            Array.newInstance(OpcUaDataType.getPrimitiveBackingClass(typeId), elements.size());
        for (int i = 0; i < elements.size(); i++) {
          Array.set(flatArray, i, elements.get(i));
        }

        if (dimensions.length == 0) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "Variant Dimensions is empty");
        }

        checkMatrixElementCount(flatArray, dimensions);

        if (dimensions.length == 1) {
          // One dimension describes a one-dimensional array, as in OpcUaBinaryDecoder.
          return new Variant(flatArray);
        }

        var matrix = new Matrix(flatArray, dimensions, OpcUaDataType.fromTypeId(typeId));

        return new Variant(matrix);
      } finally {
        jsonReader = reader;
      }
    }
  }

  /**
   * Count one more level of nesting, refusing it past the context's MaxRecursionDepth, the same
   * limit {@code OpcUaBinaryDecoder} applies to Variants and DiagnosticInfos.
   *
   * <p>The caller must decrement {@link #depth} when the nested value is decoded, in a {@code
   * finally} block.
   */
  private void enterNestedValue() throws UaSerializationException {
    int maxDepth = context.getEncodingLimits().getMaxRecursionDepth();

    if (depth >= maxDepth) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded, "max recursion depth exceeded: " + maxDepth);
    }

    depth++;
  }

  /**
   * Validate the Array and Dimensions members of a structure field Matrix.
   *
   * <p>Both members must be present, Dimensions must have at least two entries (the minimum {@link
   * Matrix} allows), and the product of Dimensions must equal the Array length.
   */
  private void validateMatrixDimensions(Object flatArray, int[] dimensions)
      throws UaSerializationException {
    if (flatArray == null) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, "matrix Array is missing");
    }

    if (dimensions == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "matrix Dimensions is missing");
    }

    if (dimensions.length < 2) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError,
          String.format(
              "matrix must have at least 2 dimensions (dimensions=%s)",
              Arrays.toString(dimensions)));
    }

    checkMatrixElementCount(flatArray, dimensions);
  }

  /**
   * Validate that every dimension is non-negative, within the encoding limits, and that the product
   * of {@code dimensions} equals the length of {@code flatArray}.
   */
  private void checkMatrixElementCount(Object flatArray, int[] dimensions)
      throws UaSerializationException {
    int maxMessageSize = context.getEncodingLimits().getMaxMessageSize();
    int flatArrayLength = Array.getLength(flatArray);
    int expectedLength = 1;

    for (int dimension : dimensions) {
      if (dimension < 0) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError,
            String.format("matrix dimension is negative (dimension=%s)", dimension));
      }

      if (dimension > maxMessageSize) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            String.format(
                "matrix dimension exceeds max message size (dimension=%s, max=%s)",
                dimension, maxMessageSize));
      }

      if (expectedLength == 0 || dimension == 0) {
        expectedLength = 0;
      } else {
        if (expectedLength > maxMessageSize / dimension) {
          throw new UaSerializationException(
              StatusCodes.Bad_EncodingLimitsExceeded,
              String.format("matrix length exceeds max message size (max=%s)", maxMessageSize));
        }

        expectedLength *= dimension;
      }
    }

    if (expectedLength != flatArrayLength) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError,
          String.format(
              "matrix dimensions do not match array length (dimensionsLength=%s, arrayLength=%s)",
              expectedLength, flatArrayLength));
    }
  }

  private Object readBuiltinTypeValue(String field, int typeId) throws UaSerializationException {
    return switch (typeId) {
      case 1 -> decodeBoolean(field);
      case 2 -> decodeSByte(field);
      case 3 -> decodeByte(field);
      case 4 -> decodeInt16(field);
      case 5 -> decodeUInt16(field);
      case 6 -> decodeInt32(field);
      case 7 -> decodeUInt32(field);
      case 8 -> decodeInt64(field);
      case 9 -> decodeUInt64(field);
      case 10 -> decodeFloat(field);
      case 11 -> decodeDouble(field);
      case 12 -> decodeString(field);
      case 13 -> decodeDateTime(field);
      case 14 -> decodeGuid(field);
      case 15 -> decodeByteString(field);
      case 16 -> decodeXmlElement(field);
      case 17 -> decodeNodeId(field);
      case 18 -> decodeExpandedNodeId(field);
      case 19 -> decodeStatusCode(field);
      case 20 -> decodeQualifiedName(field);
      case 21 -> decodeLocalizedText(field);
      case 22 -> decodeExtensionObject(field);
      case 23 -> decodeDataValue(field);
      case 24 -> decodeVariant(field);
      case 25 -> decodeDiagnosticInfo(field);
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_EncodingError, "not a built-in type: " + typeId);
    };
  }

  @Override
  public DiagnosticInfo decodeDiagnosticInfo(String field) throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return DiagnosticInfo.NULL_VALUE;
        }
      }

      enterNestedValue();
      try {
        if (jsonReader.peek() == JsonToken.NULL) {
          jsonReader.nextNull();
          return null;
        }

        jsonReader.beginObject();

        int symbolicId = -1;
        int namespaceUri = -1;
        int locale = -1;
        int localizedText = -1;
        String additionalInfo = null;
        StatusCode innerStatusCode = null;
        DiagnosticInfo innerDiagnosticInfo = null;

        while (jsonReader.peek() == JsonToken.NAME) {
          String nextName = nextName();
          if (nextName == null) continue;

          switch (nextName) {
            case "SymbolicId":
              symbolicId = jsonReader.nextInt();
              break;
            case "NamespaceUri":
              namespaceUri = jsonReader.nextInt();
              break;
            case "Locale":
              locale = jsonReader.nextInt();
              break;
            case "LocalizedText":
              localizedText = jsonReader.nextInt();
              break;
            case "AdditionalInfo":
              additionalInfo = jsonReader.nextString();
              break;
            case "InnerStatusCode":
              innerStatusCode = decodeStatusCode(null);
              break;
            case "InnerDiagnosticInfo":
              innerDiagnosticInfo = decodeDiagnosticInfo(null);
              break;
          }
        }

        jsonReader.endObject();

        return new DiagnosticInfo(
            namespaceUri,
            symbolicId,
            locale,
            localizedText,
            additionalInfo,
            innerStatusCode,
            innerDiagnosticInfo);
      } finally {
        depth--;
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public UaMessageType decodeMessage(String field) throws UaSerializationException {
    ExtensionObject value = readExtensionObject(field);
    UaStructuredType decoded;
    if (value instanceof ExtensionObject.Json json) {
      var decoder = new OpcUaJsonDecoder(context, json.getBody());
      decoder.setEncoding(encoding);
      decoded = decoder.decodeStruct(null, json.getEncodingOrTypeId());
    } else if (value != null) {
      decoded = value.decode(context);
    } else {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, "Message is null");
    }
    if (decoded instanceof UaMessageType message) return message;
    throw new UaSerializationException(StatusCodes.Bad_DecodingError, "Not a message: " + decoded);
  }

  @Override
  public Integer decodeEnum(String field) {
    if (encoding == Encoding.COMPACT) {
      return decodeInt32(field);
    }
    String value = decodeString(field);
    if (value == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "Missing enumeration value");
    }
    try {
      return Integer.parseInt(value.substring(value.lastIndexOf('_') + 1));
    } catch (NumberFormatException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public UaStructuredType decodeStruct(String field, NodeId dataTypeId)
      throws UaSerializationException {

    DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

    if (codec == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "readStruct: no codec registered: " + dataTypeId);
    }
    return decodeStruct(field, codec);
  }

  @Override
  public UaStructuredType decodeStruct(String field, ExpandedNodeId dataTypeId)
      throws UaSerializationException {
    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_DecodingError,
                        "readStruct: namespace not registered: " + dataTypeId));

    return decodeStruct(field, localDataTypeId);
  }

  @Override
  public UaStructuredType decodeStruct(String field, DataTypeCodec codec)
      throws UaSerializationException {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          // Part 6 §5.4.6 permits omitted null structure members in COMPACT encoding.
          this.peekedNextName = nextName;
          return null;
        }
      }

      // VerboseEncoding represents a NULL struct member as JSON null (Part 6, §5.4.6, Table 45).
      if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return null;
      }

      JsonReader parentReader = jsonReader;
      JsonObject parentFields = structureFields;
      boolean parentFieldSelected = structureFieldSelected;
      String parentPeekedName = peekedNextName;
      try {
        JsonElement value = JsonValueBuffer.read(jsonReader, context.getEncodingLimits());
        if (!value.isJsonObject()) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "Expected structure object");
        }
        structureFields = value.getAsJsonObject();
        structureFieldSelected = false;
        peekedNextName = null;

        UaStructuredType decoded = decodeNested(codec);
        requireFieldConsumed();
        if (!structureFields.isEmpty()) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError,
              "Unexpected structure field: " + structureFields.keySet().iterator().next());
        }
        return decoded;
      } finally {
        jsonReader = parentReader;
        structureFields = parentFields;
        structureFieldSelected = parentFieldSelected;
        peekedNextName = parentPeekedName;
      }
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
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
      return codec.decode(context, this);
    } finally {
      NestingLevels.DECODED_STRUCTURES.exit(previous);
    }
  }

  @Override
  public Boolean[] decodeBooleanArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeBoolean, Boolean.class);
  }

  @Override
  public Byte[] decodeSByteArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeSByte, Byte.class);
  }

  @Override
  public Short[] decodeInt16Array(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeInt16, Short.class);
  }

  @Override
  public Integer[] decodeInt32Array(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeInt32, Integer.class);
  }

  @Override
  public Long[] decodeInt64Array(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeInt64, Long.class);
  }

  @Override
  public UByte[] decodeByteArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeByte, UByte.class);
  }

  @Override
  public UShort[] decodeUInt16Array(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeUInt16, UShort.class);
  }

  @Override
  public UInteger[] decodeUInt32Array(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeUInt32, UInteger.class);
  }

  @Override
  public ULong[] decodeUInt64Array(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeUInt64, ULong.class);
  }

  @Override
  public Float[] decodeFloatArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeFloat, Float.class);
  }

  @Override
  public Double[] decodeDoubleArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeDouble, Double.class);
  }

  @Override
  public String[] decodeStringArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeString, String.class);
  }

  @Override
  public DateTime[] decodeDateTimeArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeDateTime, DateTime.class);
  }

  @Override
  public UUID[] decodeGuidArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeGuid, UUID.class);
  }

  @Override
  public ByteString[] decodeByteStringArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeByteString, ByteString.class);
  }

  @Override
  public XmlElement[] decodeXmlElementArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeXmlElement, XmlElement.class);
  }

  @Override
  public NodeId[] decodeNodeIdArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeNodeId, NodeId.class);
  }

  @Override
  public ExpandedNodeId[] decodeExpandedNodeIdArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeExpandedNodeId, ExpandedNodeId.class);
  }

  @Override
  public StatusCode[] decodeStatusCodeArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeStatusCode, StatusCode.class);
  }

  @Override
  public QualifiedName[] decodeQualifiedNameArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeQualifiedName, QualifiedName.class);
  }

  @Override
  public LocalizedText[] decodeLocalizedTextArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeLocalizedText, LocalizedText.class);
  }

  @Override
  public ExtensionObject[] decodeExtensionObjectArray(String field)
      throws UaSerializationException {
    return decodeArray(field, this::decodeExtensionObject, ExtensionObject.class);
  }

  @Override
  public DataValue[] decodeDataValueArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeDataValue, DataValue.class);
  }

  @Override
  public Variant[] decodeVariantArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeVariant, Variant.class);
  }

  @Override
  public DiagnosticInfo[] decodeDiagnosticInfoArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeDiagnosticInfo, DiagnosticInfo.class);
  }

  @Override
  public Integer[] decodeEnumArray(String field) throws UaSerializationException {
    return decodeArray(field, this::decodeEnum, Integer.class);
  }

  @Override
  public UaStructuredType @Nullable [] decodeStructArray(String field, NodeId dataTypeId)
      throws UaSerializationException {
    DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

    if (codec == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "readStructArray: no codec registered: " + dataTypeId);
    }

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return null;
        }
      }

      if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return null;
      }

      var elements = new ArrayList<>();

      jsonReader.beginArray();
      while (jsonReader.peek() != JsonToken.END_ARRAY) {
        elements.add(decodeStruct(null, dataTypeId));
      }
      jsonReader.endArray();

      Object array = Array.newInstance(codec.getType(), elements.size());
      for (int i = 0; i < elements.size(); i++) {
        Array.set(array, i, elements.get(i));
      }

      return (UaStructuredType[]) array;
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public UaStructuredType @Nullable [] decodeStructArray(String field, ExpandedNodeId dataTypeId)
      throws UaSerializationException {
    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_DecodingError,
                        "readStructArray: namespace not registered: " + dataTypeId));

    return decodeStructArray(field, localDataTypeId);
  }

  private <T> T[] decodeArray(String field, Function<String, T> decoder, Class<T> clazz)
      throws UaSerializationException {

    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return null;
        }
      }

      if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return null;
      }

      var elements = new ArrayList<T>();

      jsonReader.beginArray();
      while (jsonReader.peek() != JsonToken.END_ARRAY) {
        elements.add(decoder.apply(null));
      }
      jsonReader.endArray();

      Object array = Array.newInstance(clazz, elements.size());
      for (int i = 0; i < elements.size(); i++) {
        Array.set(array, i, elements.get(i));
      }

      //noinspection unchecked
      return (T[]) array;
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Matrix decodeMatrix(String field, OpcUaDataType dataType) throws UaSerializationException {
    return decodeMatrix(field, dataType, f -> readBuiltinTypeValue(f, dataType.getTypeId()));
  }

  private Matrix decodeMatrix(
      String field, OpcUaDataType dataType, Function<String, ?> elementDecoder) {
    try {
      if (field != null) {
        String nextName = nextName(field);
        if (!field.equals(nextName)) {
          this.peekedNextName = nextName;
          return Matrix.ofNull();
        }
      }

      if (jsonReader.peek() == JsonToken.NULL) {
        jsonReader.nextNull();
        return Matrix.ofNull();
      }

      if (jsonReader.peek() != JsonToken.BEGIN_OBJECT) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "readMatrix: unexpected token: " + jsonReader.peek());
      }

      jsonReader.beginObject();

      int[] dimensions = null;
      Object flatArray = null;

      while (jsonReader.peek() == JsonToken.NAME) {
        String nextName = nextName();
        if (nextName == null) continue;

        switch (nextName) {
          case "Array":
            {
              var elements = new ArrayList<>();
              jsonReader.beginArray();
              while (jsonReader.peek() != JsonToken.END_ARRAY) {
                elements.add(elementDecoder.apply(null));
              }
              jsonReader.endArray();

              flatArray =
                  Array.newInstance(
                      OpcUaDataType.getPrimitiveBackingClass(dataType.getTypeId()),
                      elements.size());

              for (int i = 0; i < elements.size(); i++) {
                Array.set(flatArray, i, elements.get(i));
              }
            }
            break;
          case "Dimensions":
            {
              var dims = new ArrayList<Integer>();
              jsonReader.beginArray();
              while (jsonReader.peek() == JsonToken.NUMBER) {
                dims.add(jsonReader.nextInt());
              }
              jsonReader.endArray();
              dimensions = new int[dims.size()];
              for (int i = 0; i < dims.size(); i++) {
                dimensions[i] = dims.get(i);
              }
            }
            break;
          default:
            throw new UaSerializationException(
                StatusCodes.Bad_DecodingError, "readMatrix: unexpected field: " + nextName);
        }
      }

      jsonReader.endObject();

      validateMatrixDimensions(flatArray, dimensions);

      return new Matrix(flatArray, dimensions, dataType);
    } catch (IOException | IllegalStateException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  @Override
  public Matrix decodeEnumMatrix(String field) throws UaSerializationException {
    return decodeMatrix(field, OpcUaDataType.Int32, this::decodeEnum);
  }

  @Override
  public Matrix decodeStructMatrix(String field, NodeId dataTypeId)
      throws UaSerializationException {
    DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

    if (codec != null) {
      try {
        if (field != null) {
          String nextName = nextName(field);
          if (!field.equals(nextName)) {
            // Part 6 §5.4.6 permits omitted null structure members in COMPACT encoding.
            this.peekedNextName = nextName;
            return Matrix.ofNull();
          }
        }

        if (jsonReader.peek() == JsonToken.NULL) {
          jsonReader.nextNull();
          return Matrix.ofNull();
        }

        if (jsonReader.peek() != JsonToken.BEGIN_OBJECT) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError,
              "decodeStructMatrix: unexpected token: " + jsonReader.peek());
        }

        jsonReader.beginObject();

        int[] dimensions = null;
        Object flatArray = null;

        while (jsonReader.peek() == JsonToken.NAME) {
          String nextName = nextName();
          if (nextName == null) continue;

          switch (nextName) {
            case "Array":
              {
                var elements = new ArrayList<>();
                jsonReader.beginArray();
                while (jsonReader.peek() != JsonToken.END_ARRAY) {
                  elements.add(decodeStruct(null, codec));
                }
                jsonReader.endArray();

                flatArray = Array.newInstance(codec.getType(), elements.size());

                for (int i = 0; i < elements.size(); i++) {
                  Array.set(flatArray, i, elements.get(i));
                }
              }
              break;
            case "Dimensions":
              {
                var dims = new ArrayList<Integer>();
                jsonReader.beginArray();
                while (jsonReader.peek() == JsonToken.NUMBER) {
                  dims.add(jsonReader.nextInt());
                }
                jsonReader.endArray();
                dimensions = new int[dims.size()];
                for (int i = 0; i < dims.size(); i++) {
                  dimensions[i] = dims.get(i);
                }
              }
              break;
            default:
              throw new UaSerializationException(
                  StatusCodes.Bad_DecodingError,
                  "decodeStructMatrix: unexpected field: " + nextName);
          }
        }

        jsonReader.endObject();

        validateMatrixDimensions(flatArray, dimensions);

        return new Matrix(
            flatArray, dimensions, OpcUaDataType.ExtensionObject, dataTypeId.expanded());
      } catch (IOException | IllegalStateException | IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      }
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "decodeStructMatrix: no codec registered: " + dataTypeId);
    }
  }

  @Override
  public Matrix decodeStructMatrix(String field, ExpandedNodeId dataTypeId)
      throws UaSerializationException {
    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_DecodingError,
                        "decodeStructMatrix: namespace not registered: " + dataTypeId));

    return decodeStructMatrix(field, localDataTypeId);
  }

  // Codec reads select members only within the current structure. Built-in object decoders use
  // nextName() to iterate their own value reader, so child names cannot escape into this scope.
  private String nextName(String field) throws IOException {
    if (structureFields == null) return nextName();

    requireFieldConsumed();
    JsonElement value = structureFields.remove(field);
    if (value == null) return null;

    jsonReader = JsonValueBuffer.newReader(value, context.getEncodingLimits());
    structureFieldSelected = true;
    return field;
  }

  private void requireFieldConsumed() throws IOException {
    if (structureFieldSelected && jsonReader.peek() != JsonToken.END_DOCUMENT) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "Structure field was not completely decoded");
    }
  }

  /**
   * This ugly hack is so `readArray` can "push back" the next name it reads if it doesn't match the
   * expected field name, because that probably means it was omitted due to being null.
   */
  private String nextName() throws IOException {
    if (peekedNextName != null) {
      String next = peekedNextName;
      peekedNextName = null;
      return next;
    } else {
      return jsonReader.peek() == JsonToken.NAME ? jsonReader.nextName() : null;
    }
  }
}
