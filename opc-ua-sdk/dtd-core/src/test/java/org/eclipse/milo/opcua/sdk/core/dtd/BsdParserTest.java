/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core.dtd;

import static org.junit.jupiter.api.Assertions.assertThrows;

import jakarta.xml.bind.JAXBException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

class BsdParserTest {

  private static final String ACCESS_EXTERNAL_DTD = "javax.xml.accessExternalDTD";

  // OPC Binary Schema dictionaries never use DTDs; BsdParser must explicitly disallow DOCTYPE
  // declarations rather than relying on JAXB's default Unmarshaller(InputStream) parser, which
  // still expands internal DTD entities.
  @Test
  void rejectsDoctypeAndInternalEntityDeclaration() {
    String xml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE TypeDictionary [
          <!ENTITY e "expanded">
        ]>
        <opc:TypeDictionary xmlns:opc="http://opcfoundation.org/BinarySchema/"
            TargetNamespace="urn:test" DefaultByteOrder="LittleEndian">
          <opc:Documentation>&e;</opc:Documentation>
        </opc:TypeDictionary>
        """;

    assertThrows(
        JAXBException.class,
        () -> BsdParser.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))));
  }

  // External entity blocking must be enforced on BsdParser's own XMLReader rather than depending
  // on JDK's default accessExternalDTD restriction, which another library or JAXP provider can
  // relax.
  @Test
  @ResourceLock(Resources.SYSTEM_PROPERTIES)
  void rejectsExternalEntityEvenWhenAccessExternalDtdIsPermitted(@TempDir Path tempDir)
      throws Exception {
    Path secretFile = tempDir.resolve("secret.txt");
    Files.writeString(secretFile, "secret-contents", StandardCharsets.UTF_8);

    String xml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE TypeDictionary [
          <!ENTITY xxe SYSTEM "%s">
        ]>
        <opc:TypeDictionary xmlns:opc="http://opcfoundation.org/BinarySchema/"
            TargetNamespace="urn:test" DefaultByteOrder="LittleEndian">
          <opc:Documentation>&xxe;</opc:Documentation>
        </opc:TypeDictionary>
        """
            .formatted(secretFile.toUri());

    String previous = System.getProperty(ACCESS_EXTERNAL_DTD);
    System.setProperty(ACCESS_EXTERNAL_DTD, "all");
    try {
      assertThrows(
          JAXBException.class,
          () -> BsdParser.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))));
    } finally {
      if (previous == null) {
        System.clearProperty(ACCESS_EXTERNAL_DTD);
      } else {
        System.setProperty(ACCESS_EXTERNAL_DTD, previous);
      }
    }
  }
}
