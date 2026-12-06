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

import org.eclipse.milo.opcua.sdk.core.typetree.ObjectType;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.util.Tree;

public class ObjectTypeTreeBuilder {

  /**
   * Build an {@link ObjectTypeTree} from the {@link UaObjectTypeNode}s held by the server's
   * NodeManagers, following HasSubtype References in both directions from {@link
   * NodeIds#BaseObjectType}.
   *
   * @param server the {@link OpcUaServer} to build the tree for.
   * @return the {@link ObjectTypeTree}.
   */
  public static ObjectTypeTree build(OpcUaServer server) {
    Tree<ObjectType> tree =
        SubtypeHierarchy.build(
            server,
            NodeIds.BaseObjectType,
            UaObjectTypeNode.class,
            (node, supertypeId) -> new ServerObjectType(node));

    return new ObjectTypeTree(tree);
  }

  private static class ServerObjectType implements ObjectType {

    private final UaObjectTypeNode node;

    public ServerObjectType(UaObjectTypeNode node) {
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
    public Boolean isAbstract() {
      return node.getIsAbstract();
    }
  }
}
