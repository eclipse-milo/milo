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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.*;

import com.google.common.io.CharStreams;
import java.io.*;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaRuntimeException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.NestingLevels;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeDictionary;
import org.eclipse.milo.opcua.stack.core.types.UaMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.util.Namespaces;
import org.eclipse.milo.opcua.stack.core.util.SecureXmlUtil;
import org.jspecify.annotations.Nullable;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

public class OpcUaXmlDecoder implements UaDecoder, AutoCloseable {

  private final DocumentBuilder builder;

  private Document document;
  private Node currentNode;
  private int structureDepth;

  /**
   * The Variants and DiagnosticInfos being decoded, each nested in the one before it. Structures
   * are counted per thread by {@link NestingLevels#DECODED_STRUCTURES}, because each
   * ExtensionObject body is decoded by a new decoder.
   */
  private int depth = 0;

  private final EncodingContext context;

  public OpcUaXmlDecoder(EncodingContext context) {
    this.context = context;

    try {
      builder = SecureXmlUtil.SHARED_DOCUMENT_BUILDER_FACTORY.newDocumentBuilder();
    } catch (ParserConfigurationException e) {
      throw new UaRuntimeException(StatusCodes.Bad_InternalError, e);
    }
  }

  public OpcUaXmlDecoder(EncodingContext context, String xml) throws IOException, SAXException {
    this.context = context;

    try {
      builder = SecureXmlUtil.SHARED_DOCUMENT_BUILDER_FACTORY.newDocumentBuilder();
    } catch (ParserConfigurationException e) {
      throw new UaRuntimeException(StatusCodes.Bad_InternalError, e);
    }

    setInput(new StringReader(xml));
  }

  @Override
  public EncodingContext getEncodingContext() {
    return context;
  }

  @Override
  public void close() {
    // noop
  }

  public OpcUaXmlDecoder setInput(Document document) {
    this.document = document;
    this.currentNode = document.getDocumentElement();

    return this;
  }

  public OpcUaXmlDecoder setInput(Reader reader) throws IOException, SAXException {
    return setInput(
        new ByteArrayInputStream(CharStreams.toString(reader).getBytes(StandardCharsets.UTF_8)));
  }

  public OpcUaXmlDecoder setInput(InputStream inputStream) throws IOException, SAXException {
    return setInput(builder.parse(inputStream));
  }

  private boolean currentNode(String field) throws UaSerializationException {
    if (currentNode == null) {
      // Named fields omitted from an active structure use their decoder defaults.
      if (field != null && structureDepth > 0) {
        return false;
      }
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "no XML element available for field: " + field);
    }

    return field == null || field.equals(currentNode.getLocalName());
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

