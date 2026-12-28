/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.eclipse.milo.opcua.sdk.server.identity.Identity;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Refuses the logins of a client that recently failed too many of them, as OPC 10000-4 §5.7.3.1
 * suggests for a client that repeatedly presents invalid user identity tokens.
 *
 * <p>A client with {@link OpcUaServerConfigLimits#getMaxFailedLoginsPerClient()} failed logins
 * inside the {@link OpcUaServerConfigLimits#getFailedLoginWindow()} is refused, before its token is
 * validated, until the oldest of them leaves the window. A refused login is not a failed one, so a
 * client that keeps retrying gets another chance when the window has passed.
 *
 * <p>A successful login does not clear the failures. If it did, a client with one valid account
 * could go on failing logins to others for as long as it liked.
 */
final class FailedLoginLimiter {

  /**
   * The most clients to remember. Past it, those that logged in least recently are forgotten. Only
   * clients with a login in progress can exceed it.
   */
  static final int MAX_CLIENTS = 1_000;

  private static final Logger LOGGER = LoggerFactory.getLogger(FailedLoginLimiter.class);

  /** Clients with a recent failed login or a login in progress, the least recent one first. */
  private final Map<Object, Client> clients = new LinkedHashMap<>(16, 0.75f, true);

  private final OpcUaServerConfigLimits limits;
  private final long maxFailures;
  private final long windowMillis;
  private final LongSupplier nanoTime;

  FailedLoginLimiter(OpcUaServerConfigLimits limits, LongSupplier nanoTime) {
    this.limits = limits;
    this.maxFailures = limits.getMaxFailedLoginsPerClient().longValue();
    this.windowMillis = limits.getFailedLoginWindow();
    this.nanoTime = nanoTime;
  }

  /**
   * Run {@code login} for a client, unless the client has failed too many logins.
   *
   * @param clientId identifies the client. Equal ids are the same client.
   * @param login validates the client's identity token. The login failed if it throws.
   * @return the {@link Identity} returned by {@code login}.
   * @throws UaException with Bad_ServerTooBusy if the login is refused, or as thrown by {@code
   *     login}.
   */
  Identity login(Object clientId, Login login) throws UaException {
    if (maxFailures == 0 || windowMillis <= 0) {
      return login.validate();
    }

    beginLogin(clientId);
    boolean accepted = false;

    try {
      Identity identity = login.validate();
      accepted = true;

      return identity;
    } finally {
      // Whatever the validator threw counts, because validators differ in how they report a wrong
      // password.
      boolean limitReached = endLogin(clientId, accepted);

      if (limitReached) {
        LOGGER.warn(
            "Refusing logins from client {} for up to {} ms, because {} of its logins failed in"
                + " that time",
            clientId,
            windowMillis,
            maxFailures);
      }
    }
  }

  private synchronized void beginLogin(Object clientId) throws UaException {
    Client client = clients.get(clientId);

    if (client == null) {
      forgetLeastRecentClients(MAX_CLIENTS - 1);
      client = new Client();
      clients.put(clientId, client);
    }

    forgetOldFailures(client);

    // A login in progress has not failed yet, so a client could start any number of them before the
    // first one counts. A client has no use for more than one per Session.
    if (client.failures.size() >= maxFailures
        || client.loginsInProgress >= limits.getMaxSessions().longValue()) {

      // OPC 10000-4 §7.38.2: this status also covers "an overload by the Client". The statuses that
      // reject a token would tell a client with a valid one that there is no point in retrying.
      throw new UaException(StatusCodes.Bad_ServerTooBusy, "too many failed or concurrent logins");
    }

    client.loginsInProgress++;
  }

  /** End a login, and return {@code true} if the client reached the limit by failing it. */
  private synchronized boolean endLogin(Object clientId, boolean accepted) {
    boolean limitReached = false;

    // The client is still there, because its login was in progress.
    Client client = clients.get(clientId);
    client.loginsInProgress--;
    forgetOldFailures(client);

    if (!accepted) {
      client.failures.addLast(nanoTime.getAsLong());
      limitReached = client.failures.size() == maxFailures;

      if (client.failures.size() > maxFailures) {
        // This login was already in progress when the client reached the limit.
        client.failures.removeFirst();
      }
    }

    if (client.failures.isEmpty() && client.loginsInProgress == 0) {
      clients.remove(clientId);
    }

    forgetLeastRecentClients(MAX_CLIENTS);

    return limitReached;
  }

  /**
   * Forget the least recent clients until no more than {@code maxClients} are left. A client with a
   * login in progress is kept, or the login would not count when it fails.
   */
  private void forgetLeastRecentClients(int maxClients) {
    Iterator<Client> leastRecentFirst = clients.values().iterator();

    while (clients.size() > maxClients && leastRecentFirst.hasNext()) {
      if (leastRecentFirst.next().loginsInProgress == 0) {
        leastRecentFirst.remove();
      }
    }
  }

  private void forgetOldFailures(Client client) {
    long now = nanoTime.getAsLong();
    long window = TimeUnit.MILLISECONDS.toNanos(windowMillis);

    while (!client.failures.isEmpty() && now - client.failures.getFirst() >= window) {
      client.failures.removeFirst();
    }
  }

  /** Validates the identity token of one login. */
  @FunctionalInterface
  interface Login {
    Identity validate() throws UaException;
  }

  private static final class Client {

    /** The {@link System#nanoTime()} of each recent failed login, oldest first. */
    final Deque<Long> failures = new ArrayDeque<>();

    int loginsInProgress = 0;
  }
}
