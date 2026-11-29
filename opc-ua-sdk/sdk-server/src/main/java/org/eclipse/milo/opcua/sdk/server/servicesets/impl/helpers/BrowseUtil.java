/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.Reference.Direction;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceType;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.ServerTable;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.ServerReference;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.ServerReference.ServerIndex;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePathTarget;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;

class BrowseUtil {

  private BrowseUtil() {}

  /**
   * "Normalize" an {@link ExpandedNodeId} to be relative (index-based) if it is local and absolute
   * (uri-based) if it is not.
   *
   * <p>This is required for ExpandedNodeId values returned in {@link ReferenceDescription} and
   * {@link BrowsePathTarget}. See <a
   * href="https://reference.opcfoundation.org/Core/Part4/v105/docs/7.30">ReferenceDescription</a>.
   *
   * @param nodeId the ExpandedNodeId to normalize.
   * @param namespaceTable the NamespaceTable to use.
   * @return the normalized ExpandedNodeId.
   */
  public static ExpandedNodeId normalize(ExpandedNodeId nodeId, NamespaceTable namespaceTable) {
    if (nodeId.isLocal()) {
      if (nodeId.isAbsolute()) {
        nodeId = nodeId.relative(namespaceTable).orElseThrow();
      }
    } else {
      if (nodeId.isRelative()) {
        nodeId = nodeId.absolute(namespaceTable).orElseThrow();
      }
    }
    return nodeId;
  }

  /**
   * Resolve and normalize an {@link ExpandedNodeId} against {@code serverTable} and {@code
   * namespaceTable} per OPC 10000-4 §7.16 and §7.29.
   *
   * <p>The target's server reference is resolved to a {@link ServerIndex} via {@code serverTable}
   * first so a target addressed by this server's own URI (index {@code 0}) is classified as local,
   * while an unregistered remote server URI or server index returns empty instead of failing binary
   * encoding or emitting an invalid target. Local targets (server index {@code 0}) are normalized
   * to relative namespace-index form and validated against {@code namespaceTable}; remote targets
   * (server index {@code > 0}) are normalized to absolute namespace-URI form. If the required
   * namespace entry or mapping is absent from {@code namespaceTable}, empty is returned.
   *
   * @param nodeId the ExpandedNodeId to resolve and normalize.
   * @param serverTable the ServerTable used to resolve server URIs and validate remote indices.
   * @param namespaceTable the NamespaceTable used to map namespace indices and URIs.
   * @return the normalized ExpandedNodeId (always using a {@link ServerIndex}), or empty if the
   *     target cannot be validly represented.
   */
  public static Optional<ExpandedNodeId> normalize(
      ExpandedNodeId nodeId, ServerTable serverTable, NamespaceTable namespaceTable) {

    UInteger serverIndex = nodeId.getServerIndex(serverTable);
    if (serverIndex == null) {
      return Optional.empty();
    }

    if (serverIndex.longValue() > 0L && serverTable.get(serverIndex) == null) {
      return Optional.empty();
    }

    ExpandedNodeId withServerIndex =
        nodeId.server() instanceof ServerIndex
            ? nodeId
            : new ExpandedNodeId(
                ServerReference.of(serverIndex), nodeId.namespace(), nodeId.identifier());

    if (serverIndex.longValue() == 0L) {
      if (withServerIndex.isAbsolute()) {
        return withServerIndex.relative(namespaceTable);
      } else {
        UShort namespaceIndex = withServerIndex.getNamespaceIndex();
        return namespaceIndex != null && namespaceTable.get(namespaceIndex) != null
            ? Optional.of(withServerIndex)
            : Optional.empty();
      }
    } else {
      return withServerIndex.isRelative()
          ? withServerIndex.absolute(namespaceTable)
          : Optional.of(withServerIndex);
    }
  }

  /**
   * Get {@code references}, as browsed from one Node, with every symmetric Reference forward.
   *
   * <p>OPC 10000-3 §5.3.2: both directions of a symmetric Reference "are considered to be forward
   * References". A Node can still store one as inverse: {@link Reference#invert} gives the target
   * of an added Reference an inverse copy. That copy is forward here. If the Node also stores the
   * same Reference as forward, as when a model adds it from both ends, the copy is left out.
   *
   * <p>OPC 10000-3 §4.4.4 identifies a Reference by its SourceNode, ReferenceType and TargetNode,
   * so the copy and a forward Reference of the same type are the same Reference if their targets
   * are the same Node, however each target is written. Both targets are resolved the way Browse
   * resolves targets for its results; a target that can't be resolved is compared as written.
   *
   * <p>A Reference's own ReferenceType decides, not the one a Browse asks for: in namespace 0 the
   * abstract References and NonHierarchicalReferences types are symmetric, but most of their
   * subtypes are not. A Reference whose type is not in the Server's ReferenceTypeTree keeps its
   * direction.
   *
   * @param server the Server the References were browsed on.
   * @param references the References of one Node.
   * @return {@code references} itself if none is a symmetric Reference stored as inverse, otherwise
   *     a new list in the same order.
   */
  static List<Reference> symmetricAsForward(OpcUaServer server, List<Reference> references) {
    ReferenceTypeTree referenceTypeTree = server.getReferenceTypeTree();

    Predicate<Reference> symmetricStoredAsInverse =
        reference ->
            reference.isInverse() && isSymmetric(referenceTypeTree, reference.getReferenceTypeId());

    if (references.stream().noneMatch(symmetricStoredAsInverse)) {
      return references;
    }

    Set<Reference> storedAsForward =
        references.stream()
            .filter(Reference::isForward)
            .map(reference -> resolved(server, reference))
            .collect(Collectors.toSet());

    var result = new ArrayList<Reference>(references.size());

    for (Reference reference : references) {
      if (symmetricStoredAsInverse.test(reference)) {
        var asForward =
            new Reference(
                reference.getSourceNodeId(),
                reference.getReferenceTypeId(),
                reference.getTargetNodeId(),
                Direction.FORWARD);

        if (!storedAsForward.contains(resolved(server, asForward))) {
          result.add(asForward);
        }
      } else {
        result.add(reference);
      }
    }

    return result;
  }

  /**
   * Get {@code reference} with its target resolved and normalized as Browse returns it, or as
   * written if it can't be, so two References to the same Node compare equal.
   */
  private static Reference resolved(OpcUaServer server, Reference reference) {
    ExpandedNodeId targetNodeId =
        normalize(reference.getTargetNodeId(), server.getServerTable(), server.getNamespaceTable())
            .orElse(reference.getTargetNodeId());

    return new Reference(
        reference.getSourceNodeId(),
        reference.getReferenceTypeId(),
        targetNodeId,
        reference.getDirection());
  }

  private static boolean isSymmetric(ReferenceTypeTree referenceTypeTree, NodeId referenceTypeId) {
    ReferenceType referenceType = referenceTypeTree.getType(referenceTypeId);

    return referenceType != null && referenceType.isSymmetric();
  }
}
