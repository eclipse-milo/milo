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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import java.io.*;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Optional;
import java.util.Stack;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.NestingLevels;
import org.eclipse.milo.opcua.stack.core.encoding.Transcoding;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaEnumeratedType;
import org.eclipse.milo.opcua.stack.core.types.UaMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.NamespaceReference.NamespaceIndex;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.NamespaceReference.NamespaceUri;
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
import org.eclipse.milo.opcua.stack.core.util.ArrayUtil;
import org.eclipse.milo.opcua.stack.core.util.Namespaces;
import org.eclipse.milo.opcua.stack.core.util.UriUtil;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

public class OpcUaJsonEncoder implements UaEncoder, AutoCloseable {

  enum EncoderContext {
    BUILTIN,
    STRUCT
  }

  public enum Encoding {
    COMPACT,
    VERBOSE
  }

  private final Stack<EncoderContext> contextStack = new Stack<>();

  Encoding encoding = Encoding.COMPACT;

  Writer output;
  JsonWriter jsonWriter;
  EncodingContext encodingContext;

  public OpcUaJsonEncoder(EncodingContext encodingContext) {
    this(encodingContext, new StringWriter());
  }

  public OpcUaJsonEncoder(EncodingContext encodingContext, Writer output) {
    this.encodingContext = encodingContext;

    reset(output);
  }

  @Override
  public EncodingContext getEncodingContext() {
    return encodingContext;
  }

  @Override
  public void close() throws Exception {
    if (jsonWriter != null) {
      jsonWriter.close();
    }
  }

  /** Reset this encoder and configure a new {@link StringWriter} output. */
  public void reset() {
    reset(new StringWriter());
  }

  /**
   * Reset this encoder and configure a new {@link Writer} output.
   *
   * @param output the new {@link Writer} to write to.
   */
  public void reset(Writer output) {
    this.output = output;

    jsonWriter = new JsonWriter(output);
    jsonWriter.setHtmlSafe(false);

    contextStack.clear();
  }

  /**
   * Get the {@link Writer} output is being written to.
   *
   * @return the {@link Writer} output is being written to.
   */
  public Writer getOutput() {
    return output;
  }

