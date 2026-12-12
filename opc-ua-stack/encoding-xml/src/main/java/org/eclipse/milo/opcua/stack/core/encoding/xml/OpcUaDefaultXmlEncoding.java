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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.xml.sax.SAXException;

public class OpcUaDefaultXmlEncoding implements DataTypeEncoding {

  public static final QualifiedName ENCODING_NAME = new QualifiedName(0, "Default XML");

  public static OpcUaDefaultXmlEncoding getInstance() {
    return InstanceHolder.INSTANCE;
  }

  private static class InstanceHolder {
    private static final OpcUaDefaultXmlEncoding INSTANCE = new OpcUaDefaultXmlEncoding();
  }

  @Override
  public QualifiedName getEncodingName() {
    return ENCODING_NAME;
  }

  @Override
  public ExtensionObject encode(EncodingContext context, UaStructuredType struct) {
    return encode(context, struct, false);
  }

  static ExtensionObject encode(
      EncodingContext context, UaStructuredType struct, boolean allowBinary) {
    NodeId encodingId;
    try {
      encodingId = struct.getXmlEncodingId().toNodeIdOrThrow(context.getNamespaceTable());
    } catch (UaException e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }

    DataTypeCodec codec =
        encodingId.isNull() ? null : context.getDataTypeManager().getCodec(encodingId);

    // Choose the body before writing it. An error from a supported codec must reach the caller.
    if (codec == null || !codec.supportsEncoding(ENCODING_NAME)) {
      if (allowBinary) {
        return ExtensionObject.encode(context, struct);
      }

      String reason = codec == null ? "no codec registered" : "codec does not support Default XML";
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingError,
          reason + " for encodingId=" + encodingId.toParseableString());
    }

    try (var encoder = new OpcUaXmlEncoder(context)) {
      String xmlName = OpcUaXmlEncoder.getXmlName(context, struct);

      encoder.encodeStruct(xmlName, struct, codec);

      return ExtensionObject.of(XmlElement.of(encoder.getOutputString()), encodingId);
    } catch (UaSerializationException e) {
      // Keep the encoder's status, such as Bad_EncodingLimitsExceeded.
      throw e;
    } catch (Exception e) {
      throw new UaSerializationException(StatusCodes.Bad_EncodingError, e);
    }
  }

  @Override
  public UaStructuredType decode(EncodingContext context, ExtensionObject encoded) {
    if (encoded instanceof ExtensionObject.Xml xo) {
      DataTypeCodec codec = context.getDataTypeManager().getCodec(encoded.getEncodingOrTypeId());

      if (codec == null) {
        throw new UaSerializationException(
            StatusCodes.Bad_DecodingError,
            "no codec registered for encodingId="
                + encoded.getEncodingOrTypeId().toParseableString());
      }

      XmlElement xmlBody = xo.getBody();
      String xml = xmlBody.getFragmentOrEmpty();

      OpcUaXmlDecoder decoder = new OpcUaXmlDecoder(context);
      try {
        decoder.setInput(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
      } catch (IOException | SAXException e) {
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      }

      // We have to use decoder.decodeStruct() instead of codec.decode() because
      // XML-encoded structs are wrapped in a container element with the struct name.
      try {
        return decoder.decodeStruct(null, codec);
      } catch (ClassCastException e) {
        // A nested structure decoded to a class other than the one the codec expects.
        throw new UaSerializationException(StatusCodes.Bad_DecodingError, e);
      }
    } else {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError, "not XML encoded" + encoded);
    }
  }
}
