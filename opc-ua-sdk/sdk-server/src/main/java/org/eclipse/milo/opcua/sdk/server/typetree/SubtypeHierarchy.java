/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.typetree;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.jspecify.annotations.Nullable;

/**
 * Places the types of one NodeClass under their supertypes, following HasSubtype References stored
 * in either direction by the server's NodeManagers.
 *
 * @param <N> the class or interface every type's Node implements, such as {@link
 *     org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode}.
 * @param <T> the type tree's value type.
 */
final class SubtypeHierarchy<N, T> {

  private final AddressSpaceManager addressSpaceManager;
  private final NamespaceTable namespaceTable;
  private final Class<N> nodeClass;
  private final BiFunction<N, @Nullable NodeId, T> typeFactory;

  private final Map<NodeId, Tree<T>> placed = new HashMap<>();

  private SubtypeHierarchy(
      OpcUaServer server, Class<N> nodeClass, BiFunction<N, @Nullable NodeId, T> typeFactory) {

    this.addressSpaceManager = server.getAddressSpaceManager();
    this.namespaceTable = server.getNamespaceTable();
    this.nodeClass = nodeClass;
    this.typeFactory = typeFactory;
  }

  /**
   * Build the tree of types below {@code rootId}.
   *
   * <p>Forward HasSubtype References from the root place every type they reach. A type that no
   * forward Reference reaches is then placed under the supertype its own inverse HasSubtype
   * Reference names, breadth-first from the types already placed. Each type is placed once. A Node
   * that is not a {@code nodeClass} is left out, along with the types below it.
   *
   * @param server the server whose NodeManagers hold the types.
   * @param rootId the root type, such as {@link NodeIds#BaseDataType}.
   * @param nodeClass the class or interface every type's Node implements.
   * @param typeFactory creates a tree value from a type's Node and its supertype's NodeId, which is
   *     {@code null} for the root.
   * @return the root of the tree.
   */
  static <N, T> Tree<T> build(
      OpcUaServer server,
      NodeId rootId,
      Class<N> nodeClass,
      BiFunction<N, @Nullable NodeId, T> typeFactory) {

    return new SubtypeHierarchy<>(server, nodeClass, typeFactory).build(rootId);
  }

  private Tree<T> build(NodeId rootId) {
    N rootNode = nodeClass.cast(addressSpaceManager.getManagedNode(rootId).orElseThrow());
    Tree<T> root = new Tree<>(null, typeFactory.apply(rootNode, null));
    placed.put(rootId, root);

    // Forward References from the root place every type they reach, and a type placed here never
    // moves: inverse References only add the types this walk misses.
    List<NodeId> forwardOrder = new ArrayList<>();
    Deque<NodeId> queue = new ArrayDeque<>(List.of(rootId));

    while (!queue.isEmpty()) {
      NodeId supertypeId = queue.remove();
      forwardOrder.add(supertypeId);

      for (NodeId subtypeId : forwardSubtypes(supertypeId)) {
        if (place(supertypeId, subtypeId)) {
          queue.add(subtypeId);
        }
      }
    }

    // The scan returns inverse References from every type hierarchy, so this tree usually has
    // nothing to add.
    Map<NodeId, List<NodeId>> inverseOnlySubtypes = inverseOnlySubtypes();
    if (inverseOnlySubtypes.keySet().stream().noneMatch(placed::containsKey)) {
      return root;
    }

    Set<NodeId> placedByInverse = new HashSet<>();
    queue.addAll(forwardOrder);

    while (!queue.isEmpty()) {
      NodeId supertypeId = queue.remove();

      List<NodeId> candidates = new ArrayList<>();
      if (placedByInverse.contains(supertypeId)) {
        candidates.addAll(forwardSubtypes(supertypeId));
      }
      candidates.addAll(sorted(inverseOnlySubtypes.getOrDefault(supertypeId, List.of())));

      for (NodeId subtypeId : candidates) {
        if (place(supertypeId, subtypeId)) {
          placedByInverse.add(subtypeId);
          queue.add(subtypeId);
        }
      }
    }

    return root;
  }

  /**
   * Place {@code subtypeId} under {@code supertypeId}, unless it is already placed or is not a
   * {@code nodeClass} Node held by a NodeManager.
   *
   * @return {@code true} if the subtype was placed.
   */
  private boolean place(NodeId supertypeId, NodeId subtypeId) {
    if (placed.containsKey(subtypeId)) {
      return false;
    }

    UaNode node = addressSpaceManager.getManagedNode(subtypeId).orElse(null);
    if (!nodeClass.isInstance(node)) {
      return false;
    }

    T type = typeFactory.apply(nodeClass.cast(node), supertypeId);
    Tree<T> subtree = placed.get(supertypeId).addChild(type);
    placed.put(subtypeId, subtree);

    return true;
  }

  private List<NodeId> forwardSubtypes(NodeId supertypeId) {
    List<Reference> references =
        addressSpaceManager.getManagedReferences(
            supertypeId, r -> r.isForward() && r.getReferenceTypeId().equals(NodeIds.HasSubtype));

    return references.stream()
        .flatMap(r -> r.getTargetNodeId().toNodeId(namespaceTable).stream())
        .toList();
  }

  /**
   * Group the subtypes not yet placed by the supertype their inverse HasSubtype Reference names.
   */
  private Map<NodeId, List<NodeId>> inverseOnlySubtypes() {
    List<Reference> references =
        addressSpaceManager.findManagedReferences(
            r -> r.isInverse() && r.getReferenceTypeId().equals(NodeIds.HasSubtype));

    Map<NodeId, List<NodeId>> subtypes = new HashMap<>();

    for (Reference reference : references) {
      NodeId subtypeId = reference.getSourceNodeId();
      if (placed.containsKey(subtypeId)) {
        continue;
      }

      reference
          .getTargetNodeId()
          .toNodeId(namespaceTable)
          .ifPresent(
              supertypeId ->
                  subtypes.computeIfAbsent(supertypeId, id -> new ArrayList<>()).add(subtypeId));
    }

    return subtypes;
  }

  /** Order subtypes by NodeId so the tree does not depend on the scan's iteration order. */
  private static List<NodeId> sorted(List<NodeId> subtypeIds) {
    return subtypeIds.stream()
        .distinct()
        .sorted(Comparator.comparing(NodeId::toParseableString))
        .toList();
  }
}
