/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import java.net.InetAddress;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.milo.opcua.sdk.server.diagnostics.SessionDiagnostics;
import org.eclipse.milo.opcua.sdk.server.diagnostics.SessionSecurityDiagnostics;
import org.eclipse.milo.opcua.sdk.server.identity.Identity;
import org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.AnonymousIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.IssuedIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.UserIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.UserNameIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.X509IdentityToken;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Server-side representation of an OPC UA Session.
 *
 * <p>A Session owns the per-client state established by CreateSession and ActivateSession:
 * diagnostics, security context, user identity, continuation points, subscriptions, timeout
 * tracking, and the secure channel association used to validate service calls. The {@link
 * SessionManager} creates and indexes sessions, while the Session itself owns cleanup of the
 * resources that hang from that client relationship.
 *
 * <p>Closing a Session is terminal and idempotent. Several paths can race to close the same
 * Session, including client CloseSession, timeout checks, explicit server-side session removal, and
 * server shutdown. Lifecycle listeners therefore observe at most one close notification.
 */
public class Session {

  private static final int IDENTITY_HISTORY_MAX_SIZE = 10;

  private static final int CONCURRENT_CALL_LIMIT =
      Integer.getInteger("milo.session.concurrentCallLimit", 64);

  private static final Logger LOGGER = LoggerFactory.getLogger(Session.class);

  private final List<LifecycleListener> listeners = new CopyOnWriteArrayList<>();

  private final SubscriptionManager subscriptionManager;

  /** Serializes timeout publication with the transition to closed. */
  private final Object timeoutLock = new Object();

  /** Ensures timeout, subscription, and lifecycle cleanup run once across all close paths. */
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private final LinkedList<String> clientUserIdHistory = new LinkedList<>();

  // Insertion-ordered so the oldest prior-request continuation points can be reclaimed first.
  // All accesses synchronize on synchronizedBrowseContinuationPoints, which is also the monitor
  // used by Collections.synchronizedMap.
  private final LinkedHashMap<ByteString, ContinuationPoint> browseContinuationPoints =
      new LinkedHashMap<>();

  private final Map<ByteString, ContinuationPoint> synchronizedBrowseContinuationPoints =
      Collections.synchronizedMap(browseContinuationPoints);

  private final Semaphore callSemaphore = new Semaphore(CONCURRENT_CALL_LIMIT, true);

  private volatile UserIdentityToken identityToken;

  /**
   * The user identity with the user epoch and the access epoch it belongs to. One write replaces
   * all three, so the Session is never seen with one of them from before a change and another from
   * after it. Written under the continuation point monitor.
   */
  private volatile AccessState accessState = new AccessState(null, 0L, 0L);

  private volatile ByteString lastNonce = ByteString.NULL_VALUE;
  private volatile ByteString clientNonce = ByteString.NULL_VALUE;
  private volatile @Nullable KeyPair userTokenEphemeralKeyPair;
  private volatile ByteString userTokenEphemeralPublicKey = ByteString.NULL_VALUE;

  private volatile long lastActivityNanos = System.nanoTime();

  // Guarded by timeoutLock.
  private ScheduledFuture<?> checkTimeoutFuture;

  private volatile EndpointDescription endpoint;
  private final SessionServerCertificate originalServerCertificate;
  private volatile long secureChannelId;
  private volatile SecurityConfiguration securityConfiguration;
  private volatile InetAddress clientAddress;
  private volatile String[] localeIds;
  private volatile long lastContactEpochMillis = Long.MIN_VALUE;

  private final DateTime connectTime = DateTime.now();
  private final SessionDiagnostics sessionDiagnostics;
  private final SessionSecurityDiagnostics sessionSecurityDiagnostics;

  private final OpcUaServer server;
  private final NodeId sessionId;
  private final String sessionName;
  private final Duration sessionTimeout;
  private final ApplicationDescription clientDescription;
  private final String serverUri;
  private final UInteger maxResponseMessageSize;

