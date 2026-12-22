/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.eclipse.milo.opcua.sdk.client.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.jspecify.annotations.Nullable;

public class NodeCache {

  private final ExpiringLruMap<NodeId, UaNode> cachedNodes;
  private final ConcurrentMap<NodeId, UaNode> canonicalNodes = new ConcurrentHashMap<>();

  /** Create a NodeCache that keeps up to 16,384 Nodes, each for up to 2 minutes. */
  public NodeCache() {
    this(16384, Duration.ofMinutes(2));
  }

  /**
   * Create a NodeCache with other limits.
   *
   * <p>They apply to Nodes passed to {@link #put}. A Node passed to {@link #canonicalize} stays
   * until it is invalidated.
   *
   * @param maximumSize the number of Nodes to keep; beyond it, the least recently used Node goes.
   * @param expireAfterWrite how long to keep a Node after it was put in the cache; {@code
   *     ChronoUnit.FOREVER.getDuration()} means no limit.
   * @throws IllegalArgumentException if a limit is negative.
   */
  public NodeCache(long maximumSize, Duration expireAfterWrite) {
    cachedNodes = new ExpiringLruMap<>(maximumSize, expireAfterWrite, System::nanoTime);
  }

  /**
   * Canonicalize {@code node} in the NodeCache and return it.
   *
   * <p>If a canonical {@link UaNode} by the same {@link NodeId} already exists that instance is
   * returned.
   *
   * @param node the {@link UaNode} to canonicalize.
   * @return the canonical node instance.
   */
  public UaNode canonicalize(UaNode node) {
    NodeId nodeId = node.getNodeId();

    UaNode prev = canonicalNodes.putIfAbsent(nodeId, node);

    return prev != null ? prev : node;
  }

  @Nullable
  public UaNode getIfPresent(NodeId nodeId) {
    return canonicalNodes.getOrDefault(nodeId, cachedNodes.get(nodeId));
  }

  public void put(NodeId nodeId, UaNode node) {
    cachedNodes.put(nodeId, node);
  }

  public void invalidate(NodeId nodeId) {
    canonicalNodes.remove(nodeId);
    cachedNodes.remove(nodeId);
  }
}
