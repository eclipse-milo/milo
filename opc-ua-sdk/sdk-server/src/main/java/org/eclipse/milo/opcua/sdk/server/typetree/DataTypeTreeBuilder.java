/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.typetree;

import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.structured.DataTypeDefinition;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.jspecify.annotations.Nullable;

public class DataTypeTreeBuilder {

  /**
   * Build a {@link DataTypeTree} from the {@link UaDataTypeNode}s held by the server's
   * NodeManagers, following HasSubtype References in both directions from {@link
   * NodeIds#BaseDataType}.
   *
   * @param server the {@link OpcUaServer} to build the tree for.
   * @return the {@link DataTypeTree}.
   */
  public static DataTypeTree build(OpcUaServer server) {
    Tree<DataType> tree =
        SubtypeHierarchy.build(
            server,
            NodeIds.BaseDataType,
            UaDataTypeNode.class,
            (node, supertypeId) -> newServerDataType(server, node));

    return new DataTypeTree(tree);
  }

  private static ServerDataType newServerDataType(OpcUaServer server, UaDataTypeNode node) {
    NodeId binaryEncodingId = null;
    NodeId xmlEncodingId = null;
    NodeId jsonEncodingId = null;

    for (Reference reference : node.getReferences()) {
      if (reference.getReferenceTypeId().equals(NodeIds.HasEncoding)) {
        QualifiedName browseName =
            server
                .getAddressSpaceManager()
                .getManagedNode(reference.getTargetNodeId())
                .map(UaNode::getBrowseName)
                .orElse(null);

        if (DataTypeEncoding.BINARY_ENCODING_NAME.equals(browseName)) {
          binaryEncodingId =
              reference.getTargetNodeId().toNodeId(server.getNamespaceTable()).orElse(null);
        } else if (DataTypeEncoding.XML_ENCODING_NAME.equals(browseName)) {
          xmlEncodingId =
              reference.getTargetNodeId().toNodeId(server.getNamespaceTable()).orElse(null);
        } else if (DataTypeEncoding.JSON_ENCODING_NAME.equals(browseName)) {
          jsonEncodingId =
              reference.getTargetNodeId().toNodeId(server.getNamespaceTable()).orElse(null);
        }
      }
    }

    return new ServerDataType(node, binaryEncodingId, xmlEncodingId, jsonEncodingId);
  }

  private static class ServerDataType implements DataType {

    private final UaDataTypeNode node;
    private final @Nullable NodeId binaryEncodingId;
    private final @Nullable NodeId xmlEncodingId;
    private final @Nullable NodeId jsonEncodingId;

    public ServerDataType(
        UaDataTypeNode node,
        @Nullable NodeId binaryEncodingId,
        @Nullable NodeId xmlEncodingId,
        @Nullable NodeId jsonEncodingId) {

      this.node = node;
      this.binaryEncodingId = binaryEncodingId;
      this.xmlEncodingId = xmlEncodingId;
      this.jsonEncodingId = jsonEncodingId;
    }

    @Override
    public QualifiedName getBrowseName() {
      return node.getBrowseName();
    }

    @Override
    public NodeId getNodeId() {
      return node.getNodeId();
    }

    @Override
    public @Nullable NodeId getBinaryEncodingId() {
      return binaryEncodingId;
    }

    @Override
    public @Nullable NodeId getXmlEncodingId() {
      return xmlEncodingId;
    }

    @Override
    public @Nullable NodeId getJsonEncodingId() {
      return jsonEncodingId;
    }

    @Override
    public DataTypeDefinition getDataTypeDefinition() {
      return node.getDataTypeDefinition();
    }

    @Override
    public Boolean isAbstract() {
      return node.getIsAbstract();
    }
  }
}