  public Session(
      OpcUaServer server,
      NodeId sessionId,
      String sessionName,
      Duration sessionTimeout,
      ApplicationDescription clientDescription,
      String serverUri,
      UInteger maxResponseMessageSize,
      EndpointDescription endpoint,
      long secureChannelId,
      SecurityConfiguration securityConfiguration) {

    this.server = server;
    this.sessionId = sessionId;
    this.sessionName = sessionName;
    this.sessionTimeout = sessionTimeout;
    this.clientDescription = clientDescription;
    this.serverUri = serverUri;
    this.maxResponseMessageSize = maxResponseMessageSize;
    this.secureChannelId = secureChannelId;
    this.securityConfiguration = securityConfiguration;
    this.endpoint = endpoint;
    CertificateManager certificateManager =
        server.getConfig() != null ? server.getConfig().getCertificateManager() : null;
    originalServerCertificate =
        SessionServerCertificate.of(endpoint, securityConfiguration, certificateManager);

    sessionDiagnostics = new SessionDiagnostics(this);
    sessionSecurityDiagnostics = new SessionSecurityDiagnostics(this);

    subscriptionManager = new SubscriptionManager(this, server);

    synchronized (timeoutLock) {
      checkTimeoutFuture = scheduleTimeoutCheck(server, sessionTimeout);
    }
  }

  public OpcUaServer getServer() {
    return server;
  }

  public long getSecureChannelId() {
    return secureChannelId;
  }

  public SecurityConfiguration getSecurityConfiguration() {
    return securityConfiguration;
  }

  /**
   * Get the server application certificate this Session was created with.
   *
   * <p>Unlike {@link #getSecurityConfiguration()}, which follows the Session onto a replacement
   * SecureChannel, this never changes: ActivateSession signatures and encrypted token secrets are
   * bound to it for the life of the Session.
   *
   * @return the CreateSession server certificate and its key material.
   */
  public SessionServerCertificate getOriginalServerCertificate() {
    return originalServerCertificate;
  }

  public EndpointDescription getEndpoint() {
    return endpoint;
  }

  public @Nullable Identity getIdentity() {
    return accessState.identity();
  }

  public @Nullable UserIdentityToken getIdentityToken() {
    return identityToken;
  }

  public @Nullable UserTokenType getTokenType() {
    UserIdentityToken token = identityToken;

    return token != null ? getTokenType(token) : null;
  }

  /**
   * If this Server has a {@link RoleMapper} configured, use it to get the Roles mapped to this
   * Session.
   *
   * <p>An empty Optional turns off the checks of RolePermissions that need a Session's Roles, so it
   * only ever means that the Server has no {@link RoleMapper}. A {@link RoleMapper} that returns
   * {@code null} has mapped no Roles: the result is an empty List, and the Session has only the
   * Anonymous Role that every Session has (OPC 10000-3 §4.9.1).
   *
   * @return a List of Roles mapped to this Session, which may be empty, or an empty Optional if no
   *     {@link RoleMapper} is configured.
   * @see RoleMapper#getRoleIds(Identity)
   * @see RoleMapper#getRoleIds(Identity, String, EndpointDescription)
   */
  public Optional<List<NodeId>> getRoleIds() {
    return server
        .getRoleMapper()
        .map(roleMapper -> {
          List<NodeId> roleIds =
              roleMapper.getRoleIds(
                  accessState.identity(), clientDescription.getApplicationUri(), endpoint);

          // Optional.map() would answer null with an empty Optional: no RoleMapper.
          return roleIds != null ? roleIds : List.of();
        });
  }

  /**
   * The client user id identifies the user of the client requesting an action. The client user id
   * is obtained from the UserIdentityToken passed in the ActivateSession call.
   *
   * <p>If the UserIdentityToken is a UserNameIdentityToken then the ClientUserId is the UserName.
   *
   * <p>If the UserIdentityToken is an X509IdentityToken then the ClientUserId is the X509 Subject
   * Name of the Certificate.
   *
   * <p>If the UserIdentityToken is an IssuedIdentityToken then the ClientUserId shall be a string
   * that represents the owner of the token. The best choice for the string depends on the type of
   * IssuedIdentityToken.
   *
   * <p>If an AnonymousIdentityToken was used, the value is null.
   *
   * @return the clientUserId of this {@link Session}.
   */
  public @Nullable String getClientUserId() {
    return getClientUserId(identityToken);
  }

  /**
   * @return a list containing the (possibly abbreviated) history of client user ids. This list may
   *     contain null entries.
   * @see #getClientUserId()
   */
  public List<String> getClientUserIdHistory() {
    synchronized (clientUserIdHistory) {
      return new ArrayList<>(clientUserIdHistory);
    }
  }

