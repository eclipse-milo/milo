/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What drops a {@link ReceiveEventsAccessCache} entry, and when a decision is not kept. */
class ReceiveEventsAccessCacheTest {

  private final AccessController accessController = mock(AccessController.class);
  private final Session session = mock(Session.class);
  private final Session otherSession = mock(Session.class);

  private final NodeId typeA = new NodeId(2, "TypeA");
  private final NodeId typeB = new NodeId(2, "TypeB");
  private final NodeId sourceA = new NodeId(2, "SourceA");
  private final NodeId sourceB = new NodeId(2, "SourceB");

  private ReceiveEventsAccessCache cache;

  @BeforeEach
  void setUp() {
    when(accessController.checkReceiveEventsAccess(any(), any(), any()))
        .thenReturn(AccessResult.ALLOWED);

    cache = new ReceiveEventsAccessCache(accessController);
  }

  // A Node scope names one Node, and an entry is about two. A change to the Permissions of either
  // the EventType or the SourceNode changes the answer, so the entry goes when either is covered;
  // otherwise invalidateReadAccess(sourceNode) would leave the Session's old answer in place.
  @Test
  void aNodeScopeDropsTheEntriesThatNameItAsTypeOrSource() {
    for (Session current : List.of(session, otherSession)) {
      assertEquals(AccessResult.ALLOWED, cache.getOrCheck(current, typeA, sourceA));
      assertEquals(AccessResult.ALLOWED, cache.getOrCheck(current, typeB, sourceA));
    }
    assertEquals(AccessResult.ALLOWED, cache.getOrCheck(session, typeB, sourceB));

    when(accessController.checkReceiveEventsAccess(any(), any(), any()))
        .thenReturn(AccessResult.DENIED_USER_ACCESS);

    cache.invalidate(ReadAccessScope.node(typeA));
    assertEquals(AccessResult.DENIED_USER_ACCESS, cache.getOrCheck(session, typeA, sourceA));
    assertEquals(AccessResult.DENIED_USER_ACCESS, cache.getOrCheck(otherSession, typeA, sourceA));
    assertEquals(AccessResult.ALLOWED, cache.getOrCheck(session, typeB, sourceA));

    cache.invalidate(ReadAccessScope.node(sourceA).forSession(session));
    assertEquals(AccessResult.DENIED_USER_ACCESS, cache.getOrCheck(session, typeB, sourceA));
    assertEquals(AccessResult.ALLOWED, cache.getOrCheck(otherSession, typeB, sourceA));
    assertEquals(AccessResult.ALLOWED, cache.getOrCheck(session, typeB, sourceB));
  }

  /**
   * A decision is for the user and endpoint the Session had when it was made. The Session's access
   * epoch moves the moment either changes, before the SDK's invalidation for the change drops the
   * Session's decisions, and an Event that arrives in between must not be checked against the
   * previous user's decisions: its event item would queue it as checked for the new user.
   */
  @Test
  void aDecisionIsNotAnsweredAfterTheSessionsAccessEpochMoves() {
    when(accessController.checkReceiveEventsAccess(eq(session), any(), any()))
        .thenReturn(AccessResult.ALLOWED, AccessResult.DENIED_USER_ACCESS);

    when(session.getAccessEpoch()).thenReturn(0L);
    assertEquals(AccessResult.ALLOWED, cache.getOrCheck(session, typeA, sourceA));

    when(session.getAccessEpoch()).thenReturn(1L);
    assertEquals(AccessResult.DENIED_USER_ACCESS, cache.getOrCheck(session, typeA, sourceA));
    assertEquals(AccessResult.DENIED_USER_ACCESS, cache.getOrCheck(session, typeA, sourceA));
  }

  /**
   * A check reads the Nodes' RolePermissions before the answer is stored. If they change and an
   * invalidation arrives in between, the answer describes the state before the change: stored, it
   * would decide every later Event of the pair until the next invalidation. The invalidation says
   * so, and the cache asks again.
   */
  @Test
  void aCheckOvertakenByAnInvalidationIsMadeAgain() throws Exception {
    var checkStarted = new CountDownLatch(1);
    var releaseCheck = new CountDownLatch(1);
    var checks = new AtomicInteger();

    when(accessController.checkReceiveEventsAccess(eq(session), any(), any()))
        .thenAnswer(
            invocation -> {
              if (checks.getAndIncrement() == 0) {
                // The first check is overtaken: ReceiveEvents is revoked while it is in flight.
                checkStarted.countDown();
                assertTrue(releaseCheck.await(5, TimeUnit.SECONDS));
                return AccessResult.ALLOWED;
              }
              return AccessResult.DENIED_USER_ACCESS;
            });

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<AccessResult> check = pool.submit(() -> cache.getOrCheck(session, typeA, sourceA));
      assertTrue(checkStarted.await(5, TimeUnit.SECONDS));

      cache.invalidate(ReadAccessScope.node(sourceA));
      releaseCheck.countDown();

      assertEquals(
          AccessResult.DENIED_USER_ACCESS,
          check.get(5, TimeUnit.SECONDS),
          "the caller gets the answer from after the invalidation");
      assertEquals(
          AccessResult.DENIED_USER_ACCESS,
          cache.getOrCheck(session, typeA, sourceA),
          "and it is the one cached");
      assertEquals(2, checks.get(), "the overtaken check was made once more, and no more");
    } finally {
      pool.shutdownNow();
    }
  }
}
