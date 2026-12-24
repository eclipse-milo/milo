/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.conditions;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.server.NodeManager;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.UaNodeManager;
import org.eclipse.milo.opcua.sdk.server.access.FallbackUserRolePermissionsFilter;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.objects.ConditionTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.BrowsePath;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.InstanceDeclaration;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.InstantiationRequest;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.InstantiationResult;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.MaterializedNode;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.ModellingRule;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.NodeIdContext;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.jspecify.annotations.Nullable;

/**
 * An immutable per-branch event snapshot used by ConditionRefresh/ConditionRefresh2 replay.
 *
 * <p>The snapshot materializes an event node tree in its own private {@link NodeManager} that is
 * never registered with the Server's AddressSpaceManager: the tree carries a copy of the Condition
 * instance's variable values, the NodeIds of the Condition instance and its components (so a
 * ConditionId select clause resolves to the ConditionId, as it does for live events), and the
 * branch's last EventId and Time. A private manager per snapshot means concurrent refreshes
 * replaying the same Condition cannot collide, and the tree is invisible to the Server's services.
 *
 * <p>The tree answers access checks as the Condition instance's own nodes do, so a replayed Event
 * withholds the fields from a Session that the live Event withholds. A filter that denies the read
 * of a Value itself is not part of that: the tree holds a copy of the Value, read for no Session.
 *
 * <p>Snapshots must be {@link #delete() deleted} once replay has delivered them.
 */
public final class ConditionEventSnapshot {

  private final BaseEventTypeNode eventNode;
  private final Runnable cleanup;

  ConditionEventSnapshot(BaseEventTypeNode eventNode) {
    this(eventNode, eventNode::delete);
  }

  private ConditionEventSnapshot(BaseEventTypeNode eventNode, Runnable cleanup) {
    this.eventNode = eventNode;
    this.cleanup = cleanup;
  }

  /**
   * Get the snapshot's event node, delivered to monitored items through their normal filtered
   * delivery path.
   *
   * @return the snapshot's {@link BaseEventTypeNode}.
   */
  public BaseEventTypeNode getEventNode() {
    return eventNode;
  }

  /** Delete the snapshot's event node tree from its private manager. */
  public void delete() {
    cleanup.run();
  }

  /**
   * Create a snapshot of {@code branch}'s state from {@code conditionNode}'s current variable
   * values.
   *
   * <p>Must be called under the owning Condition's lock so the copied values are mutually
   * consistent, and only for branches whose last recorded state the node currently reflects (for
   * the trunk that is always the case: every state change while Retained generates an event).
   *
   * @param server the {@link OpcUaServer} the Condition belongs to.
   * @param conditionNode the Condition instance node to snapshot.
   * @param branch the {@link ConditionBranch} whose last EventId/Time the snapshot carries.
   * @return the created {@link ConditionEventSnapshot}.
   * @throws UaException if materializing the snapshot's event node tree fails.
   */
  static ConditionEventSnapshot create(
      OpcUaServer server, ConditionTypeNode conditionNode, ConditionBranch branch)
      throws UaException {

    NodeId typeDefinitionId = conditionNode.getTypeDefinitionNode().getNodeId();

    var nodeManager = new UaNodeManager();

    var nodeContext =
        new UaNodeContext() {
          @Override
          public OpcUaServer getServer() {
            return server;
          }

          @Override
          public NodeManager<UaNode> getNodeManager() {
            return nodeManager;
          }
        };

    var sourceNodes = new SourceNodes(server, conditionNode);

    InstantiationRequest<BaseEventTypeNode> request =
        InstantiationRequest.of(BaseEventTypeNode.class, typeDefinitionId)
            .nodeId(conditionNode.getNodeId())
            .nodeIdStrategy(sourceNodes::nodeId)
            .target(nodeManager)
            .includeOptionals(sourceNodes::hasOptional)
            .build();

    InstantiationResult<BaseEventTypeNode> result =
        server.getNodeInstantiator().instantiate(request);
    BaseEventTypeNode snapshotNode = result.root();

    copyFromSource(sourceNodes, result.materializedNodes());

    snapshotNode.setEventType(typeDefinitionId);
    snapshotNode.setEventId(branch.getLastEventId());
    snapshotNode.setTime(branch.getLastEventTime());

    return new ConditionEventSnapshot(snapshotNode, result::deleteCreated);
  }

  /**
   * Give each node of the snapshot the Value of the Condition's node at the same browse path, and
   * have it answer access checks as that node does.
   *
   * <p>Nodes of the Condition with no counterpart in the snapshot (non-modelled children added by
   * the application) are skipped. Nodes of the snapshot with no counterpart in the Condition
   * (mandatory components that it was loaded without) keep their unset values and extract as null.
   * The snapshot has no optional component that the Condition doesn't have.
   */
  private static void copyFromSource(SourceNodes sourceNodes, List<MaterializedNode> snapshot) {
    for (MaterializedNode materialized : snapshot) {
      UaNode copy = materialized.node();
      UaNode source = sourceNodes.find(materialized.browsePath(), copy.getNodeClass());

      if (source != null) {
        copy.getFilterChain().addFirst(new SourceAccessFilter(source));

        if (source instanceof UaVariableNode sourceVariable
            && copy instanceof UaVariableNode copiedVariable) {
          copiedVariable.setValue(sourceVariable.getValue());
        }
      }
    }
  }