  /**
   * Get the synchronized, insertion-ordered map of active browse {@link ContinuationPoint}s held
   * for this Session.
   *
   * <p>Individual map operations are thread-safe, and iterating over the returned map requires
   * synchronizing on it. Callers implementing Browse or BrowseNext should prefer {@link
   * #addBrowseContinuationPoints(List, int)}, {@link #nextBrowseContinuationPoint(ByteString)}, and
   * {@link #releaseBrowseContinuationPoint(ByteString)}, which enforce per-session limits and
   * automatic reclamation atomically.
   *
   * <p>Changing the identity or endpoint clears this map. To store results of a Browse access
   * check, read {@link #getAccessEpoch()} before the check, then synchronize on this map and store
   * the results only if the epoch is unchanged.
   *
   * @return the synchronized map of active browse continuation points.
   */
  public Map<ByteString, ContinuationPoint> getBrowseContinuationPoints() {
    return synchronizedBrowseContinuationPoints;
  }

  /**
   * Store a single browse {@link ContinuationPoint} for this Session, reclaiming the oldest
   * continuation points from prior requests if necessary to stay within {@code
   * maxContinuationPoints}.
   *
   * @param continuationPoint the continuation point to store.
   * @param maxContinuationPoints the maximum number of active continuation points allowed for this
   *     Session, or {@code 0} for no limit.
   * @return {@code true} if the continuation point was stored, or {@code false} if this Session is
   *     closed.
   * @throws IllegalArgumentException if {@code maxContinuationPoints} is negative or the
   *     continuation point id is null or empty.
   */
  public boolean addBrowseContinuationPoint(
      ContinuationPoint continuationPoint, int maxContinuationPoints) {

    return addBrowseContinuationPoints(List.of(continuationPoint), maxContinuationPoints) == 1;
  }

  /**
   * Store up to {@code maxContinuationPoints} browse {@link ContinuationPoint}s requested by a
   * single Browse call, in operation order.
   *
   * <p>When {@code maxContinuationPoints} is positive, the oldest continuation points from prior
   * requests on this Session are freed as needed to make room (OPC UA Part 4 §7.9). Continuation
   * points allocated for this call are never evicted to satisfy later entries in the same call;
   * once the limit is reached, remaining entries are not stored. A {@code maxContinuationPoints} of
   * {@code 0} imposes no limit (OPC UA Part 5 §6.3.2).
   *
   * <p>If this Session is closed, no continuation points are stored and {@code 0} is returned.
   *
   * @param continuationPoints the continuation points requested by a single Browse call, in
   *     operation order.
   * @param maxContinuationPoints the maximum number of active continuation points allowed for this
   *     Session, or {@code 0} for no limit.
   * @return the number of leading elements from {@code continuationPoints} that were stored.
   * @throws IllegalArgumentException if {@code maxContinuationPoints} is negative, any continuation
   *     point id is null or empty, or the batch contains duplicate ids.
   */
  public int addBrowseContinuationPoints(
      List<ContinuationPoint> continuationPoints, int maxContinuationPoints) {

    if (maxContinuationPoints < 0) {
      throw new IllegalArgumentException(
          "maxContinuationPoints must be >= 0: " + maxContinuationPoints);
    }

    Objects.requireNonNull(continuationPoints, "continuationPoints");

    if (continuationPoints.isEmpty()) {
      return 0;
    }

    // Validate every entry before mutating session state so invalid input cannot evict prior
    // continuation points or partially commit a batch.
    Set<ByteString> batchIds = new HashSet<>(continuationPoints.size());
    for (ContinuationPoint continuationPoint : continuationPoints) {
      Objects.requireNonNull(continuationPoint, "continuationPoint");
      ByteString id = continuationPoint.id();
      if (id == null || id.isNullOrEmpty()) {
        throw new IllegalArgumentException("continuationPoint id must not be null or empty");
      }
      if (!batchIds.add(id)) {
        throw new IllegalArgumentException("duplicate continuationPoint id in batch");
      }
    }

    synchronized (synchronizedBrowseContinuationPoints) {
      if (closed.get()) {
        return 0;
      }

      int stored = 0;
      Set<ByteString> currentRequestIds = new HashSet<>();

      for (ContinuationPoint continuationPoint : continuationPoints) {
        ByteString id = continuationPoint.id();

        if (maxContinuationPoints > 0) {
          if (currentRequestIds.size() >= maxContinuationPoints) {
            break;
          }

          int targetSizeBeforePut =
              browseContinuationPoints.containsKey(id)
                  ? maxContinuationPoints
                  : maxContinuationPoints - 1;

          int toEvict = browseContinuationPoints.size() - targetSizeBeforePut;
          if (toEvict > 0) {
            evictOldestBrowseContinuationPoints(toEvict, currentRequestIds, id);
          }
        }

        browseContinuationPoints.put(id, continuationPoint);
        currentRequestIds.add(id);
        stored++;
      }

      return stored;
    }
  }

