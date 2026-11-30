/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import org.eclipse.milo.opcua.sdk.client.SessionActivityListener.AttemptStep;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;

/**
 * Decides whether the {@link OpcUaClient} tries again after an attempt to establish or recover its
 * Session failed.
 *
 * <p>Once {@link OpcUaClient#connect()} has been called, the client keeps a Session open on its
 * own, and retries each failed attempt after a delay. Before it schedules a retry, it asks this
 * policy, with the same step and failure that {@link
 * SessionActivityListener#onSessionAttemptFailed(AttemptStep, Throwable)} reports. When the policy
 * declines, the client disconnects instead: it closes the transport, leaving no Session and no
 * SecureChannel, as {@link OpcUaClient#disconnect()} would. A {@code connect()} or {@code
 * getSession()} waiting for the attempt fails with its failure, and the client makes no further
 * attempts until the application connects it again.
 *
 * <p>The client asks the policy only when it would otherwise retry. It does not ask once the
 * application has started to disconnect, or when the transport no longer connects on its own, which
 * are also the failures that are not reported to {@code onSessionAttemptFailed}. An attempt the
 * policy declined is still reported there, so a listener hears the failure that ended the attempts.
 *
 * <p>The policy runs on the thread of the client's Session state machine, before it handles any
 * other Session event. Return quickly, and don't block or wait on the client. A policy that throws
 * is logged, and the client retries.
 *
 * <pre>{@code
 * OpcUaClientConfig config =
 *     OpcUaClientConfig.builder()
 *         .setEndpoint(endpoint)
 *         .setIdentityProvider(new UsernameProvider("user", "password"))
 *         .setSessionRetryPolicy(SessionRetryPolicy.UNLESS_IDENTITY_REJECTED)
 *         .build();
 * }</pre>
 *
 * @see OpcUaClientConfig#getSessionRetryPolicy()
 */
@FunctionalInterface
public interface SessionRetryPolicy {

  /** Retry every failed attempt. This is the default. */
  SessionRetryPolicy ALWAYS = (step, failure) -> true;

  /**
   * Retry every failed attempt, except when the Server refused the client's identity.
   *
   * <p>The Server receives the identity token from the client's {@link
   * org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider} at {@link
   * AttemptStep#ACTIVATE_SESSION} and {@link AttemptStep#REACTIVATE_SESSION}, and the client sends
   * the same identity again on every retry. Retrying a refused identity cannot succeed, and OPC
   * 10000-4 §5.7.3.1 allows a Server to lock a client out after repeated failed logins. This policy
   * stops when either step fails with one of the ActivateSession results of OPC 10000-4 §5.7.3.3
   * for an identity token the Server does not accept:
   *
   * <ul>
   *   <li>{@code Bad_IdentityTokenInvalid}: the token is not valid. Servers answer this for a
   *       password that fails to decrypt, and some, such as Milo's Server, also for an encrypted
   *       password that is wrong, so as not to reveal which check failed.
   *   <li>{@code Bad_IdentityTokenRejected}: the token is valid, but the Server rejected it.
   *   <li>{@code Bad_UserAccessDenied}: the user may not log on. Servers commonly answer this for
   *       an unknown user or a wrong password, and Milo's Server for a wrong password sent
   *       unencrypted.
   * </ul>
   *
   * <p>Other failures are retried, including refusals at other steps, and {@code
   * Bad_UserSignatureInvalid}, which refuses the signature the client computes over the Server's
   * certificate and nonce rather than the token itself.
   */
  SessionRetryPolicy UNLESS_IDENTITY_REJECTED =
      (step, failure) -> {
        boolean identityStep =
            step == AttemptStep.ACTIVATE_SESSION || step == AttemptStep.REACTIVATE_SESSION;

        return !(identityStep && isIdentityRejected(failure));
      };

  /**
   * Decide whether the client tries again after an attempt failed at {@code step}.
   *
   * <p>Called on the thread of the client's Session state machine. Return quickly, and don't block
   * or wait on the client.
   *
   * @param step the step of the attempt that failed.
   * @param failure the cause of the failed attempt, as {@link
   *     SessionActivityListener#onSessionAttemptFailed(AttemptStep, Throwable)} receives it. {@link
   *     UaException#extractStatusCode(Throwable)} finds its StatusCode, when it has one.
   * @return {@code true} to retry after the usual delay, or {@code false} to disconnect the client
   *     instead.
   */
  boolean shouldRetry(AttemptStep step, Throwable failure);

  private static boolean isIdentityRejected(Throwable failure) {
    long status =
        UaException.extractStatusCode(failure).map(StatusCode::value).orElse(StatusCodes.Good);

    return status == StatusCodes.Bad_IdentityTokenInvalid
        || status == StatusCodes.Bad_IdentityTokenRejected
        || status == StatusCodes.Bad_UserAccessDenied;
  }
}
