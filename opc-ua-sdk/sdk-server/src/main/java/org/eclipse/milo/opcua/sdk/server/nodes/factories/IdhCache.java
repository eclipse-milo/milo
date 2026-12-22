/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.nodes.factories;

import java.time.Duration;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.jspecify.annotations.Nullable;

/** The process-wide cache of instance declaration hierarchies used by {@link NodeFactory}. */
final class IdhCache {

  // In access order, so the entry unused for longest is always first.
  private final LinkedHashMap<NodeId, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

  /** The hierarchies being created, to recognize one that needs itself. */
  private final Set<Creation> creating = new HashSet<>();

  /** Counts invalidations. A hierarchy whose creation overlaps one may be out of date. */
  private long generation;

  private final int maximumSize;
  private final long idleNanos;
  private final LongSupplier nanoTime;

  IdhCache(int maximumSize, Duration expireAfterAccess, LongSupplier nanoTime) {
    this.maximumSize = maximumSize;
    this.idleNanos = expireAfterAccess.toNanos();
    this.nanoTime = nanoTime;
  }

  /**
   * Get the hierarchy of a type, creating it if absent.
   *
   * <p>Concurrent callers may each create it, without waiting for each other. The first one to
   * finish is cached. A hierarchy whose creation overlapped an invalidation is returned, but not
   * cached.
   *
   * @param typeId the {@link NodeId} of the type.
   * @param factory creates the hierarchy.
   * @return the hierarchy of the type.
   * @throws IllegalStateException if this thread is already creating the same hierarchy.
   */
  InstanceDeclarationHierarchy get(NodeId typeId, Supplier<InstanceDeclarationHierarchy> factory) {
    var creation = new Creation(typeId, Thread.currentThread());
    long start;

    synchronized (this) {
      if (creating.contains(creation)) {
        throw new IllegalStateException("type needs its own hierarchy: " + typeId);
      }

      InstanceDeclarationHierarchy cached = getIfPresent(typeId);
      if (cached != null) {
        return cached;
      }

      creating.add(creation);
      start = generation;
    }

    try {
      // Reads from the application's NodeManagers, so the lock must not be held.
      InstanceDeclarationHierarchy created = factory.get();

      synchronized (this) {
        InstanceDeclarationHierarchy first = getIfPresent(typeId);
        if (first != null) {
          return first;
        }

        if (start == generation) {
          put(typeId, created);
        }
        return created;
      }
    } finally {
      synchronized (this) {
        creating.remove(creation);
      }
    }
  }

  synchronized void invalidate(NodeId typeId) {
    Objects.requireNonNull(typeId);
    generation++;
    entries.remove(typeId);
  }

  private @Nullable InstanceDeclarationHierarchy getIfPresent(NodeId typeId) {
    long now = nanoTime.getAsLong();

    Iterator<Entry> oldest = entries.values().iterator();
    while (oldest.hasNext() && now - oldest.next().accessed >= idleNanos) {
      oldest.remove();
    }

    Entry entry = entries.get(typeId);
    if (entry == null) {
      return null;
    }

    entry.accessed = now;
    return entry.hierarchy;
  }

  private void put(NodeId typeId, InstanceDeclarationHierarchy hierarchy) {
    entries.put(typeId, new Entry(hierarchy, nanoTime.getAsLong()));

    if (entries.size() > maximumSize) {
      entries.remove(entries.keySet().iterator().next());
    }
  }

  private static final class Entry {
    final InstanceDeclarationHierarchy hierarchy;
    long accessed;

    Entry(InstanceDeclarationHierarchy hierarchy, long accessed) {
      this.hierarchy = hierarchy;
      this.accessed = accessed;
    }
  }

  /**
   * A creation in progress. Unlike a compilation in {@code TypeModelCache}, it does not include the
   * generation: {@link NodeFactory} has always rejected a type that needs itself, even after an
   * invalidation.
   */
  private record Creation(NodeId typeId, Thread thread) {
    // A Thread subclass may override equals and hashCode. Only the same thread can recurse.
    @Override
    public boolean equals(Object obj) {
      return obj instanceof Creation other && thread == other.thread && typeId.equals(other.typeId);
    }

    @Override
    public int hashCode() {
      return 31 * typeId.hashCode() + System.identityHashCode(thread);
    }
  }
}
