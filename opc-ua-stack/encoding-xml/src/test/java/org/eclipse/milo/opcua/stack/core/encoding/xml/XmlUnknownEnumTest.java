/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.xml;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.types.structured.RedundantServerDataType;
import org.eclipse.milo.opcua.stack.core.types.structured.SecuritySettingsDataType;
import org.junit.jupiter.api.Test;

class XmlUnknownEnumTest {
  private final EncodingContext context = new DefaultEncodingContext();

  // Part 6 §5.3.3 requires a symbolic name. Omitting this field would decode as Running (0).
  @Test
  void refusesToWriteAnUnknownState() throws Exception {
    String xml =
        "<RedundantServerDataType><ServerState>Future_99</ServerState></RedundantServerDataType>";
    try (var decoder = new OpcUaXmlDecoder(context, xml);
        var encoder = new OpcUaXmlEncoder(context)) {
      var server =
          (RedundantServerDataType) decoder.decodeStruct(null, RedundantServerDataType.TYPE_ID);
      assertEquals(99, server.getServerStateValue());
      var error =
          assertThrows(
              UaSerializationException.class,
              () ->
                  encoder.encodeStruct(
                      "RedundantServerDataType", server, RedundantServerDataType.TYPE_ID));
      assertEquals(StatusCodes.Bad_EncodingError, error.getStatusCode().value());
    }
  }

  // Unknown numbers have no XML literal even when the list's first element is known.
  @Test
  void refusesToInventAnArrayElementLiteral() throws Exception {
    String xml =
        """
        <SecuritySettingsDataType>
          <SecurityModes>
            <MessageSecurityMode>None_1</MessageSecurityMode>
            <MessageSecurityMode>Future_99</MessageSecurityMode>
          </SecurityModes>
        </SecuritySettingsDataType>
        """;
    try (var decoder = new OpcUaXmlDecoder(context, xml);
        var encoder = new OpcUaXmlEncoder(context)) {
      var value =
          (SecuritySettingsDataType) decoder.decodeStruct(null, SecuritySettingsDataType.TYPE_ID);
      assertArrayEquals(new Integer[] {1, 99}, value.getSecurityModesValues());
      var error =
          assertThrows(
              UaSerializationException.class,
              () ->
                  encoder.encodeStruct(
                      "SecuritySettingsDataType", value, SecuritySettingsDataType.TYPE_ID));
      assertEquals(StatusCodes.Bad_EncodingError, error.getStatusCode().value());
    }
  }
}
