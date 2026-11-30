/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.session;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.eclipse.milo.opcua.sdk.client.OpcUaSession;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener.AttemptStep;
import org.eclipse.milo.opcua.sdk.client.SessionRetryPolicy;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.jspecify.annotations.Nullable;

interface Event {

  // user-initiated events
  class OpenSession implements Event {
    final CompletableFuture<OpcUaSession> future = new CompletableFuture<>();

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class CloseSession implements Event {
    final CompletableFuture<Unit> future = new CompletableFuture<>();

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class GetSession implements Event {
    final CompletableFuture<OpcUaSession> future = new CompletableFuture<>();

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ChangeIdentity implements Event {
    final IdentityProvider identityProvider;
    final CompletableFuture<OpcUaSession> future = new CompletableFuture<>();

    ChangeIdentity(IdentityProvider identityProvider) {
      this.identityProvider = identityProvider;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  // "internal" events
  class CloseSessionSuccess implements Event {
    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class CreatingWaitExpired implements Event {
    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ReactivatingWaitExpired implements Event {
    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class CreateSessionSuccess implements Event {
    final SessionFsm.SessionAttempt attempt;
    final CreateSessionResponse response;
    final EndpointDescription endpoint;
    final ByteString clientNonce;
    final ByteString clientCertificate;

    CreateSessionSuccess(
        SessionFsm.SessionAttempt attempt,
        CreateSessionResponse response,
        EndpointDescription endpoint,
        ByteString clientNonce,
        ByteString clientCertificate) {
      this.attempt = attempt;
      this.response = response;
      this.endpoint = endpoint;
      this.clientNonce = clientNonce;
      this.clientCertificate = clientCertificate;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  /**
   * A step of an attempt to establish or recover a Session failed.
   *
   * <p>The FSM retries the attempt from a wait state, unless the client's {@link
   * SessionRetryPolicy} declines. The decision is made once, on the FSM's thread, while the event
   * is matched to a transition, and {@link #retryDeclined} records it for the actions of that
   * transition.
   */
  abstract class AttemptFailure implements Event {
    final AttemptStep step;
    final Throwable failure;

    boolean retryDeclined = false;

    AttemptFailure(AttemptStep step, Throwable failure) {
      this.step = step;
      this.failure = failure;
    }

    /** Whether this failure belongs to the attempt in progress, and not one the FSM abandoned. */
    boolean isCurrent() {
      return true;
    }
  }

  class CreateSessionFailure extends AttemptFailure {
    final SessionFsm.SessionAttempt attempt;
    final @Nullable CreateSessionResponse pendingResponse;

    CreateSessionFailure(
        SessionFsm.SessionAttempt attempt,
        Throwable failure,
        @Nullable CreateSessionResponse pendingResponse) {
      super(AttemptStep.CREATE_SESSION, failure);

      this.attempt = attempt;
      this.pendingResponse = pendingResponse;
    }

    /**
     * Get the Session this failed attempt left on the Server.
     *
     * @return the Session and the channel that carried its CreateSession, or {@code null} if
     *     CreateSession itself failed.
     */
    SessionFsm.@Nullable PendingSession pendingSession() {
      if (pendingResponse == null) {
        return null;
      }

      return new SessionFsm.PendingSession(pendingResponse, attempt.channel());
    }

    @Override
    boolean isCurrent() {
      return attempt.isActive();
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ActivateSessionSuccess implements Event {
    final OpcUaSession session;

    ActivateSessionSuccess(OpcUaSession session) {
      this.session = session;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ActivateSessionFailure extends AttemptFailure {
    ActivateSessionFailure(Throwable failure) {
      super(AttemptStep.ACTIVATE_SESSION, failure);
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ReactivateSessionSuccess implements Event {
    final SessionFsm.SessionAttempt attempt;
    final OpcUaSession session;

    ReactivateSessionSuccess(SessionFsm.SessionAttempt attempt, OpcUaSession session) {
      this.attempt = attempt;
      this.session = session;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ReactivateSessionFailure extends AttemptFailure {
    final SessionFsm.SessionAttempt attempt;

    ReactivateSessionFailure(SessionFsm.SessionAttempt attempt, Throwable failure) {
      super(AttemptStep.REACTIVATE_SESSION, failure);

      this.attempt = attempt;
    }

    @Override
    boolean isCurrent() {
      return attempt.isActive();
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class TransferSubscriptionsSuccess implements Event {
    final OpcUaSession session;

    TransferSubscriptionsSuccess(OpcUaSession session) {
      this.session = session;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class TransferSubscriptionsFailure extends AttemptFailure {
    TransferSubscriptionsFailure(Throwable failure) {
      super(AttemptStep.TRANSFER_SUBSCRIPTIONS, failure);
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class InitializeSuccess implements Event {
    final OpcUaSession session;

    InitializeSuccess(OpcUaSession session) {
      this.session = session;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class InitializeFailure extends AttemptFailure {
    InitializeFailure(Throwable failure) {
      super(AttemptStep.INITIALIZE, failure);
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class KeepAlive implements Event {
    final OpcUaSession session;

    KeepAlive(OpcUaSession session) {
      this.session = session;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class KeepAliveFailure implements Event {
    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  /**
   * A ServiceFault saying that a Session, or the SecureChannel it runs on, is no longer usable.
   *
   * <p>A session fault concerns only the Session whose authentication token the faulted request
   * carried. A SecureChannel fault concerns every Session on the channel.
   */
  class ServiceFault implements Event {
    final StatusCode statusCode;
    final boolean channelFault;
    final @Nullable NodeId authenticationToken;

    private ServiceFault(
        StatusCode statusCode, boolean channelFault, @Nullable NodeId authenticationToken) {

      this.statusCode = statusCode;
      this.channelFault = channelFault;
      this.authenticationToken = authenticationToken;
    }

    static ServiceFault channelFault(StatusCode statusCode) {
      return new ServiceFault(statusCode, true, null);
    }

    static ServiceFault sessionFault(
        StatusCode statusCode, @Nullable NodeId requestAuthenticationToken) {

      return new ServiceFault(statusCode, false, requestAuthenticationToken);
    }

    /** Return {@code true} if this fault says {@code session} is no longer usable. */
    boolean concerns(@Nullable OpcUaSession session) {
      if (channelFault) {
        return true;
      }

      return session != null
          && Objects.equals(session.getAuthenticationToken(), authenticationToken);
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ConnectionLost implements Event {
    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ChangeIdentityPreNegotiationSuccess implements Event {
    final SessionFsm.ChangeIdentityAttempt attempt;
    final OpcUaSession session;
    final EndpointDescription endpoint;
    final @Nullable SecurityPolicy currentEnhancedPolicy;
    final ByteString serverNonce;
    final SecurityPolicy targetEnhancedPolicy;
    final ByteString receiverEphemeralPublicKey;

    ChangeIdentityPreNegotiationSuccess(
        SessionFsm.ChangeIdentityAttempt attempt,
        OpcUaSession session,
        EndpointDescription endpoint,
        @Nullable SecurityPolicy currentEnhancedPolicy,
        ByteString serverNonce,
        SecurityPolicy targetEnhancedPolicy,
        ByteString receiverEphemeralPublicKey) {
      this.attempt = attempt;
      this.session = session;
      this.endpoint = endpoint;
      this.currentEnhancedPolicy = currentEnhancedPolicy;
      this.serverNonce = serverNonce;
      this.targetEnhancedPolicy = targetEnhancedPolicy;
      this.receiverEphemeralPublicKey = receiverEphemeralPublicKey;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ChangeIdentitySuccess implements Event {
    final SessionFsm.ChangeIdentityAttempt attempt;
    final OpcUaSession session;
    final StatusCode serviceResult;
    final ByteString serverNonce;
    final @Nullable ByteString receiverEphemeralPublicKey;
    final @Nullable SecurityPolicy receiverEphemeralPublicKeyPolicy;

    ChangeIdentitySuccess(
        SessionFsm.ChangeIdentityAttempt attempt,
        OpcUaSession session,
        StatusCode serviceResult,
        ByteString serverNonce,
        @Nullable ByteString receiverEphemeralPublicKey,
        @Nullable SecurityPolicy receiverEphemeralPublicKeyPolicy) {
      this.attempt = attempt;
      this.session = session;
      this.serviceResult = serviceResult;
      this.serverNonce = serverNonce;
      this.receiverEphemeralPublicKey = receiverEphemeralPublicKey;
      this.receiverEphemeralPublicKeyPolicy = receiverEphemeralPublicKeyPolicy;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }

  class ChangeIdentityFailure implements Event {
    final SessionFsm.ChangeIdentityAttempt attempt;
    final Throwable failure;
    final boolean recoverSession;

    ChangeIdentityFailure(
        SessionFsm.ChangeIdentityAttempt attempt, Throwable failure, boolean recoverSession) {
      this.attempt = attempt;
      this.failure = failure;
      this.recoverSession = recoverSession;
    }

    @Override
    public String toString() {
      return getClass().getSimpleName();
    }
  }
}
