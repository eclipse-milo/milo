/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessCache;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelExType;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.junit.jupiter.api.Test;

class WriteAccessInvalidationTest extends AbstractClientServerTest {

  // Cached samplers in other Sessions kept reporting values after a Write revoked read access.
  // A mixed batch must drop only the decisions for Nodes whose access attributes were written.
  @Test
  void successfulAccessWritesInvalidateOtherSessionsCachedReads() throws Exception {
    ReadValueId level = variable("Level", WriteMask.AccessLevel);
    ReadValueId extended = variable("Extended", WriteMask.AccessLevelEx);
    ReadValueId restricted = variable("Restricted", WriteMask.AccessRestrictions);
    ReadValueId unchanged = variable("Unchanged", WriteMask.AccessLevel);

    Session reader = server.getSessionManager().getAllSessions().get(0);
    ReadAccessCache cache = server.getAccessControlManager().getReadAccessCache();
    var reads = List.of(level, extended, restricted, unchanged);
    cache.getOrCheck(reader, reads);
    for (ReadValueId read : reads) {
      assertEquals(AccessResult.ALLOWED, cache.get(reader, read).orElseThrow());
    }

    OpcUaClient writer = TestClient.create(server, b -> {});
    try {
      writer.connectAsync().get(5, TimeUnit.SECONDS);

      var writes =
          List.of(
              write(level, AttributeId.AccessLevel, AccessLevel.toValue(AccessLevel.WRITE_ONLY)),
              write(unchanged, AttributeId.AccessLevel, "invalid"),
              write(
                  extended,
                  AttributeId.AccessLevelEx,
                  AccessLevelExType.of(AccessLevelExType.Field.CurrentWrite).getValue()),
              write(
                  restricted,
                  AttributeId.AccessRestrictions,
                  AccessRestrictionType.of(AccessRestrictionType.Field.EncryptionRequired)
                      .getValue()),
              write(unchanged, AttributeId.Value, 42));

      assertArrayEquals(
          new StatusCode[] {
            StatusCode.GOOD,
            new StatusCode(StatusCodes.Bad_TypeMismatch),
            StatusCode.GOOD,
            StatusCode.GOOD,
            StatusCode.GOOD
          },
          writer.write(writes).getResults());

      assertAll(
          () ->
              assertEquals(
                  AccessResult.DENIED_NOT_READABLE,
                  cache.getOrCheck(reader, List.of(level)).get(level)),
          () -> assertTrue(cache.get(reader, extended).isEmpty(), "AccessLevelEx"),
          () ->
              assertEquals(
                  AccessResult.DENIED_SECURITY_MODE,
                  cache.getOrCheck(reader, List.of(restricted)).get(restricted)),
          () -> assertEquals(AccessResult.ALLOWED, cache.get(reader, unchanged).orElseThrow()));
    } finally {
      writer.disconnectAsync().get(5, TimeUnit.SECONDS);
    }
  }

  private ReadValueId variable(String name, WriteMask writable) {
    UInteger mask = uint(writable.getValue());
    testNamespace.configure(
        (context, manager) ->
            new UaVariableNode.UaVariableNodeBuilder(context)
                .setNodeId(newNodeId(name))
                .setBrowseName(newQualifiedName(name))
                .setDisplayName(LocalizedText.english(name))
                .setDataType(NodeIds.Int32)
                .setAccessLevel(AccessLevel.READ_WRITE)
                .setUserAccessLevel(AccessLevel.READ_WRITE)
                .setWriteMask(mask)
                .setUserWriteMask(mask)
                .buildAndAdd());

    return new ReadValueId(
        newNodeId(name), AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE);
  }

  private static WriteValue write(ReadValueId read, AttributeId attribute, Object value) {
    return new WriteValue(
        read.getNodeId(), attribute.uid(), null, DataValue.valueOnly(new Variant(value)));
  }
}
