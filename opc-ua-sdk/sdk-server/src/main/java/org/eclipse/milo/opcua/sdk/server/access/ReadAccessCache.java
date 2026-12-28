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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;

/**
 * Server-wide cache of read access decisions, keyed by Session, Node, and Attribute.
 *
 * <p>The server owns one instance, available from {@link
 * AccessControlManager#getReadAccessCache()}. A sampler on the {@link
 * org.eclipse.milo.opcua.sdk.server.sampling.ReadAccessPolicy#cached()} policy looks its items up
 * here on every cycle and pays a map lookup for a hit; a miss is answered by the server's {@code
 * AccessController} and stored. A component outside the sampling framework that refreshes read
 * access results on its own can share the same entries through {@link #getOrCheck}.
 *
 * <p>Entries stay until something drops them: {@link AccessControlManager#invalidateReadAccess} for
 * a change the application or the SDK knows about, and the close of a Session for its entries. A
 * cached answer is as current as the last invalidation, so an application on the cached policy must
 * call {@code invalidateReadAccess} when its security configuration changes; an application that
 * cannot tell when that happens should stay on {@link
 * org.eclipse.milo.opcua.sdk.server.sampling.ReadAccessPolicy#perCycle()}.
 *
 * <p>Each decision is also for one {@link Session#getAccessEpoch() access epoch} of its Session: a
 * decision made before the Session's identity or endpoint changed is never answered after the
 * change, even before the SDK's invalidation for that change has dropped it.
 *
 * <p>The key holds the Session object, not the user it represents, so a Subscription transferred to
 * another Session, or a user who reconnects, starts from a miss. {@link AccessResult#NODE_UNKNOWN}
 * is no decision and is never stored, and neither is a denial that {@linkplain
 * AccessResult#isReadCheckFailure() says the check could not be made}, or one from a check that
 * could not read a Node's {@code RolePermissions}. All methods are safe to call from any thread.
 */
public final class ReadAccessCache {

  private record Key(NodeId nodeId, UInteger attributeId) {}

  /** A Session's decisions, all made at one of its access epochs. */
  private record SessionDecisions(long accessEpoch, Map<Key, AccessResult> decisions) {}

  /**
   * What the {@code AccessController} answered.
   *
   * @param rolePermissionsFailed whether a Node's {@code RolePermissions} could not be read. Any
   *     denial among the results may then stand for that failure, since a Node whose {@code
   *     RolePermissions} could not be read looks like one that grants the Session nothing.
   */
  private record Checked(Map<ReadValueId, AccessResult> results, boolean rolePermissionsFailed) {

    /** Whether {@code result} is a decision to keep, and not the sign of a check that failed. */
    private boolean isKept(AccessResult result) {
      return result.isDecision()
          && !result.isReadCheckFailure()
          && !(result.isDenied() && rolePermissionsFailed);
    }
  }

  /** The generations and the access epoch a lookup for one Session started under. */
  private record Generation(long shared, long session, long accessEpoch) {}

  /** How many times a lookup is made before answers overtaken by invalidations are given up on. */
  private static final int MAX_CHECK_ATTEMPTS = 3;

  private final Map<Session, SessionDecisions> entries = new ConcurrentHashMap<>();

  // An invalidation bumps a generation under the write lock: the Session's own for a scope with a
  // Session, the shared one for a scope that covers every Session. A lookup reads both, and the
  // Session's access epoch, before it starts and uses its answers, hits included, and stores them
  // under the read lock, only if none has moved since. So a lookup that an invalidation of its
  // answers or a change of the Session overtook is made again, and an invalidation of another
  // Session does not disturb it.
  private final ReadWriteLock lock = new ReentrantReadWriteLock();
  private volatile long sharedGeneration = 0;
  private final Map<Session, Long> sessionGenerations = new ConcurrentHashMap<>();

  private final AccessController accessController;

  /**
   * Create a cache that answers misses with {@code accessController}.
   *
   * @param accessController the controller that answers misses.
   */
  public ReadAccessCache(AccessController accessController) {
    this.accessController = accessController;
  }

  /**
   * Look up a cached decision without checking.
   *
   * @param session the Session the decision is for.
   * @param readValueId the Node and Attribute the decision is for.
   * @return the cached decision, or empty if there is none.
   */
  public Optional<AccessResult> get(Session session, ReadValueId readValueId) {
    Map<Key, AccessResult> decisions = decisions(session, session.getAccessEpoch());

    return Optional.ofNullable(decisions.get(key(readValueId)));
  }

  /**
   * The decisions kept for {@code session} at {@code accessEpoch}; none if they are for another.
   */
  private Map<Key, AccessResult> decisions(Session session, long accessEpoch) {
    SessionDecisions sessionDecisions = entries.get(session);

    return sessionDecisions != null && sessionDecisions.accessEpoch() == accessEpoch
        ? sessionDecisions.decisions()
        : Map.of();
  }

