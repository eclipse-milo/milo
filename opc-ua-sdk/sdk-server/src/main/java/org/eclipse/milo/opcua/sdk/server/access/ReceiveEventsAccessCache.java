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
import org.eclipse.milo.opcua.stack.core.StatusCodes;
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
 * the entry's Session and either of its Nodes. Grants are kept, and so are the denials of a
 * Permission the Session lacks. A denial for any other reason, such as an attribute lookup that
 * failed, holds back the Event it was asked for and is not kept, so the next Event is checked
 * again. {@link AccessResult#NODE_UNKNOWN} is no decision and is never stored.
 *
 * <p>Each decision is also for one {@link Session#getAccessEpoch() access epoch} of its Session: a
 * decision made before the Session's identity or endpoint changed is never answered after the
 * change, even before the SDK's invalidation for that change has dropped it. An event MonitoredItem
 * relies on this when it holds back its queue until the Events in it are checked for the Session as
 * it is now.
 *
 * <p>The key holds the Session object, not the user it represents, so a Subscription transferred to
 * another Session starts from that Session's own decisions. All methods are safe to call from any
 * thread.
 */
public final class ReceiveEventsAccessCache {

  private record Key(@Nullable NodeId eventType, @Nullable NodeId sourceNode) {}

  /** A Session's decisions, all made at one of its access epochs. */
  private record SessionDecisions(long accessEpoch, Map<Key, AccessResult> decisions) {}

  /** The generations and the access epoch a check for one Session started under. */
  private record Generation(long shared, long session, long accessEpoch) {}

  /** How many times a check is made before answers overtaken by invalidations are given up on. */
  private static final int MAX_CHECK_ATTEMPTS = 3;

  private final Map<Session, SessionDecisions> entries = new ConcurrentHashMap<>();

  // The same protocol as ReadAccessCache's. An invalidation bumps a generation under the write
  // lock: the Session's own for a scope with a Session, the shared one for a scope that covers
  // every Session. A check reads both, and the Session's access epoch, before it starts and stores
  // its answer under the read lock, only if none has moved since, so an answer an invalidation or
  // a change of the Session overtook is checked again rather than kept.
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
   * <p>A hit is answered only if it was decided at the Session's current access epoch. An
   * invalidation that covers {@code session}, or a change of its identity or endpoint, that arrives
   * during the check says that its answer may already be wrong, so the check is made again, up to
   * {@value #MAX_CHECK_ATTEMPTS} times in all; if they keep arriving, the last answer is returned
   * without being stored. Nothing is stored for a Session that has closed, for an answer that is
   * not a decision ({@link AccessResult#NODE_UNKNOWN}), or for a denial that says the check could
   * not decide. If the check throws, nothing is stored and the exception propagates.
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
    SessionDecisions sessionDecisions = entries.get(session);

    if (sessionDecisions != null && sessionDecisions.accessEpoch() == session.getAccessEpoch()) {
      AccessResult cached = sessionDecisions.decisions().get(key);

      if (cached != null) {
        return cached;
      }
    }

    for (int attempt = 1; ; attempt++) {
      Generation before = generation(session);
      AccessResult result =
          accessController.checkReceiveEventsAccess(session, eventType, sourceNode);

      if (store(session, key, result, before) || attempt == MAX_CHECK_ATTEMPTS) {
        return result;
      }

      // Overtaken: the answer may describe the state before an invalidation or a change.
    }
  }

  /**
   * Store {@code result} for {@code session}, unless an invalidation that covers it, or a change of
   * its identity or endpoint, has come since {@code before}, in which case nothing is stored.
   * Nothing is stored for a closed Session either, and its answer is used as it is, since it
   * receives nothing again.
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

      if (isKept(result)) {
        entries.compute(
            session,
            (s, current) -> {
              if (current != null && current.accessEpoch() > before.accessEpoch()) {
                // The Session changed after this check passed and a newer decision is in: this
                // one is for an epoch that is never answered again.
                return current;
              }

              // Decisions from an earlier access epoch are never answered again.
              SessionDecisions target =
                  current != null && current.accessEpoch() == before.accessEpoch()
                      ? current
                      : new SessionDecisions(before.accessEpoch(), new ConcurrentHashMap<>());

              target.decisions().put(key, result);

              return target;
            });
      }

      return true;
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Whether {@code result} is a decision to keep: a grant, or a denial of a Permission the Session
   * lacks, which is {@code Bad_UserAccessDenied}, or {@code Bad_SecurityModeInsufficient} for its
   * channel. Any other denial says the check could not decide, such as an attribute lookup that
   * timed out; kept, it would hold back every later Event of the pair.
   */
  private static boolean isKept(AccessResult result) {
    if (result instanceof AccessResult.Denied denied) {
      long code = denied.statusCode().getValue();

      return code == StatusCodes.Bad_UserAccessDenied
          || code == StatusCodes.Bad_SecurityModeInsufficient;
    }

    return result.isAllowed();
  }

  private Generation generation(Session session) {
    return new Generation(
        sharedGeneration, sessionGenerations.getOrDefault(session, 0L), session.getAccessEpoch());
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
    sessionDecisions
        .decisions()
        .keySet()
        .removeIf(key -> covers(scope, key.eventType()) || covers(scope, key.sourceNode()));
  }

  private static boolean covers(ReadAccessScope scope, @Nullable NodeId nodeId) {
    return nodeId != null && scope.includesNode(nodeId);
  }
}