  private void evictOldestBrowseContinuationPoints(
      int count, Set<ByteString> protectedIds, ByteString incomingId) {

    int remaining = count;
    Iterator<ByteString> iterator = browseContinuationPoints.keySet().iterator();

    while (remaining > 0 && iterator.hasNext()) {
      ByteString existingId = iterator.next();
      if (!protectedIds.contains(existingId) && !existingId.equals(incomingId)) {
        iterator.remove();
        remaining--;
      }
    }
  }

  /**
   * Advance the browse {@link ContinuationPoint} identified by {@code id} and return the next page
   * of references.
   *
   * <p>When more references remain after the returned page, the continuation point is updated in
   * place under the session lock without temporarily releasing its slot. When the returned page
   * exhausts the remaining references, the continuation point is removed.
   *
   * @param id the continuation point identifier supplied by BrowseNext.
   * @return the next page of references, or empty if this Session is closed or {@code id} is not an
   *     active continuation point.
   */
  public Optional<ContinuationPoint.Page> nextBrowseContinuationPoint(@Nullable ByteString id) {
    if (id == null || id.isNullOrEmpty()) {
      return Optional.empty();
    }

    synchronized (synchronizedBrowseContinuationPoints) {
      if (closed.get()) {
        return Optional.empty();
      }

      ContinuationPoint c = browseContinuationPoints.get(id);
      if (c == null) {
        return Optional.empty();
      }

      int max = c.max();
      List<ReferenceDescription> references = c.references();

      if (max > 0 && references.size() > max) {
        List<ReferenceDescription> current = List.copyOf(references.subList(0, max));
        List<ReferenceDescription> remaining = ContinuationPoint.slice(references, max);

        browseContinuationPoints.put(id, new ContinuationPoint(c.id(), remaining, max));

        return Optional.of(new ContinuationPoint.Page(c.id(), current));
      } else {
        browseContinuationPoints.remove(id);

        return Optional.of(new ContinuationPoint.Page(null, List.copyOf(references)));
      }
    }
  }

  /**
   * Release the browse {@link ContinuationPoint} identified by {@code id}.
   *
   * @param id the continuation point identifier to release.
   * @return {@code true} if an active continuation point was removed, or {@code false} if none
   *     matched.
   */
  public boolean releaseBrowseContinuationPoint(@Nullable ByteString id) {
    if (id == null || id.isNullOrEmpty()) {
      return false;
    }

    synchronized (synchronizedBrowseContinuationPoints) {
      return browseContinuationPoints.remove(id) != null;
    }
  }

  /** Remove all active browse {@link ContinuationPoint}s held for this Session. */
  public void clearBrowseContinuationPoints() {
    synchronized (synchronizedBrowseContinuationPoints) {
      browseContinuationPoints.clear();
    }
  }

  public void setSecureChannelId(long secureChannelId) {
    this.secureChannelId = secureChannelId;
  }

  public void setIdentity(Identity identity, UserIdentityToken identityToken) {
    boolean committed = false;

    while (!committed) {
      AccessState previous = this.accessState;

      // The Identity makes the comparison, and an application can supply it, so it runs
      // outside the monitor.
      boolean sameUser = isSameUser(identity, previous.identity());

      synchronized (synchronizedBrowseContinuationPoints) {
        // Another change may have committed since the comparison. Compare again, with the
        // Identity the Session has now.
        if (this.accessState == previous) {
          long userEpoch = sameUser ? previous.userEpoch() : previous.userEpoch() + 1;

          this.identityToken = identityToken;
          commit(new AccessState(identity, userEpoch, previous.accessEpoch() + 1));

          committed = true;
        }
      }
    }

    synchronized (clientUserIdHistory) {
      clientUserIdHistory.addLast(getClientUserId(identityToken));

      while (clientUserIdHistory.size() > IDENTITY_HISTORY_MAX_SIZE) {
        clientUserIdHistory.removeFirst();
      }
    }
  }