  /**
   * Get the decision for each of {@code readValueIds} under {@code session}, checking the misses
   * with the server's {@code AccessController} in one call and storing the decisions it returns.
   *
   * <p>An invalidation that covers {@code session}, or a change of its identity or endpoint, that
   * arrives during the lookup says that its hits and its answers may already be wrong, so the whole
   * lookup is made again, up to {@value #MAX_CHECK_ATTEMPTS} times in all; if they keep arriving,
   * the last answers are returned without being stored, which leaves them no staler than a check
   * made one cycle earlier. An invalidation of another Session's answers does not count. Nothing is
   * stored for a Session that has closed, for an answer that is not a decision ({@link
   * AccessResult#NODE_UNKNOWN}), or for a denial that {@linkplain AccessResult#isReadCheckFailure()
   * says the check could not be made} or comes from a check that could not read a Node's {@code
   * RolePermissions}; those are answered again on the next call. If the check throws, nothing is
   * stored and the exception propagates.
   *
   * @param session the Session to decide for.
   * @param readValueIds the Nodes and Attributes to decide for.
   * @return the decision for each of {@code readValueIds} the cache or the check answered for.
   */
  public Map<ReadValueId, AccessResult> getOrCheck(
      Session session, List<ReadValueId> readValueIds) {

    var results = new HashMap<ReadValueId, AccessResult>(readValueIds.size());

    for (int attempt = 1; attempt <= MAX_CHECK_ATTEMPTS; attempt++) {
      Generation before = generation(session);
      Map<Key, AccessResult> decisions = decisions(session, before.accessEpoch());

      results.clear();
      var misses = new ArrayList<ReadValueId>();

      for (ReadValueId readValueId : readValueIds) {
        AccessResult cached = decisions.get(key(readValueId));

        if (cached != null) {
          results.put(readValueId, cached);
        } else {
          misses.add(readValueId);
        }
      }

      if (misses.isEmpty()) {
        if (before.equals(generation(session))) {
          return results;
        }
      } else {
        Checked checked = check(session, misses);
        results.putAll(checked.results());

        if (store(session, checked, before)) {
          return results;
        }
      }

      // Overtaken: the hits and the answers may describe the state before an invalidation or a
      // change.
    }

    return results;
  }

  /**
   * Check {@code readValueIds} with the server's {@code AccessController}, from the Session's Roles
   * and the Nodes' {@code RolePermissions} as they are now. The caller can be inside a Read of the
   * same Session, such as when an Event fires from one, and what that Read resolved earlier must
   * not end up in a decision that outlives it.
   */
  private Checked check(Session session, List<ReadValueId> readValueIds) {
    try (RolePermissionsReadScope scope = RolePermissionsReadScope.open(session)) {
      // Copied here because a controller can return a Map that decides as it is read, which must
      // happen before the scope is asked about failures, and not under this cache's lock.
      var results = new HashMap<>(accessController.checkReadAccess(session, readValueIds));

      return new Checked(results, scope.rolePermissionsFailure() != null);
    }
  }

  /**
   * Store the decisions in {@code checked} for {@code session}, unless an invalidation that covers
   * it, or a change of its identity or endpoint, has come since {@code before}, in which case
   * nothing is stored. Nothing is stored for a closed Session either, and its answers are used as
   * they are, since it reads nothing again.
   *
   * @return {@code true} if the answers stand, {@code false} if they were overtaken.
   */
  private boolean store(Session session, Checked checked, Generation before) {
    lock.readLock().lock();
    try {
      // Checked under the lock: the close sets the flag before its invalidation takes the write
      // lock, so whatever is stored before that invalidation is dropped by it.
      if (session.isClosed()) {
        return true;
      }

      if (!before.equals(generation(session))) {
        return false;
      }

      entries.compute(
          session,
          (s, current) -> {
            if (current != null && current.accessEpoch() > before.accessEpoch()) {
              // The Session changed after this check passed and newer decisions are in: these are
              // for an epoch that is never answered again.
              return current;
            }

            // Decisions from an earlier access epoch are never answered again.
            SessionDecisions target =
                current != null && current.accessEpoch() == before.accessEpoch()
                    ? current
                    : new SessionDecisions(before.accessEpoch(), new ConcurrentHashMap<>());

            checked
                .results()
                .forEach((readValueId, result) -> {
                  if (checked.isKept(result)) {
                    target.decisions().put(key(readValueId), result);
                  }
                });

            return target;
          });

      return true;
    } finally {
      lock.readLock().unlock();
    }
  }

  private Generation generation(Session session) {
    return new Generation(
        sharedGeneration, sessionGenerations.getOrDefault(session, 0L), session.getAccessEpoch());
  }

  /**
   * Drop every decision {@code scope} covers.
   *
   * <p>Application code calls {@link AccessControlManager#invalidateReadAccess} instead, which also
   * tells other components that the answers changed.
   *
   * @param scope the Sessions and Nodes whose decisions to drop.
   */
  public void invalidate(ReadAccessScope scope) {
    lock.writeLock().lock();
    try {
      Optional<Session> session = scope.session();

      if (session.isPresent()) {
        // A closed Session's answers are never stored again, so it needs no generation, and
        // keeping one would hold it for good.
        if (session.get().isClosed()) {
          sessionGenerations.remove(session.get());
        } else {
          sessionGenerations.merge(session.get(), 1L, Long::sum);
        }

        if (scope.coversAllNodes()) {
          entries.remove(session.get());
        } else {
          SessionDecisions sessionDecisions = entries.get(session.get());

          if (sessionDecisions != null) {
            evict(sessionDecisions, scope);
          }
        }
      } else {
        //noinspection NonAtomicOperationOnVolatileField
        sharedGeneration++;

        if (scope.coversAllNodes()) {
          entries.clear();
        } else {
          entries.values().forEach(sessionDecisions -> evict(sessionDecisions, scope));
        }
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Get the number of cached decisions, across all Sessions.
   *
   * @return the number of cached decisions.
   */
  public int size() {
    return entries.values().stream().mapToInt(d -> d.decisions().size()).sum();
  }

  private static void evict(SessionDecisions sessionDecisions, ReadAccessScope scope) {
    sessionDecisions.decisions().keySet().removeIf(key -> scope.includesNode(key.nodeId()));
  }

  private static Key key(ReadValueId readValueId) {
    return new Key(readValueId.getNodeId(), readValueId.getAttributeId());
  }
}