  private static boolean isNil(Node node) {
    Node attribute = node.getAttributes().getNamedItemNS(Namespaces.XML_SCHEMA_INSTANCE, "nil");
    if (attribute == null) {
      return false;
    }

    return switch (attribute.getNodeValue().trim()) {
      case "true", "1" -> true;
      case "false", "0" -> false;
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "invalid xsi:nil value: " + attribute.getNodeValue());
    };
  }

  @Override
  public Boolean decodeBoolean(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return XmlSchemaValues.parseBoolean(currentNode.getTextContent());
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return false;
    }
  }

  @Override
  public Byte decodeSByte(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return (byte)
            XmlSchemaValues.parseLong(currentNode.getTextContent(), Byte.MIN_VALUE, Byte.MAX_VALUE);
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return (byte) 0;
    }
  }

  @Override
  public Short decodeInt16(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return (short)
            XmlSchemaValues.parseLong(
                currentNode.getTextContent(), Short.MIN_VALUE, Short.MAX_VALUE);
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return 0;
    }
  }

  @Override
  public Integer decodeInt32(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return (int)
            XmlSchemaValues.parseLong(
                currentNode.getTextContent(), Integer.MIN_VALUE, Integer.MAX_VALUE);
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return 0;
    }
  }

  @Override
  public Long decodeInt64(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return XmlSchemaValues.parseLong(
            currentNode.getTextContent(), Long.MIN_VALUE, Long.MAX_VALUE);
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return 0L;
    }
  }

  @Override
  public UByte decodeByte(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return ubyte(XmlSchemaValues.parseLong(currentNode.getTextContent(), 0, UByte.MAX_VALUE));
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return UByte.MIN;
    }
  }

  @Override
  public UShort decodeUInt16(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return ushort(
            (int) XmlSchemaValues.parseLong(currentNode.getTextContent(), 0, UShort.MAX_VALUE));
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return UShort.MIN;
    }
  }

  @Override
  public UInteger decodeUInt32(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return uint(XmlSchemaValues.parseLong(currentNode.getTextContent(), 0, UInteger.MAX_VALUE));
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return UInteger.MIN;
    }
  }

  /**
   * Decodes {@code EncodingMask} as written, including bits past the last optional field.
   *
   * <p>OPC 10000-6 §5.3.6 says XML "decoders shall ignore unused bits", so a mask that sets them
   * decodes; Binary refuses such a mask.
   */
  @Override
  public UInteger decodeEncodingMask(String... optionalFieldNames) throws UaSerializationException {
    return decodeUInt32("EncodingMask");
  }

  @Override
  public ULong decodeUInt64(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return ulong(XmlSchemaValues.parseUnsignedLong(currentNode.getTextContent()));
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return ULong.MIN;
    }
  }

  @Override
  public Float decodeFloat(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return XmlSchemaValues.parseFloat(currentNode.getTextContent());
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return 0f;
    }
  }

  @Override
  public Double decodeDouble(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return XmlSchemaValues.parseDouble(currentNode.getTextContent());
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return 0.0;
    }
  }

  @Override
  public String decodeString(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return isNil(currentNode) ? null : currentNode.getTextContent();
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return null;
    }
  }

  @Override
  public DateTime decodeDateTime(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return new DateTime(XmlSchemaValues.parseDateTime(currentNode.getTextContent()));
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return DateTime.NULL_VALUE;
    }
  }

  @Override
  public UUID decodeGuid(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return UUID.fromString(currentNode.getTextContent().trim());
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return new UUID(0L, 0L);
    }
  }

  @Override
  public ByteString decodeByteString(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        if (isNil(currentNode)) {
          return ByteString.NULL_VALUE;
        }
        return ByteString.of(XmlSchemaValues.parseBase64Binary(currentNode.getTextContent()));
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return ByteString.NULL_VALUE;
    }
  }

  @Override
  public XmlElement decodeXmlElement(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        return isNil(currentNode)
            ? XmlElement.of(null)
            : nodeToXmlElement(firstElementChild(currentNode));
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return XmlElement.of(null);
    }
  }

  @Override
  public NodeId decodeNodeId(String field) throws UaSerializationException {
    if (currentNode(field)) {
      Node idNode = firstElementChild(currentNode);

      try {
        if (idNode != null) {
          String textContent = idNode.getTextContent();

          NodeId nodeId =
              NodeId.parseSafe(textContent)
                  .orElseThrow(
                      () ->
                          new UaSerializationException(
                              StatusCodes.Bad_DecodingError, "invalid NodeId: " + textContent));

          return reindexNodeId(nodeId);
        } else {
          return NodeId.NULL_VALUE;
        }
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return NodeId.NULL_VALUE;
    }
  }

  @Override
  public ExpandedNodeId decodeExpandedNodeId(String field) throws UaSerializationException {
    if (currentNode(field)) {
      Node expandedIdNode = firstElementChild(currentNode);

      try {
        if (expandedIdNode != null) {
          ExpandedNodeId xni = ExpandedNodeId.parse(expandedIdNode.getTextContent());

          return reindexExpandedNodeId(xni);
        } else {
          return ExpandedNodeId.NULL_VALUE;
        }
      } catch (UaRuntimeException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return ExpandedNodeId.NULL_VALUE;
    }
  }

  @Override
  public StatusCode decodeStatusCode(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        long code = 0L;

        Node codeNode = firstElementChild(currentNode);

        if (codeNode != null) {
          code = XmlSchemaValues.parseLong(codeNode.getTextContent(), 0, UInteger.MAX_VALUE);
        }

        return new StatusCode(code);
      } catch (IllegalArgumentException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return new StatusCode(0L);
    }
  }

  @Override
  public QualifiedName decodeQualifiedName(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        Map<String, Node> children = nodeMap(currentNode.getChildNodes());

        int namespaceIndex = 0;
        String name = null;

        Node namespaceIndexNode = children.get("NamespaceIndex");
        if (namespaceIndexNode != null) {
          namespaceIndex =
              (int)
                  XmlSchemaValues.parseLong(
                      namespaceIndexNode.getTextContent(), 0, UShort.MAX_VALUE);
        }

        Node nameNode = children.get("Name");
        if (nameNode != null) {
          name = nameNode.getTextContent();
        }

        return reindexQualifiedName(new QualifiedName(namespaceIndex, name));
      } catch (Throwable t) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, t);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return QualifiedName.NULL_VALUE;
    }
  }

  @Override
  public LocalizedText decodeLocalizedText(String field) throws UaSerializationException {
    if (currentNode(field)) {
      try {
        Map<String, Node> children = nodeMap(currentNode.getChildNodes());

        String locale = null;
        String text = null;

        Node localeNode = children.get("Locale");
        if (localeNode != null) {
          locale = localeNode.getTextContent();
        }

        Node textNode = children.get("Text");
        if (textNode != null) {
          text = textNode.getTextContent();
        }

        return new LocalizedText(locale, text);
      } catch (Throwable t) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, t);
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return LocalizedText.NULL_VALUE;
    }
  }

  @Override
  public ExtensionObject decodeExtensionObject(String field) throws UaSerializationException {
    NodeId typeId = NodeId.NULL_VALUE;

    ExtensionObject extensionObject = ExtensionObject.of(XmlElement.NULL_VALUE, NodeId.NULL_VALUE);

    if (currentNode(field)) {
      Node node = currentNode;

      try {
        Map<String, Node> children = nodeMap(currentNode.getChildNodes());

        Node typeIdNode = children.get("TypeId");
        if (typeIdNode != null) {
          currentNode = typeIdNode;
          typeId = decodeNodeId("TypeId");
        }

        Node bodyNode = children.get("Body");
        if (bodyNode != null) {
          Node payloadNode = firstElementChild(bodyNode);
          if (payloadNode != null
              && "ByteString".equals(payloadNode.getLocalName())
              && Namespaces.OPC_UA_XSD.equals(payloadNode.getNamespaceURI())) {

            currentNode = payloadNode;

            extensionObject = ExtensionObject.of(decodeByteString("ByteString"), typeId);
          } else {
            extensionObject = ExtensionObject.of(nodeToXmlElement(payloadNode), typeId);
          }
        }

        return extensionObject;
      } catch (Throwable t) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, t);
      } finally {
        currentNode = nextElementSibling(node);
      }
    } else {
      return extensionObject;
    }
  }

  @Override
  public DataValue decodeDataValue(String field) throws UaSerializationException {
    if (currentNode(field)) {
      Node node = currentNode;

      Map<String, Node> children = nodeMap(currentNode.getChildNodes());

      Variant value = Variant.NULL_VALUE;
      StatusCode statusCode = StatusCode.GOOD;
      DateTime sourceTimestamp = null;
      UShort sourcePicoseconds = null;
      DateTime serverTimestamp = null;
      UShort serverPicoseconds = null;

      try {
        Node valueNode = children.get("Value");
        if (valueNode != null) {
          currentNode = valueNode;
          value = decodeVariant("Value");
        }

        Node statusCodeNode = children.get("StatusCode");
        if (statusCodeNode != null) {
          currentNode = statusCodeNode;
          statusCode = decodeStatusCode("StatusCode");
        }

        Node sourceTimestampNode = children.get("SourceTimestamp");
        if (sourceTimestampNode != null) {
          currentNode = sourceTimestampNode;
          sourceTimestamp = decodeDateTime("SourceTimestamp");
        }

        Node sourcePicosecondsNode = children.get("SourcePicoseconds");
        if (sourcePicosecondsNode != null) {
          currentNode = sourcePicosecondsNode;
          sourcePicoseconds = decodeUInt16("SourcePicoseconds");
        }

        Node serverTimestampNode = children.get("ServerTimestamp");
        if (serverTimestampNode != null) {
          currentNode = serverTimestampNode;
          serverTimestamp = decodeDateTime("ServerTimestamp");
        }

        Node serverPicosecondsNode = children.get("ServerPicoseconds");
        if (serverPicosecondsNode != null) {
          currentNode = serverPicosecondsNode;
          serverPicoseconds = decodeUInt16("ServerPicoseconds");
        }

        return new DataValue(
            value,
            statusCode,
            sourceTimestamp,
            sourcePicoseconds,
            serverTimestamp,
            serverPicoseconds);
      } finally {
        currentNode = nextElementSibling(node);
      }
    } else {
      return new DataValue(Variant.NULL_VALUE);
    }
  }

  @Override
  public Variant decodeVariant(String field) throws UaSerializationException {
    if (currentNode(field)) {
      Node node = currentNode;

      enterNestedValue();
      try {
        Node valueNode = firstElementChild(node);
        currentNode = valueNode != null ? firstElementChild(valueNode) : null;

        if (currentNode == null) {
          return Variant.NULL_VALUE;
        } else {
          Object value = decodeVariantValue();
          return new Variant(value);
        }
      } catch (UaSerializationException e) {
        // Already a decoding failure; wrapping it again at each enclosing Variant would bury the
        // status of the innermost one, such as Bad_EncodingLimitsExceeded, under Bad_DecodingError.
        throw e;
      } catch (Throwable t) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, t);
      } finally {
        depth--;
        currentNode = nextElementSibling(node);
      }
    } else {
      return Variant.NULL_VALUE;
    }
  }

  public Object decodeVariantValue() {
    if (currentNode(null)) {
      Node node = currentNode;

      String nodeName = node.getLocalName();

      if (nodeName.startsWith("ListOf")) {
        if (isNil(node)) {
          currentNode = nextElementSibling(node);
          return null;
        }
        String type = nodeName.substring(6);

        List<Object> values = new ArrayList<>();
        NodeList childNodes = node.getChildNodes();

        for (int i = 0; i < childNodes.getLength(); i++) {
          currentNode = childNodes.item(i);

          if (currentNode.getNodeType() == Node.ELEMENT_NODE) {
            values.add(readBuiltinType(type, type));
          }
        }

        Object array = Array.newInstance(builtinTypeClass(type), values.size());
        for (int i = 0; i < values.size(); i++) {
          Array.set(array, i, values.get(i));
        }

        return array;
      } else if (nodeName.equals("Matrix")) {
        Node dimensionsNode = firstElementChild(node);
        if (dimensionsNode == null) {
          return Matrix.ofNull();
        }

        Node elementsNode = nextElementSibling(dimensionsNode);
        Node element = elementsNode != null ? firstElementChild(elementsNode) : null;
        if (element == null) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "Matrix has dimensions but no elements");
        }

        OpcUaDataType dataType;
        try {
          dataType = OpcUaDataType.valueOf(element.getLocalName());
        } catch (IllegalArgumentException e) {
          throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
        }

        int[] dimensions = decodeMatrixDimensions(dimensionsNode);

        if (dimensions.length == 0) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "Matrix has no dimensions");
        }

        Object elements = decodeMatrixElements(elementsNode, dataType);

        checkMatrixElementCount(dimensions, Array.getLength(elements));

        currentNode = nextElementSibling(node);

        if (dimensions.length == 1) {
          // One dimension describes a one-dimensional array, as in OpcUaBinaryDecoder.
          return elements;
        } else {
          return new Matrix(elements, dimensions, dataType);
        }
      } else {
        return readBuiltinType(nodeName, nodeName);
      }
    } else {
      return null;
    }
  }

  private Object readBuiltinType(String field, String type) {
    return switch (type) {
      case "Boolean" -> decodeBoolean(field);
      case "SByte" -> decodeSByte(field);
      case "Int16" -> decodeInt16(field);
      case "Int32" -> decodeInt32(field);
      case "Int64" -> decodeInt64(field);
      case "Byte" -> decodeByte(field);
      case "UInt16" -> decodeUInt16(field);
      case "UInt32" -> decodeUInt32(field);
      case "UInt64" -> decodeUInt64(field);
      case "Float" -> decodeFloat(field);
      case "Double" -> decodeDouble(field);
      case "String" -> decodeString(field);
      case "DateTime" -> decodeDateTime(field);
      case "Guid" -> decodeGuid(field);
      case "ByteString" -> decodeByteString(field);
      case "XmlElement" -> decodeXmlElement(field);
      case "NodeId" -> decodeNodeId(field);
      case "ExpandedNodeId" -> decodeExpandedNodeId(field);
      case "StatusCode" -> decodeStatusCode(field);
      case "QualifiedName" -> decodeQualifiedName(field);
      case "LocalizedText" -> decodeLocalizedText(field);
      case "ExtensionObject" -> decodeExtensionObject(field);
      case "DataValue" -> decodeDataValue(field);
      case "Variant" -> decodeVariant(field);
      case "DiagnosticInfo" -> decodeDiagnosticInfo(field);
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "not builtin type: " + type);
    };
  }

  private static Class<?> builtinTypeClass(String type) {
    return switch (type) {
      case "Boolean" -> Boolean.class;
      case "SByte" -> Byte.class;
      case "Int16" -> Short.class;
      case "Int32" -> Integer.class;
      case "Int64" -> Long.class;
      case "Byte" -> UByte.class;
      case "UInt16" -> UShort.class;
      case "UInt32" -> UInteger.class;
      case "UInt64" -> ULong.class;
      case "Float" -> Float.class;
      case "Double" -> Double.class;
      case "String" -> String.class;
      case "DateTime" -> DateTime.class;
      case "Guid" -> UUID.class;
      case "ByteString" -> ByteString.class;
      case "XmlElement" -> XmlElement.class;
      case "NodeId" -> NodeId.class;
      case "ExpandedNodeId" -> ExpandedNodeId.class;
      case "StatusCode" -> StatusCode.class;
      case "QualifiedName" -> QualifiedName.class;
      case "LocalizedText" -> LocalizedText.class;
      case "ExtensionObject" -> ExtensionObject.class;
      case "DataValue" -> DataValue.class;
      case "Variant" -> Variant.class;
      case "DiagnosticInfo" -> DiagnosticInfo.class;
      default ->
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "not builtin type: " + type);
    };
  }

  @Override
  public DiagnosticInfo decodeDiagnosticInfo(String field) throws UaSerializationException {
    if (currentNode(field)) {
      Node node = currentNode;

      enterNestedValue();
      try {
        Map<String, Node> children = nodeMap(node.getChildNodes());

        int symbolicId = -1;
        int namespaceUri = -1;
        int locale = -1;
        int localizedText = -1;
        String additionalInfo = null;
        StatusCode innerStatusCode = null;
        DiagnosticInfo innerDiagnosticInfo = null;

        Node child = children.get("SymbolicId");
        if (child != null) {
          currentNode = child;
          symbolicId = decodeInt32("SymbolicId");
        }

        child = children.get("NamespaceUri");
        if (child != null) {
          currentNode = child;
          namespaceUri = decodeInt32("NamespaceUri");
        }

        child = children.get("Locale");
        if (child != null) {
          currentNode = child;
          locale = decodeInt32("Locale");
        }

        child = children.get("LocalizedText");
        if (child != null) {
          currentNode = child;
          localizedText = decodeInt32("LocalizedText");
        }

        child = children.get("AdditionalInfo");
        if (child != null) {
          currentNode = child;
          additionalInfo = decodeString("AdditionalInfo");
        }

        child = children.get("InnerStatusCode");
        if (child != null) {
          currentNode = child;
          innerStatusCode = decodeStatusCode("InnerStatusCode");
        }

        child = children.get("InnerDiagnosticInfo");
        if (child != null) {
          currentNode = child;
          innerDiagnosticInfo = decodeDiagnosticInfo("InnerDiagnosticInfo");
        }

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
        currentNode = nextElementSibling(node);
      }
    } else {
      return DiagnosticInfo.NULL_VALUE;
    }
  }

  @Override
  public UaMessageType decodeMessage(String field) throws UaSerializationException {
    if (currentNode(field)) {
      Node node = currentNode;

      String typeName = node.getLocalName();

      DataTypeCodec codec = null;

      DataTypeDictionary dictionary =
          context.getDataTypeManager().getTypeDictionary(Namespaces.OPC_UA_XSD);

      if (dictionary != null) {
        codec = dictionary.getCodec(String.format("//xs:element[@name='%s']", typeName));
      }

      if (codec != null) {
        return (UaMessageType) decodeStructure(node, codec);
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "no codec registered: " + typeName);
      }
    } else {
      // TODO could be better if we passed Class<?> into method
      return null;
    }
  }

  @Override
  public Integer decodeEnum(String field) {
    if (currentNode(field)) {
      try {
        String s = currentNode.getTextContent();
        int lastIndex = s.lastIndexOf("_");

        if (lastIndex != -1) {
          try {
            return Integer.parseInt(s.substring(lastIndex + 1));
          } catch (Exception e) {
            throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
          }
        } else {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "invalid enum value: " + s);
        }
      } finally {
        currentNode = nextElementSibling(currentNode);
      }
    } else {
      return 0;
    }
  }

  @Override
  public UaStructuredType decodeStruct(String field, NodeId dataTypeId)
      throws UaSerializationException {

    if (currentNode(field)) {
      Node node = currentNode;

      DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

      if (codec != null) {
        return decodeStructure(node, codec);
      } else {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError, "no codec registered: " + dataTypeId);
      }
    } else {
      // TODO could be better if we passed Class<?> into method
      return null;
    }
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
                        StatusCodes.Bad_DecodingError, "namespace not registered: " + dataTypeId));

    return decodeStruct(field, localDataTypeId);
  }

  @Override
  public UaStructuredType decodeStruct(String field, DataTypeCodec codec)
      throws UaSerializationException {

    if (currentNode(field)) {
      Node node = currentNode;

      return decodeStructure(node, codec);
    } else {
      // TODO could be better if we passed Class<?> into method
      return null;
    }
  }

  private UaStructuredType decodeStructure(Node node, DataTypeCodec codec) {
    int previous = NestingLevels.DECODED_STRUCTURES.enter(context);
    structureDepth++;
    try {
      currentNode = firstElementChild(node);
      return codec.decode(context, this);
    } finally {
      NestingLevels.DECODED_STRUCTURES.exit(previous);
      structureDepth--;
      currentNode = nextElementSibling(node);
    }
  }

  private <T> T[] decodeArray(String field, Function<String, T> decoder, Class<T> clazz)
      throws UaSerializationException {
    if (currentNode(field)) {
      Node node = currentNode;
      try {
        return isNil(node) ? null : decodeArrayElements(node, decoder, clazz);
      } finally {
        currentNode = nextElementSibling(node);
      }
    } else {
      return null;
    }
  }

  @SuppressWarnings("unchecked")
  private <T> T[] decodeArrayElements(Node node, Function<String, T> decoder, Class<?> clazz) {
    List<T> values = new ArrayList<>();

    // Part 6 §5.3.4: the field itself is the container; its direct elements are the members.
    for (Node member = firstElementChild(node);
        member != null;
        member = nextElementSibling(member)) {
      checkArrayLength(values.size() + 1);
      currentNode = member;
      values.add(decoder.apply(member.getLocalName()));
    }

    return values.toArray(size -> (T[]) Array.newInstance(clazz, size));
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
    if (currentNode(field)) {
      Node node = currentNode;
      try {
        if (isNil(node)) {
          return null;
        }

        DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);
        if (codec == null) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError, "no codec registered: " + dataTypeId);
        }

        return decodeArrayElements(node, member -> decodeStruct(member, codec), codec.getType());
      } finally {
        currentNode = nextElementSibling(node);
      }
    } else {
      return null;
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

  @Override
  public Matrix decodeMatrix(String field, OpcUaDataType dataType) throws UaSerializationException {
    if (currentNode(field)) {
      Node node = currentNode;

      try {
        Node dimensionsNode = firstElementChild(node);

        if (dimensionsNode == null) {
          // A null Matrix encodes as an empty/nil field with no Dimensions or Elements.
          return Matrix.ofNull();
        }

        int[] dimensions = decodeMatrixDimensions(dimensionsNode);
        checkMatrixDimensionCount(dimensions);

        Object array = decodeMatrixElements(nextElementSibling(dimensionsNode), dataType);

        checkMatrixElementCount(dimensions, Array.getLength(array));

        return new Matrix(array, dimensions, dataType);
      } finally {
        currentNode = nextElementSibling(node);
      }
    } else {
      return Matrix.ofNull();
    }
  }

  @Override
  public Matrix decodeEnumMatrix(String field) {
    if (currentNode(field)) {
      Node node = currentNode;

      try {
        Node dimensionsNode = firstElementChild(node);

        if (dimensionsNode == null) {
          return Matrix.ofNull();
        }

        int[] dimensions = decodeMatrixDimensions(dimensionsNode);
        checkMatrixDimensionCount(dimensions);

        List<Integer> elements = new ArrayList<>();
        Node elementsNode = nextElementSibling(dimensionsNode);

        if (elementsNode != null) {
          NodeList children = elementsNode.getChildNodes();

          for (int i = 0; i < children.getLength(); i++) {
            currentNode = children.item(i);

            if (currentNode.getNodeType() == Node.ELEMENT_NODE) {
              elements.add(decodeEnum(currentNode.getLocalName()));
            }
          }
        }

        checkMatrixElementCount(dimensions, elements.size());

        // Enumerations reduce to Int32, mirroring OpcUaBinaryDecoder.decodeEnumMatrix.
        return new Matrix(elements.toArray(Integer[]::new), dimensions, OpcUaDataType.Int32);
      } finally {
        currentNode = nextElementSibling(node);
      }
    } else {
      return Matrix.ofNull();
    }
  }

  /**
   * {@code OpcUaXmlEncoder.encodeStructMatrix} writes each structure as a self-describing {@link
   * ExtensionObject}, so the elements are read back as ExtensionObjects and then decoded into their
   * structures — the result is a Matrix of {@code UaStructuredType}, mirroring {@code
   * OpcUaBinaryDecoder.decodeStructMatrix} and {@link #decodeStructArray}. (Returning the raw
   * ExtensionObjects would break the decode-encode round-trip, since {@code encodeStructMatrix}
   * casts each element to {@code UaStructuredType}.)
   *
   * <p>{@code dataTypeId} is the expected structure type for this field; for a non-subtyped field
   * the decoded type must match it, so an ExtensionObject of any other type is rejected rather than
   * handing the caller a Matrix with unexpected element types.
   */
  @Override
  public Matrix decodeStructMatrix(String field, NodeId dataTypeId) {
    Matrix matrix = decodeMatrix(field, OpcUaDataType.ExtensionObject);

    if (matrix.isNull()) {
      return matrix;
    }

    DataTypeCodec codec = context.getDataTypeManager().getCodec(dataTypeId);

    if (codec == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "no codec registered: " + dataTypeId);
    }

    Class<?> expectedType = codec.getType();

    return matrix.transform(
        o -> {
          Object struct = ((ExtensionObject) o).decode(context);

          if (!expectedType.isInstance(struct)) {
            throw new UaSerializationException(
                StatusCodes.Bad_DecodingError,
                "expected struct type "
                    + dataTypeId
                    + " but decoded "
                    + (struct != null ? struct.getClass().getName() : "null"));
          }

          return struct;
        },
        expectedType,
        OpcUaDataType.ExtensionObject,
        dataTypeId.expanded());
  }

  @Override
  public Matrix decodeStructMatrix(String field, ExpandedNodeId dataTypeId) {
    NodeId localDataTypeId =
        dataTypeId
            .toNodeId(context.getNamespaceTable())
            .orElseThrow(
                () ->
                    new UaSerializationException(
                        StatusCodes.Bad_DecodingError, "namespace not registered: " + dataTypeId));

    return decodeStructMatrix(field, localDataTypeId);
  }

  private int[] decodeMatrixDimensions(Node dimensionsNode) {
    List<Integer> dimensions = new ArrayList<>();
    NodeList children = dimensionsNode.getChildNodes();

    for (int i = 0; i < children.getLength(); i++) {
      currentNode = children.item(i);

      if (currentNode.getNodeType() == Node.ELEMENT_NODE) {
        int dimension = decodeInt32("Int32");

        // OPC 10000-6 5.3.1.17: all Matrix dimensions shall be greater than zero.
        if (dimension <= 0) {
          throw new UaSerializationException(
              StatusCodes.Bad_DecodingError,
              "Matrix dimension must be greater than zero: " + dimension);
        }

        dimensions.add(dimension);
      }
    }

    int[] dims = new int[dimensions.size()];
    for (int i = 0; i < dims.length; i++) {
      dims[i] = dimensions.get(i);
    }
    return dims;
  }

  /**
   * Validate that {@code dimensions} can describe a {@link Matrix}, which requires at least two
   * dimensions. One dimension describes an array and zero dimensions describe nothing.
   *
   * @throws UaSerializationException if there are fewer than two dimensions.
   */
  private static void checkMatrixDimensionCount(int[] dimensions) {
    if (dimensions.length < 2) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError,
          "Matrix must have at least 2 dimensions but found " + Arrays.toString(dimensions));
    }
  }

  /**
   * Decode the children of a Matrix {@code <Elements>} node into a flat array of {@code dataType}.
   *
   * @param elementsNode the {@code <Elements>} node, or {@code null} if the Matrix has none.
   * @return a flat array whose component type is the backing class of {@code dataType}; empty if
   *     {@code elementsNode} is {@code null}.
   */
  private Object decodeMatrixElements(@Nullable Node elementsNode, OpcUaDataType dataType) {
    List<Object> elements = new ArrayList<>();

    if (elementsNode != null) {
      NodeList children = elementsNode.getChildNodes();

      for (int i = 0; i < children.getLength(); i++) {
        currentNode = children.item(i);

        if (currentNode.getNodeType() == Node.ELEMENT_NODE) {
          String elementName = currentNode.getLocalName();

          // OPC 10000-6 5.3.4: the element name shall be the type name. The caller asked for a
          // dataType Matrix, so every element under <Elements> must carry that type's name.
          if (!dataType.name().equals(elementName)) {
            throw new UaSerializationException(
                StatusCodes.Bad_DecodingError,
                "expected Matrix element <"
                    + dataType.name()
                    + "> but found <"
                    + elementName
                    + ">");
          }

          elements.add(readBuiltinType(elementName, dataType.name()));
        }
      }
    }

    Object array = Array.newInstance(builtinTypeClass(dataType.name()), elements.size());
    for (int i = 0; i < elements.size(); i++) {
      Array.set(array, i, elements.get(i));
    }

    return array;
  }

  /**
   * Validate that the product of {@code dimensions} equals {@code elementCount}.
   *
   * <p>OPC 10000-6 5.3.1.17 requires the Matrix dimensions to be consistent with the number of
   * flattened elements; a mismatch is a decoding error rather than a silently-malformed Matrix.
   *
   * @throws UaSerializationException if the dimensions do not describe exactly {@code elementCount}
   *     elements.
   */
  private static void checkMatrixElementCount(int[] dimensions, int elementCount) {
    long product = 1;
    for (int dimension : dimensions) {
      product *= dimension;
    }

    if (product != elementCount) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError,
          "Matrix dimensions "
              + Arrays.toString(dimensions)
              + " describe "
              + product
              + " elements but found "
              + elementCount);
    }
  }

  /**
   * @return the first child of {@code node} that is an element, skipping any intervening text nodes
   *     (e.g. whitespace in indented XML), or {@code null} if there is none.
   */
  private static @Nullable Node firstElementChild(Node node) {
    Node child = node.getFirstChild();
    while (child != null && child.getNodeType() != Node.ELEMENT_NODE) {
      child = child.getNextSibling();
    }
    return child;
  }

  /**
   * @return the next sibling of {@code node} that is an element, skipping any intervening text
   *     nodes (e.g. whitespace in indented XML), or {@code null} if there is none.
   */
  private static @Nullable Node nextElementSibling(Node node) {
    Node sibling = node.getNextSibling();
    while (sibling != null && sibling.getNodeType() != Node.ELEMENT_NODE) {
      sibling = sibling.getNextSibling();
    }
    return sibling;
  }

  /**
   * Special overload for use when processing values from a UANodeSet.
   *
   * @param nodeId the NodeId to reindex.
   * @return the re-indexed NodeId.
   */
  protected NodeId reindexNodeId(NodeId nodeId) {
    return nodeId;
  }

  /**
   * Special overload for use when processing values from a UANodeSet.
   *
   * @param expandedNodeId the ExpandedNodeId to reindex.
   * @return the re-indexed ExpandedNodeId.
   */
  protected ExpandedNodeId reindexExpandedNodeId(ExpandedNodeId expandedNodeId) {
    return expandedNodeId;
  }

  /**
   * Special overload for use when processing values from a UANodeSet.
   *
   * @param qualifiedName the QualifiedName to reindex.
   * @return the re-indexed QualifiedName.
   */
  protected QualifiedName reindexQualifiedName(QualifiedName qualifiedName) {
    return qualifiedName;
  }

  private void checkArrayLength(int length) throws UaSerializationException {
    if (length > context.getEncodingLimits().getMaxMessageSize()) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded,
          String.format(
              "array length exceeds max message size (length=%s, max=%s)",
              length, context.getEncodingLimits().getMaxMessageSize()));
    }
  }

  private static XmlElement nodeToXmlElement(Node node) throws UaSerializationException {
    try {
      StringWriter sw = new StringWriter();

      Transformer transformer = SecureXmlUtil.SHARED_TRANSFORMER_FACTORY.newTransformer();
      transformer.setOutputProperty("omit-xml-declaration", "yes");
      transformer.transform(new DOMSource(node), new StreamResult(sw));

      return new XmlElement(restoreLineSeparators(sw.toString(), System.lineSeparator()));
    } catch (TransformerException e) {
      throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
    }
  }

  /**
   * @return {@code xml} with {@code separator} restored to "\n", which XML 1.0 2.11 guarantees is
   *     what the payload had.
   */
  static String restoreLineSeparators(String xml, String separator) {
    return "\n".equals(separator) ? xml : xml.replace(separator, "\n");
  }

  private static Map<String, Node> nodeMap(NodeList nodeList) {
    LinkedHashMap<String, Node> nodeMap = new LinkedHashMap<>();

    for (int i = 0; i < nodeList.getLength(); i++) {
      Node node = nodeList.item(i);
      nodeMap.put(node.getLocalName(), node);
    }

    return nodeMap;
  }
}