  public void setEndpoint(EndpointDescription endpoint) {
    synchronized (synchronizedBrowseContinuationPoints) {
      AccessState previous = this.accessState;

      this.endpoint = endpoint;
      commit(
          new AccessState(previous.identity(), previous.userEpoch(), previous.accessEpoch() + 1));
    }
  }

  // Called under the continuation point monitor so BrowseNext cannot take a page checked for
  // the previous identity or endpoint once the new one is visible. The components that read
  // the identity and the epochs rely on the single write: a new user epoch is never seen with
  // the previous access epoch, nor a new Identity with the previous user epoch.
  private void commit(AccessState accessState) {
    this.accessState = accessState;

    browseContinuationPoints.clear();
  }

  /**
   * Whether {@code identity} is the user this Session already has, as {@link Identity#equalTo}
   * says. A comparison that fails counts as a change of user.
   */
  private static boolean isSameUser(Identity identity, @Nullable Identity previous) {
    try {
      return previous != null && identity.equalTo(previous);
    } catch (RuntimeException e) {
      LOGGER.warn("Identity comparison failed; treating the identity as another user", e);

      return false;
    }
  }

  public void setSecurityConfiguration(SecurityConfiguration securityConfiguration) {
    this.securityConfiguration = securityConfiguration;
  }

  public void setClientAddress(InetAddress clientAddress) {
    this.clientAddress = clientAddress;
  }

  /**
   * Get the {@link InetAddress} of the client that created or activated this session.
   *
   * <p>The address is set or updated during CreateSession and ActivateSession calls.
   *
   * @return the {@link InetAddress} of the client that created or activated this session.
   */
  public @Nullable InetAddress getClientAddress() {
    return clientAddress;
  }

  public SessionDiagnostics getSessionDiagnostics() {
    return sessionDiagnostics;
  }

  public SessionSecurityDiagnostics getSessionSecurityDiagnostics() {
    return sessionSecurityDiagnostics;
  }

  public void addLifecycleListener(LifecycleListener listener) {
    listeners.add(listener);
  }

  void updateLastActivity() {
    lastActivityNanos = System.nanoTime();
    lastContactEpochMillis = System.currentTimeMillis();
  }

  public ApplicationDescription getClientDescription() {
    return clientDescription;
  }

  public String getServerUri() {
    return serverUri;
  }

  public Double getSessionTimeout() {
    return (double) sessionTimeout.toMillis();
  }

  public UInteger getMaxResponseMessageSize() {
    return maxResponseMessageSize;
  }

  public DateTime getConnectionTime() {
    return connectTime;
  }

  public DateTime getLastContactTime() {
    long millis = lastContactEpochMillis;
    return millis == Long.MIN_VALUE ? null : new DateTime(Instant.ofEpochMilli(millis));
  }

  void setLastNonce(ByteString lastNonce) {
    this.lastNonce = lastNonce;
  }

  void setClientNonce(ByteString clientNonce) {
    this.clientNonce = clientNonce;
  }

  /**
   * Get the last server nonce issued for this session.
   *
   * <p>The value is the CreateSession nonce before first activation and then the newest
   * ActivateSession nonce after each successful activation or reactivation.
   *
   * @return the latest server nonce issued to the client.
   */
  public ByteString getLastNonce() {
    return lastNonce;
  }

  /**
   * Get the client nonce from the original CreateSession request.
   *
   * <p>SecureChannel-enhancement ActivateSession signatures keep using this nonce when the session
   * is later reactivated on a different SecureChannel.
   *
   * @return the CreateSession client nonce.
   */
  public ByteString getClientNonce() {
    return clientNonce;
  }

  /**
   * Get the server ephemeral key pair issued for enhanced username-token encryption.
   *
   * <p>The key pair is generated during CreateSession when the client asks for enhanced user-token
   * key material. The username validator uses it during ActivateSession to decrypt the password
   * secret.
   *
   * @return the session-scoped enhanced user-token key pair.
   */
  public Optional<KeyPair> getUserTokenEphemeralKeyPair() {
    return Optional.ofNullable(userTokenEphemeralKeyPair);
  }