  /**
   * The Condition's own Object and Variable nodes, found by their browse path from it.
   *
   * <p>Only the paths that are asked for are followed, so whatever else the application has
   * attached to the Condition is never walked.
   */
  private static final class SourceNodes {

    private final Map<BrowsePath, Map<QualifiedName, UaNode>> childrenByPath = new HashMap<>();
    private final Set<NodeId> usedNodeIds = new HashSet<>();

    private final OpcUaServer server;
    private final ConditionTypeNode conditionNode;

    SourceNodes(OpcUaServer server, ConditionTypeNode conditionNode) {
      this.server = server;
      this.conditionNode = conditionNode;

      usedNodeIds.add(conditionNode.getNodeId());
    }

    /** Whether {@code declaration} is of an optional component that the Condition has. */
    boolean hasOptional(InstanceDeclaration declaration) {
      return declaration.rule() == ModellingRule.OPTIONAL
          && find(declaration.browsePath(), declaration.nodeClass()) != null;
    }

    /**
     * Get the NodeId for the snapshot's node at {@code context}'s path: that of the Condition's
     * node, which a loaded Condition can have chosen freely. A node found at two paths gives its
     * NodeId to the first, because the snapshot can use it only once.
     *
     * <p>Any other node gets a random NodeId. One derived from its path could be the NodeId that
     * the Condition has given to another of its components.
     */
    NodeId nodeId(NodeIdContext context) {
      UaNode source = find(context.path(), context.declaration().nodeClass());

      return source != null && usedNodeIds.add(source.getNodeId())
          ? source.getNodeId()
          : new NodeId(conditionNode.getNodeId().getNamespaceIndex(), UUID.randomUUID());
    }

    @Nullable UaNode find(BrowsePath path, NodeClass nodeClass) {
      UaNode node = find(path);

      return node != null && node.getNodeClass() == nodeClass ? node : null;
    }

    private @Nullable UaNode find(BrowsePath path) {
      if (path.isRoot()) {
        return conditionNode;
      }

      BrowsePath parentPath = path.parent();
      Map<QualifiedName, UaNode> children = childrenByPath.get(parentPath);

      if (children == null) {
        UaNode parent = find(parentPath);
        children = parent != null ? findChildren(parent) : new HashMap<>();
        childrenByPath.put(parentPath, children);
      }

      return children.get(path.lastElement());
    }

    private Map<QualifiedName, UaNode> findChildren(UaNode parent) {
      var children = new HashMap<QualifiedName, UaNode>();
      ReferenceTypeTree referenceTypeTree = server.getReferenceTypeTree();

      for (Reference reference : parent.getReferences()) {
        if (!reference.isForward()
            || !referenceTypeTree.isSubtypeOf(
                reference.getReferenceTypeId(), NodeIds.HierarchicalReferences)) {
          continue;
        }

        UaNode child =
            parent
                .getNodeManager()
                .getNode(reference.getTargetNodeId(), server.getNamespaceTable())
                .or(() ->
                    server.getAddressSpaceManager().getManagedNode(reference.getTargetNodeId()))
                .orElse(null);

        if (child instanceof UaVariableNode || child instanceof UaObjectNode) {
          // The first one counts, as it does when a field is read from a live Event.
          children.putIfAbsent(child.getBrowseName(), child);
        }
      }

      return children;
    }
  }

  /**
   * Answers the attributes an access decision is made from as {@code source}, the Condition's own
   * node, does for the same Session.
   *
   * <p>A snapshot node is instantiated from the type, so it has none of the RolePermissions or
   * filters the application put on the Condition's node. Without them, ConditionRefresh would
   * replay a field to a Session that the live Event withholds it from.
   */
  private record SourceAccessFilter(UaNode source) implements FallbackUserRolePermissionsFilter {

    private static final Set<AttributeId> ACCESS_ATTRIBUTES =
        Set.of(
            AttributeId.RolePermissions,
            AttributeId.UserRolePermissions,
            AttributeId.AccessRestrictions,
            AttributeId.WriteMask,
            AttributeId.AccessLevel,
            AttributeId.UserAccessLevel);

    @Override
    public @Nullable Object getAttribute(AttributeFilterContext ctx, AttributeId attributeId) {
      if (ACCESS_ATTRIBUTES.contains(attributeId)) {
        return source
            .getFilterChain()
            .getAttribute(ctx.getSession().orElse(null), source, attributeId);
      } else {
        return ctx.getAttribute(attributeId);
      }
    }

    @Override
    public @Nullable Object readAttribute(AttributeFilterContext ctx, AttributeId attributeId)
        throws UaException {

      if (ACCESS_ATTRIBUTES.contains(attributeId)) {
        return source
            .getFilterChain()
            .readAttribute(ctx.getSession().orElse(null), source, attributeId);
      } else {
        return ctx.readAttribute(attributeId);
      }
    }

    @Override
    public RolePermissionType @Nullable [] getFallbackUserRolePermissions(
        Session session, UaNode node) {

      return source.getFilterChain().getFallbackUserRolePermissions(session, source);
    }
  }
}
