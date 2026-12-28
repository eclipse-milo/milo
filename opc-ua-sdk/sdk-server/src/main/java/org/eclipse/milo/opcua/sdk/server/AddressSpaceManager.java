/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AddressSpaceManager extends AddressSpaceComposite {

  private final Logger logger = LoggerFactory.getLogger(getClass());

  private final List<NodeManager<UaNode>> nodeManagers = new CopyOnWriteArrayList<>();

  public AddressSpaceManager(OpcUaServer server) {
    super(server);
  }

  /**
   * Register a {@link NodeManager} with this {@link AddressSpaceManager}.
   *
   * @param nodeManager the {@link NodeManager} to register.
   */
  public synchronized void register(NodeManager<UaNode> nodeManager) {
    if (!nodeManagers.contains(nodeManager)) {
      nodeManagers.add(nodeManager);
      invalidateTypeModels();
    } else {
      logger.warn("NodeManager already registered: {}", nodeManager);
    }
  }

  /**
   * Unregister a {@link NodeManager} with this {@link AddressSpaceManager}.
   *
   * @param nodeManager the {@link NodeManager} to unregister.
   */
  public synchronized void unregister(NodeManager<UaNode> nodeManager) {
    if (nodeManagers.contains(nodeManager)) {
      nodeManagers.remove(nodeManager);
      invalidateTypeModels();
    } else {
      logger.warn("NodeManager not registered: {}", nodeManager);
    }
  }

  /**
   * Conservatively invalidate all cached type instantiation models: a registration change can add
   * or remove any node a cached model was compiled from.
   */
  private void invalidateTypeModels() {
    getServer().getTypeModelCache().invalidateAll();
  }

  /**
   * Check if {@code nodeManager} is registered with this {@link AddressSpaceManager}.
   *
   * @param nodeManager the {@link NodeManager} to check.
   * @return {@code true} if {@code nodeManager} is registered.
   */
  public boolean isRegistered(NodeManager<UaNode> nodeManager) {
    return nodeManagers.contains(nodeManager);
  }

  /**
   * Get the managed {@link UaNode} identified by {@code nodeId} from the first registered {@link
   * NodeManager} that has it, if there is one.
   *
   * @param nodeId the {@link NodeId} identifying the managed {@link UaNode}.
   * @return the managed {@link UaNode} identified by {@code nodeId}, if there is one.
   */
  public Optional<UaNode> getManagedNode(NodeId nodeId) {
    for (NodeManager<UaNode> nodeManager : nodeManagers) {
      Optional<UaNode> node = nodeManager.getNode(nodeId);
      if (node.isPresent()) {
        return node;
      }
    }
    return Optional.empty();
  }

  /**
   * Get the managed {@link UaNode} identified by {@code nodeId} from the first registered {@link
   * NodeManager} that has it, if there is one.
   *
   * @param nodeId the {@link ExpandedNodeId} identifying the managed {@link UaNode}.
   * @return the managed {@link UaNode} identified by {@code nodeId}, if there is one.
   */
  public Optional<UaNode> getManagedNode(ExpandedNodeId nodeId) {
    return nodeId.toNodeId(getServer().getNamespaceTable()).flatMap(this::getManagedNode);
  }

  /**
   * Find a managed {@link UaNode} that passes {@code filter}, in the registered {@link
   * NodeManager}s that can list their Nodes. One that throws while it is searched is passed over.
   *
   * @param filter the test the {@link UaNode} must pass.
   * @return a managed {@link UaNode} that passes {@code filter}, if one was found.
   */
  Optional<UaNode> findManagedNode(Predicate<UaNode> filter) {
    for (NodeManager<UaNode> nodeManager : nodeManagers) {
      if (nodeManager instanceof AbstractNodeManager<UaNode> searchable) {
        try {
          Optional<UaNode> node = searchable.getNodes().stream().filter(filter).findFirst();

          if (node.isPresent()) {
            return node;
          }
        } catch (RuntimeException e) {
          logger.debug("Could not search the Nodes of NodeManager: {}", nodeManager, e);
        }
      }
    }

    return Optional.empty();
  }

  /**
   * Collect all {@link Reference}s from all registered {@link NodeManager}s where {@code nodeId} is
   * the source {@link NodeId} in the Reference.
   *
   * @param nodeId the {@link NodeId} of the source NodeId in the {@link Reference}.
   * @return all {@link Reference}s from all registered {@link NodeManager}s where {@code nodeId} is
   *     the source {@link NodeId} in the Reference.
   */
  public List<Reference> getManagedReferences(NodeId nodeId) {
    return nodeManagers.stream()
        .map(n -> n.getReferences(nodeId))
        .flatMap(Collection::stream)
        .collect(Collectors.toList());
  }

  /**
   * Collect all {@link Reference}s from all registered {@link NodeManager}s where {@code nodeId} is
   * the source {@link NodeId} in the Reference and the Reference passes {@code filter}.
   *
   * @param nodeId the {@link NodeId} of the source NodeId in the {@link Reference}.
   * @param filter a {@link Predicate} to apply to the collected {@link Reference}s.
   * @return all {@link Reference}s from all registered {@link NodeManager}s where {@code nodeId} is
   *     the source {@link NodeId} in the Reference.
   */
  public List<Reference> getManagedReferences(NodeId nodeId, Predicate<Reference> filter) {
    return nodeManagers.stream()
        .map(n -> n.getReferences(nodeId, filter))
        .flatMap(Collection::stream)
        .collect(Collectors.toList());
  }

  /**
   * Find every {@link Reference} that passes {@code filter} in every registered {@link
   * NodeManager}, whatever its source Node.
   *
   * <p>Each NodeManager answers through {@link NodeManager#findReferences(Predicate)}, so one that
   * keeps the default contributes nothing. The NodeManagers are asked one after another, so the
   * result is not a single snapshot across them.
   *
   * @param filter the test a Reference must pass to be returned.
   * @return the References that pass {@code filter}, in no particular order.
   */
  public List<Reference> findManagedReferences(Predicate<Reference> filter) {
    return nodeManagers.stream()
        .map(n -> n.findReferences(filter))
        .flatMap(Collection::stream)
        .collect(Collectors.toList());
  }

  /**
   * Remove {@code reference} and its inverse from every registered {@link NodeManager}.
   *
   * <p>References may be stored by either endpoint's manager, or by another registered manager. Use
   * this when removing an association collected through {@link #getManagedReferences(NodeId)}.
   *
   * @param reference the association to remove in both directions.
   */
  public void removeManagedReferences(Reference reference) {
    for (NodeManager<UaNode> nodeManager : nodeManagers) {
      nodeManager.removeReferences(reference, getServer().getNamespaceTable());
    }
  }
}
