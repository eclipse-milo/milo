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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription;
import org.junit.jupiter.api.Test;

/**
 * Part 6 §7.1.2.3: a response over the client's MaxMessageSize or MaxChunkCount is answered with
 * Bad_ResponseTooLarge, so the client learns that its request asked for too much.
 */
class ResponseTooLargeTest extends AbstractClientServerTest {

  // A Browse of every reference is about 290 KB: over both client limits below, and under the
  // default MaxMessageSize, so each test reaches only the limit it names.
  private static final int CHILD_COUNT = 4_000;

  private NodeId folderId;

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    folderId = newNodeId("Wide");

    namespace.configure(
        (context, nodeManager) -> {
          var folder =
              new UaFolderNode(
                  context, folderId, newQualifiedName("Wide"), LocalizedText.english("Wide"));
          nodeManager.addNode(folder);

          for (int i = 0; i < CHILD_COUNT; i++) {
            NodeId childId = newNodeId("Wide.Child" + i);
            nodeManager.addNode(
                new UaFolderNode(
                    context,
                    childId,
                    newQualifiedName("Wide.Child" + i),
                    LocalizedText.english("Wide.Child" + i)));
            folder.addReference(
                new Reference(folderId, NodeIds.Organizes, childId.expanded(), true));
          }
        });
  }

  // The server used to log Bad_ResponseTooLarge but send Bad_InternalError, because the status of
  // the UaSerializationException that reported the limit was not found.
  @Test
  void responseOverMaxMessageSizeIsResponseTooLarge() throws Exception {
    var limits =
        new EncodingLimits(
            EncodingLimits.DEFAULT_MAX_CHUNK_SIZE,
            EncodingLimits.DEFAULT_MAX_CHUNK_COUNT,
            256 * 1024,
            EncodingLimits.DEFAULT_MAX_RECURSION_DEPTH);

    assertBrowseIsResponseTooLarge(limits);
  }

  // The server used to send Bad_EncodingLimitsExceeded, ChunkEncoder's default status for a
  // message over the peer's MaxChunkCount, whether it is a request or a response.
  @Test
  void responseOverMaxChunkCountIsResponseTooLarge() throws Exception {
    var limits =
        new EncodingLimits(
            16 * 1024,
            4,
            EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE,
            EncodingLimits.DEFAULT_MAX_RECURSION_DEPTH);

    assertBrowseIsResponseTooLarge(limits);
  }

  private void assertBrowseIsResponseTooLarge(EncodingLimits clientLimits) throws Exception {
    OpcUaClient limitedClient =
        TestClient.create(server, config -> config.setEncodingLimits(clientLimits));

    try {
      limitedClient.connectAsync().get(10, TimeUnit.SECONDS);

      var description =
          new BrowseDescription(
              folderId,
              BrowseDirection.Forward,
              NodeIds.HierarchicalReferences,
              true,
              uint(0),
              uint(BrowseResultMask.All.getValue()));

      UaException e =
          assertThrows(
              UaException.class,
              () ->
                  limitedClient.browse(
                      new ViewDescription(NodeId.NULL_VALUE, DateTime.MIN_VALUE, uint(0)),
                      uint(0),
                      List.of(description)));

      assertEquals(StatusCodes.Bad_ResponseTooLarge, e.getStatusCode().value());
    } finally {
      limitedClient.disconnectAsync().get(10, TimeUnit.SECONDS);
    }
  }
}