  /**
   * Get the encoded server public key that was returned to the client.
   *
   * @return the encoded session public key advertised for enhanced username-token encryption.
   */
  public Optional<ByteString> getUserTokenEphemeralPublicKey() {
    return userTokenEphemeralPublicKey.isNotNull()
        ? Optional.of(userTokenEphemeralPublicKey)
        : Optional.empty();
  }

  /**
   * Store the session-scoped key pair returned to the client for enhanced username-token
   * encryption.
   *
   * @param userTokenEphemeralKeyPair the private/public key pair retained for ActivateSession
   *     decryption.
   * @param userTokenEphemeralPublicKey the encoded public key returned in CreateSession.
   */
  public synchronized void setUserTokenEphemeralKeyPair(
      KeyPair userTokenEphemeralKeyPair, ByteString userTokenEphemeralPublicKey) {
    this.userTokenEphemeralKeyPair = userTokenEphemeralKeyPair;
    this.userTokenEphemeralPublicKey = userTokenEphemeralPublicKey;
  }

  /**
   * Clear the enhanced username-token key pair after it has been consumed by ActivateSession.
   *
   * <p>The server calls this when the identity validator has returned, whether it accepted the
   * token or not. An identity validator must not, because one tried after it, by a {@code
   * CompositeValidator}, could then no longer decrypt the token.
   */
  public synchronized void clearUserTokenEphemeralKeyPair() {
    userTokenEphemeralKeyPair = null;
    userTokenEphemeralPublicKey = ByteString.NULL_VALUE;
  }

  /**
   * Clear {@code usedKeyPair}, unless another ActivateSession has already replaced it with a key
   * that the client can still use.
   */
  synchronized void clearUserTokenEphemeralKeyPair(KeyPair usedKeyPair) {
    if (userTokenEphemeralKeyPair == usedKeyPair) {
      clearUserTokenEphemeralKeyPair();
    }
  }

  private void checkTimeout() {
    synchronized (timeoutLock) {
      if (closed.get()) {
        return;
      }

      long elapsed = Math.abs(System.nanoTime() - lastActivityNanos);

      if (elapsed <= sessionTimeout.toNanos()) {
        Duration remaining = Duration.ofNanos(sessionTimeout.toNanos() - elapsed);

        LOGGER.trace(
            "Session id={} timeout scheduled for +{}s.", sessionId, remaining.getSeconds());

        checkTimeoutFuture = scheduleTimeoutCheck(server, remaining);
        return;
      }
    }

    if (closeInternal(false)) {
      LOGGER.debug("Session id={} lifetime expired ({}ms).", sessionId, sessionTimeout.toMillis());

      server.getDiagnosticsSummary().getSessionTimeoutCount().increment();
    }
  }

  private ScheduledFuture<?> scheduleTimeoutCheck(OpcUaServer server, Duration sessionTimeout) {
    return server
        .getScheduledExecutorService()
        .schedule(
            () ->
                RejectedExecutionFallback.execute(
                    server.getConfig().getExecutor(), this::checkTimeout),
            sessionTimeout.toNanos(),
            TimeUnit.NANOSECONDS);
  }

  public NodeId getSessionId() {
    return sessionId;
  }

  public String getSessionName() {
    return sessionName;
  }

  public String @Nullable [] getLocaleIds() {
    return localeIds;
  }

  public void setLocaleIds(String @Nullable [] localeIds) {
    this.localeIds = localeIds;
  }

  public SubscriptionManager getSubscriptionManager() {
    return subscriptionManager;
  }

  public Semaphore getCallSemaphore() {
    return callSemaphore;
  }

  /**
   * Get a count of the changes to what this Session's access decisions are made from: its identity
   * and its endpoint.
   *
   * <p>A component that checks access for this Session reads it before the check and discards the
   * answers if it has changed by the time they would apply, since they may describe the Session as
   * it was before the change. Only a change in the value means anything.
   *
   * @return the current access epoch.
   */
  public long getAccessEpoch() {
    return accessState.accessEpoch();
  }

