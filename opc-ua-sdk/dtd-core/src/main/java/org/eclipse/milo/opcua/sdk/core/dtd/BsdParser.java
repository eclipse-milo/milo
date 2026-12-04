/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core.dtd;

import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import java.io.InputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import javax.xml.transform.sax.SAXSource;
import org.opcfoundation.opcua.binaryschema.ObjectFactory;
import org.opcfoundation.opcua.binaryschema.TypeDictionary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXNotRecognizedException;
import org.xml.sax.SAXNotSupportedException;
import org.xml.sax.XMLReader;

public class BsdParser {

  private static final Logger LOGGER = LoggerFactory.getLogger(BsdParser.class);

  private BsdParser() {}

  /**
   * Parse an XML document containing a type dictionary conforming to the OPC Binary XML Schema.
   *
   * <p>DOCTYPE declarations and external XML entities are disallowed.
   *
   * @param inputStream the {@link InputStream} to read the XML document from.
   * @return a {@link TypeDictionary}.
   * @throws IllegalArgumentException if {@code inputStream} is {@code null}.
   * @throws JAXBException if parsing fails or the XML parser cannot be configured safely.
   */
  public static TypeDictionary parse(InputStream inputStream) throws JAXBException {
    if (inputStream == null) {
      throw new IllegalArgumentException("inputStream must not be null");
    }

    JAXBContext context = JAXBContext.newInstance(ObjectFactory.class);
    XMLReader xmlReader = createSecureXmlReader();
    SAXSource source = new SAXSource(xmlReader, new InputSource(inputStream));

    return (TypeDictionary) context.createUnmarshaller().unmarshal(source);
  }

  public static TypeDictionary parseBuiltinTypeDictionary() throws JAXBException {
    InputStream inputStream =
        BsdParser.class.getClassLoader().getResourceAsStream("Opc.Ua.Types.bsd.xml");

    return parse(inputStream);
  }

  private static XMLReader createSecureXmlReader() throws JAXBException {
    try {
      SAXParserFactory factory = SAXParserFactory.newInstance();
      factory.setNamespaceAware(true);
      factory.setValidating(false);
      factory.setXIncludeAware(false);

      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);

      SAXParser parser = factory.newSAXParser();
      trySetProperty(parser, XMLConstants.ACCESS_EXTERNAL_DTD, "");
      trySetProperty(parser, XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

      return parser.getXMLReader();
    } catch (ParserConfigurationException | SAXException e) {
      throw new JAXBException("Failed to configure secure XML parser", e);
    }
  }

  private static void trySetProperty(SAXParser parser, String property, Object value) {
    try {
      parser.setProperty(property, value);
    } catch (SAXNotRecognizedException | SAXNotSupportedException e) {
      LOGGER.debug("SAXParser property not supported: {}", property, e);
    }
  }
}