  /**
   * Get the value of {@link #toString()} called on the current {@link Writer}.
   *
   * <p>If not set explicitly to something else, this will be a {@link StringWriter}, and the value
   * will be a String containing JSON.
   *
   * @return the value of {@link #toString()} called on the current {@link Writer}.
   */
  public String getOutputString() {
    try {
      jsonWriter.flush();
      return output.toString();
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  /**
   * Set the encoding to use.
   *
   * <p>{@link Encoding#COMPACT} is the default, and is used for serialization between OPC UA
   * applications.
   *
   * <p>{@link Encoding#VERBOSE} includes default values and descriptive text for consumers such as
   * cloud applications. Decoding optional structures and unions requires matching codecs that use
   * the semantic header operations and a JSON decoder configured for VERBOSE.
   *
   * @param encoding the encoding to use.
   */
  public void setEncoding(Encoding encoding) {
    this.encoding = encoding;
  }

  private EncoderContext contextPeek() {
    return contextStack.isEmpty() ? EncoderContext.BUILTIN : contextStack.peek();
  }

  private void contextPush(EncoderContext context) {
    contextStack.push(context);
  }

  private void contextPop() {
    contextStack.pop();
  }

  @Override
  public void encodeBoolean(String field, Boolean value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value);
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeSByte(String field, Byte value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != 0) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value);
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeInt16(String field, Short value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != 0) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value);
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeInt32(String field, Integer value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != 0) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value);
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeInt64(String field, Long value) throws UaSerializationException {
    // Int64 and UInt64 values shall be formatted as a decimal number
    // encoded as a JSON string.

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != 0) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value.toString());
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeByte(String field, UByte value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || value.intValue() != 0) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value.shortValue());
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeUInt16(String field, UShort value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || value.intValue() != 0) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value.intValue());
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeUInt32(String field, UInteger value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || value.longValue() != 0L) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value.longValue());
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeEncodingMask(UInteger mask) throws UaSerializationException {
    if (encoding == Encoding.COMPACT) {
      UaEncoder.super.encodeEncodingMask(mask);
    }
  }

  @Override
  public void encodeSwitchField(UInteger selector) throws UaSerializationException {
    if (encoding == Encoding.COMPACT) {
      UaEncoder.super.encodeSwitchField(selector);
    }
  }

  @Override
  public void encodeUInt64(String field, ULong value) throws UaSerializationException {
    // Int64 and UInt64 values shall be formatted as a decimal number
    // encoded as a JSON string (See the XML encoding of 64-bit values
    // described in 5.3.1.3).

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || value.longValue() != 0L) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value.toString());
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeFloat(String field, Float value) throws UaSerializationException {
    // Normal Float and Double values shall be encoded as a JSON number.
    // Special floating-point numbers such as positive infinity (INF),
    // negative infinity (-INF) and not-a-number (NaN) shall be
    // represented by the values "Infinity", "-Infinity" and "NaN" encoded
    // as a JSON string.

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != 0.0f) {
        if (field != null) {
          jsonWriter.name(field);
        }
        if (value == Float.POSITIVE_INFINITY) {
          jsonWriter.value("Infinity");
        } else if (value == Float.NEGATIVE_INFINITY) {
          jsonWriter.value("-Infinity");
        } else if (value.isNaN()) {
          jsonWriter.value("NaN");
        } else {
          jsonWriter.value(value);
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeDouble(String field, Double value) throws UaSerializationException {
    // Normal Float and Double values shall be encoded as a JSON number.
    // Special floating-point numbers such as positive infinity (INF),
    // negative infinity (-INF) and not-a-number (NaN) shall be
    // represented by the values "Infinity", "-Infinity" and "NaN" encoded
    // as a JSON string.

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != 0.0d) {
        if (field != null) {
          jsonWriter.name(field);
        }
        if (value == Double.POSITIVE_INFINITY) {
          jsonWriter.value("Infinity");
        } else if (value == Double.NEGATIVE_INFINITY) {
          jsonWriter.value("-Infinity");
        } else if (value.isNaN()) {
          jsonWriter.value("NaN");
        } else {
          jsonWriter.value(value);
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeString(String field, String value) throws UaSerializationException {
    // String values shall be encoded as JSON strings.
    // Any characters which are not allowed in JSON strings are escaped
    // using the rules defined in RFC 7159.
    //
    // String is a nullable built-in type (OPC 10000-6 Table 1), so per §5.4.2.1 only a NULL
    // value is omitted in CompactEncoding. An empty string is a present value and is encoded
    // as "" — do not conflate empty with null.

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != null) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value);
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeDateTime(String field, DateTime value) throws UaSerializationException {
    // DateTime values shall be formatted as specified by ISO 8601:2004
    // and encoded as a JSON string.
    // DateTime values which exceed the minimum or maximum values supported
    // on a platform shall be encoded as "0001-01-01T00:00:00Z" or
    // "9999-12-31T23:59:59Z" respectively. During decoding, these values
    // shall be converted to the minimum or maximum values supported on the
    // platform.

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isValid())) {
        if (field != null) {
          jsonWriter.name(field);
        }

        if (value == null) {
          jsonWriter.value(DateTime.MIN_ISO_8601_STRING);
        } else if (value.getJavaInstant().isBefore(DateTime.MIN_ISO_8601_INSTANT)) {
          jsonWriter.value(DateTime.MIN_ISO_8601_STRING);
        } else if (value.getJavaInstant().isAfter(DateTime.MAX_ISO_8601_INSTANT)) {
          jsonWriter.value(DateTime.MAX_ISO_8601_STRING);
        } else {
          jsonWriter.value(DateTimeFormatter.ISO_INSTANT.format(value.getJavaInstant()));
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeGuid(String field, UUID value) throws UaSerializationException {
    // Guid is omitted in CompactEncoding only when it equals the default all-zero value; a Guid
    // with either 64-bit half being non-zero is a real value and must be written.
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null
              && (value.getLeastSignificantBits() != 0L || value.getMostSignificantBits() != 0L))) {

        if (field != null) {
          jsonWriter.name(field);
        }
        if (value == null) {
          jsonWriter.value(new UUID(0L, 0L).toString().toUpperCase());
        } else {
          jsonWriter.value(value.toString().toUpperCase());
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeByteString(String field, ByteString value) throws UaSerializationException {
    // ByteString values shall be formatted as a Base64 text and encoded as a JSON string.
    //
    // Any characters that are not allowed in JSON strings are escaped using the rules defined in
    // RFC 7159.
    //
    // ByteString is a nullable built-in type (OPC 10000-6 Table 1), so per §5.4.2.1 only a NULL
    // value is omitted in CompactEncoding. A NULL value that is written, in VerboseEncoding or as
    // an array element, is the JSON literal null. A zero-length ByteString is a present value and
    // is encoded as the Base64 of an empty array ("").

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {
        if (field != null) {
          jsonWriter.name(field);
        }
        if (value == null || value.isNull()) {
          jsonWriter.nullValue();
        } else {
          jsonWriter.value(Base64.getEncoder().encodeToString(value.bytesOrEmpty()));
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeXmlElement(String field, XmlElement value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {
        if (field != null) {
          jsonWriter.name(field);
        }
        jsonWriter.value(value == null ? "" : value.getFragmentOrEmpty());
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeNodeId(String field, NodeId value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {

        if (field != null) {
          jsonWriter.name(field);
        }

        NodeId effective = value != null ? value : NodeId.NULL_VALUE;

        ExpandedNodeId expanded;
        try {
          expanded = effective.expanded(encodingContext.getNamespaceTable());
        } catch (IllegalStateException e) {
          // This is kind of similar to what's required of the decoder when it encounters a
          // namespace URI it can't map to a namespace index:
          // "When decoders need to replace a NamespaceUri with a NamespaceIndex and the
          // NamespaceUri cannot be mapped to a NamespaceIndex, then decoders shall use 0 for the
          // NamespaceIndex, String for the IdType and the JSON string as the Identifier."
          expanded = ExpandedNodeId.of(effective.toParseableString());
        }
        jsonWriter.value(expanded.toParseableString());
      }
    } catch (IOException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeExpandedNodeId(String field, ExpandedNodeId value)
      throws UaSerializationException {

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {

        if (field != null) {
          jsonWriter.name(field);
        }

        if (value == null) {
          value = ExpandedNodeId.NULL_VALUE;
        }

        var sb = new StringBuilder();

        if (value.server() instanceof ServerIndex index) {
          if (index.serverIndex().intValue() != 0) {
            String uri = encodingContext.getServerTable().get(index.serverIndex().intValue());
            if (uri != null) {
              sb.append("svu=").append(UriUtil.escape(uri)).append(";");
            } else {
              throw new UaSerializationException(
                  StatusCodes.Bad_EncodingError,
                  "server index=" + index.serverIndex() + " not found");
            }
          }
        } else if (value.server() instanceof ServerUri uri) {
          UInteger index = encodingContext.getServerTable().getIndex(uri.serverUri());
          if (index == null || index.intValue() != 0) {
            sb.append("svu=").append(UriUtil.escape(uri.serverUri())).append(";");
          }
        }

        if (value.namespace() instanceof NamespaceIndex index) {
          if (index.namespaceIndex().intValue() != 0) {
            String uri = encodingContext.getNamespaceTable().get(index.namespaceIndex().intValue());
            if (uri != null) {
              sb.append("nsu=").append(UriUtil.escape(uri)).append(";");
            } else {
              throw new UaSerializationException(
                  StatusCodes.Bad_EncodingError,
                  "namespace index=" + index.namespaceIndex() + " not found");
            }
          }
        } else if (value.namespace() instanceof NamespaceUri uri) {
          if (!uri.namespaceUri().equals(Namespaces.OPC_UA)) {
            sb.append("nsu=").append(UriUtil.escape(uri.namespaceUri())).append(";");
          }
        }

        switch (value.getType()) {
          case Numeric:
            sb.append("i=").append(value.identifier());
            break;
          case String:
            sb.append("s=").append(value.identifier());
            break;
          case Guid:
            sb.append("g=").append(value.identifier().toString().toUpperCase());
            break;
          case Opaque:
            ByteString bs = (ByteString) value.identifier();
            if (bs.isNull()) sb.append("b=");
            else sb.append("b=").append(Base64.getEncoder().encodeToString(bs.bytes()));
            break;

          default:
            throw new IllegalStateException("IdType " + value.getType());
        }

        jsonWriter.value(sb.toString());
      }
    } catch (Exception e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeStatusCode(String field, StatusCode value) throws UaSerializationException {
    // Per OPC 10000-6 §5.4.2.12, StatusCode is encoded as a JSON object with fields:
    //   - "Code": numeric code; omitted when 0 (Good).
    //   - "Symbol": string literal; always omitted in CompactEncoding, omitted when 0 (Good),
    //     and omitted in VerboseEncoding when the literal is not known to the encoder.

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.value() != 0L)) {

        long code = value == null ? 0L : value.value();

        if (field != null) {
          jsonWriter.name(field);
        }

        jsonWriter.beginObject();
        if (code != 0L) {
          jsonWriter.name("Code").value(code);
          if (encoding == Encoding.VERBOSE) {
            Optional<String[]> symbol = StatusCodes.lookup(code);
            if (symbol.isPresent()) {
              jsonWriter.name("Symbol").value(symbol.get()[0]);
            }
          }
        }
        jsonWriter.endObject();
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeQualifiedName(String field, QualifiedName value)
      throws UaSerializationException {

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {

        if (field != null) {
          jsonWriter.name(field);
        }

        if (value == null || value.isNull()) {
          jsonWriter.nullValue();
          return;
        }

        int index = value.namespaceIndex().intValue();

        if (index == 0) {
          jsonWriter.value(value.name());
        } else {
          String namespaceUri = encodingContext.getNamespaceTable().get(index);
          if (namespaceUri != null) {
            jsonWriter.value("nsu=" + UriUtil.escape(namespaceUri) + ";" + value.name());
          } else {
            throw new UaSerializationException(
                StatusCodes.Bad_EncodingError, "namespace index=" + index + " not found");
          }
        }
      }
    } catch (IOException | IllegalArgumentException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeLocalizedText(String field, LocalizedText value)
      throws UaSerializationException {

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {

        if (field != null) {
          jsonWriter.name(field);
        }

        if (value == null || value.isNull()) {
          // LocalizedText is a nullable built-in type (OPC 10000-6 Table 1), so per §5.4.2.1 a
          // null value is encoded as JSON null in VerboseEncoding and as a null array element in
          // BUILTIN context. The empty-object form is specific to ExtensionObject (§5.4.2.16).
          jsonWriter.nullValue();
          return;
        }

        jsonWriter.beginObject();
        if (value.locale() != null) {
          jsonWriter.name("Locale").value(value.locale());
        }
        if (value.text() != null) {
          jsonWriter.name("Text").value(value.text());
        }
        jsonWriter.endObject();
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeExtensionObject(String field, ExtensionObject value)
      throws UaSerializationException {

    if (isNullExtensionObject(value)) {
      value = null;
    }

    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != null) {
        if (field != null) {
          jsonWriter.name(field);
        }

        if (value == null) {
          if (encoding == Encoding.VERBOSE) {
            jsonWriter.beginObject();
            jsonWriter.endObject();
          } else {
            jsonWriter.nullValue();
          }
        } else {
          NativeBody body = nativeBody(value);

          if (body != null) {
            encodeNativeBody(body);
          } else {
            encodeOpaqueBody(value);
          }
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  /**
   * Wraps a structure in a JSON body written by its DataType's codec, which this encoder writes
   * beside {@code UaTypeId} as the ExtensionObject's own fields (OPC 10000-6 §5.4.2.16). The body
   * is COMPACT, the form {@link ExtensionObject#decode} reads; a VERBOSE encoder writes it again in
   * VERBOSE. A structure with no codec that writes it as JSON keeps its Default Binary body.
   */
  @Override
  public ExtensionObject wrapStructure(UaStructuredType value) throws UaSerializationException {
    NativeBody body = nativeBody(value, Encoding.COMPACT);

    if (body != null) {
      return ExtensionObject.of(body.fields().toString(), body.typeId());
    } else {
      return UaEncoder.super.wrapStructure(value);
    }
  }

  /** A structure's DataType id and the fields this encoder writes beside it as {@code UaTypeId}. */
  private record NativeBody(NodeId typeId, JsonObject fields) {}

  /**
   * Choose the native form of an ExtensionObject's body. §5.4.2.16 describes the JSON form first.
   *
   * <ul>
   *   <li>A JSON body is written as it is held, in COMPACT form. A VERBOSE encoder writes a body
   *       its context can decode again in VERBOSE.
   *   <li>A Binary body is written natively when its context decodes all of it, under the encoding
   *       id a decoder gives it back, and its codec writes JSON.
   *   <li>An XML body is never decoded. The XML decoder gives a field it can't find its default
   *       value instead of failing, so an XML body that doesn't match its DataType would be written
   *       as a structure of defaults, and its content would be lost.
   * </ul>
   *
   * @return the native body, or {@code null} to keep the body in {@code UaEncoding} and {@code
   *     UaBody}.
   */
  private @Nullable NativeBody nativeBody(ExtensionObject value) throws IOException {
    if (value instanceof ExtensionObject.Json json) {
      NodeId typeId = json.getEncodingOrTypeId();
      if (typeId.isNull()) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingError, "ExtensionObject data type is unresolved: " + typeId);
      }

      NativeBody verbose = encoding == Encoding.VERBOSE ? verboseBody(json) : null;

      return verbose != null ? verbose : new NativeBody(typeId, readNativeBody(json.getBody()));
    } else if (value instanceof ExtensionObject.Binary binary) {
      UaStructuredType decoded = Transcoding.decodeBinaryBody(encodingContext, binary);

      return decoded != null ? nativeBody(decoded, encoding) : null;
    } else {
      return null;
    }
  }

  /**
   * Decode a JSON body, held in COMPACT form, and write it again in VERBOSE.
   *
   * @return the VERBOSE body, or {@code null} if this context can't decode the body or write it
   *     again.
   */
  private @Nullable NativeBody verboseBody(ExtensionObject.Json value) {
    DataTypeCodec codec =
        encodingContext.getDataTypeManager().getCodec(value.getEncodingOrTypeId());

    if (codec == null) {
      return null;
    }

    UaStructuredType decoded;
    try {
      var decoder = new OpcUaJsonDecoder(encodingContext, value.getBody());

      decoded = Transcoding.decode(() -> decoder.decodeStruct(null, codec));
    } catch (RuntimeException e) {
      return null;
    }

    return nativeBody(decoded, Encoding.VERBOSE);
  }

  /**
   * Write a structure with its DataType's codec as the fields of a native body, in {@code mode}.
   * The body is written apart from this encoder's output, so a codec that fails leaves that output
   * untouched.
   *
   * @return the native body, or {@code null} if no codec registered for the structure's DataType
   *     writes it as JSON, or the codec writes a field named like an envelope header.
   * @throws UaSerializationException with {@code Bad_EncodingLimitsExceeded} if the structure
   *     exceeds the context's limits.
   */
  private @Nullable NativeBody nativeBody(UaStructuredType value, Encoding mode)
      throws UaSerializationException {

    NodeId typeId = value.getTypeId().toNodeId(encodingContext.getNamespaceTable()).orElse(null);
    DataTypeCodec codec =
        typeId != null ? encodingContext.getDataTypeManager().getCodec(typeId) : null;

    if (codec == null || !codec.getType().isInstance(value)) {
      return null;
    }

    try (var bodyEncoder = new OpcUaJsonEncoder(encodingContext)) {
      bodyEncoder.setEncoding(mode);
      bodyEncoder.encodeStruct(null, value, codec);

      return new NativeBody(typeId, readNativeBody(bodyEncoder.getOutputString()));
    } catch (UaSerializationException e) {
      if (e.getStatusCode().getValue() == StatusCodes.Bad_EncodingLimitsExceeded) {
        throw e;
      }

      // For example, a codec that writes only UA Binary, or a field named UaEncoding.
      return null;
    } catch (Exception e) {
      return null;
    }
  }

  private void encodeNativeBody(NativeBody body) throws IOException {
    jsonWriter.beginObject();
    // Headers are required even when this value is a field of a COMPACT structure.
    contextPush(EncoderContext.BUILTIN);
    try {
      encodeNodeId("UaTypeId", body.typeId());
      for (var member : body.fields().entrySet()) {
        jsonWriter.name(member.getKey()).jsonValue(member.getValue().toString());
      }
    } finally {
      contextPop();
    }
    jsonWriter.endObject();
  }

  private void encodeOpaqueBody(ExtensionObject value) throws IOException {
    NodeId typeId = opaqueBodyDataTypeId(value);
    if (typeId == null || typeId.isNull()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          "ExtensionObject data type is unresolved: " + value.getEncodingOrTypeId());
    }

    jsonWriter.beginObject();
    // Headers are required even when this value is a field of a COMPACT structure.
    contextPush(EncoderContext.BUILTIN);
    try {
      encodeNodeId("UaTypeId", typeId);
      if (value instanceof ExtensionObject.Binary xo) {
        jsonWriter.name("UaEncoding").value(1);
        encodeByteString("UaBody", xo.getBody());
      } else if (value instanceof ExtensionObject.Xml xo) {
        jsonWriter.name("UaEncoding").value(2);
        String xml = xo.getBody().getFragment();
        encodeByteString(
            "UaBody", ByteString.of(xml == null ? null : xml.getBytes(StandardCharsets.UTF_8)));
      }
    } finally {
      contextPop();
    }
    jsonWriter.endObject();
  }

  /**
   * Check for the null ExtensionObject, a null body under a null id, which dynamic codecs hold for
   * a null Structure field. JSON writes it as null.
   */
  private static boolean isNullExtensionObject(@Nullable Object value) {
    return value instanceof ExtensionObject xo && xo.isNull() && xo.getEncodingOrTypeId().isNull();
  }

  /**
   * Resolve the DataType of a Binary or XML ExtensionObject for its envelope, which names the
   * DataType and the body's format but not the encoding id. A decoder takes the encoding id back
   * from the DataType's forward mapping for that format, so a body is written only when that
   * mapping returns the body's own id. A body labelled with its DataType's id fails the same way,
   * unless the DataType is registered as its own encoding id.
   *
   * @return the body's DataType id, or {@code null} if the body's id resolves to none.
   * @throws UaSerializationException with {@code Bad_EncodingError} if a decoder would give the
   *     body another id, or none.
   */
  private @Nullable NodeId opaqueBodyDataTypeId(ExtensionObject value) {
    DataTypeManager manager = encodingContext.getDataTypeManager();
    NodeId encodingId = value.getEncodingOrTypeId();
    NodeId dataTypeId = manager.getDataTypeId(encodingId);

    if (dataTypeId == null) {
      return null;
    }

    NodeId decodedId =
        value instanceof ExtensionObject.Binary
            ? manager.getBinaryEncodingId(dataTypeId)
            : manager.getXmlEncodingId(dataTypeId);

    if (!encodingId.equals(decodedId)) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          "a JSON envelope would bring ExtensionObject encoding id "
              + encodingId.toParseableString()
              + " back as "
              + (decodedId != null ? decodedId.toParseableString() : "no id"));
    }

    return dataTypeId;
  }

  private JsonObject readNativeBody(String body) throws IOException {
    try (JsonReader reader =
        JsonValueBuffer.newReader(new StringReader(body), encodingContext.getEncodingLimits())) {
      JsonElement value = JsonValueBuffer.read(reader, encodingContext.getEncodingLimits());
      if (!value.isJsonObject() || reader.peek() != JsonToken.END_DOCUMENT) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingError, "ExtensionObject JSON body must be one object");
      }
      JsonObject object = value.getAsJsonObject();
      if (object.has("UaTypeId") || object.has("UaEncoding")) {
        throw new UaSerializationException(
            StatusCodes.Bad_EncodingError, "ExtensionObject body collides with an envelope header");
      }
      return object;
    } catch (UaSerializationException e) {
      if (e.getStatusCode().getValue() == StatusCodes.Bad_EncodingLimitsExceeded) throw e;
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeDataValue(String field, DataValue value) throws UaSerializationException {
    try {
      if (value == null || allFieldsAreOmitted(value)) {
        // Part 6, 5.1.2: an all-default DataValue is null. COMPACT omits a null structure field
        // and writes JSON null elsewhere; VERBOSE keeps its {} default outside arrays.
        if (encoding == Encoding.COMPACT && contextPeek() == EncoderContext.STRUCT) {
          return;
        }
        if (field != null) {
          jsonWriter.name(field);
        }
        if (encoding == Encoding.COMPACT) {
          jsonWriter.nullValue();
        } else {
          jsonWriter.beginObject();
          jsonWriter.endObject();
        }
        return;
      }

      if (field != null) {
        jsonWriter.name(field);
      }

      contextPush(EncoderContext.BUILTIN);
      try {
        jsonWriter.beginObject();

        // Part 6, 5.4.2.18: the Variant fields share the DataValue object.
        Variant v = value.value();
        if (v.isNotNull()) {
          // The decoders count a DataValue's Variant only when it has one.
          int previous = NestingLevels.ENCODED_VALUES.enter(encodingContext);
          try {
            encodeVariantFields(v.value());
          } finally {
            NestingLevels.ENCODED_VALUES.exit(previous);
          }
        }
        StatusCode s = value.statusCode();
        if (s.value() != 0L) {
          encodeStatusCode("Status", s);
        }
        DateTime sourceTime = value.sourceTime();
        if (sourceTime != null && sourceTime.isNotNull()) {
          encodeDateTime("SourceTimestamp", sourceTime);
        }
        UShort sourcePicoseconds = value.sourcePicoseconds();
        if (sourcePicoseconds != null && sourcePicoseconds.intValue() > 0) {
          encodeUInt16("SourcePicoseconds", sourcePicoseconds);
        }
        DateTime serverTime = value.serverTime();
        if (serverTime != null && serverTime.isNotNull()) {
          encodeDateTime("ServerTimestamp", serverTime);
        }
        UShort serverPicoseconds = value.serverPicoseconds();
        if (serverPicoseconds != null && serverPicoseconds.intValue() > 0) {
          encodeUInt16("ServerPicoseconds", serverPicoseconds);
        }

        jsonWriter.endObject();
      } finally {
        contextPop();
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  /**
   * Encode a DataValue array element, writing JSON null for a null or all-default value.
   *
   * <p>Part 6, 5.4.5: a null array element keeps its position as JSON null in both modes.
   */
  private void encodeDataValueElement(DataValue value) throws IOException {
    if (value == null || allFieldsAreOmitted(value)) {
      jsonWriter.nullValue();
    } else {
      encodeDataValue(null, value);
    }
  }

  /**
   * @return {@code true} if all fields in {@code value} would be omitted from the encoding.
   */
  private static boolean allFieldsAreOmitted(DataValue value) {
    return value.value().isNull()
        && value.statusCode().value() == 0L
        && (value.sourceTime() == null || value.sourceTime().isNull())
        && (value.sourcePicoseconds() == null || value.sourcePicoseconds().intValue() == 0)
        && (value.serverTime() == null || value.serverTime().isNull())
        && (value.serverPicoseconds() == null || value.serverPicoseconds().intValue() == 0);
  }

  @Override
  public void encodeVariant(String field, Variant value) throws UaSerializationException {
    // Counted per thread: a structure in the Variant is written by a new encoder, as an
    // ExtensionObject, before the Variant is done.
    int previous = NestingLevels.ENCODED_VALUES.enter(encodingContext);
    try {
      if (value == null || value.isNull()) {
        EncoderContext context = contextPeek();
        if (context == EncoderContext.BUILTIN || encoding == Encoding.VERBOSE) {
          if (field != null) {
            jsonWriter.name(field);
          }
          jsonWriter.nullValue();
        }
        return;
      }

      if (field != null) {
        jsonWriter.name(field);
      }

      assert value.value() != null;
      encodeVariantValue(value.value());
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    } finally {
      NestingLevels.ENCODED_VALUES.exit(previous);
    }
  }

  enum TypeHint {
    BUILTIN,
    ENUM,
    STRUCT,
    OPTION_SET
  }

  private void encodeVariantValue(@NonNull Object value) throws IOException {
    jsonWriter.beginObject();
    encodeVariantFields(value);
    jsonWriter.endObject();
  }

  /**
   * Write the UaType, Value, and Dimensions fields of a non-null Variant value into the current
   * object. Variants and DataValues both use these fields.
   */
  private void encodeVariantFields(@NonNull Object value) throws IOException {
    Class<?> valueClass;
    if (value instanceof Matrix m) {
      if (m.getElements() == null) return;
      valueClass = getClass(m.getElements());
    } else {
      valueClass = getClass(value);
    }

    TypeHint typeHint = TypeHint.BUILTIN;
    if (UaEnumeratedType.class.isAssignableFrom(valueClass)) {
      typeHint = TypeHint.ENUM;
    } else if (UaStructuredType.class.isAssignableFrom(valueClass)) {
      typeHint = TypeHint.STRUCT;
    } else if (OptionSetUInteger.class.isAssignableFrom(valueClass)) {
      typeHint = TypeHint.OPTION_SET;
    }

    int typeId;
    if (typeHint == TypeHint.ENUM) {
      typeId = OpcUaDataType.Int32.getTypeId();
    } else if (typeHint == TypeHint.STRUCT) {
      typeId = OpcUaDataType.ExtensionObject.getTypeId();
    } else if (typeHint == TypeHint.OPTION_SET) {
      // Derive the backing UInteger type from the OptionSet class hierarchy so that empty
      // arrays still resolve a type id without needing an element to inspect.
      Class<?> backing = optionSetBackingClass(valueClass);
      typeId = OpcUaDataType.getBuiltinTypeId(backing);
    } else {
      typeId = OpcUaDataType.getBuiltinTypeId(valueClass);
    }

    if (typeId == -1) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "not a built-in type: " + valueClass.getName());
    }

    jsonWriter.name("UaType").value(typeId);
    jsonWriter.name("Value");

    if (value.getClass().isArray()) {
      encodeVariantBodyArray(value, typeHint, typeId);
    } else if (value instanceof Matrix m) {
      encodeVariantBodyArray(m.getElements(), typeHint, typeId);

      jsonWriter.name("Dimensions");
      jsonWriter.beginArray();
      for (int dimension : m.getDimensions()) {
        jsonWriter.value(dimension);
      }
      jsonWriter.endArray();
    } else {
      encodeVariantBodyValue(value, typeHint, typeId);
    }
  }

  private void encodeVariantBodyArray(Object array, TypeHint typeHint, int typeId)
      throws IOException {
    int length = Array.getLength(array);
    jsonWriter.beginArray();
    for (int i = 0; i < length; i++) {
      Object o = Array.get(array, i);

      if (typeId == OpcUaDataType.DataValue.getTypeId()) {
        encodeDataValueElement((DataValue) o);
      } else if (typeHint == TypeHint.BUILTIN) {
        encodeBuiltinTypeArrayElement(typeId, o);
      } else {
        encodeVariantBodyValue(o, typeHint, typeId);
      }
    }
    jsonWriter.endArray();
  }

  private void encodeVariantBodyValue(Object value, TypeHint typeHint, int typeId)
      throws IOException {
    switch (typeHint) {
      case BUILTIN:
        {
          encodeBuiltinTypeValue(null, typeId, value);
          break;
        }
      case ENUM:
        {
          Object enumValue = ((UaEnumeratedType) value).getValue();
          encodeBuiltinTypeValue(null, typeId, enumValue);
          break;
        }
      case STRUCT:
        {
          UaStructuredType struct = (UaStructuredType) value;
          if (struct == null) {
            // Part 6, 5.4.5: null array elements are JSON null in both encoding modes.
            jsonWriter.nullValue();
          } else {
            // Written in this encoder's mode, rather than wrapped in COMPACT and written again.
            NativeBody body = nativeBody(struct, encoding);

            if (body != null) {
              encodeNativeBody(body);
            } else {
              encodeBuiltinTypeValue(null, typeId, UaEncoder.super.wrapStructure(struct));
            }
          }
          break;
        }
      case OPTION_SET:
        {
          Object optionSetValue = ((OptionSetUInteger<?>) value).getValue();
          encodeBuiltinTypeValue(null, typeId, optionSetValue);
          break;
        }
    }
  }

  private void encodeBuiltinTypeArrayElement(int typeId, Object value)
      throws UaSerializationException {
    if ((value == null || isNullExtensionObject(value))
        && (typeId == OpcUaDataType.ExtensionObject.getTypeId()
            || typeId == OpcUaDataType.DiagnosticInfo.getTypeId())) {
      // Part 6, 5.4.5: null elements override these types' scalar empty-object defaults.
      try {
        jsonWriter.nullValue();
      } catch (IOException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      }
    } else {
      encodeBuiltinTypeValue(null, typeId, value);
    }
  }

  private void encodeBuiltinTypeValue(String field, int typeId, Object value)
      throws UaSerializationException {
    contextPush(EncoderContext.BUILTIN);
    try {
      switch (typeId) {
        case 1:
          encodeBoolean(field, (Boolean) value);
          break;
        case 2:
          encodeSByte(field, (Byte) value);
          break;
        case 3:
          encodeByte(field, (UByte) value);
          break;
        case 4:
          encodeInt16(field, (Short) value);
          break;
        case 5:
          encodeUInt16(field, (UShort) value);
          break;
        case 6:
          encodeInt32(field, (Integer) value);
          break;
        case 7:
          encodeUInt32(field, (UInteger) value);
          break;
        case 8:
          encodeInt64(field, (Long) value);
          break;
        case 9:
          encodeUInt64(field, (ULong) value);
          break;
        case 10:
          encodeFloat(field, (Float) value);
          break;
        case 11:
          encodeDouble(field, (Double) value);
          break;
        case 12:
          encodeString(field, (String) value);
          break;
        case 13:
          encodeDateTime(field, (DateTime) value);
          break;
        case 14:
          encodeGuid(field, (UUID) value);
          break;
        case 15:
          encodeByteString(field, (ByteString) value);
          break;
        case 16:
          encodeXmlElement(field, (XmlElement) value);
          break;
        case 17:
          encodeNodeId(field, (NodeId) value);
          break;
        case 18:
          encodeExpandedNodeId(field, (ExpandedNodeId) value);
          break;
        case 19:
          encodeStatusCode(field, (StatusCode) value);
          break;
        case 20:
          encodeQualifiedName(field, (QualifiedName) value);
          break;
        case 21:
          encodeLocalizedText(field, (LocalizedText) value);
          break;
        case 22:
          encodeExtensionObject(field, (ExtensionObject) value);
          break;
        case 23:
          encodeDataValue(field, (DataValue) value);
          break;
        case 24:
          encodeVariant(field, (Variant) value);
          break;
        case 25:
          encodeDiagnosticInfo(field, (DiagnosticInfo) value);
          break;
        default:
          throw new UaSerializationException(
              StatusCodes.Bad_EncodingError, "not a built-in type: " + value.getClass());
      }
    } finally {
      contextPop();
    }
  }

  private static Class<?> getClass(@NonNull Object o) {
    if (o.getClass().isArray()) {
      return ArrayUtil.getType(o);
    } else {
      return o.getClass();
    }
  }

  private static Class<?> optionSetBackingClass(Class<?> optionSetClass) {
    if (OptionSetUI8.class.isAssignableFrom(optionSetClass)) return UByte.class;
    if (OptionSetUI16.class.isAssignableFrom(optionSetClass)) return UShort.class;
    if (OptionSetUI32.class.isAssignableFrom(optionSetClass)) return UInteger.class;
    if (OptionSetUI64.class.isAssignableFrom(optionSetClass)) return ULong.class;
    throw new UaSerializationException(
        StatusCodes.Bad_EncodingError,
        "no OptionSetUI8/16/32/64 ancestor for " + optionSetClass.getName());
  }

  @Override
  public void encodeDiagnosticInfo(String field, DiagnosticInfo value)
      throws UaSerializationException {
    int previous = NestingLevels.ENCODED_VALUES.enter(encodingContext);
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE || context == EncoderContext.BUILTIN || value != null) {
        if (field != null) {
          jsonWriter.name(field);
        }

        if (value == null) {
          jsonWriter.beginObject();
          jsonWriter.endObject();
          return;
        }

        // Part 6, 5.4.2.13: DiagnosticInfo fields omit their defaults in both modes.
        contextPush(EncoderContext.BUILTIN);
        try {
          jsonWriter.beginObject();
          encodeDiagnosticInfoInt32("SymbolicId", value.symbolicId());
          encodeDiagnosticInfoInt32("NamespaceUri", value.namespaceUri());
          encodeDiagnosticInfoInt32("Locale", value.locale());
          encodeDiagnosticInfoInt32("LocalizedText", value.localizedText());
          if (value.additionalInfo() != null) {
            encodeString("AdditionalInfo", value.additionalInfo());
          }
          if (value.innerStatusCode() != null && value.innerStatusCode().value() != 0L) {
            encodeStatusCode("InnerStatusCode", value.innerStatusCode());
          }
          if (value.innerDiagnosticInfo() != null) {
            encodeDiagnosticInfo("InnerDiagnosticInfo", value.innerDiagnosticInfo());
          }
          jsonWriter.endObject();
        } finally {
          contextPop();
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    } finally {
      NestingLevels.ENCODED_VALUES.exit(previous);
    }
  }

  /**
   * Encode a DiagnosticInfo Int32 field whose default value is -1 (per OPC 10000-6 §5.4.2.13).
   * Omitted in both encoding modes when equal to -1.
   */
  private void encodeDiagnosticInfoInt32(String field, int value) throws IOException {
    if (value != -1) {
      jsonWriter.name(field).value(value);
    }
  }

  @Override
  public void encodeMessage(String field, UaMessageType message) throws UaSerializationException {
    if (message == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "encodeMessage: message is null");
    }

    NodeId typeId =
        message
            .getTypeId()
            .toNodeId(encodingContext.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_EncodingError, "Message namespace is not registered"));
    try (var bodyEncoder = new OpcUaJsonEncoder(encodingContext)) {
      bodyEncoder.setEncoding(encoding);
      bodyEncoder.encodeStruct(null, message, typeId);
      encodeExtensionObject(field, ExtensionObject.of(bodyEncoder.getOutputString(), typeId));
    } catch (UaSerializationException e) {
      throw e;
    } catch (Exception e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeEnum(String field, UaEnumeratedType value) throws UaSerializationException {
    if (encoding == Encoding.COMPACT) {
      encodeInt32(field, value.getValue());
    } else {
      if (value.getName() != null) {
        encodeString(field, value.getName() + "_" + value.getValue());
      } else {
        encodeString(field, String.valueOf(value.getValue()));
      }
    }
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {

    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(encodingContext.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_EncodingError, "namespace not registered: " + dataTypeId));

    encodeStruct(field, value, localDataTypeId);
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, NodeId dataTypeId)
      throws UaSerializationException {

    DataTypeCodec codec = encodingContext.getDataTypeManager().getCodec(dataTypeId);

    if (codec == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "no codec registered: " + dataTypeId);
    }

    encodeStruct(field, value, codec);
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, DataTypeCodec codec)
      throws UaSerializationException {

    if (value == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "encodeStruct: value is null");
    }

    try {
      if (field != null) {
        jsonWriter.name(field);
      }

      contextPush(EncoderContext.STRUCT);
      try {
        jsonWriter.beginObject();
        encodeNested(codec, value);
        jsonWriter.endObject();
      } finally {
        contextPop();
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  /**
   * Encode a structure one nesting level deeper, refusing it past MaxRecursionDepth.
   *
   * <p>The level is counted per thread, so nesting through ExtensionObject bodies, each encoded by
   * a new encoder, adds up.
   */
  private void encodeNested(DataTypeCodec codec, UaStructuredType value)
      throws UaSerializationException {

    int previous = NestingLevels.ENCODED_STRUCTURES.enter(encodingContext);
    try {
      codec.encode(encodingContext, this, value);
    } finally {
      NestingLevels.ENCODED_STRUCTURES.exit(previous);
    }
  }

  @Override
  public void encodeBooleanArray(String field, Boolean[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeBoolean);
  }

  @Override
  public void encodeSByteArray(String field, Byte[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeSByte);
  }

  @Override
  public void encodeInt16Array(String field, Short[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeInt16);
  }

  @Override
  public void encodeInt32Array(String field, Integer[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeInt32);
  }

  @Override
  public void encodeInt64Array(String field, Long[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeInt64);
  }

  @Override
  public void encodeByteArray(String field, UByte[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeByte);
  }

  @Override
  public void encodeUInt16Array(String field, UShort[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeUInt16);
  }

  @Override
  public void encodeUInt32Array(String field, UInteger[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeUInt32);
  }

  @Override
  public void encodeUInt64Array(String field, ULong[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeUInt64);
  }

  @Override
  public void encodeFloatArray(String field, Float[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeFloat);
  }

  @Override
  public void encodeDoubleArray(String field, Double[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeDouble);
  }

  @Override
  public void encodeStringArray(String field, String[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeString);
  }

  @Override
  public void encodeDateTimeArray(String field, DateTime[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeDateTime);
  }

  @Override
  public void encodeGuidArray(String field, UUID[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeGuid);
  }

  @Override
  public void encodeByteStringArray(String field, ByteString[] value)
      throws UaSerializationException {
    encodeArray(field, value, this::encodeByteString);
  }

  @Override
  public void encodeXmlElementArray(String field, XmlElement[] value)
      throws UaSerializationException {
    encodeArray(field, value, this::encodeXmlElement);
  }

  @Override
  public void encodeNodeIdArray(String field, NodeId[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeNodeId);
  }

  @Override
  public void encodeExpandedNodeIdArray(String field, ExpandedNodeId[] value)
      throws UaSerializationException {
    encodeArray(field, value, this::encodeExpandedNodeId);
  }

  @Override
  public void encodeStatusCodeArray(String field, StatusCode[] value)
      throws UaSerializationException {
    encodeArray(field, value, this::encodeStatusCode);
  }

  @Override
  public void encodeQualifiedNameArray(String field, QualifiedName[] value)
      throws UaSerializationException {
    encodeArray(field, value, this::encodeQualifiedName);
  }

  @Override
  public void encodeLocalizedTextArray(String field, LocalizedText[] value)
      throws UaSerializationException {
    encodeArray(field, value, this::encodeLocalizedText);
  }

  @Override
  public void encodeExtensionObjectArray(String field, ExtensionObject[] value)
      throws UaSerializationException {
    encodeArray(
        field,
        value,
        (f, v) -> encodeBuiltinTypeArrayElement(OpcUaDataType.ExtensionObject.getTypeId(), v));
  }

  @Override
  public void encodeDataValueArray(String field, DataValue[] value)
      throws UaSerializationException {
    encodeArray(
        field,
        value,
        (f, v) -> {
          try {
            encodeDataValueElement(v);
          } catch (IOException e) {
            throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
          }
        });
  }

  @Override
  public void encodeVariantArray(String field, Variant[] value) throws UaSerializationException {
    encodeArray(field, value, this::encodeVariant);
  }

  @Override
  public void encodeDiagnosticInfoArray(String field, DiagnosticInfo[] value)
      throws UaSerializationException {
    encodeArray(
        field,
        value,
        (f, v) -> encodeBuiltinTypeArrayElement(OpcUaDataType.DiagnosticInfo.getTypeId(), v));
  }

  @Override
  public void encodeEnumArray(String field, UaEnumeratedType[] value)
      throws UaSerializationException {
    encodeArray(field, value, this::encodeEnum);
  }

  @Override
  public void encodeStructArray(String field, UaStructuredType[] value, NodeId dataTypeId)
      throws UaSerializationException {
    encodeArray(field, value, (f, v) -> encodeStruct(null, v, dataTypeId));
  }

  @Override
  public void encodeStructArray(String field, UaStructuredType[] value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {

    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(encodingContext.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_EncodingError,
                        "encodeStructArray: namespace not registered: " + dataTypeId));

    encodeStructArray(field, value, localDataTypeId);
  }

  private <T> void encodeArray(String field, T[] values, BiConsumer<String, T> encoder)
      throws UaSerializationException {

    if (values == null) {
      if (encoding == Encoding.VERBOSE || contextPeek() == EncoderContext.BUILTIN) {
        try {
          if (field != null) {
            jsonWriter.name(field);
          }
          jsonWriter.nullValue();
        } catch (IOException e) {
          throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
        }
      }
      return;
    }

    if (values.length > encodingContext.getEncodingLimits().getMaxMessageSize()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded, "array length exceeds max message size");
    }

    try {
      if (field != null) {
        jsonWriter.name(field);
      }

      contextPush(EncoderContext.BUILTIN);
      try {
        jsonWriter.beginArray();
        for (T value : values) {
          encoder.accept(null, value);
        }
        jsonWriter.endArray();
      } finally {
        contextPop();
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeMatrix(String field, Matrix value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {

        if (field != null) {
          jsonWriter.name(field);
        }

        Object flatArray = value == null ? null : value.getElements();

        if (flatArray == null) {
          try {
            jsonWriter.nullValue();
          } catch (IOException e) {
            throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
          }
        } else {
          OpcUaDataType dataType = value.getDataType().orElseThrow();

          int[] dimensions = value.getDimensions();

          jsonWriter.beginObject();
          // "Array" member
          jsonWriter.name("Array");
          jsonWriter.beginArray();
          for (int i = 0; i < Array.getLength(flatArray); i++) {
            Object e = Array.get(flatArray, i);
            encodeBuiltinTypeArrayElement(dataType.getTypeId(), e);
          }
          jsonWriter.endArray();

          // "Dimensions" member
          jsonWriter.name("Dimensions");
          jsonWriter.beginArray();
          for (int dimension : dimensions) {
            jsonWriter.value(dimension);
          }
          jsonWriter.endArray();
          jsonWriter.endObject();
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeEnumMatrix(String field, Matrix value) throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {

        if (field != null) {
          jsonWriter.name(field);
        }

        Object flatArray = value == null ? null : value.getElements();

        if (flatArray == null) {
          try {
            jsonWriter.nullValue();
          } catch (IOException e) {
            throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
          }
        } else {
          int[] dimensions = value.getDimensions();

          jsonWriter.beginObject();
          // "Array" member
          jsonWriter.name("Array");
          jsonWriter.beginArray();
          contextPush(EncoderContext.BUILTIN);
          try {
            for (int i = 0; i < Array.getLength(flatArray); i++) {
              Object e = Array.get(flatArray, i);
              encodeEnum(null, (UaEnumeratedType) e);
            }
          } finally {
            contextPop();
          }
          jsonWriter.endArray();

          // "Dimensions" member
          jsonWriter.name("Dimensions");
          jsonWriter.beginArray();
          for (int dimension : dimensions) {
            jsonWriter.value(dimension);
          }
          jsonWriter.endArray();
          jsonWriter.endObject();
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeStructMatrix(String field, Matrix value, NodeId dataTypeId)
      throws UaSerializationException {
    try {
      EncoderContext context = contextPeek();
      if (encoding == Encoding.VERBOSE
          || context == EncoderContext.BUILTIN
          || (value != null && value.isNotNull())) {

        if (field != null) {
          jsonWriter.name(field);
        }

        Object flatArray = value == null ? null : value.getElements();

        if (flatArray == null) {
          try {
            jsonWriter.nullValue();
          } catch (IOException e) {
            throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
          }
        } else {
          int[] dimensions = value.getDimensions();

          jsonWriter.beginObject();
          // "Array" member
          jsonWriter.name("Array");
          jsonWriter.beginArray();
          for (int i = 0; i < Array.getLength(flatArray); i++) {
            UaStructuredType e = (UaStructuredType) Array.get(flatArray, i);
            encodeStruct(null, e, dataTypeId);
          }
          jsonWriter.endArray();

          // "Dimensions" member
          jsonWriter.name("Dimensions");
          jsonWriter.beginArray();
          for (int dimension : dimensions) {
            jsonWriter.value(dimension);
          }
          jsonWriter.endArray();
          jsonWriter.endObject();
        }
      }
    } catch (IOException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public void encodeStructMatrix(String field, Matrix value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {
    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(encodingContext.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_EncodingError,
                        "encodeStructArray: namespace not registered: " + dataTypeId));

    encodeStructMatrix(field, value, localDataTypeId);
  }
}
