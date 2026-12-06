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

import org.eclipse.milo.opcua.sdk.core.typetree.VariableType;
import org.eclipse.milo.opcua.sdk.core.typetree.VariableTypeTree;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableTypeNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.util.Tree;

public class VariableTypeTreeBuilder {

  /**
   * Build a {@link VariableTypeTree} from the {@link UaVariableTypeNode}s held by the server's
   * NodeManagers, following HasSubtype References in both directions from {@link
   * NodeIds#BaseVariableType}.
   *
   * @param server the {@link OpcUaServer} to build the tree for.
   * @return the {@link VariableTypeTree}.
   */
  public static VariableTypeTree build(OpcUaServer server) {
    Tree<VariableType> tree =
        SubtypeHierarchy.build(
            server,
            NodeIds.BaseVariableType,
            UaVariableTypeNode.class,
            (node, supertypeId) -> new ServerVariableType(node));

    return new VariableTypeTree(tree);
  }

  private static class ServerVariableType implements VariableType {

    private final UaVariableTypeNode node;

    public ServerVariableType(UaVariableTypeNode node) {
      this.node = node;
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
    public DataValue getValue() {
      return node.getValue();
    }

    @Override
    public NodeId getDataType() {
      return node.getDataType();
    }

    @Override
    public Integer getValueRank() {
      return node.getValueRank();
    }

    @Override
    public UInteger[] getArrayDimensions() {
      return node.getArrayDimensions();
    }

    @Override
    public Boolean isAbstract() {
      return node.getIsAbstract();
    }
  }
}
