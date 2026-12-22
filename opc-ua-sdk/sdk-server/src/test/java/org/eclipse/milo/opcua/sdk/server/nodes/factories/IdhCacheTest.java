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

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link NodeFactory} has one cache for the whole process, and creating a hierarchy calls the
 * application's NodeManagers.
 */
class IdhCacheTest {

  private static final NodeId A = new NodeId(1, "A");
  private static final NodeId B = new NodeId(1, "B");
  private static final NodeId C = new NodeId(1, "C");

  private final AtomicLong now = new AtomicLong();
  private final IdhCache cache = new IdhCache(2, Duration.ofHours(1), now::get);

  // Eviction by insertion order would discard a frequently used hierarchy.
  @Test
  void aFullCacheEvictsTheLeastRecentlyUsedHierarchy() {
    var a = get(A);
    var b = get(B);
    get(A);
    get(C);

    assertSame(a, get(A));
    assertNotSame(b, get(B));
  }

  // A long build must not use up the idle period. Each hit starts a new one.
  @Test
  void idleTimeStartsAtPublicationAndResetsOnAccess() {
    long hour = Duration.ofHours(1).toNanos();
    var a =
        cache.get(
            A,
            () -> {
              now.addAndGet(hour);
              return mock(InstanceDeclarationHierarchy.class);
            });

    now.addAndGet(hour - 1);
    assertSame(a, get(A));
    now.addAndGet(hour - 1);
    assertSame(a, get(A));
    now.addAndGet(hour);
    assertNotSame(a, get(A));
  }

  // After a type has changed, neither its cached hierarchy nor one that is being created from its
  // old declarations may stay.
  @Test
  void invalidationDropsCachedAndUnfinishedHierarchies() {
    var cached = get(A);
    cache.invalidate(A);

    var unfinished =
        cache.get(
            A,
            () -> {
              cache.invalidate(A);
              return mock(InstanceDeclarationHierarchy.class);
            });
    assertNotSame(cached, unfinished);

    assertNotSame(unfinished, get(A));
  }

  // A NodeManager can fail once, for example while its device is offline. If the failed creation
  // still counted as running, this thread could never create that hierarchy again.
  @Test
  void aThreadCanCreateAHierarchyAfterItFailedTo() {
    Supplier<InstanceDeclarationHierarchy> failing =
        () -> {
          throw new IllegalArgumentException();
        };
    assertThrows(IllegalArgumentException.class, () -> cache.get(A, failing));

    assertSame(get(A), get(A));
  }

  // Even after invalidation, a NodeManager can recurse back to the same type through another type.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void recursiveCreationFails(boolean invalidate) {
    Supplier<InstanceDeclarationHierarchy> buildB =
        () -> {
          if (invalidate) {
            cache.invalidate(A);
          }
          return get(A);
        };

    assertThrows(IllegalStateException.class, () -> cache.get(A, () -> cache.get(B, buildB)));
  }

  // Waiting for another NodeManager can deadlock if it needs work from the caller's executor.
  @Test
  void aSecondBuilderCanFinishFirstAndSupplyTheCachedHierarchy() throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    Supplier<InstanceDeclarationHierarchy> slowBuilder =
        () -> {
          started.countDown();
          try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
          }
          return mock(InstanceDeclarationHierarchy.class);
        };

    var executor = Executors.newFixedThreadPool(2);
    try {
      var slow = executor.submit(() -> cache.get(A, slowBuilder));
      assertTrue(started.await(10, TimeUnit.SECONDS));
      var fast = executor.submit(() -> get(A));
      var winner = fast.get(5, TimeUnit.SECONDS);
      release.countDown();

      assertSame(winner, slow.get(5, TimeUnit.SECONDS));
      assertSame(winner, get(A));
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  private InstanceDeclarationHierarchy get(NodeId typeId) {
    return cache.get(typeId, () -> mock(InstanceDeclarationHierarchy.class));
  }
}
