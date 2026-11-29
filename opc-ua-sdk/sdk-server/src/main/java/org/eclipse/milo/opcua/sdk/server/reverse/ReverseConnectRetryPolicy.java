/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.reverse;

import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.jspecify.annotations.Nullable;

/**
 * Calculates the delay before a server reverse-connect target dials again after a failed or
 * client-rejected attempt.
 *
 * <p>Policies are called after {@link ReverseConnectAttemptState#FAILED} and {@link
 * ReverseConnectAttemptState#CLIENT_ERROR} attempt events: a failed connect, a close before the
 * client's {@code Hello}, or a client {@code ErrorMessage}. They return the delay before the
 * target's next dial. A socket that closes after {@code Hello} is replaced without consulting the
 * policy, as OPC 10000-6 §7.1.3 asks.
 *
 * <p>Implementations should be deterministic from the immutable target configuration and the event,
 * and should return promptly. {@link ReverseConnectTargetManager} calls them on the server executor
 * and holds the target's next dial until they return; if the executor refuses the call, the target
 * waits its registration period instead. A policy must not wait on the manager: it may use only the
 * asynchronous forms of the manager's operations. Scheduling and lifecycle ownership remain with
 * the manager, whose pacer may space dials further than a short delay asks.
 */
@FunctionalInterface
public interface ReverseConnectRetryPolicy {

  /**
   * Get the retry delay in milliseconds.
   *
   * @param target the immutable target configuration.
   * @param event the failed or client-error attempt event that triggered the retry.
   * @return the retry delay in milliseconds.
   */
  long getRetryDelayMillis(ReverseConnectTarget target, ReverseConnectAttemptEvent event);

  /**
   * Retry using the target's registration period.
   *
   * @return a retry policy using the target registration period.
   */
  static ReverseConnectRetryPolicy registrationPeriod() {
    return RegistrationPeriodRetryPolicy.INSTANCE;
  }

  /**
   * Retry using a fixed delay.
   *
   * @param delay the retry delay.
   * @return a retry policy using {@code delay}.
   * @throws IllegalArgumentException if {@code delay} is zero.
   */
  static ReverseConnectRetryPolicy fixedDelay(UInteger delay) {
    return new FixedDelayRetryPolicy(delay);
  }

  final class RegistrationPeriodRetryPolicy implements ReverseConnectRetryPolicy {

    private static final RegistrationPeriodRetryPolicy INSTANCE =
        new RegistrationPeriodRetryPolicy();

    private RegistrationPeriodRetryPolicy() {}

    @Override
    public long getRetryDelayMillis(ReverseConnectTarget target, ReverseConnectAttemptEvent event) {

      return target.getRegistrationPeriod().longValue();
    }

    @Override
    public boolean equals(@Nullable Object obj) {
      return obj instanceof RegistrationPeriodRetryPolicy;
    }

    @Override
    public int hashCode() {
      return RegistrationPeriodRetryPolicy.class.hashCode();
    }

    @Override
    public String toString() {
      return "ReverseConnectRetryPolicy.registrationPeriod()";
    }
  }

  record FixedDelayRetryPolicy(UInteger delay) implements ReverseConnectRetryPolicy {

    public FixedDelayRetryPolicy {
      if (delay.longValue() <= 0) {
        throw new IllegalArgumentException("delay must be greater than 0");
      }
    }

    @Override
    public long getRetryDelayMillis(ReverseConnectTarget target, ReverseConnectAttemptEvent event) {

      return delay.longValue();
    }
  }
}
