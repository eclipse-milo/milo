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

import java.io.StringWriter;
import java.io.Writer;
import java.lang.reflect.Array;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import javax.xml.stream.*;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.NestingLevels;
import org.eclipse.milo.opcua.stack.core.encoding.Transcoding;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaDataType;
import org.eclipse.milo.opcua.stack.core.types.UaEnumeratedType;
import org.eclipse.milo.opcua.stack.core.types.UaMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.util.ArrayUtil;
import org.eclipse.milo.opcua.stack.core.util.Namespaces;
import org.jspecify.annotations.Nullable;

public class OpcUaXmlEncoder implements UaEncoder, AutoCloseable {

  private Writer output;
  private XMLStreamWriter xmlStreamWriter;

  private final Deque<String> namespaceStack = new ArrayDeque<>();

  private final EncodingContext context;

  private @Nullable FieldNamespaces fieldNamespaces;

  // Namespace pushes also delimit builtin contents and array items. A mapping belongs only to
  // immediate fields at the depth where its codec entered, even when nested URIs are identical.
  private record FieldNamespaces(int depth, Map<String, String> namespaces) {}

  void withFieldNamespaces(Map<String, String> namespaces, Runnable encode) {
    FieldNamespaces previous = fieldNamespaces;
    fieldNamespaces = new FieldNamespaces(namespaceStack.size(), namespaces);
    try {
      encode.run();
    } finally {
      fieldNamespaces = previous;
    }
  }

  private @Nullable String getDeclaredFieldNamespace(@Nullable String field) {
    if (field != null
        && fieldNamespaces != null
        && fieldNamespaces.depth() == namespaceStack.size()) {
      String modelUri = fieldNamespaces.namespaces().get(field);
      if (modelUri != null) {
        return Namespaces.OPC_UA.equals(modelUri)
            ? Namespaces.OPC_UA_XSD
            : context.getXmlNamespaceUris().getOrDefault(modelUri, modelUri);
      }
    }
    return null;
  }

  private @Nullable String getFieldNamespace(@Nullable String field) {
    String declared = getDeclaredFieldNamespace(field);
    return declared != null ? declared : namespaceStack.peek();
  }

  public OpcUaXmlEncoder(EncodingContext context) {
    this(context, new StringWriter());
  }

  public OpcUaXmlEncoder(EncodingContext context, Writer output) {
    this.context = context;

    reset(output);
  }

  @Override
  public EncodingContext getEncodingContext() {
    return context;
  }

  @Override
  public void close() throws Exception {
    if (xmlStreamWriter != null) {
      xmlStreamWriter.close();
    }
  }

  /** Reset this encoder and configure a new {@link StringWriter} output. */
  public void reset() {
    reset(new StringWriter());
  }

