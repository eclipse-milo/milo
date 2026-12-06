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

import java.util.Optional;
import org.eclipse.milo.opcua.sdk.core.nodes.ReferenceTypeNode;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceType;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.jspecify.annotations.Nullable;

public class ReferenceTypeTreeBuilder {

  /**
   * Build a {@link ReferenceTypeTree} from the {@link ReferenceTypeNode}s held by the server's
   * NodeManagers, following HasSubtype References in both directions from {@link
   * NodeIds#References}.
   *
   * @param server the {@link OpcUaServer} to build the tree for.
   * @return the {@link ReferenceTypeTree}.
   */
  public static ReferenceTypeTree build(OpcUaServer server) {
    Tree<ReferenceType> tree =
        SubtypeHierarchy.build(
            server,
            NodeIds.References,
            // The interface, not UaReferenceTypeNode: a NodeManager may hold its own UaNode
            // class that implements ReferenceTypeNode.
            ReferenceTypeNode.class,
            (node, supertypeId) -> new ServerReferenceType(supertypeId, node));

    return new ReferenceTypeTree(tree);
  }

  private static class ServerReferenceType implements ReferenceType {

    private final @Nullable NodeId parentNodeId;
    private final ReferenceTypeNode node;

    private ServerReferenceType(@Nullable NodeId parentNodeId, ReferenceTypeNode node) {
      this.parentNodeId = parentNodeId;
      this.node = node;
    }

    public ReferenceTypeNode getNode() {
      return node;
    }

    @Override
    public NodeId getNodeId() {
      return node.getNodeId();
    }

    @Override
    public QualifiedName getBrowseName() {
      return node.getBrowseName();
    }

    @Override
    public Optional<String> getInverseName() {
      String name = node.getInverseName().text();
      return Optional.ofNullable(name);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Browse asks this about every inverse Reference of a Node it browses, so a ReferenceType
     * Node without a Symmetric value is not symmetric, rather than failing the Browse.
     */
    @Override
    public boolean isSymmetric() {
      return Boolean.TRUE.equals(node.getSymmetric());
    }

    @Override
    public boolean isAbstract() {
      return node.getIsAbstract();
    }

    @Override
    public Optional<NodeId> getSupertypeId() {
      return Optional.ofNullable(parentNodeId);
    }
  }
}