  /**
   * Get a count of the changes of this Session's user: the activations with an {@link Identity}
   * that is not {@linkplain Identity#equalTo equal to} the one it replaces.
   *
   * <p>What the server built for this Session before a change of this value, it built for another
   * user. A change of the {@linkplain #getAccessEpoch() access epoch} alone leaves the user the
   * same: the same user activated the Session again, or moved it to another channel. A switch to
   * another user and back changes the value twice, so a value read before the switch never returns.
   *
   * <p>The Session changes its Identity, this value, and the access epoch in one step. A component
   * that has seen the new value therefore finds the new access epoch too, so whatever it guards by
   * the access epoch is already held back for the change. And a component that reads this value,
   * then {@link #getIdentity()}, holds the Identity of the user the value counts if the value reads
   * the same afterward: TransferSubscriptions compares the users of two Sessions that way. Only a
   * change in the value means anything.
   *
   * @return the current user epoch.
   */
  public long getUserEpoch() {
    return accessState.userEpoch();
  }

  /**
   * Whether this Session has been closed.
   *
   * <p>True once any close path has run: client CloseSession, timeout, server-side removal, or
   * server shutdown. A component that holds a Session it learned of from a {@link SessionListener}
   * can use this to skip a Session that has closed since, as the close notification may not have
   * reached it yet.
   *
   * @return {@code true} if this Session has been closed.
   */
  public boolean isClosed() {
    return closed.get();
  }

  /**
   * Close this Session and release the resources owned by it.
   *
   * <p>This method may be reached concurrently from protocol handling, timeout handling, explicit
   * administrative removal, and server shutdown. Only the first caller performs cleanup and
   * notifies lifecycle listeners; later callers return without changing state.
   *
   * @param deleteSubscriptions {@code true} if subscriptions owned by this Session should be
   *     deleted as part of the close.
   */
  void close(boolean deleteSubscriptions) {
    closeInternal(deleteSubscriptions);
  }

  private boolean closeInternal(boolean deleteSubscriptions) {
    ScheduledFuture<?> timeoutFuture;
    synchronized (timeoutLock) {
      if (!closed.compareAndSet(false, true)) {
        return false;
      }

      timeoutFuture = checkTimeoutFuture;
    }

    // Cancellation, subscription cleanup, and application listeners can call back into the Session.
    if (timeoutFuture != null) {
      timeoutFuture.cancel(false);
    }

    clearBrowseContinuationPoints();

    subscriptionManager.sessionClosed(deleteSubscriptions);

    listeners.forEach(listener -> listener.onSessionClosed(this, deleteSubscriptions));

    return true;
  }

  @Nullable
  private static String getClientUserId(UserIdentityToken identityToken) {
    UserTokenType tokenType = getTokenType(identityToken);

    if (tokenType == null) {
      return null;
    }

    switch (tokenType) {
      case Anonymous:
        return null;

      case UserName:
        return ((UserNameIdentityToken) identityToken).getUserName();

      case Certificate:
        {
          try {
            ByteString bs = ((X509IdentityToken) identityToken).getCertificateData();
            X509Certificate certificate = CertificateUtil.decodeCertificate(bs.bytesOrEmpty());
            return certificate.getSubjectX500Principal().getName();
          } catch (Throwable t) {
            return null;
          }
        }
      case IssuedToken:
        return "IssuedToken";

      default:
        throw new IllegalStateException("unhandled UserIdentityToken: " + identityToken);
    }
  }

  private static UserTokenType getTokenType(UserIdentityToken identityToken) {
    UserTokenType identityType = null;
    if (identityToken instanceof AnonymousIdentityToken) {
      identityType = UserTokenType.Anonymous;
    } else if (identityToken instanceof UserNameIdentityToken) {
      identityType = UserTokenType.UserName;
    } else if (identityToken instanceof X509IdentityToken) {
      identityType = UserTokenType.Certificate;
    } else if (identityToken instanceof IssuedIdentityToken) {
      identityType = UserTokenType.IssuedToken;
    }
    return identityType;
  }

  /**
   * What a Session's access decisions are made for, as far as it changes together: the user
   * identity and the two counts of its changes.
   *
   * @param identity the user identity, or {@code null} before the first activation.
   * @param userEpoch the {@linkplain #getUserEpoch() user epoch} the identity belongs to.
   * @param accessEpoch the {@linkplain #getAccessEpoch() access epoch}.
   */
  private record AccessState(@Nullable Identity identity, long userEpoch, long accessEpoch) {}

  public interface LifecycleListener {
    void onSessionClosed(Session session, boolean subscriptionsDeleted);
  }
}
