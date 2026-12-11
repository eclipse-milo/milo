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

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.jspecify.annotations.Nullable;

/**
 * Server-wide cache of ReceiveEvents decisions, keyed by Session and by the EventType and
 * SourceNode of an Event.
 *
 * <p>The server owns one instance, available from {@link
 * AccessControlManager#getReceiveEventsAccessCache()}. An event MonitoredItem looks up every Event
 * its filter passes here and pays a map lookup for a hit; a miss is answered by the server's {@link
 * AccessController#checkReceiveEventsAccess} and stored. A Session holds one entry for each pair of
 * EventType and SourceNode its items have been offered, so the cache grows with the variety of
 * Events, not with their rate.
 *
 * <p>Entries stay until something drops them, as in the {@link ReadAccessCache}: {@link
 * AccessControlManager#invalidateReadAccess} for a change the application or the SDK knows about,
 * and the close of a Session for its entries. An invalidation drops an entry when its scope covers
 * the entry's Session and either of its Nodes. Grants and denials are kept alike; {@link
 * AccessResult#NODE_UNKNOWN} is no decision and is never stored.
 *
 * <p>The key holds the Session object, not the user it represents, so a Subscription transferred to
 * another Session starts from that Session's own decisions. All methods are safe to call from any
 * thread.
 */
public final class ReceiveEventsAccessCache {

  private record Key(@Nullable NodeId eventType, @Nullable NodeId sourceNode) {}

  /** The generations a check for one Session started under. */
  private record Generation(long shared, long session) {}

  /** How many times a check is made before answers overtaken by invalidations are given up on. */
  private static final int MAX_CHECK_ATTEMPTS = 3;

  private final Map<Session, Map<Key, AccessResult>> entries = new ConcurrentHashMap<>();

  // The same protocol as ReadAccessCache's. An invalidation bumps a generation under the write
  // lock: the Session's own for a scope with a Session, the shared one for a scope that covers
  // every Session. A check reads both before it starts and stores its answer under the read lock,
  // only if neither has moved since, so an answer an invalidation overtook is checked again rather
  // than kept until the next invalidation.
  private final ReadWriteLock lock = new ReentrantReadWriteLock();
  private volatile long sharedGeneration = 0;
  private final Map<Session, Long> sessionGenerations = new ConcurrentHashMap<>();

  private final AccessController accessController;

  /**
   * Create a cache that answers misses with {@code accessController}.
   *
   * @param accessController the controller that answers misses.
   */
  public ReceiveEventsAccessCache(AccessController accessController) {
    this.accessController = accessController;
  }

  /**
   * Get the decision whether {@code session} may receive an Event of {@code eventType} from {@code
   * sourceNode}, checking a miss with the server's {@code AccessController} and storing the
   * decision it returns.
   *
   * <p>An invalidation that covers {@code session} and arrives during the check says that its
   * answer may already be wrong, so the check is made again, up to {@value #MAX_CHECK_ATTEMPTS}
   * times in all; if invalidations keep arriving, the last answer is returned without being stored.
   * Nothing is stored for a Session that has closed or for an answer that is not a decision ({@link
   * AccessResult#NODE_UNKNOWN}). If the check throws, nothing is stored and the exception
   * propagates.
   *
   * @param session the Session to decide for.
   * @param eventType the Node the Event's EventType field identifies, or {@code null} if the Event
   *     has none.
   * @param sourceNode the Node the Event's SourceNode field identifies, or {@code null} if the
   *     Event has none.
   * @return the decision for the Event, from the cache or the check.
   */
  public AccessResult getOrCheck(
      Session session, @Nullable NodeId eventType, @Nullable NodeId sourceNode) {

    var key = new Key(eventType, sourceNode);

    // A hit is used as found. Unlike a ReadAccessCache lookup, it is never combined with fresh
    // answers, so an invalidation racing with it only orders this Event's delivery before the
    // invalidation, as a check made a moment earlier would.
    Map<Key, AccessResult> sessionEntries = entries.get(session);
    AccessResult cached = sessionEntries == null ? null : sessionEntries.get(key);

    if (cached != null) {
      return cached;
    }

    for (int attempt = 1; ; attempt++) {
      Generation before = generation(session);
      AccessResult result =
          accessController.checkReceiveEventsAccess(session, eventType, sourceNode);

      if (store(session, key, result, before) || attempt == MAX_CHECK_ATTEMPTS) {
        return result;
      }

      // Overtaken by an invalidation: the answer may describe the state before it.
    }
  }

  /**
   * Store {@code result} for {@code session}, unless an invalidation that covers it has run since
   * {@code before}, in which case nothing is stored. Nothing is stored for a closed Session either,
   * and its answer is used as it is, since it receives nothing again.
   *
   * @return {@code true} if the answer stands, {@code false} if it was overtaken.
   */
  private boolean store(Session session, Key key, AccessResult result, Generation before) {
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

      if (result.isDecision()) {
        entries.computeIfAbsent(session, s -> new ConcurrentHashMap<>()).put(key, result);
      }

      return true;
    } finally {
      lock.readLock().unlock();
    }
  }

  private Generation generation(Session session) {
    return new Generation(sharedGeneration, sessionGenerations.getOrDefault(session, 0L));
  }

  /**
   * Drop every decision {@code scope} covers: those for a Session it covers whose EventType or
   * SourceNode it covers.
   *
   * <p>Application code calls {@link AccessControlManager#invalidateReadAccess} instead, which
   * drops the matching read access decisions too and tells other components that the answers
   * changed.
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
          Map<Key, AccessResult> sessionEntries = entries.get(session.get());

          if (sessionEntries != null) {
            evict(sessionEntries, scope);
          }
        }
      } else {
        //noinspection NonAtomicOperationOnVolatileField
        sharedGeneration++;

        if (scope.coversAllNodes()) {
          entries.clear();
        } else {
          entries.values().forEach(sessionEntries -> evict(sessionEntries, scope));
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
    return entries.values().stream().mapToInt(Map::size).sum();
  }

  private static void evict(Map<Key, AccessResult> sessionEntries, ReadAccessScope scope) {
    sessionEntries
        .keySet()
        .removeIf(key -> covers(scope, key.eventType()) || covers(scope, key.sourceNode()));
  }

  private static boolean covers(ReadAccessScope scope, @Nullable NodeId nodeId) {
    return nodeId != null && scope.includesNode(nodeId);
  }
}
