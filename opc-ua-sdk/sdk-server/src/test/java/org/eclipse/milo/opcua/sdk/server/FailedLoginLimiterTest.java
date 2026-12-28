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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.server.FailedLoginLimiter.Login;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.junit.jupiter.api.Test;

/**
 * OPC 10000-4 §5.7.3.1: a Server shall act when a Client repeatedly presents invalid user identity
 * tokens, for example by locking the Client out for a period of time, while "sporadic failures
 * shall not delay connections with valid tokens".
 *
 * <p>The limiter under test allows 3 failed logins in 60 seconds, and 5 Sessions.
 */
class FailedLoginLimiterTest {

  private static final Identity IDENTITY = new DefaultUsernameIdentity("user");

  private long now = Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(30);

  private final FailedLoginLimiter limiter = new FailedLoginLimiter(new TestLimits(), () -> now);

  // Counting refused logins as failures would lock out a client that retries on a timer for good,
  // even after its password was corrected. If a successful login cleared the failures, a client
  // with
  // one valid account could keep trying passwords for the others.
  @Test
  void aClientWithTooManyFailuresIsRefusedUntilTheWindowHasPassed() throws Exception {
    failLogin("client");
    failLogin("client");
    assertEquals(IDENTITY, limiter.login("client", () -> IDENTITY), "sporadic failures");
    failLogin("client");

    for (int second = 0; second < 60; second++) {
      assertRefused("client");
      now += TimeUnit.SECONDS.toNanos(1);
    }

    assertEquals(IDENTITY, limiter.login("client", () -> IDENTITY));
  }

  // Logins that are still being validated have not failed yet. Without a bound on them, a client
  // that sends its logins all at once would have every one of them validated.
  @Test
  void aClientHasNoMoreLoginsInProgressThanSessions() throws Exception {
    var validated = new AtomicInteger();

    // Each login starts another one while it is in progress, until one is refused.
    Login login =
        new Login() {
          @Override
          public Identity validate() throws UaException {
            validated.incrementAndGet();
            return limiter.login("client", this);
          }
        };

    UaException refusal = assertThrows(UaException.class, () -> limiter.login("client", login));

    assertEquals(StatusCodes.Bad_ServerTooBusy, refusal.getStatusCode().value());
    assertEquals(5, validated.get());
  }

  // On an unsecured channel anyone can be a new client, so what is remembered has to have a bound.
  // Forgetting the oldest entry instead of the least recent one would favor the clients that keep
  // retrying.
  @Test
  void theLeastRecentClientIsForgottenWhenThereAreTooMany() throws Exception {
    failLogins("first");
    failLogins("second");

    for (int i = 2; i < FailedLoginLimiter.MAX_CLIENTS; i++) {
      failLogin("client " + i);
    }

    assertRefused("first");
    failLogin("one too many");

    assertRefused("first");
    assertEquals(IDENTITY, limiter.login("second", () -> IDENTITY));
  }

  // A client was forgotten while its login was still being validated, and the failure of that login
  // was lost with it.
  @Test
  void aClientWithALoginInProgressIsNotForgotten() {
    failLogin("client");
    failLogin("client");

    Login slowLogin =
        () -> {
          for (int i = 0; i < FailedLoginLimiter.MAX_CLIENTS; i++) {
            failLogin("client " + i);
          }

          throw new UaException(StatusCodes.Bad_UserAccessDenied);
        };

    assertThrows(UaException.class, () -> limiter.login("client", slowLogin));

    assertRefused("client");
  }

  private void failLogins(Object clientId) {
    for (int i = 0; i < 3; i++) {
      failLogin(clientId);
    }
  }

  private void failLogin(Object clientId) {
    UaException failure =
        assertThrows(
            UaException.class,
            () ->
                limiter.login(
                    clientId,
                    () -> {
                      throw new UaException(StatusCodes.Bad_UserAccessDenied);
                    }));

    assertEquals(StatusCodes.Bad_UserAccessDenied, failure.getStatusCode().value());
  }

  private void assertRefused(Object clientId) {
    UaException refusal =
        assertThrows(
            UaException.class,
            () ->
                limiter.login(
                    clientId,
                    () -> {
                      throw new AssertionError("a refused login is not validated");
                    }));

    assertEquals(StatusCodes.Bad_ServerTooBusy, refusal.getStatusCode().value());
  }

  private static final class TestLimits implements OpcUaServerConfigLimits {
    @Override
    public UInteger getMaxFailedLoginsPerClient() {
      return uint(3);
    }

    @Override
    public long getFailedLoginWindow() {
      return TimeUnit.SECONDS.toMillis(60);
    }

    @Override
    public UInteger getMaxSessions() {
      return uint(5);
    }
  }
}