  /**
   * Reset this encoder and configure a new {@link Writer} output.
   *
   * @param output the {@link Writer} to write to.
   */
  public void reset(Writer output) {
    try {
      XMLOutputFactory factory = XMLOutputFactory.newInstance();
      factory.setProperty(XMLOutputFactory.IS_REPAIRING_NAMESPACES, true);

      xmlStreamWriter = factory.createXMLStreamWriter(output);
      xmlStreamWriter.setPrefix("uax", Namespaces.OPC_UA_XSD);
      xmlStreamWriter.setPrefix("xsi", Namespaces.XML_SCHEMA_INSTANCE);

      String[] namespaces = context.getNamespaceTable().toArray();
      for (int i = 0; i < namespaces.length; i++) {
        if (i > 0) {
          xmlStreamWriter.setPrefix(
              "ns" + i, context.getXmlNamespaceUris().getOrDefault(namespaces[i], namespaces[i]));
        }
      }

      this.output = output;

      namespaceStack.clear();
      fieldNamespaces = null;
    } catch (XMLStreamException e) {
      throw new RuntimeException(e);
    }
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
   * will be a String containing XML.
   *
   * @return the value of {@link #toString()} called on the current {@link Writer}.
   */
  public String getOutputString() {
    try {
      xmlStreamWriter.flush();
      return output.toString();
    } catch (XMLStreamException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  private boolean beginField(String field) {
    return beginField(field, false, false);
  }

  private boolean beginField(String field, boolean isDefault, boolean isNillable) {
    return beginField(field, isDefault, isNillable, false);
  }

  private boolean beginField(
      String field, boolean isDefault, boolean isNillable, boolean isArrayElement) {
    return beginField(field, isDefault, isNillable, isArrayElement, getFieldNamespace(field));
  }

  private boolean beginField(
      String field,
      boolean isDefault,
      boolean isNillable,
      boolean isArrayElement,
      @Nullable String namespaceUri) {
    try {
      if (field != null && !field.isEmpty()) {
        if (isNillable && isDefault && !isArrayElement) {
          return false;
        }

        if (namespaceUri != null) {
          xmlStreamWriter.writeStartElement(namespaceUri, field);
        } else {
          xmlStreamWriter.writeStartElement(field);
        }

        if (isDefault) {
          if (isNillable) {
            xmlStreamWriter.writeAttribute("xsi:nil", "true");
          }
          xmlStreamWriter.writeEndElement();
          return false;
        }
      }

      return !isDefault;
    } catch (XMLStreamException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  private void endField(String field) {
    try {
      if (field != null && !field.isEmpty()) {
        xmlStreamWriter.writeEndElement();
      }
    } catch (XMLStreamException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  static String getNamespaceUri(EncodingContext context, ExpandedNodeId typeId) {
    UShort namespaceIndex = typeId.getNamespaceIndex(context.getNamespaceTable());
    if (namespaceIndex == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "no namespace registered: " + typeId.toParseableString());
    }

    if (namespaceIndex.intValue() == 0) {
      // Namespace zero has a fixed XML schema namespace.
      return Namespaces.OPC_UA_XSD;
    }

    String namespaceUri = typeId.getNamespaceUri(context.getNamespaceTable());
    if (namespaceUri == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "no namespace registered: " + typeId.toParseableString());
    }

    return context.getXmlNamespaceUris().getOrDefault(namespaceUri, namespaceUri);
  }

  static String getXmlName(EncodingContext context, UaDataType dataType) {
    UShort namespaceIndex = dataType.getTypeId().getNamespaceIndex(context.getNamespaceTable());
    if (UShort.MIN.equals(namespaceIndex)) {
      // Only use `UaDataType::getTypeName` and apply the XML name encoding rules to types
      // from namespaces. Types defined by OPC UA have their SymbolicName hardcoded in the
      // XML schema file, and the SymbolicName was used to generate the Class name.
      return dataType.getClass().getSimpleName();
    } else {
      return XmlSerializationUtil.encodeXmlName(dataType.getTypeName());
    }
  }

  @Override
  public void encodeBoolean(String field, Boolean value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(Boolean.toString(value));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeSByte(String field, Byte value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(Byte.toString(value));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeInt16(String field, Short value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(Short.toString(value));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeInt32(String field, Integer value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(Integer.toString(value));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeInt64(String field, Long value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(Long.toString(value));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeByte(String field, UByte value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(Short.toString(value.shortValue()));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeUInt16(String field, UShort value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(Integer.toString(value.intValue()));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeUInt32(String field, UInteger value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(Long.toString(value.longValue()));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeUInt64(String field, ULong value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(value.toBigInteger().toString());
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeFloat(String field, Float value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(XmlSchemaValues.printFloat(value));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeDouble(String field, Double value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        xmlStreamWriter.writeCharacters(XmlSchemaValues.printDouble(value));
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeString(String field, String value) throws UaSerializationException {
    encodeStringValue(field, value, false);
  }

  private void encodeStringValue(String field, String value, boolean isArrayElement) {
    if (beginField(field, value == null, true, isArrayElement)) {
      try {
        if (value != null && !value.isBlank()) {
          xmlStreamWriter.writeCharacters(value);
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeDateTime(String field, DateTime value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        if (value != null) {
          xmlStreamWriter.writeCharacters(value.toIso8601String());
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeGuid(String field, UUID value) throws UaSerializationException {
    if (beginField(field)) {
      try {
        if (value != null) {
          xmlStreamWriter.writeCharacters(value.toString().toUpperCase());
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeByteString(String field, ByteString value) throws UaSerializationException {
    if (beginField(field, value == null, true)) {
      try {
        if (value != null && value.isNotNull()) {
          xmlStreamWriter.writeCharacters(XmlSchemaValues.printBase64Binary(value.bytesOrEmpty()));
        } else {
          xmlStreamWriter.writeAttribute("xsi", Namespaces.XML_SCHEMA_INSTANCE, "nil", "true");
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeXmlElement(String field, XmlElement value) throws UaSerializationException {
    if (beginField(field, value == null, true)) {
      try {
        if (value != null && value.isNotNull()) {
          String fragment = value.getFragmentOrEmpty();
          if (!fragment.isEmpty()) {
            XmlSerializationUtil.writeXmlFragment(xmlStreamWriter, fragment);
          }
        } else {
          xmlStreamWriter.writeAttribute("xsi", Namespaces.XML_SCHEMA_INSTANCE, "nil", "true");
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeNodeId(String field, NodeId value) throws UaSerializationException {
    //noinspection DuplicatedCode
    if (beginField(field, value == null, true)) {
      namespaceStack.push(Namespaces.OPC_UA_XSD);
      try {
        if (value != null) {
          encodeString("Identifier", value.toParseableString());
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeExpandedNodeId(String field, ExpandedNodeId value)
      throws UaSerializationException {

    String identifier = null;
    if (value != null) {
      try {
        identifier = value.toParseableString();
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      }
    }

    //noinspection DuplicatedCode
    if (beginField(field, value == null, true)) {
      namespaceStack.push(Namespaces.OPC_UA_XSD);
      try {
        if (identifier != null) {
          encodeString("Identifier", identifier);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeStatusCode(String field, StatusCode value) throws UaSerializationException {
    if (beginField(field, value == null, true)) {
      namespaceStack.push(Namespaces.OPC_UA_XSD);
      try {
        if (value != null) {
          encodeUInt32("Code", UInteger.valueOf(value.getValue()));
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeQualifiedName(String field, QualifiedName value)
      throws UaSerializationException {

    if (beginField(field, value == null, true)) {
      namespaceStack.push(Namespaces.OPC_UA_XSD);
      try {
        if (value != null) {
          encodeUInt16("NamespaceIndex", value.getNamespaceIndex());
          encodeString("Name", value.getName());
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeLocalizedText(String field, LocalizedText value)
      throws UaSerializationException {

    if (beginField(field, value == null, true)) {
      namespaceStack.push(Namespaces.OPC_UA_XSD);
      try {
        if (value != null) {
          if (value.locale() != null) {
            encodeString("Locale", value.locale());
          }
          if (value.text() != null) {
            encodeString("Text", value.text());
          }
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeExtensionObject(String field, ExtensionObject value)
      throws UaSerializationException {
    encodeExtensionObjectValue(field, value, false);
  }

  /**
   * Wraps a structure in its Default XML encoding. A structure with no XML codec that can encode it
   * keeps its Default Binary body, which an XML ExtensionObject can also carry.
   */
  @Override
  public ExtensionObject wrapStructure(UaStructuredType value) throws UaSerializationException {
    DataTypeCodec codec =
        value
            .getXmlEncodingId()
            .toNodeId(context.getNamespaceTable())
            .map(encodingId -> context.getDataTypeManager().getCodec(encodingId))
            .orElse(null);

    if (codec != null && codec.getType().isInstance(value)) {
      try {
        return ExtensionObject.encode(context, value, OpcUaDefaultXmlEncoding.getInstance());
      } catch (UaSerializationException e) {
        if (e.getStatusCode().getValue() == StatusCodes.Bad_EncodingLimitsExceeded) {
          throw e;
        }
        // For example, a codec that writes only UA Binary.
      }
    }

    return UaEncoder.super.wrapStructure(value);
  }

  /**
   * Decode a JSON body and wrap its value again with {@link #wrapStructure}, because an XML
   * ExtensionObject carries an XML or Binary body (OPC 10000-6 §5.3.1.16).
   *
   * @throws UaSerializationException with {@code Bad_EncodingError} if the context can't decode the
   *     body or encode its value, or with {@code Bad_EncodingLimitsExceeded} if the value exceeds
   *     the context's limits.
   */
  private ExtensionObject xmlOrBinaryBody(ExtensionObject.Json value)
      throws UaSerializationException {

    try {
      return wrapStructure(Transcoding.decodeJsonBody(context, value));
    } catch (UaSerializationException e) {
      if (e.getStatusCode().getValue() == StatusCodes.Bad_EncodingLimitsExceeded) {
        throw e;
      }

      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          "JSON ExtensionObject body can't be written as XML: " + e.getMessage());
    }
  }

  private void encodeExtensionObjectValue(
      String field, ExtensionObject value, boolean isArrayElement) throws UaSerializationException {

    if (value instanceof ExtensionObject.Json json && !json.isNull()) {
      value = xmlOrBinaryBody(json);
    }

    if (beginField(field, value == null, true, isArrayElement)) {
      namespaceStack.push(Namespaces.OPC_UA_XSD);
      try {
        if (value == null || value.isNull()) {
          return;
        }

        if (value instanceof ExtensionObject.Xml xml) {
          NodeId typeId = xml.getEncodingOrTypeId();

          encodeNodeId("TypeId", typeId);

          xmlStreamWriter.writeStartElement(Namespaces.OPC_UA_XSD, "Body");
          XmlSerializationUtil.writeXmlFragment(
              xmlStreamWriter, xml.getBody().getFragmentOrEmpty());
          xmlStreamWriter.writeEndElement();
        } else if (value instanceof ExtensionObject.Binary binary) {
          NodeId typeId = binary.getEncodingOrTypeId();

          encodeNodeId("TypeId", typeId);

          xmlStreamWriter.writeStartElement(Namespaces.OPC_UA_XSD, "Body");
          xmlStreamWriter.writeStartElement(Namespaces.OPC_UA_XSD, "ByteString");
          xmlStreamWriter.writeCharacters(
              XmlSchemaValues.printBase64Binary(binary.getBody().bytesOrEmpty()));
          xmlStreamWriter.writeEndElement();
          xmlStreamWriter.writeEndElement();
        } else {
          throw new UaSerializationException(
              StatusCodes.Bad_EncodingError,
              "unsupported ExtensionObject body: " + value.getClass());
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeDataValue(String field, DataValue value) throws UaSerializationException {
    if (beginField(field, value == null, true)) {
      namespaceStack.push(Namespaces.OPC_UA_XSD);
      try {
        if (value != null) {
          if (!value.getValue().isNull()) {
            encodeVariant("Value", value.getValue());
          }

          if (!StatusCode.GOOD.equals(value.getStatusCode())) {
            encodeStatusCode("StatusCode", value.getStatusCode());
          }

          if (value.getSourceTime() != null) {
            encodeDateTime("SourceTimestamp", value.getSourceTime());
          }

          if (value.getSourcePicoseconds() != null) {
            encodeUInt16("SourcePicoseconds", value.getSourcePicoseconds());
          }

          if (value.getServerTime() != null) {
            encodeDateTime("ServerTimestamp", value.getServerTime());
          }

          if (value.getServerPicoseconds() != null) {
            encodeUInt16("ServerPicoseconds", value.getServerPicoseconds());
          }
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeVariant(String field, Variant value) throws UaSerializationException {
    if (beginField(field)) {
      namespaceStack.push(Namespaces.OPC_UA_XSD);

      try {
        int previous = NestingLevels.ENCODED_VALUES.enter(context);
        try {
          if (value.isNull()) {
            xmlStreamWriter.writeEmptyElement(Namespaces.OPC_UA_XSD, "Value");
            xmlStreamWriter.writeAttribute("xsi:nil", "true");
          } else {
            xmlStreamWriter.writeStartElement(Namespaces.OPC_UA_XSD, "Value");
            encodeVariantValue(value.value());
            xmlStreamWriter.writeEndElement();
          }
        } finally {
          NestingLevels.ENCODED_VALUES.exit(previous);
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        namespaceStack.pop();
        endField(field);
      }
    }
  }

  public void encodeVariantValue(@Nullable Object value) {
    if (value == null) {
      return;
    }

    Class<?> valueClass;
    if (value instanceof Matrix m) {
      if (m.getElements() == null) return;
      valueClass = ArrayUtil.getType(m.getElements());
    } else {
      valueClass = ArrayUtil.getType(value);
    }

    TypeHint typeHint = TypeHint.BUILTIN;
    if (UaEnumeratedType.class.isAssignableFrom(valueClass)) {
      typeHint = TypeHint.ENUM;
    } else if (UaStructuredType.class.isAssignableFrom(valueClass)) {
      typeHint = TypeHint.STRUCT;
    } else if (OptionSetUInteger.class.isAssignableFrom(valueClass)) {
      typeHint = TypeHint.OPTION_SET;
    }

    int typeId =
        switch (typeHint) {
          case ENUM -> OpcUaDataType.Int32.getTypeId();
          case STRUCT -> OpcUaDataType.ExtensionObject.getTypeId();
          case OPTION_SET -> {
            if (OptionSetUI8.class.isAssignableFrom(valueClass)) {
              yield OpcUaDataType.Byte.getTypeId();
            } else if (OptionSetUI16.class.isAssignableFrom(valueClass)) {
              yield OpcUaDataType.UInt16.getTypeId();
            } else if (OptionSetUI32.class.isAssignableFrom(valueClass)) {
              yield OpcUaDataType.UInt32.getTypeId();
            } else if (OptionSetUI64.class.isAssignableFrom(valueClass)) {
              yield OpcUaDataType.UInt64.getTypeId();
            } else {
              throw new UaSerializationException(
                  StatusCodes.Bad_EncodingError, "unknown OptionSet type: " + valueClass);
            }
          }
          default -> OpcUaDataType.getBuiltinTypeId(valueClass);
        };

    OpcUaDataType dataType = OpcUaDataType.fromTypeId(typeId);
    if (dataType == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError, "unknown typeId: " + typeId);
    }

    namespaceStack.push(Namespaces.OPC_UA_XSD);
    try {
      if (value.getClass().isArray()) {
        switch (typeHint) {
          case BUILTIN -> encodeBuiltinTypeArrayValue(value, dataType);
          case ENUM -> {
            if (value instanceof UaEnumeratedType[] array) {
              Integer[] values = new Integer[array.length];
              for (int i = 0; i < array.length; i++) {
                values[i] = array[i].getValue();
              }
              encodeBuiltinTypeArrayValue(values, OpcUaDataType.Int32);
            }
          }
          case STRUCT -> {
            if (value instanceof UaStructuredType[] array) {
              ExtensionObject[] xos = new ExtensionObject[array.length];
              for (int i = 0; i < array.length; i++) {
                UaStructuredType structValue = array[i];
                xos[i] =
                    structValue != null
                        ? ExtensionObject.encode(
                            context, structValue, OpcUaDefaultXmlEncoding.getInstance())
                        : null;
              }
              encodeBuiltinTypeArrayValue(xos, OpcUaDataType.ExtensionObject);
            }
          }
          case OPTION_SET -> {
            if (value instanceof OptionSetUI8<?>[] array) {
              UByte[] values = new UByte[array.length];
              for (int i = 0; i < array.length; i++) {
                values[i] = array[i].getValue();
              }
              encodeBuiltinTypeArrayValue(values, OpcUaDataType.Byte);
            } else if (value instanceof OptionSetUI16<?>[] array) {
              UShort[] values = new UShort[array.length];
              for (int i = 0; i < array.length; i++) {
                values[i] = array[i].getValue();
              }
              encodeBuiltinTypeArrayValue(values, OpcUaDataType.UInt16);
            } else if (value instanceof OptionSetUI32<?>[] array) {
              UInteger[] values = new UInteger[array.length];
              for (int i = 0; i < array.length; i++) {
                values[i] = array[i].getValue();
              }
              encodeBuiltinTypeArrayValue(values, OpcUaDataType.UInt32);
            } else if (value instanceof OptionSetUI64<?>[] array) {
              ULong[] values = new ULong[array.length];
              for (int i = 0; i < array.length; i++) {
                values[i] = array[i].getValue();
              }
              encodeBuiltinTypeArrayValue(values, OpcUaDataType.UInt64);
            } else {
              throw new UaSerializationException(
                  StatusCodes.Bad_EncodingError, "unknown OptionSet type: " + valueClass.getName());
            }
          }
        }
      } else if (value instanceof Matrix matrix && isEmptyMatrix(matrix)) {
        // An empty Matrix has no XML Matrix form, so write an empty one-dimensional array of the
        // element type instead, as the binary encoding does.
        encodeBuiltinTypeArrayValue(Array.newInstance(dataType.getBackingClass(), 0), dataType);
      } else if (value instanceof Matrix matrix) {
        switch (typeHint) {
          case BUILTIN -> encodeMatrix("Matrix", matrix);
          case ENUM -> {
            Matrix transformed =
                matrix.transform(
                    e -> ((UaEnumeratedType) e).getValue(), Integer.class, OpcUaDataType.Int32);
            encodeMatrix("Matrix", transformed);
          }
          case STRUCT -> encodeStructMatrix("Matrix", matrix, matrix.getDataTypeId().orElseThrow());
          case OPTION_SET -> {
            OpcUaDataType optionSetDataType = matrix.getDataType().orElseThrow();
            Matrix transformed =
                matrix.transform(
                    os -> ((OptionSetUInteger<?>) os).getValue(),
                    optionSetDataType.getBackingClass(),
                    optionSetDataType);
            encodeMatrix("Matrix", transformed);
          }
        }
      } else {
        switch (typeHint) {
          case BUILTIN -> encodeBuiltinTypeValue(value, dataType);
          case ENUM -> {
            UaEnumeratedType enumValue = (UaEnumeratedType) value;
            encodeBuiltinTypeValue(enumValue.getValue(), OpcUaDataType.Int32);
          }
          case STRUCT -> {
            UaStructuredType structValue = (UaStructuredType) value;
            var xo =
                ExtensionObject.encode(context, structValue, OpcUaDefaultXmlEncoding.getInstance());
            encodeBuiltinTypeValue(xo, OpcUaDataType.ExtensionObject);
          }
          case OPTION_SET -> {
            OptionSetUInteger<?> optionSet = (OptionSetUInteger<?>) value;
            encodeBuiltinTypeValue(optionSet.getValue(), dataType);
          }
        }
      }
    } finally {
      namespaceStack.pop();
    }
  }

  /**
   * OPC 10000-6, 5.3.1.17: all Matrix dimensions shall be greater than 0, so a Matrix with a zero
   * or negative dimension has no XML Matrix form.
   *
   * @return {@code true} if {@code matrix} has a zero or negative dimension and no elements.
   * @throws UaSerializationException if {@code matrix} has such a dimension and also has elements.
   */
  private static boolean isEmptyMatrix(Matrix matrix) {
    Object elements = matrix.getElements();
    if (elements == null || allDimensionsPositive(matrix.getDimensions())) {
      return false;
    }

    int length = Array.getLength(elements);
    if (length != 0) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          String.format(
              "matrix has %s elements but invalid dimensions %s",
              length, Arrays.toString(matrix.getDimensions())));
    }
    return true;
  }

  private static boolean allDimensionsPositive(int[] dimensions) {
    for (int dimension : dimensions) {
      if (dimension <= 0) return false;
    }
    return true;
  }

  private void encodeBuiltinTypeValue(Object value, OpcUaDataType dataType) {
    switch (dataType) {
      case Boolean -> encodeBoolean("Boolean", (Boolean) value);
      case Byte -> encodeByte("Byte", (UByte) value);
      case SByte -> encodeSByte("SByte", (Byte) value);
      case Int16 -> encodeInt16("Int16", (Short) value);
      case UInt16 -> encodeUInt16("UInt16", (UShort) value);
      case Int32 -> encodeInt32("Int32", (Integer) value);
      case UInt32 -> encodeUInt32("UInt32", (UInteger) value);
      case Int64 -> encodeInt64("Int64", (Long) value);
      case UInt64 -> encodeUInt64("UInt64", (ULong) value);
      case Float -> encodeFloat("Float", (Float) value);
      case Double -> encodeDouble("Double", (Double) value);
      case String -> encodeString("String", (String) value);
      case DateTime -> encodeDateTime("DateTime", (DateTime) value);
      case Guid -> encodeGuid("Guid", (UUID) value);
      case ByteString -> encodeByteString("ByteString", (ByteString) value);
      case XmlElement -> encodeXmlElement("XmlElement", (XmlElement) value);
      case NodeId -> encodeNodeId("NodeId", (NodeId) value);
      case ExpandedNodeId -> encodeExpandedNodeId("ExpandedNodeId", (ExpandedNodeId) value);
      case StatusCode -> encodeStatusCode("StatusCode", (StatusCode) value);
      case QualifiedName -> encodeQualifiedName("QualifiedName", (QualifiedName) value);
      case LocalizedText -> encodeLocalizedText("LocalizedText", (LocalizedText) value);
      case ExtensionObject -> encodeExtensionObject("ExtensionObject", (ExtensionObject) value);
      case DataValue -> encodeDataValue("DataValue", (DataValue) value);
      case Variant -> encodeVariant("Variant", (Variant) value);
      case DiagnosticInfo -> encodeDiagnosticInfo("DiagnosticInfo", (DiagnosticInfo) value);
    }
  }

  private void encodeBuiltinTypeArrayValue(Object value, OpcUaDataType dataType) {
    switch (dataType) {
      case Boolean -> {
        if (value instanceof boolean[] primitiveArray) {
          Boolean[] boxedArray = new Boolean[primitiveArray.length];
          for (int i = 0; i < primitiveArray.length; i++) {
            boxedArray[i] = primitiveArray[i];
          }
          encodeBooleanArray("ListOfBoolean", boxedArray);
        } else {
          encodeBooleanArray("ListOfBoolean", (Boolean[]) value);
        }
      }
      case Byte -> encodeByteArray("ListOfByte", (UByte[]) value);
      case SByte -> {
        if (value instanceof byte[] primitiveArray) {
          Byte[] boxedArray = new Byte[primitiveArray.length];
          for (int i = 0; i < primitiveArray.length; i++) {
            boxedArray[i] = primitiveArray[i];
          }
          encodeSByteArray("ListOfSByte", boxedArray);
        } else {
          encodeSByteArray("ListOfSByte", (Byte[]) value);
        }
      }
      case Int16 -> {
        if (value instanceof short[] primitiveArray) {
          Short[] boxedArray = new Short[primitiveArray.length];
          for (int i = 0; i < primitiveArray.length; i++) {
            boxedArray[i] = primitiveArray[i];
          }
          encodeInt16Array("ListOfInt16", boxedArray);
        } else {
          encodeInt16Array("ListOfInt16", (Short[]) value);
        }
      }
      case UInt16 -> encodeUInt16Array("ListOfUInt16", (UShort[]) value);
      case Int32 -> {
        if (value instanceof int[] primitiveArray) {
          Integer[] boxedArray = new Integer[primitiveArray.length];
          for (int i = 0; i < primitiveArray.length; i++) {
            boxedArray[i] = primitiveArray[i];
          }
          encodeInt32Array("ListOfInt32", boxedArray);
        } else {
          encodeInt32Array("ListOfInt32", (Integer[]) value);
        }
      }
      case UInt32 -> encodeUInt32Array("ListOfUInt32", (UInteger[]) value);
      case Int64 -> {
        if (value instanceof long[] primitiveArray) {
          Long[] boxedArray = new Long[primitiveArray.length];
          for (int i = 0; i < primitiveArray.length; i++) {
            boxedArray[i] = primitiveArray[i];
          }
          encodeInt64Array("ListOfInt64", boxedArray);
        } else {
          encodeInt64Array("ListOfInt64", (Long[]) value);
        }
      }
      case UInt64 -> encodeUInt64Array("ListOfUInt64", (ULong[]) value);
      case Float -> {
        if (value instanceof float[] primitiveArray) {
          Float[] boxedArray = new Float[primitiveArray.length];
          for (int i = 0; i < primitiveArray.length; i++) {
            boxedArray[i] = primitiveArray[i];
          }
          encodeFloatArray("ListOfFloat", boxedArray);
        } else {
          encodeFloatArray("ListOfFloat", (Float[]) value);
        }
      }
      case Double -> {
        if (value instanceof double[] primitiveArray) {
          Double[] boxedArray = new Double[primitiveArray.length];
          for (int i = 0; i < primitiveArray.length; i++) {
            boxedArray[i] = primitiveArray[i];
          }
          encodeDoubleArray("ListOfDouble", boxedArray);
        } else {
          encodeDoubleArray("ListOfDouble", (Double[]) value);
        }
      }
      case String -> encodeStringArray("ListOfString", (String[]) value);
      case DateTime -> encodeDateTimeArray("ListOfDateTime", (DateTime[]) value);
      case Guid -> encodeGuidArray("ListOfGuid", (UUID[]) value);
      case ByteString -> encodeByteStringArray("ListOfByteString", (ByteString[]) value);
      case XmlElement -> encodeXmlElementArray("ListOfXmlElement", (XmlElement[]) value);
      case NodeId -> encodeNodeIdArray("ListOfNodeId", (NodeId[]) value);
      case ExpandedNodeId ->
          encodeExpandedNodeIdArray("ListOfExpandedNodeId", (ExpandedNodeId[]) value);
      case StatusCode -> encodeStatusCodeArray("ListOfStatusCode", (StatusCode[]) value);
      case QualifiedName ->
          encodeQualifiedNameArray("ListOfQualifiedName", (QualifiedName[]) value);
      case LocalizedText ->
          encodeLocalizedTextArray("ListOfLocalizedText", (LocalizedText[]) value);
      case ExtensionObject ->
          encodeExtensionObjectArray("ListOfExtensionObject", (ExtensionObject[]) value);
      case DataValue -> encodeDataValueArray("ListOfDataValue", (DataValue[]) value);
      case Variant -> encodeVariantArray("ListOfVariant", (Variant[]) value);
      case DiagnosticInfo ->
          encodeDiagnosticInfoArray("ListOfDiagnosticInfo", (DiagnosticInfo[]) value);
    }
  }

  @Override
  public void encodeDiagnosticInfo(String field, DiagnosticInfo value)
      throws UaSerializationException {

    if (beginField(field, value == null, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        int previous = NestingLevels.ENCODED_VALUES.enter(context);
        try {
          if (value != null) {
            encodeInt32("SymbolicId", value.symbolicId());
            encodeInt32("NamespaceUri", value.namespaceUri());
            encodeInt32("Locale", value.locale());
            encodeInt32("LocalizedText", value.localizedText());
            if (value.additionalInfo() != null && !value.additionalInfo().isEmpty()) {
              encodeString("AdditionalInfo", value.additionalInfo());
            }
            if (value.innerStatusCode() != null) {
              encodeStatusCode("InnerStatusCode", value.innerStatusCode());
            }
            if (value.innerDiagnosticInfo() != null) {
              encodeDiagnosticInfo("InnerDiagnosticInfo", value.innerDiagnosticInfo());
            }
          }
        } finally {
          NestingLevels.ENCODED_VALUES.exit(previous);
        }
      } finally {
        namespaceStack.pop();
        endField(field);
      }
    }
  }

  @Override
  public void encodeMessage(String field, UaMessageType message) throws UaSerializationException {
    if (beginField(field)) {
      try {
        if (message != null) {
          NodeId encodingId =
              message
                  .getXmlEncodingId()
                  .toNodeId(context.getNamespaceTable())
                  .orElseThrow(
                      () ->
                          new UaSerializationException(
                              StatusCodes.Bad_EncodingError,
                              "namespace not registered: "
                                  + message.getXmlEncodingId().toParseableString()));

          DataTypeCodec codec = context.getDataTypeManager().getCodec(encodingId);

          if (codec != null) {
            encodeNested(codec, message);
          } else {
            throw new UaSerializationException(
                StatusCodes.Bad_EncodingError, "no codec registered: " + encodingId);
          }
        }
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeEnum(String field, UaEnumeratedType value) {
    if (beginField(field, value == null, true)) {
      if (value != null) {
        try {
          xmlStreamWriter.writeCharacters(
              String.format("%s_%s", value.getName(), value.getValue()));
        } catch (XMLStreamException e) {
          throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
        } finally {
          endField(field);
        }
      }
    }
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {

    NodeId localDateTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_EncodingError,
                        "namespace not registered: " + dataTypeId.toParseableString()));

    encodeStruct(field, value, localDateTypeId);
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, NodeId dataTypeId)
      throws UaSerializationException {

    if (beginField(field)) {
      try {
        String namespaceUri = getNamespaceUri(context, dataTypeId.expanded());

        DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

        if (codec == null) {
          throw new UaSerializationException(
              StatusCodes.Bad_EncodingError, "no codec registered: " + dataTypeId);
        }

        namespaceStack.push(namespaceUri);
        try {
          encodeNested(codec, value);
        } finally {
          namespaceStack.pop();
        }
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeStruct(String field, UaStructuredType value, DataTypeCodec codec)
      throws UaSerializationException {

    String namespaceUri = getNamespaceUri(context, value.getTypeId());

    String declaredNamespaceUri = getDeclaredFieldNamespace(field);
    namespaceStack.push(namespaceUri);
    try {
      if (beginField(
          field,
          false,
          false,
          false,
          declaredNamespaceUri != null ? declaredNamespaceUri : namespaceUri)) {
        try {
          encodeNested(codec, value);
        } finally {
          endField(field);
        }
      }
    } finally {
      namespaceStack.pop();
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

    int previous = NestingLevels.ENCODED_STRUCTURES.enter(context);
    try {
      codec.encode(context, this, value);
    } finally {
      NestingLevels.ENCODED_STRUCTURES.exit(previous);
    }
  }

  @Override
  public void encodeBooleanArray(String field, Boolean[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (Boolean v : value) {
          encodeBoolean("Boolean", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeSByteArray(String field, Byte[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (Byte v : value) {
          encodeSByte("SByte", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeInt16Array(String field, Short[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (Short v : value) {
          encodeInt16("Int16", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeInt32Array(String field, Integer[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (Integer v : value) {
          encodeInt32("Int32", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeInt64Array(String field, Long[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (Long v : value) {
          encodeInt64("Int64", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeByteArray(String field, UByte[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (UByte v : value) {
          encodeByte("Byte", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeUInt16Array(String field, UShort[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (UShort v : value) {
          encodeUInt16("UInt16", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeUInt32Array(String field, UInteger[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (UInteger v : value) {
          encodeUInt32("UInt32", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeUInt64Array(String field, ULong[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (ULong v : value) {
          encodeUInt64("UInt64", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeFloatArray(String field, Float[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (Float v : value) {
          encodeFloat("Float", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeDoubleArray(String field, Double[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (Double v : value) {
          encodeDouble("Double", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeStringArray(String field, String[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (String v : value) {
          encodeStringValue("String", v, true);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeDateTimeArray(String field, DateTime[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (DateTime v : value) {
          encodeDateTime("DateTime", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeGuidArray(String field, UUID[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (UUID v : value) {
          encodeGuid("Guid", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeByteStringArray(String field, ByteString[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (ByteString v : value) {
          encodeByteString("ByteString", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeXmlElementArray(String field, XmlElement[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (XmlElement v : value) {
          encodeXmlElement("XmlElement", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeNodeIdArray(String field, NodeId[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (NodeId v : value) {
          encodeNodeId("NodeId", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeExpandedNodeIdArray(String field, ExpandedNodeId[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (ExpandedNodeId v : value) {
          encodeExpandedNodeId("ExpandedNodeId", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeStatusCodeArray(String field, StatusCode[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (StatusCode v : value) {
          encodeStatusCode("StatusCode", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeQualifiedNameArray(String field, QualifiedName[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (QualifiedName v : value) {
          encodeQualifiedName("QualifiedName", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeLocalizedTextArray(String field, LocalizedText[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (LocalizedText v : value) {
          encodeLocalizedText("LocalizedText", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeExtensionObjectArray(String field, ExtensionObject[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (ExtensionObject v : value) {
          encodeExtensionObjectValue("ExtensionObject", v, true);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeDataValueArray(String field, DataValue[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (DataValue v : value) {
          encodeDataValue("DataValue", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeVariantArray(String field, Variant[] value) throws UaSerializationException {
    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (Variant v : value) {
          encodeVariant("Variant", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeDiagnosticInfoArray(String field, DiagnosticInfo[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        assert value != null;
        for (DiagnosticInfo v : value) {
          encodeDiagnosticInfo("DiagnosticInfo", v);
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeEnumArray(String field, UaEnumeratedType[] value)
      throws UaSerializationException {

    if (beginField(field, value == null, true, true)) {
      try {
        assert value != null;

        if (value.length > 0) {
          String namespaceUri = getNamespaceUri(context, value[0].getTypeId());

          namespaceStack.push(namespaceUri);

          try {
            for (UaEnumeratedType element : value) {
              encodeEnum(getXmlName(context, element), element);
            }
          } finally {
            namespaceStack.pop();
          }
        }
      } finally {
        endField(field);
      }
    }
  }

  @Override
  public void encodeStructArray(String field, UaStructuredType[] values, NodeId dataTypeId)
      throws UaSerializationException {

    if (beginField(field, values == null, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        String namespaceUri = getNamespaceUri(context, dataTypeId.expanded());

        namespaceStack.push(namespaceUri);

        try {
          assert values != null;
          for (UaStructuredType v : values) {
            encodeStruct(getXmlName(context, v), v, dataTypeId);
          }
        } finally {
          namespaceStack.pop();
        }
      } finally {
        namespaceStack.pop();

        endField(field);
      }
    }
  }

  @Override
  public void encodeStructArray(String field, UaStructuredType[] value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {

    NodeId localDateTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_EncodingError,
                        "namespace not registered: " + dataTypeId.toParseableString()));

    encodeStructArray(field, value, localDateTypeId);
  }

  @Override
  public void encodeMatrix(String field, Matrix value) throws UaSerializationException {
    // An empty Matrix is written as null, which OPC 10000-6, 5.1.11 treats as equivalent.
    boolean isNull = value == null || value.isNull() || isEmptyMatrix(value);
    if (beginField(field, isNull, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        int previous = NestingLevels.ENCODED_VALUES.enter(context);
        try {
          if (!isNull) {
            Integer[] dimensions = new Integer[value.getDimensions().length];
            for (int i = 0; i < dimensions.length; i++) {
              dimensions[i] = value.getDimensions()[i];
            }
            encodeInt32Array("Dimensions", dimensions);

            xmlStreamWriter.writeStartElement(Namespaces.OPC_UA_XSD, "Elements");

            OpcUaDataType dataType = value.getDataType().orElseThrow();
            Object elements = value.getElements();

            // The flat array may be primitive, typed, or Object[]; write each element by the
            // Matrix's built-in type either way.
            int length = Array.getLength(elements);
            for (int i = 0; i < length; i++) {
              encodeMatrixElement(dataType, Array.get(elements, i));
            }

            xmlStreamWriter.writeEndElement();
          }
        } finally {
          NestingLevels.ENCODED_VALUES.exit(previous);
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        namespaceStack.pop();
        endField(field);
      }
    }
  }

  /**
   * Write one Matrix element as {@code dataType}.
   *
   * <p>A null element keeps its position, so the element count still matches the dimensions.
   *
   * @throws UaSerializationException if {@code element} is null and {@code dataType} has no null
   *     value, or {@code element} is not an instance of the class that backs {@code dataType}.
   */
  private void encodeMatrixElement(OpcUaDataType dataType, @Nullable Object element) {
    if (element == null) {
      encodeNullMatrixElement(dataType);
    } else if (dataType.getBackingClass().isInstance(element)) {
      encodeBuiltinTypeValue(element, dataType);
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          "%s Matrix element is a %s, not a %s"
              .formatted(
                  dataType.name(),
                  element.getClass().getName(),
                  dataType.getBackingClass().getName()));
    }
  }

  private void encodeNullMatrixElement(OpcUaDataType dataType) {
    switch (dataType) {
      // Part 6 Table 1: these types have no null value.
      case Boolean, SByte, Byte, Int16, UInt16, Int32, UInt32, Int64, UInt64, Float, Double ->
          throw new UaSerializationException(
              StatusCodes.Bad_EncodingError,
              "%s Matrix element is null, but %s has no null value"
                  .formatted(dataType.name(), dataType.name()));
      // Opc.Ua.Types.xsd doesn't make these list elements nillable. Part 6 Table 1 defines a null
      // value for each.
      case DateTime -> encodeDateTime("DateTime", DateTime.NULL_VALUE);
      case Guid -> encodeGuid("Guid", new UUID(0L, 0L));
      case Variant -> encodeVariant("Variant", Variant.NULL_VALUE);
      // Not nillable and, per Part 6 Table 1, not nullable. OpcUaBinaryEncoder writes Good for a
      // null StatusCode, and OpcUaXmlDecoder reads an omitted one as Good.
      case StatusCode -> encodeStatusCode("StatusCode", StatusCode.GOOD);
      // <Type xsi:nil="true"/>, which OpcUaXmlDecoder reads back as the type's null value.
      default -> beginField(dataType.name(), true, true, true);
    }
  }

  @Override
  public void encodeEnumMatrix(String field, Matrix value) throws UaSerializationException {
    // An empty Matrix is written as null, which OPC 10000-6, 5.1.11 treats as equivalent.
    boolean isNull = value == null || value.isNull() || isEmptyMatrix(value);
    if (beginField(field, isNull, true, true)) {
      try {
        namespaceStack.push(Namespaces.OPC_UA_XSD);

        int previous = NestingLevels.ENCODED_VALUES.enter(context);
        try {
          Integer[] dimensions = new Integer[value.getDimensions().length];
          for (int i = 0; i < dimensions.length; i++) {
            dimensions[i] = value.getDimensions()[i];
          }
          encodeInt32Array("Dimensions", dimensions);

          xmlStreamWriter.writeStartElement(Namespaces.OPC_UA_XSD, "Elements");

          // Generic codecs build the flat array as Object[] rather than UaEnumeratedType[].
          Object elements = value.getElements();
          int length = Array.getLength(elements);
          for (int i = 0; i < length; i++) {
            Object element = Array.get(elements, i);
            if (!(element instanceof UaEnumeratedType enumValue)) {
              throw new UaSerializationException(
                  StatusCodes.Bad_EncodingError,
                  "enum Matrix element is not a UaEnumeratedType: "
                      + (element != null ? element.getClass().getName() : "null"));
            }

            String namespaceUri = getNamespaceUri(context, enumValue.getTypeId());

            namespaceStack.push(namespaceUri);

            encodeEnum(getXmlName(context, enumValue), enumValue);

            namespaceStack.pop();
          }

          xmlStreamWriter.writeEndElement();
        } finally {
          NestingLevels.ENCODED_VALUES.exit(previous);
        }
      } catch (XMLStreamException e) {
        throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
      } finally {
        namespaceStack.pop();
        endField(field);
      }
    }
  }

  @Override
  public void encodeStructMatrix(String field, Matrix value, ExpandedNodeId dataTypeId)
      throws UaSerializationException {

    NodeId localDateTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_EncodingError,
                        "namespace not registered: " + dataTypeId.toParseableString()));

    encodeStructMatrix(field, value, localDateTypeId);
  }

  @Override
  public void encodeStructMatrix(String field, Matrix value, NodeId dataTypeId)
      throws UaSerializationException {

    if (value == null || value.isNull()) {
      encodeMatrix(field, null);
      return;
    }

    Matrix transformed =
        value.transform(
            e -> {
              UaStructuredType struct = (UaStructuredType) e;
              return struct != null
                  ? ExtensionObject.encode(context, struct, OpcUaDefaultXmlEncoding.getInstance())
                  : null;
            },
            ExtensionObject.class,
            OpcUaDataType.ExtensionObject);

    encodeMatrix(field, transformed);
  }

  enum TypeHint {
    BUILTIN,
    ENUM,
    STRUCT,
    OPTION_SET
  }
}
