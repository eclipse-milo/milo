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

import static java.util.Objects.requireNonNull;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_CHANGE_IDENTITY_ATTEMPT;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_CHANNEL_STATE_TRANSITION_LISTENER;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_CLOSE_FUTURE;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_IDENTITY_PROVIDER;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_KEEP_ALIVE_FAILURE_COUNT;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_KEEP_ALIVE_SCHEDULED_FUTURE;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_PENDING_SESSION;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_SESSION;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_SESSION_ACTIVITY_LISTENERS;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_SESSION_ATTEMPT;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_SESSION_FUTURE;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_SESSION_INITIALIZERS;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_SHELVED_CLOSE_SESSION;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_WAIT_FUTURE;
import static org.eclipse.milo.opcua.sdk.client.session.SessionFsm.KEY_WAIT_TIME;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.util.FutureUtils.complete;
import static org.eclipse.milo.opcua.stack.core.util.FutureUtils.failedFuture;

import com.digitalpetri.fsm.Fsm;
import com.digitalpetri.fsm.FsmContext;
import com.digitalpetri.fsm.dsl.ActionContext;
import com.digitalpetri.fsm.dsl.FsmBuilder;
import com.digitalpetri.fsm.dsl.Transition;
import com.google.common.collect.Streams;
import io.netty.channel.Channel;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.client.*;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener.AttemptStep;
import org.eclipse.milo.opcua.sdk.client.identity.ChannelSignatureInputs;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProviderContext;
import org.eclipse.milo.opcua.sdk.client.identity.SignedIdentityToken;
import org.eclipse.milo.opcua.sdk.client.session.SessionFsm.PendingSession;
import org.eclipse.milo.opcua.sdk.client.session.SessionFsm.SessionFuture;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.stack.core.*;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.ChannelBoundSignatureData;
import org.eclipse.milo.opcua.stack.core.security.EccEncryptedSecret;
import org.eclipse.milo.opcua.stack.core.security.EnhancedUserTokenAdditionalHeader;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ServerState;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.CloseSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EphemeralKeyType;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.core.types.structured.SignatureData;
import org.eclipse.milo.opcua.stack.core.types.structured.SignedSoftwareCertificate;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferResult;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.UserIdentityToken;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;
import org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.ChannelBoundTransport;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.eclipse.milo.opcua.stack.transport.client.CurrentChannelProvider;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.MDC.MDCCloseable;

public class SessionFsmFactory {

  private static final Logger LOGGER = LoggerFactory.getLogger(SessionFsm.LOGGER_NAME);

  private static final AtomicLong INSTANCE_ID = new AtomicLong();

  private static final int MAX_WAIT_SECONDS = 16;
  private static final FsmContext.Key<Channel> KEY_SESSION_CHANNEL =
      new FsmContext.Key<>("sessionChannel", Channel.class);
  private static final FsmContext.Key<Boolean> KEY_SESSION_CHANNEL_LOST =
      new FsmContext.Key<>("sessionChannelLost", Boolean.class);

  /**
   * Lower bound, in milliseconds, on the keep-alive interval derived from a revised session
   * timeout, so that a Server revising the timeout down to a very small value can't turn the
   * keep-alive into a flood of requests.
   */
  private static final long MIN_KEEP_ALIVE_INTERVAL = 1000L;

  /**
   * StatusCodes that mean the Server no longer has a usable Session for us, i.e. the Session it
   * would have to be reactivated against is gone or was never activated.
   */
  private static final Predicate<StatusCode> SESSION_ERROR =
      statusCode -> {
        long status = statusCode.value();

        return status == StatusCodes.Bad_SessionClosed
            || status == StatusCodes.Bad_SessionIdInvalid
            || status == StatusCodes.Bad_SessionNotActivated;
      };

  private SessionFsmFactory() {}

  public static SessionFsm newSessionFsm(OpcUaClient client) {
    return newSessionFsm(
        client,
        () ->
            new EndpointConfiguration(
                client.getConfig().getEndpoint(), client.getConfig().getDiscoveryEndpoints()));
  }

  /**
   * Create a {@link SessionFsm} whose CreateSession reads its endpoint from {@code endpoints}.
   *
   * @param client the client the FSM manages a Session for.
   * @param endpoints supplies the endpoint and discovery list to create Sessions with. It is read
   *     once the channel is ready, so a description refreshed while reconnecting is used.
   * @return the new {@link SessionFsm}.
   */
  public static SessionFsm newSessionFsm(
      OpcUaClient client, Supplier<EndpointConfiguration> endpoints) {
    Long instanceId = INSTANCE_ID.incrementAndGet();

    // The state machine leaves an event queued when its executor rejects the step that would
    // process it, so a rejected step goes to a fallback thread instead.
    FsmBuilder<State, Event> builder =
        new FsmBuilder<>(
            SessionFsm.LOGGER_NAME,
            Map.of("instance-id", String.valueOf(instanceId)),
            RejectedExecutionFallback.wrap(client.getTransport().getConfig().getExecutor()),
            instanceId);

    var activeSessionFutureRef = new AtomicReference<CompletableFuture<OpcUaSession>>();

    configureSessionFsm(builder, client, endpoints, activeSessionFutureRef);

    Fsm<State, Event> fsm = builder.build(State.Inactive);

    client.addFaultListener(new SessionFaultListener(fsm));

    return new SessionFsm(
        fsm,
        client.getTransport().getConfig().getExecutor(),
        client.getConfig().getIdentityProvider(),
        activeSessionFutureRef);
  }

  private static void configureSessionFsm(
      FsmBuilder<State, Event> fb,
      OpcUaClient client,
      Supplier<EndpointConfiguration> endpoints,
      AtomicReference<CompletableFuture<OpcUaSession>> activeSessionFutureRef) {
    configureInactiveState(fb, client);
    configureRetryDeclined(fb, client);
    configureCreatingWaitState(fb, client);
    configureCreatingState(fb, client, endpoints);
    configureActivatingState(fb, client);
    configureTransferringState(fb, client);
    configureInitializingState(fb, client);
    configureActiveState(fb, client, activeSessionFutureRef);
    configureChangingIdentityState(fb, client);
    configureClosingState(fb, client);
    configureReactivatingWaitState(fb, client);
    configureReactivatingState(fb, client);
  }

  private static void configureInactiveState(
      FsmBuilder<State, Event> fb, @SuppressWarnings("unused") OpcUaClient client) {

    /* Transitions */

    fb.when(State.Inactive).on(Event.OpenSession.class).transitionTo(State.Creating);

    /* External Transition Actions */

    fb.onTransitionTo(State.Inactive)
        .from(s -> s != State.Inactive)
        .viaAny()
        .execute(FsmContext::processShelvedEvents);

    // Every route a CloseSession takes, shelved or not, ends here.
    fb.onTransitionTo(State.Inactive)
        .from(s -> s != State.Inactive)
        .viaAny()
        .execute(
            ctx -> {
              KEY_SHELVED_CLOSE_SESSION.remove(ctx);
              KEY_SESSION_CHANNEL.remove(ctx);
              KEY_SESSION_CHANNEL_LOST.remove(ctx);
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.Inactive)
        .via(Event.GetSession.class)
        .execute(
            ctx -> {
              Event.GetSession event = (Event.GetSession) ctx.event();

              completeOnExecutor(
                  client,
                  () ->
                      event.future.completeExceptionally(
                          new UaException(StatusCodes.Bad_SessionClosed)));
            });

    fb.onInternalTransition(State.Inactive)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              Event.CloseSession event = (Event.CloseSession) ctx.event();

              completeOnExecutor(client, () -> event.future.complete(Unit.VALUE));
            });

    fb.onInternalTransition(State.Inactive)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionClosed, "session is closed"));
  }

  /**
   * Configure what happens when the client's {@link SessionRetryPolicy} declines to retry a failed
   * attempt: the {@link RetryDeclined} edge each failure state adds takes the attempt to {@link
   * State#Inactive}, and this action ends it there and disconnects the client.
   */
  private static void configureRetryDeclined(FsmBuilder<State, Event> fb, OpcUaClient client) {
    fb.onTransitionTo(State.Inactive)
        .fromAny()
        .via(e -> e instanceof Event.AttemptFailure f && f.retryDeclined)
        .executeFirst(ctx -> handleRetryDeclined(client, ctx));
  }

  private static void configureCreatingWaitState(
      FsmBuilder<State, Event> fb, @SuppressWarnings("unused") OpcUaClient client) {

    /* Transitions */

    fb.when(State.CreatingWait).on(Event.CreatingWaitExpired.class).transitionTo(State.Creating);

    fb.when(State.CreatingWait).on(Event.CloseSession.class).transitionTo(State.Inactive);

    /* External Transition Actions */

    fb.onTransitionTo(State.CreatingWait)
        .from(s -> s != State.CreatingWait)
        .viaAny()
        .execute(FsmContext::processShelvedEvents);

    fb.onTransitionTo(State.CreatingWait)
        .from(s -> s != State.CreatingWait)
        .viaAny()
        .execute(
            ctx -> {
              // KEY_SESSION_CHANNEL stays: it leaves with the Session it belongs to, which an
              // action that runs after this one may still abandon on that channel.
              KEY_SESSION_CHANNEL_LOST.remove(ctx);

              SessionFuture sessionFuture = new SessionFuture();
              KEY_SESSION_FUTURE.set(ctx, sessionFuture);

              Long waitTime = KEY_WAIT_TIME.get(ctx);
              if (waitTime == null) {
                waitTime = 1L;
              } else {
                waitTime = Math.min(MAX_WAIT_SECONDS, waitTime << 1);
              }
              KEY_WAIT_TIME.set(ctx, waitTime);

              ScheduledFuture<?> waitFuture =
                  client
                      .getTransport()
                      .getConfig()
                      .getScheduledExecutor()
                      .schedule(
                          () -> ctx.fireEvent(new Event.CreatingWaitExpired()),
                          waitTime,
                          TimeUnit.SECONDS);
              KEY_WAIT_FUTURE.set(ctx, waitFuture);
            });

    fb.onTransitionFrom(State.CreatingWait)
        .to(State.Inactive)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              ScheduledFuture<?> waitFuture = KEY_WAIT_FUTURE.remove(ctx);
              if (waitFuture != null) {
                waitFuture.cancel(false);
              }

              KEY_WAIT_TIME.remove(ctx);

              handleFailureToOpenSession(
                  client, ctx, new UaException(StatusCodes.Bad_SessionClosed));

              Event.CloseSession event = (Event.CloseSession) ctx.event();

              completeOnExecutor(client, () -> event.future.complete(Unit.VALUE));
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.CreatingWait)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.CreatingWait)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);

    fb.onInternalTransition(State.CreatingWait)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionNotActivated, "session is not active"));
  }

  private static void configureCreatingState(
      FsmBuilder<State, Event> fb, OpcUaClient client, Supplier<EndpointConfiguration> endpoints) {
    /* Transitions */

    fb.when(State.Creating)
        .on(e -> e instanceof Event.CreateSessionSuccess s && s.attempt.isActive())
        .transitionTo(State.Activating);

    fb.addTransition(new RetryDeclined(client, State.Creating, Event.CreateSessionFailure.class));

    fb.when(State.Creating)
        .on(e -> e instanceof Event.CreateSessionFailure f && f.attempt.isActive())
        .transitionTo(State.CreatingWait)
        .executeFirst(
            ctx -> {
              Event.CreateSessionFailure e = (Event.CreateSessionFailure) ctx.event();

              PendingSession pendingSession = e.pendingSession();
              if (pendingSession != null) {
                KEY_PENDING_SESSION.set(ctx, pendingSession);
              }

              notifySessionAttemptFailed(client, ctx, AttemptStep.CREATE_SESSION, e.failure);
              handleFailureToOpenSession(client, ctx, e.failure);
            });

    fb.when(State.Creating)
        .on(Event.CloseSession.class)
        .transitionTo(State.Inactive)
        .guardedBy(ctx -> !isChannelConnected(client));

    /* External Transition Actions */

    fb.onTransitionTo(State.Creating)
        .from(State.Inactive)
        .via(Event.OpenSession.class)
        .execute(
            ctx -> {
              SessionFuture sessionFuture = new SessionFuture();
              KEY_SESSION_FUTURE.set(ctx, sessionFuture);

              handleOpenSessionEvent(ctx);

              startCreateSession(ctx, client, endpoints);
            });

    fb.onTransitionTo(State.Creating)
        .from(State.CreatingWait)
        .via(Event.CreatingWaitExpired.class)
        .execute(ctx -> startCreateSession(ctx, client, endpoints));

    fb.onTransitionFrom(State.Creating)
        .to(s -> s != State.Creating)
        .viaAny()
        .execute(SessionFsmFactory::deactivateSessionAttempt);

    fb.onTransitionFrom(State.Creating)
        .to(State.Inactive)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              try (MDCCloseable ignoredInstanceId = putInstanceId(ctx)) {
                LOGGER.debug(
                    "Skipping shelved CloseSession in Creating: transport channel is not"
                        + " connected");
              }

              completeCloseWithoutCloseSession(ctx, client);
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.Creating)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.Creating)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);

    fb.onInternalTransition(State.Creating)
        .via(Event.CloseSession.class)
        .execute(SessionFsmFactory::shelveCloseSession);

    fb.onInternalTransition(State.Creating)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionNotActivated, "session is not active"));
  }

  private static void configureActivatingState(FsmBuilder<State, Event> fb, OpcUaClient client) {
    /* Transitions */

    fb.when(State.Activating)
        .on(Event.ActivateSessionSuccess.class)
        .transitionTo(State.Transferring);

    fb.addTransition(
        new RetryDeclined(client, State.Activating, Event.ActivateSessionFailure.class));

    fb.when(State.Activating)
        .on(Event.ActivateSessionFailure.class)
        .transitionTo(State.CreatingWait)
        .executeFirst(
            ctx -> {
              Event.ActivateSessionFailure e = (Event.ActivateSessionFailure) ctx.event();

              notifySessionAttemptFailed(client, ctx, AttemptStep.ACTIVATE_SESSION, e.failure);
              handleFailureToOpenSession(client, ctx, e.failure);
            });

    /* External Transition Actions */

    fb.onTransitionTo(State.Activating)
        .from(State.Creating)
        .via(Event.CreateSessionSuccess.class)
        .execute(
            ctx -> {
              Event.CreateSessionSuccess event = (Event.CreateSessionSuccess) ctx.event();

              // Record the Server-side Session on the FSM actor so any later activation, transfer,
              // or initialization failure closes it best-effort via handleFailureToOpenSession.
              // The Session is bound to the channel that carried CreateSession, and its first
              // ActivateSession has to go out on that channel too (Part 4 §5.7.3.1).
              var pendingSession = new PendingSession(event.response, event.attempt.channel());
              KEY_PENDING_SESSION.set(ctx, pendingSession);

              activateSession(
                      ctx,
                      client,
                      pendingSession,
                      event.endpoint,
                      event.clientNonce,
                      event.clientCertificate)
                  .whenComplete(
                      (session, ex) -> {
                        if (session != null) {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(session)) {

                            LOGGER.debug("Session activated: {}", session);
                          }

                          ctx.fireEvent(new Event.ActivateSessionSuccess(session));
                        } else {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId =
                                  putSessionId(event.response.getSessionId())) {

                            LOGGER.debug("ActivateSession failed: {}", ex.getMessage(), ex);
                          }

                          ctx.fireEvent(new Event.ActivateSessionFailure(ex));
                        }
                      });
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.Activating)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.Activating)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);

    fb.onInternalTransition(State.Activating)
        .via(Event.CloseSession.class)
        .execute(SessionFsmFactory::shelveCloseSession);

    fb.onInternalTransition(State.Activating)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionNotActivated, "session is not active"));
  }

  private static void configureTransferringState(FsmBuilder<State, Event> fb, OpcUaClient client) {
    /* Transitions */

    fb.when(State.Transferring)
        .on(Event.TransferSubscriptionsSuccess.class)
        .transitionTo(State.Initializing);

    fb.addTransition(
        new RetryDeclined(client, State.Transferring, Event.TransferSubscriptionsFailure.class));

    fb.when(State.Transferring)
        .on(Event.TransferSubscriptionsFailure.class)
        .transitionTo(State.CreatingWait)
        .executeFirst(
            ctx -> {
              Event.TransferSubscriptionsFailure e =
                  (Event.TransferSubscriptionsFailure) ctx.event();

              notifySessionAttemptFailed(
                  client, ctx, AttemptStep.TRANSFER_SUBSCRIPTIONS, e.failure);
              handleFailureToOpenSession(client, ctx, e.failure);
            });

    /* External Transition Actions */

    fb.onTransitionTo(State.Transferring)
        .from(State.Activating)
        .via(Event.ActivateSessionSuccess.class)
        .execute(
            ctx -> {
              Event.ActivateSessionSuccess event = (Event.ActivateSessionSuccess) ctx.event();

              transferSubscriptions(ctx, client, event.session)
                  .whenComplete(
                      (u, ex) -> {
                        if (u != null) {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(event.session)) {

                            LOGGER.debug("TransferSubscriptions succeeded");
                          }

                          ctx.fireEvent(new Event.TransferSubscriptionsSuccess(event.session));
                        } else {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(event.session)) {

                            LOGGER.debug("TransferSubscriptions failed: {}", ex.getMessage(), ex);
                          }

                          ctx.fireEvent(new Event.TransferSubscriptionsFailure(ex));
                        }
                      });
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.Transferring)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.Transferring)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);

    fb.onInternalTransition(State.Transferring)
        .via(Event.CloseSession.class)
        .execute(SessionFsmFactory::shelveCloseSession);

    fb.onInternalTransition(State.Transferring)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionNotActivated, "session is not active"));
  }

  private static void configureInitializingState(FsmBuilder<State, Event> fb, OpcUaClient client) {
    /* Transitions */

    fb.when(State.Initializing).on(Event.InitializeSuccess.class).transitionTo(State.Active);

    fb.addTransition(new RetryDeclined(client, State.Initializing, Event.InitializeFailure.class));

    fb.when(State.Initializing)
        .on(Event.InitializeFailure.class)
        .transitionTo(State.CreatingWait)
        .executeFirst(
            ctx -> {
              Event.InitializeFailure e = (Event.InitializeFailure) ctx.event();

              notifySessionAttemptFailed(client, ctx, AttemptStep.INITIALIZE, e.failure);
              handleFailureToOpenSession(client, ctx, e.failure);
            });

    /* External Transition Actions */

    fb.onTransitionTo(State.Initializing)
        .from(State.Transferring)
        .via(Event.TransferSubscriptionsSuccess.class)
        .execute(
            ctx -> {
              Event.TransferSubscriptionsSuccess event =
                  (Event.TransferSubscriptionsSuccess) ctx.event();

              OpcUaSession session = event.session;

              initialize(ctx, client, session)
                  .whenComplete(
                      (u, ex) -> {
                        if (u != null) {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(session)) {

                            LOGGER.debug("Initialization succeeded: {}", session);
                          }

                          ctx.fireEvent(new Event.InitializeSuccess(session));
                        } else {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(session)) {

                            LOGGER.warn("Initialization failed: {}", session, ex);
                          }

                          ctx.fireEvent(new Event.InitializeFailure(ex));
                        }
                      });
            });

    fb.onTransitionTo(State.Initializing)
        .from(State.Reactivating)
        .via(Event.ReactivateSessionSuccess.class)
        .execute(
            ctx -> {
              Event.ReactivateSessionSuccess event = (Event.ReactivateSessionSuccess) ctx.event();

              // A successful ActivateSession binds the Session to the channel that carried it.
              setSessionChannel(ctx, event.attempt.channel());

              OpcUaSession session = event.session;

              initialize(ctx, client, session)
                  .whenComplete(
                      (u, ex) -> {
                        if (u != null) {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(session)) {

                            LOGGER.debug("Initialization succeeded: {}", session);
                          }

                          ctx.fireEvent(new Event.InitializeSuccess(session));
                        } else {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(session)) {

                            LOGGER.warn("Initialization failed: {}", session, ex);
                          }

                          ctx.fireEvent(new Event.InitializeFailure(ex));
                        }
                      });
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.Initializing)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.Initializing)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);

    fb.onInternalTransition(State.Initializing)
        .via(Event.CloseSession.class)
        .execute(SessionFsmFactory::shelveCloseSession);

    fb.onInternalTransition(State.Initializing)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionNotActivated, "session is not active"));
  }

  private static void configureActiveState(
      FsmBuilder<State, Event> fb,
      OpcUaClient client,
      AtomicReference<CompletableFuture<OpcUaSession>> activeSessionFutureRef) {
    /* Transitions */

    fb.when(State.Active).on(Event.ChangeIdentity.class).transitionTo(State.ChangingIdentity);

    fb.when(State.Active)
        .on(Event.CloseSession.class)
        .transitionTo(State.Closing)
        .guardedBy(ctx -> canCloseSession(ctx, client));

    fb.when(State.Active).on(Event.CloseSession.class).transitionTo(State.Inactive);

    fb.when(State.Active)
        .on(
            e ->
                e.getClass() == Event.KeepAliveFailure.class
                    || e.getClass() == Event.ConnectionLost.class)
        .transitionTo(State.ReactivatingWait);

    fb.addTransition(new SessionFault(State.Active));

    /* External Transition Actions */

    fb.onTransitionTo(State.Active)
        .from(State.Initializing)
        .via(Event.InitializeSuccess.class)
        .execute(
            ctx -> {
              Event.InitializeSuccess event = (Event.InitializeSuccess) ctx.event();

              // reset the wait time
              KEY_WAIT_TIME.remove(ctx);

              // The Server is free to revise the requested session timeout downwards, and it
              // terminates the Session if the Client issues no request within the revised
              // interval (Part 4 §5.7.2.2). Keep-alives scheduled from the configured interval
              // alone would let the Session expire between them, so bound the interval at half
              // the revised timeout, leaving room for one keep-alive to be missed. The clamp only
              // ever lowers the interval; a configured value that is already safe is untouched.
              long configuredInterval = client.getConfig().getKeepAliveInterval().longValue();
              long revisedTimeout = event.session.getSessionTimeout().longValue();

              long keepAliveInterval =
                  Math.min(
                      configuredInterval, Math.max(MIN_KEEP_ALIVE_INTERVAL, revisedTimeout / 2));

              if (keepAliveInterval != configuredInterval) {
                try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                    MDCCloseable ignoredSessionId = putSessionId(event.session)) {

                  LOGGER.warn(
                      "Server revised the session timeout to {}ms; the configured keep-alive"
                          + " interval of {}ms leaves too little margin before the Session"
                          + " expires, using {}ms instead.",
                      revisedTimeout,
                      configuredInterval,
                      keepAliveInterval);
                }
              }

              // A new counter instance per epoch, so a keep-alive sent on a previous epoch can
              // recognize that the one it captured is no longer the current one.
              KEY_KEEP_ALIVE_FAILURE_COUNT.set(ctx, new AtomicLong(0L));

              ScheduledFuture<?> scheduledFuture =
                  client
                      .getTransport()
                      .getConfig()
                      .getScheduledExecutor()
                      .scheduleWithFixedDelay(
                          () -> ctx.fireEvent(new Event.KeepAlive(event.session)),
                          keepAliveInterval,
                          keepAliveInterval,
                          TimeUnit.MILLISECONDS);
              KEY_KEEP_ALIVE_SCHEDULED_FUTURE.set(ctx, scheduledFuture);

              KEY_SESSION.set(ctx, event.session);

              // The Session is established; it's reachable via KEY_SESSION from here on. A new
              // Session stays bound to the channel that carried its CreateSession and its first
              // ActivateSession.
              PendingSession pendingSession = KEY_PENDING_SESSION.remove(ctx);
              if (pendingSession != null) {
                setSessionChannel(ctx, pendingSession.channel());
              }

              SessionFuture sessionFuture = KEY_SESSION_FUTURE.get(ctx);

              KEY_SESSION_CHANNEL_LOST.remove(ctx);

              OpcClientTransport transport = client.getTransport();

              if (transport instanceof ChannelStateObservable observable) {
                ChannelStateObservable.TransitionListener listener =
                    connected -> {
                      if (!connected) {
                        try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                            MDCCloseable ignoredSessionId = putSessionId(event.session)) {
                          LOGGER.debug("Client transport reported connection lost");
                        }

                        ctx.fireEvent(new Event.ConnectionLost());
                      }
                    };

                observable.addTransitionListener(listener);
                KEY_CHANNEL_STATE_TRANSITION_LISTENER.set(ctx, listener);
              }

              // Check for channel loss only after registering the TransitionListener above, so a
              // drop cannot slip between the liveness check and listener registration.
              if (transport instanceof ChannelBoundTransport) {
                Channel sessionChannel = KEY_SESSION_CHANNEL.get(ctx);
                if (sessionChannel == null || !sessionChannel.isActive()) {
                  KEY_SESSION_CHANNEL.remove(ctx);
                  KEY_SESSION_CHANNEL_LOST.set(ctx, Boolean.TRUE);
                }
              } else if (transport instanceof CurrentChannelProvider channelProvider) {
                // Best effort for a transport that doesn't report which channel carried the
                // activation: take the channel it has now as the Session's.
                Channel currentChannel = channelProvider.getCurrentChannel();
                if (currentChannel != null && currentChannel.isActive()) {
                  KEY_SESSION_CHANNEL.set(ctx, currentChannel);
                } else {
                  KEY_SESSION_CHANNEL.remove(ctx);
                  KEY_SESSION_CHANNEL_LOST.set(ctx, Boolean.TRUE);
                }
              } else if (transport instanceof ChannelStateObservable observable
                  && observable.getChannelState()
                      != ChannelStateObservable.ChannelState.CONNECTED) {
                KEY_SESSION_CHANNEL_LOST.set(ctx, Boolean.TRUE);
              }

              if (transport instanceof ChannelStateObservable
                  && Boolean.TRUE.equals(KEY_SESSION_CHANNEL_LOST.get(ctx))) {
                // If the channel went inactive between the SecureChannel handshake and registering
                // the listener above, the transport already emitted connected=false before the
                // listener was attached. Fire ConnectionLost synthetically so recovery starts
                // immediately instead of waiting for the next request or keep-alive to fail.
                ctx.fireEvent(new Event.ConnectionLost());
              }

              completeOnExecutor(client, () -> sessionFuture.future.complete(event.session));
            });

    fb.onTransitionTo(State.Active)
        .from(State.Initializing)
        .via(Event.InitializeSuccess.class)
        .execute(FsmContext::processShelvedEvents);

    // Tear down keep-alives and transport listener only when leaving the active session pair
    // {Active, ChangingIdentity}, not when transitioning between them.
    fb.onTransitionFrom(SessionFsmFactory::isSessionActive)
        .to(s -> !isSessionActive(s))
        .viaAny()
        .execute(
            ctx -> {
              activeSessionFutureRef.set(null);

              ScheduledFuture<?> scheduledFuture = KEY_KEEP_ALIVE_SCHEDULED_FUTURE.remove(ctx);

              if (scheduledFuture != null) {
                scheduledFuture.cancel(false);
              }

              ChannelStateObservable.TransitionListener transitionListener =
                  KEY_CHANNEL_STATE_TRANSITION_LISTENER.remove(ctx);

              if (transitionListener != null
                  && client.getTransport() instanceof ChannelStateObservable observable) {
                observable.removeTransitionListener(transitionListener);
              }
            });

    // onSessionActive() callbacks: fired only when entering Active from outside {Active,
    // ChangingIdentity}.
    fb.onTransitionTo(State.Active)
        .from(s -> !isSessionActive(s))
        .viaAny()
        .execute(
            ctx -> {
              SessionFuture sf = KEY_SESSION_FUTURE.get(ctx);
              activeSessionFutureRef.set(sf != null ? sf.future : null);

              OpcUaSession session = KEY_SESSION.get(ctx);

              notifySessionActivityListeners(ctx, listener -> listener.onSessionActive(session));
            });

    // onSessionInactive() callbacks: fired only when leaving {Active, ChangingIdentity}.
    fb.onTransitionFrom(SessionFsmFactory::isSessionActive)
        .to(s -> !isSessionActive(s))
        .viaAny()
        .execute(
            ctx -> {
              OpcUaSession session = KEY_SESSION.get(ctx);

              notifySessionActivityListeners(ctx, listener -> listener.onSessionInactive(session));
            });

    fb.onTransitionFrom(SessionFsmFactory::isSessionActive)
        .to(State.ReactivatingWait)
        .via(Event.ConnectionLost.class)
        .execute(
            ctx -> {
              KEY_SESSION_CHANNEL.remove(ctx);
              KEY_SESSION_CHANNEL_LOST.set(ctx, Boolean.TRUE);
            });

    // Registered after onSessionInactive() so listeners still receive the departing Session.
    fb.onTransitionFrom(State.Active)
        .to(State.Inactive)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              OpcUaSession session = KEY_SESSION.remove(ctx);

              try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                  MDCCloseable ignoredSessionId = session != null ? putSessionId(session) : null) {

                LOGGER.debug(
                    "Skipping CloseSession for {}: Session's SecureChannel is no longer available",
                    session != null ? session.getSessionId() : null);
              }

              Event.CloseSession event = (Event.CloseSession) ctx.event();

              completeOnExecutor(client, () -> event.future.complete(Unit.VALUE));
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.Active)
        .via(Event.KeepAlive.class)
        .execute(ctx -> handleKeepAliveEvent(client, ctx));

    fb.onInternalTransition(State.Active)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.Active)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);
  }

  private static void configureChangingIdentityState(
      FsmBuilder<State, Event> fb, OpcUaClient client) {

    /* Transitions */

    fb.when(State.ChangingIdentity)
        .on(e -> e instanceof Event.ChangeIdentitySuccess s && s.attempt.isActive())
        .transitionTo(State.Active);

    fb.when(State.ChangingIdentity)
        .on(
            e ->
                e instanceof Event.ChangeIdentityFailure f
                    && f.attempt.isActive()
                    && !f.recoverSession)
        .transitionTo(State.Active);

    fb.when(State.ChangingIdentity)
        .on(
            e ->
                e instanceof Event.ChangeIdentityFailure f
                    && f.attempt.isActive()
                    && f.recoverSession
                    && isTransportDisconnectedForGood(client))
        .transitionTo(State.Inactive);

    fb.when(State.ChangingIdentity)
        .on(
            e ->
                e instanceof Event.ChangeIdentityFailure f
                    && f.attempt.isActive()
                    && f.recoverSession)
        .transitionTo(State.CreatingWait);

    fb.when(State.ChangingIdentity)
        .on(Event.CloseSession.class)
        .transitionTo(State.Closing)
        .guardedBy(ctx -> canCloseSession(ctx, client));

    fb.when(State.ChangingIdentity).on(Event.CloseSession.class).transitionTo(State.Inactive);

    fb.when(State.ChangingIdentity)
        .on(
            e ->
                e.getClass() == Event.KeepAliveFailure.class
                    || e.getClass() == Event.ConnectionLost.class)
        .transitionTo(State.ReactivatingWait);

    fb.addTransition(new SessionFault(State.ChangingIdentity));

    /* External Transition Actions */

    fb.onTransitionTo(State.ChangingIdentity)
        .from(State.Active)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx -> {
              Event.ChangeIdentity event = (Event.ChangeIdentity) ctx.event();
              var attempt = new SessionFsm.ChangeIdentityAttempt(event);
              KEY_CHANGE_IDENTITY_ATTEMPT.set(ctx, attempt);

              OpcUaSession session = KEY_SESSION.get(ctx);
              assert session != null;

              IdentityProvider currentProvider = getIdentityProvider(ctx, client);

              startChangeIdentity(ctx, client, session, currentProvider, attempt);
            });

    fb.onTransitionFrom(State.ChangingIdentity)
        .to(State.Active)
        .via(Event.ChangeIdentitySuccess.class)
        .execute(
            ctx -> {
              Event.ChangeIdentitySuccess event = (Event.ChangeIdentitySuccess) ctx.event();
              event.attempt.deactivate();
              KEY_CHANGE_IDENTITY_ATTEMPT.remove(ctx);

              KEY_IDENTITY_PROVIDER.set(ctx, event.attempt.event.identityProvider);

              OpcUaSession session = event.session;
              session.setLastActivateSessionServiceResult(event.serviceResult);
              session.setServerNonce(event.serverNonce);

              if (event.receiverEphemeralPublicKey != null
                  && event.receiverEphemeralPublicKey.isNotNull()) {
                session.setUserTokenReceiverEphemeralPublicKey(
                    event.receiverEphemeralPublicKey, event.receiverEphemeralPublicKeyPolicy);
              } else {
                session.clearUserTokenReceiverEphemeralPublicKey();
              }

              notifySessionActivityListeners(
                  ctx, listener -> listener.onSessionIdentityChanged(session));

              completeOnExecutor(client, () -> event.attempt.event.future.complete(session));
            });

    fb.onTransitionFrom(State.ChangingIdentity)
        .to(State.Active)
        .via(Event.ChangeIdentityFailure.class)
        .execute(
            ctx -> {
              Event.ChangeIdentityFailure event = (Event.ChangeIdentityFailure) ctx.event();
              event.attempt.deactivate();
              KEY_CHANGE_IDENTITY_ATTEMPT.remove(ctx);

              completeOnExecutor(
                  client, () -> event.attempt.event.future.completeExceptionally(event.failure));
            });

    fb.onTransitionFrom(State.ChangingIdentity)
        .to(State.Inactive)
        .via(Event.ChangeIdentityFailure.class)
        .execute(
            ctx -> {
              Event.ChangeIdentityFailure event = (Event.ChangeIdentityFailure) ctx.event();
              event.attempt.deactivate();
              KEY_CHANGE_IDENTITY_ATTEMPT.remove(ctx);
              KEY_WAIT_TIME.remove(ctx);
              KEY_SESSION.remove(ctx);
              KEY_SESSION_FUTURE.remove(ctx);

              completeOnExecutor(
                  client, () -> event.attempt.event.future.completeExceptionally(event.failure));
            });

    fb.onTransitionFrom(State.ChangingIdentity)
        .to(State.CreatingWait)
        .via(Event.ChangeIdentityFailure.class)
        .execute(
            ctx -> {
              Event.ChangeIdentityFailure event = (Event.ChangeIdentityFailure) ctx.event();
              event.attempt.deactivate();
              KEY_CHANGE_IDENTITY_ATTEMPT.remove(ctx);
              KEY_WAIT_TIME.remove(ctx);

              // Registered after onSessionInactive(), so listeners already received the departing
              // Session. Abandon it best-effort without deleting Subscriptions so the replacement
              // Session created under the retained provider can transfer them.
              abandonEstablishedSession(ctx, client);

              completeOnExecutor(
                  client, () -> event.attempt.event.future.completeExceptionally(event.failure));
            });

    fb.onTransitionFrom(State.ChangingIdentity)
        .to(State.Closing)
        .via(Event.CloseSession.class)
        .execute(
            ctx ->
                abortChangeIdentity(
                    client,
                    ctx,
                    new UaException(
                        StatusCodes.Bad_SessionClosed, "session closed while changing identity")));

    fb.onTransitionFrom(State.ChangingIdentity)
        .to(State.Inactive)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              abortChangeIdentity(
                  client,
                  ctx,
                  new UaException(
                      StatusCodes.Bad_SessionClosed, "session closed while changing identity"));

              OpcUaSession session = KEY_SESSION.remove(ctx);
              KEY_SESSION_FUTURE.remove(ctx);

              try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                  MDCCloseable ignoredSessionId = session != null ? putSessionId(session) : null) {

                LOGGER.debug(
                    "Skipping CloseSession for {}: Session's SecureChannel is no longer available",
                    session != null ? session.getSessionId() : null);
              }

              Event.CloseSession event = (Event.CloseSession) ctx.event();

              completeOnExecutor(client, () -> event.future.complete(Unit.VALUE));
            });

    fb.onTransitionFrom(State.ChangingIdentity)
        .to(State.ReactivatingWait)
        .viaAny()
        .execute(
            ctx -> {
              UaException failure;
              if (ctx.event() instanceof Event.ServiceFault fault) {
                failure =
                    new UaException(
                        fault.statusCode, "session service fault while changing identity");
              } else if (ctx.event() instanceof Event.KeepAliveFailure) {
                failure =
                    new UaException(
                        StatusCodes.Bad_ConnectionClosed,
                        "keep-alive failed while changing identity");
              } else {
                failure =
                    new UaException(
                        StatusCodes.Bad_ConnectionClosed,
                        "connection lost while changing identity");
              }

              abortChangeIdentity(client, ctx, failure);
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.ChangingIdentity)
        .via(e -> e instanceof Event.ChangeIdentityPreNegotiationSuccess s && s.attempt.isActive())
        .execute(
            ctx -> {
              Event.ChangeIdentityPreNegotiationSuccess event =
                  (Event.ChangeIdentityPreNegotiationSuccess) ctx.event();

              // Commit step 1's rotated serverNonce and negotiated EphemeralKey on the FSM actor
              // while this attempt still owns the Session, so a delayed completion after an abort
              // cannot overwrite a recovered Session's state.
              event.session.setServerNonce(event.serverNonce);
              event.session.setUserTokenReceiverEphemeralPublicKey(
                  event.receiverEphemeralPublicKey, event.targetEnhancedPolicy);

              sendChangeIdentityActivateSession(
                  ctx,
                  client,
                  event.session,
                  event.endpoint,
                  Optional.ofNullable(event.currentEnhancedPolicy),
                  event.attempt,
                  event.serverNonce,
                  Optional.of(event.targetEnhancedPolicy),
                  Optional.of(event.receiverEphemeralPublicKey));
            });

    fb.onInternalTransition(State.ChangingIdentity)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client,
                    ctx,
                    StatusCodes.Bad_InvalidState,
                    "identity change already in progress"));

    fb.onInternalTransition(State.ChangingIdentity)
        .via(Event.KeepAlive.class)
        .execute(ctx -> handleKeepAliveEvent(client, ctx));

    fb.onInternalTransition(State.ChangingIdentity)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.ChangingIdentity)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);
  }

  private static void configureClosingState(FsmBuilder<State, Event> fb, OpcUaClient client) {
    /* Transitions */

    fb.when(State.Closing).on(Event.CloseSessionSuccess.class).transitionTo(State.Inactive);

    /* External Transition Actions */

    fb.onTransitionTo(State.Closing)
        .from(s -> s == State.Active || s == State.ChangingIdentity || s == State.ReactivatingWait)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              SessionFsm.CloseFuture closeFuture = new SessionFsm.CloseFuture();
              KEY_CLOSE_FUTURE.set(ctx, closeFuture);

              Event.CloseSession closeSession = (Event.CloseSession) ctx.event();
              complete(closeSession.future).with(closeFuture.future);

              OpcUaSession session = KEY_SESSION.get(ctx);
              Channel sessionChannel = KEY_SESSION_CHANNEL.get(ctx);

              closeSession(ctx, client, session, sessionChannel)
                  .whenComplete(
                      (u, ex) -> {
                        try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                            MDCCloseable ignoredSessionId = putSessionId(session)) {

                          if (u != null) {
                            LOGGER.debug("Session closed: {}", session);
                          } else {
                            LOGGER.debug("CloseSession failed: {}", ex.getMessage(), ex);
                          }
                        }

                        ctx.fireEvent(new Event.CloseSessionSuccess());
                      });
            });

    fb.onTransitionFrom(State.Closing)
        .to(State.Inactive)
        .via(Event.CloseSessionSuccess.class)
        .execute(
            ctx -> {
              KEY_SESSION.remove(ctx);

              SessionFsm.CloseFuture closeFuture = KEY_CLOSE_FUTURE.get(ctx);

              if (closeFuture != null) {
                completeOnExecutor(client, () -> closeFuture.future.complete(Unit.VALUE));
              }
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.Closing)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              Event.CloseSession event = (Event.CloseSession) ctx.event();

              SessionFsm.CloseFuture closeFuture = KEY_CLOSE_FUTURE.get(ctx);

              if (closeFuture != null) {
                complete(event.future).with(closeFuture.future);
              }
            });

    fb.onInternalTransition(State.Closing)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionClosed, "session is closing"));

    fb.onInternalTransition(State.Closing)
        .via(
            e ->
                e.getClass() != Event.CloseSession.class
                    && e.getClass() != Event.ChangeIdentity.class
                    && e.getClass() != Event.ChangeIdentityPreNegotiationSuccess.class
                    && e.getClass() != Event.ChangeIdentitySuccess.class
                    && e.getClass() != Event.ChangeIdentityFailure.class)
        .execute(ctx -> ctx.shelveEvent(ctx.event()));
  }

  private static void configureReactivatingWaitState(
      FsmBuilder<State, Event> fb, OpcUaClient client) {

    fb.when(State.ReactivatingWait)
        .on(Event.ReactivatingWaitExpired.class)
        .transitionTo(State.Reactivating);

    fb.when(State.ReactivatingWait)
        .on(Event.CloseSession.class)
        .transitionTo(State.Closing)
        .guardedBy(ctx -> canCloseSession(ctx, client));

    fb.when(State.ReactivatingWait).on(Event.CloseSession.class).transitionTo(State.Inactive);

    fb.onTransitionTo(State.ReactivatingWait)
        .from(s -> s != State.ReactivatingWait)
        .viaAny()
        .execute(FsmContext::processShelvedEvents);

    fb.onTransitionTo(State.ReactivatingWait)
        .from(s -> s != State.ReactivatingWait)
        .viaAny()
        .execute(
            ctx -> {
              SessionFuture sessionFuture = new SessionFuture();
              KEY_SESSION_FUTURE.set(ctx, sessionFuture);

              Long waitTime = KEY_WAIT_TIME.get(ctx);
              if (waitTime == null) {
                waitTime = 1L;
              } else {
                waitTime = Math.min(MAX_WAIT_SECONDS, waitTime << 1);
              }
              KEY_WAIT_TIME.set(ctx, waitTime);

              ScheduledFuture<?> waitFuture =
                  client
                      .getTransport()
                      .getConfig()
                      .getScheduledExecutor()
                      .schedule(
                          () -> ctx.fireEvent(new Event.ReactivatingWaitExpired()),
                          waitTime,
                          TimeUnit.SECONDS);
              KEY_WAIT_FUTURE.set(ctx, waitFuture);
            });

    fb.onTransitionFrom(State.ReactivatingWait)
        .to(s -> s == State.Closing || s == State.Inactive)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              ScheduledFuture<?> waitFuture = KEY_WAIT_FUTURE.remove(ctx);
              if (waitFuture != null) {
                waitFuture.cancel(false);
              }

              KEY_WAIT_TIME.remove(ctx);

              handleFailureToOpenSession(
                  client, ctx, new UaException(StatusCodes.Bad_SessionClosed));
            });

    fb.onTransitionFrom(State.ReactivatingWait)
        .to(State.Inactive)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              OpcUaSession session = KEY_SESSION.remove(ctx);

              try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                  MDCCloseable ignoredSessionId = session != null ? putSessionId(session) : null) {

                LOGGER.debug(
                    "Skipping CloseSession for {}: Session's SecureChannel is no longer available",
                    session != null ? session.getSessionId() : null);
              }

              Event.CloseSession event = (Event.CloseSession) ctx.event();

              completeOnExecutor(client, () -> event.future.complete(Unit.VALUE));
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.ReactivatingWait)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.ReactivatingWait)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);

    fb.onInternalTransition(State.ReactivatingWait)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionNotActivated, "session is not active"));
  }

  private static void configureReactivatingState(FsmBuilder<State, Event> fb, OpcUaClient client) {
    Predicate<Event> isReactivateSessionFailure =
        e -> e instanceof Event.ReactivateSessionFailure f && f.attempt.isActive();

    // Part 4 §6.7: a Client shall create a new Session if ActivateSession fails. Escalate on the
    // StatusCode rather than the exception type so that a Server reporting a definitive
    // session-level error with a channel-level Error message instead of an application-level
    // ServiceFault - the same defective behavior guarded against on the transfer path below -
    // escalates as well. Failures that carry no such StatusCode, e.g. Bad_Timeout or
    // Bad_ConnectionClosed, are connectivity problems; Part 4 §5.7.2.1 says to keep trying to
    // reactivate over a new connection, so those stay on the ReactivatingWait retry loop.
    Predicate<Event> isReactivateSessionFailureFatal =
        isReactivateSessionFailure.and(
            e -> {
              Event.ReactivateSessionFailure event = (Event.ReactivateSessionFailure) e;
              return UaException.extract(event.failure)
                  .map(
                      ex ->
                          ex instanceof UaServiceFaultException
                              || SESSION_ERROR.test(ex.getStatusCode()))
                  .orElse(false);
            });

    // Neither retrying the reactivation nor creating a new Session can succeed while the transport
    // is disconnected for good, and both routes retry indefinitely, so this has to be evaluated
    // before the escalation to CreatingWait below. A failure the SessionRetryPolicy declined takes
    // its own edge to Inactive, and is excluded so this edge's actions can't also run on it.
    Predicate<Event> isReactivateSessionFailureTerminal =
        isReactivateSessionFailure
            .and(e -> !((Event.ReactivateSessionFailure) e).retryDeclined)
            .and(e -> isTransportDisconnectedForGood(client));

    fb.when(State.Reactivating)
        .on(isReactivateSessionFailureTerminal)
        .transitionTo(State.Inactive)
        .executeFirst(
            ctx -> {
              KEY_WAIT_TIME.remove(ctx);

              Event.ReactivateSessionFailure e = (Event.ReactivateSessionFailure) ctx.event();

              OpcUaSession session = KEY_SESSION.remove(ctx);

              try (MDCCloseable ignoredInstanceId = putInstanceId(ctx)) {
                LOGGER.warn(
                    "Transport is disconnected and will not reconnect on its own; abandoning"
                        + " Session {}.",
                    session != null ? session.getSessionId() : null);
              }

              // The Session can't be closed on the Server without a channel to send the request
              // over; it is left to expire when the Session timeout elapses (Part 4 §5.6.2).
              handleFailureToOpenSession(client, ctx, e.failure);

              // Not reported to onSessionAttemptFailed(): no attempt follows, and only the
              // application disconnecting the transport gets the FSM here.
            });

    fb.addTransition(
        new RetryDeclined(client, State.Reactivating, Event.ReactivateSessionFailure.class));

    fb.when(State.Reactivating)
        .on(isReactivateSessionFailureFatal)
        .transitionTo(State.CreatingWait)
        .executeFirst(
            ctx -> {
              KEY_WAIT_TIME.remove(ctx);

              Event.ReactivateSessionFailure e = (Event.ReactivateSessionFailure) ctx.event();

              notifySessionAttemptFailed(client, ctx, AttemptStep.REACTIVATE_SESSION, e.failure);
              handleFailureToOpenSession(client, ctx, e.failure);

              // Reactivation is being abandoned in favor of creating a new Session. The old one may
              // still exist on the Server (the fault might have been e.g.
              // Bad_IdentityTokenRejected rather than Bad_SessionIdInvalid), so close it
              // best-effort without deleting its Subscriptions: the replacement Session will try
              // to transfer them. A fault in response to this is expected and ignored.
              abandonEstablishedSession(ctx, client);
            });

    // If reactivating fails for any other reason, move back to ReactivatingWait and keep trying to
    // reactivate
    fb.when(State.Reactivating)
        .on(isReactivateSessionFailure)
        .transitionTo(State.ReactivatingWait)
        .executeFirst(
            ctx -> {
              Event.ReactivateSessionFailure e = (Event.ReactivateSessionFailure) ctx.event();

              notifySessionAttemptFailed(client, ctx, AttemptStep.REACTIVATE_SESSION, e.failure);
              handleFailureToOpenSession(client, ctx, e.failure);
            });

    fb.when(State.Reactivating)
        .on(e -> e instanceof Event.ReactivateSessionSuccess s && s.attempt.isActive())
        .transitionTo(State.Initializing);

    fb.when(State.Reactivating)
        .on(Event.CloseSession.class)
        .transitionTo(State.Inactive)
        .guardedBy(ctx -> !canCloseSession(ctx, client));

    fb.onTransitionTo(State.Reactivating)
        .from(State.ReactivatingWait)
        .via(Event.ReactivatingWaitExpired.class)
        .execute(
            ctx -> {
              OpcUaSession currentSession = KEY_SESSION.get(ctx);
              var attempt = new SessionFsm.SessionAttempt();
              KEY_SESSION_ATTEMPT.set(ctx, attempt);

              reactivateSession(ctx, client, attempt)
                  .whenComplete(
                      (session, ex) -> {
                        if (!attempt.isActive()) {
                          return;
                        }

                        if (session != null) {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(session)) {

                            LOGGER.debug("Session reactivated: {}", session);
                          }

                          ctx.fireEvent(new Event.ReactivateSessionSuccess(attempt, session));
                        } else {
                          try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                              MDCCloseable ignoredSessionId = putSessionId(currentSession)) {

                            LOGGER.debug("Reactivation failed: {}", ex.getMessage(), ex);
                          }

                          ctx.fireEvent(new Event.ReactivateSessionFailure(attempt, ex));
                        }
                      });
            });

    fb.onTransitionFrom(State.Reactivating)
        .to(s -> s != State.Reactivating)
        .viaAny()
        .execute(SessionFsmFactory::deactivateSessionAttempt);

    fb.onTransitionFrom(State.Reactivating)
        .to(State.Inactive)
        .via(Event.CloseSession.class)
        .execute(
            ctx -> {
              OpcUaSession session = KEY_SESSION.remove(ctx);

              try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                  MDCCloseable ignoredSessionId = session != null ? putSessionId(session) : null) {

                LOGGER.debug(
                    "Skipping CloseSession for {}: Session's SecureChannel is no longer available",
                    session != null ? session.getSessionId() : null);
              }

              completeCloseWithoutCloseSession(ctx, client);
            });

    /* Internal Transition Actions */

    fb.onInternalTransition(State.Reactivating)
        .via(Event.GetSession.class)
        .execute(SessionFsmFactory::handleGetSessionEvent);

    fb.onInternalTransition(State.Reactivating)
        .via(Event.OpenSession.class)
        .execute(SessionFsmFactory::handleOpenSessionEvent);

    fb.onInternalTransition(State.Reactivating)
        .via(Event.CloseSession.class)
        .execute(SessionFsmFactory::shelveCloseSession);

    fb.onInternalTransition(State.Reactivating)
        .via(Event.ChangeIdentity.class)
        .execute(
            ctx ->
                failChangeIdentity(
                    client, ctx, StatusCodes.Bad_SessionNotActivated, "session is not active"));
  }

  private static boolean isSessionActive(State state) {
    return state == State.Active || state == State.ChangingIdentity;
  }

  private static IdentityProvider getIdentityProvider(
      FsmContext<State, Event> ctx, OpcUaClient client) {
    IdentityProvider identityProvider = KEY_IDENTITY_PROVIDER.get(ctx);
    return identityProvider != null ? identityProvider : client.getConfig().getIdentityProvider();
  }

  private static void failChangeIdentity(
      OpcUaClient client, ActionContext<State, Event> ctx, long statusCode, String message) {
    Event.ChangeIdentity event = (Event.ChangeIdentity) ctx.event();

    completeOnExecutor(
        client, () -> event.future.completeExceptionally(new UaException(statusCode, message)));
  }

  private static void completeCloseWithoutCloseSession(
      ActionContext<State, Event> ctx, OpcUaClient client) {

    KEY_WAIT_TIME.remove(ctx);
    KEY_WAIT_FUTURE.remove(ctx);

    handleFailureToOpenSession(client, ctx, new UaException(StatusCodes.Bad_SessionClosed));

    Event.CloseSession event = (Event.CloseSession) ctx.event();

    completeOnExecutor(client, () -> event.future.complete(Unit.VALUE));
  }

  private static void deactivateSessionAttempt(ActionContext<State, Event> ctx) {
    SessionFsm.SessionAttempt attempt = KEY_SESSION_ATTEMPT.remove(ctx);
    if (attempt != null) {
      attempt.deactivate();
    }
  }

  private static void abortChangeIdentity(
      OpcUaClient client, ActionContext<State, Event> ctx, UaException failure) {
    SessionFsm.ChangeIdentityAttempt attempt = KEY_CHANGE_IDENTITY_ATTEMPT.remove(ctx);
    if (attempt != null && attempt.deactivate()) {
      completeOnExecutor(client, () -> attempt.event.future.completeExceptionally(failure));
    }
  }

  private static void handleKeepAliveEvent(OpcUaClient client, ActionContext<State, Event> ctx) {
    Event.KeepAlive event = (Event.KeepAlive) ctx.event();

    // Capture the counter belonging to the epoch this keep-alive is sent on. Leaving the active
    // session states cancels the scheduling of new keep-alives but does not cancel one that has
    // already been sent, and the Event.ServiceFault route leaves without taking the channel down,
    // so the request below can still be pending when the Session is re-activated (Part 4 §5.6.3)
    // and complete against a later epoch.
    AtomicLong failureCount = KEY_KEEP_ALIVE_FAILURE_COUNT.get(ctx);

    sendKeepAlive(client, event.session)
        .whenComplete(
            (response, ex) -> {
              if (!isSessionActive(ctx.currentState())
                  || KEY_SESSION.get(ctx) != event.session
                  || KEY_KEEP_ALIVE_FAILURE_COUNT.get(ctx) != failureCount) {

                // The epoch this keep-alive was sent on is over; whatever it observed is
                // no longer relevant to the Session the FSM has now.
                return;
              }

              if (response != null) {
                DataValue[] results = response.getResults();

                if (results != null && results.length > 0) {
                  Object value = results[0].value().value();
                  if (value instanceof Integer i) {
                    ServerState state = ServerState.from(i);

                    try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                        MDCCloseable ignoredSessionId = putSessionId(event.session)) {

                      LOGGER.debug("ServerState: {}", state);
                    }
                  }
                }

                failureCount.set(0L);
              } else {
                long keepAliveFailureCount = failureCount.incrementAndGet();

                long keepAliveFailuresAllowed =
                    client.getConfig().getKeepAliveFailuresAllowed().longValue();

                if (keepAliveFailureCount > keepAliveFailuresAllowed) {
                  try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                      MDCCloseable ignoredSessionId = putSessionId(event.session)) {

                    LOGGER.warn(
                        "Keep Alive failureCount={} exceeds failuresAllowed={}",
                        keepAliveFailureCount,
                        keepAliveFailuresAllowed);
                  }

                  ctx.fireEvent(new Event.KeepAliveFailure());

                  // Close the underlying channel to force a reconnect.
                  // This is useful if the server has gone offline in an "unclean"
                  // manner to avoid having to wait for the underlying TCP stack's keep
                  // alive to kick in.
                  OpcClientTransport transport = client.getTransport();
                  if (transport instanceof CurrentChannelProvider channelProvider) {
                    Channel channel = channelProvider.getCurrentChannel();
                    if (channel != null) {
                      channel.close();
                    }
                  }
                } else {
                  try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                      MDCCloseable ignoredSessionId = putSessionId(event.session)) {

                    LOGGER.debug("Keep Alive failureCount={}", keepAliveFailureCount, ex);
                  }
                }
              }
            });
  }

  /**
   * Check whether the transport is disconnected in a way that nothing will undo on its own.
   *
   * <p>A transport that loses its connection reconnects without any help from the Session. One
   * whose channel state is {@link ChannelStateObservable.ChannelState#DISCONNECTED} is the
   * exception: it makes no attempt to connect until the application connects it again, and every
   * request attempted over it fails. A Session has nothing left to reactivate over until then. A
   * transport that does not report its channel state may reconnect.
   *
   * @param client the {@link OpcUaClient} the Session belongs to.
   * @return {@code true} if the transport is disconnected and will not reconnect on its own.
   */
  private static boolean isTransportDisconnectedForGood(OpcUaClient client) {
    return client.getTransport() instanceof ChannelStateObservable observable
        && observable.getChannelState() == ChannelStateObservable.ChannelState.DISCONNECTED;
  }

  /**
   * Check whether the transport currently reports a connected channel.
   *
   * <p>Transports that do not implement {@link ChannelStateObservable} cannot report channel state
   * and are treated as connected so existing best-effort CloseSession behavior is preserved.
   *
   * @param client the {@link OpcUaClient} the Session belongs to.
   * @return {@code true} if the transport reports {@link
   *     ChannelStateObservable.ChannelState#CONNECTED} or does not report channel state.
   */
  private static boolean isChannelConnected(OpcUaClient client) {
    return !(client.getTransport() instanceof ChannelStateObservable observable)
        || observable.getChannelState() == ChannelStateObservable.ChannelState.CONNECTED;
  }

  /**
   * Check whether a CloseSession request for the Session in {@code ctx} can be sent over the
   * SecureChannel the Session is bound to.
   *
   * <p>A Session is bound to the SecureChannel it was activated on (Part 4 §5.7.2.1, §7.35). Once
   * that channel is lost, sending CloseSession would either wait for the transport to open a new
   * SecureChannel or transmit over a replacement channel that the Server will reject with {@code
   * Bad_SessionIdInvalid}.
   *
   * <p>A {@link ChannelBoundTransport} sends CloseSession on the Session's channel only, so that
   * channel has to be active. Any other transport sends it on whatever channel it has, and the
   * check is best effort.
   *
   * <p>This runs in transition guards, under the FSM's lock, so it must not block or throw.
   *
   * @param ctx the current FSM context.
   * @param client the {@link OpcUaClient} the Session belongs to.
   * @return {@code true} if CloseSession should be attempted.
   */
  private static boolean canCloseSession(FsmContext<State, Event> ctx, OpcUaClient client) {
    if (Boolean.TRUE.equals(KEY_SESSION_CHANNEL_LOST.get(ctx))) {
      return false;
    }

    Channel sessionChannel = KEY_SESSION_CHANNEL.get(ctx);

    if (client.getTransport() instanceof ChannelBoundTransport) {
      return sessionChannel != null && sessionChannel.isActive();
    }

    if (!isChannelConnected(client)) {
      return false;
    }

    if (client.getTransport() instanceof CurrentChannelProvider channelProvider) {
      Channel currentChannel = channelProvider.getCurrentChannel();

      return currentChannel != null
          && currentChannel.isActive()
          && (sessionChannel == null || sessionChannel == currentChannel);
    }

    return true;
  }

  private static void handleGetSessionEvent(ActionContext<State, Event> ctx) {
    CompletableFuture<OpcUaSession> sessionFuture = KEY_SESSION_FUTURE.get(ctx).future;

    Event.GetSession event = (Event.GetSession) ctx.event();
    complete(event.future).with(sessionFuture);
  }

  private static MDCCloseable putInstanceId(FsmContext<State, Event> ctx) {
    return MDC.putCloseable("instance-id", ctx.getUserContext().toString());
  }

  private static MDCCloseable putSessionId(OpcUaSession session) {
    return putSessionId(session.getSessionId());
  }

  private static MDCCloseable putSessionId(NodeId sessionId) {
    return MDC.putCloseable("session-id", sessionId.toParseableString());
  }

  private static void handleOpenSessionEvent(ActionContext<State, Event> ctx) {
    CompletableFuture<OpcUaSession> sessionFuture = KEY_SESSION_FUTURE.get(ctx).future;

    Event.OpenSession event = (Event.OpenSession) ctx.event();
    complete(event.future).with(sessionFuture);
  }

  private static void handleFailureToOpenSession(
      OpcUaClient client, ActionContext<State, Event> ctx, Throwable failure) {

    // If CreateSession already succeeded the Session exists on the Server, whether client-side
    // verification refused it (OPC 10000-4 §5.7.2.1) or a later establishment step failed. Close
    // it best-effort before failing callers so CloseSessionRequest is queued ahead of any
    // immediate disconnect triggered by the failure, while preserving any Subscriptions already
    // transferred to it so the replacement Session can recover them. Failure to close changes
    // nothing about the outcome here.
    PendingSession pendingSession = KEY_PENDING_SESSION.remove(ctx);

    if (pendingSession != null) {
      abandonSession(ctx, client, pendingSession);
    }

    SessionFuture sessionFuture = KEY_SESSION_FUTURE.remove(ctx);

    if (sessionFuture != null) {
      completeOnExecutor(client, () -> sessionFuture.future.completeExceptionally(failure));
    }
  }

  /**
   * Shelve a CloseSession that arrived while an attempt is in progress, so the attempt can end
   * first, and remember that it waits there.
   */
  private static void shelveCloseSession(ActionContext<State, Event> ctx) {
    KEY_SHELVED_CLOSE_SESSION.set(ctx, (Event.CloseSession) ctx.event());

    ctx.shelveEvent(ctx.event());
  }

  /**
   * Tell the {@link SessionActivityListener}s that an attempt failed at {@code step} and another
   * will follow.
   *
   * <p>Call this on the edges a failed attempt takes into {@link State#CreatingWait} or {@link
   * State#ReactivatingWait}, and not on a {@link Event.CloseSession}: the application ending the
   * attempts is not a failure it needs to hear about.
   *
   * <p>Call it before {@link #handleFailureToOpenSession}, which hands the failure to whoever waits
   * for the Session, so the check sees the transport as it was when the attempt failed. Otherwise
   * an application that connects again as soon as {@code connect()} fails can move the transport
   * out of its disconnected state first, and an attempt made while it was disconnected is reported.
   */
  private static void notifySessionAttemptFailed(
      OpcUaClient client, FsmContext<State, Event> ctx, AttemptStep step, Throwable failure) {

    // Once the application has started to disconnect, a failed attempt is its own doing.
    if (isDisconnecting(client, ctx)) {
      return;
    }

    Throwable cause = unwrapCompletionException(failure);

    notifySessionActivityListeners(ctx, listener -> listener.onSessionAttemptFailed(step, cause));
  }

  /**
   * Check whether the application has started to disconnect, so no retry that could succeed follows
   * a failed attempt: a shelved CloseSession is processed as soon as the FSM reaches the wait
   * state, and over a transport disconnected for good every attempt fails until the application
   * connects again.
   */
  private static boolean isDisconnecting(OpcUaClient client, FsmContext<State, Event> ctx) {
    return KEY_SHELVED_CLOSE_SESSION.get(ctx) != null || isTransportDisconnectedForGood(client);
  }

  /**
   * Ask the client's {@link SessionRetryPolicy} whether to retry after {@code failure}.
   *
   * <p>A policy that throws is logged and treated as one that retries. It runs while the FSM
   * matches the failure to a transition, where an exception would stop the FSM from processing any
   * further event.
   */
  private static boolean shouldRetry(
      OpcUaClient client, FsmContext<State, Event> ctx, Event.AttemptFailure failure) {

    try {
      SessionRetryPolicy policy = client.getConfig().getSessionRetryPolicy();

      return policy.shouldRetry(failure.step, unwrapCompletionException(failure.failure));
    } catch (Throwable t) {
      try (MDCCloseable ignoredInstanceId = putInstanceId(ctx)) {
        LOGGER.warn("SessionRetryPolicy failed after {} failed; retrying", failure.step, t);
      }

      return true;
    }
  }

  /**
   * End the attempts after the client's {@link SessionRetryPolicy} declined to retry a failed one,
   * and disconnect the client, as {@link OpcUaClient#disconnectAsync()} would.
   */
  private static void handleRetryDeclined(OpcUaClient client, ActionContext<State, Event> ctx) {
    Event.AttemptFailure e = (Event.AttemptFailure) ctx.event();

    try (MDCCloseable ignoredInstanceId = putInstanceId(ctx)) {
      LOGGER.info(
          "SessionRetryPolicy declined to retry after {} failed; disconnecting: {}",
          e.step,
          unwrapCompletionException(e.failure).getMessage());
    }

    KEY_WAIT_TIME.remove(ctx);

    // Close any Session the attempt leaves on the Server best-effort, before the transport is
    // disconnected, and without deleting its Subscriptions, so the Session the application creates
    // when it connects again can transfer them.
    if (e instanceof Event.CreateSessionFailure f && f.pendingSession() != null) {
      KEY_PENDING_SESSION.set(ctx, f.pendingSession());
    }

    PendingSession pendingSession = KEY_PENDING_SESSION.remove(ctx);

    if (pendingSession != null) {
      abandonSession(ctx, client, pendingSession);
    }

    abandonEstablishedSession(ctx, client);

    // Start the disconnect outside this transition, since disconnectAsync() sends the FSM a
    // CloseSession and takes the client's lifecycle locks, but before the application hears of the
    // failure: an application that connects again from onSessionAttemptFailed, or as soon as
    // connect() fails, then waits for this disconnect instead of having its new connection closed
    // by
    // it. It is queued ahead of the notification on the listeners' executor, and ahead of failing
    // connect() and getSession() on the client's executor, which a slow listener can't hold up.
    var startDisconnect = new StartDisconnectOnce(client);

    KEY_SESSION_ACTIVITY_LISTENERS.get(ctx).executor.execute(startDisconnect);

    notifySessionAttemptFailed(client, ctx, e.step, e.failure);

    SessionFuture sessionFuture = KEY_SESSION_FUTURE.remove(ctx);

    completeOnExecutor(
        client,
        () -> {
          startDisconnect.run();

          if (sessionFuture != null) {
            sessionFuture.future.completeExceptionally(e.failure);
          }
        });
  }

  /**
   * Starts {@link OpcUaClient#disconnectAsync()} once, from whichever caller runs first. A caller
   * that runs second returns only once the first has started it.
   */
  private static final class StartDisconnectOnce implements Runnable {

    private final OpcUaClient client;

    private boolean started = false;

    StartDisconnectOnce(OpcUaClient client) {
      this.client = client;
    }

    @Override
    public synchronized void run() {
      if (!started) {
        started = true;

        client.disconnectAsync();
      }
    }
  }

  /**
   * The edge a failed attempt in {@code from} takes to {@link State#Inactive}, instead of to a wait
   * state, when the client's {@link SessionRetryPolicy} declines to retry it.
   *
   * <p>The policy is asked while the FSM matches the failure to a transition, because its answer
   * picks the target state. The decision needs the event and the context, which the DSL's
   * predicates see one at a time, and it is recorded on the event for {@link #handleRetryDeclined}.
   * The policy is not asked once the application has started to disconnect, when no retry follows
   * anyway. Add this edge before the failure's retry edges.
   */
  private record RetryDeclined(
      OpcUaClient client, State from, Class<? extends Event.AttemptFailure> failureType)
      implements Transition<State, Event> {

    @Override
    public State target() {
      return State.Inactive;
    }

    @Override
    public boolean matches(FsmContext<State, Event> ctx, State state, Event event) {
      if (state != from || !failureType.isInstance(event)) {
        return false;
      }

      Event.AttemptFailure failure = failureType.cast(event);

      if (!failure.isCurrent() || isDisconnecting(client, ctx)) {
        return false;
      }

      failure.retryDeclined = !shouldRetry(client, ctx, failure);

      return failure.retryDeclined;
    }
  }

  /**
   * The edge an {@link Event.ServiceFault} takes from {@code from} to {@link
   * State#ReactivatingWait} when it concerns the current Session.
   *
   * <p>A session fault answers the Session that the faulted request's authentication token named
   * (Part 4 §7.32). A request bound to an earlier Session, such as one sent by {@code
   * BrowseHelper.browse(client, session, ...)} after a reconnect, gets a fault that says nothing
   * about the current Session, so it matches no edge and the current Session stays as it is. The
   * decision needs the event and the Session in the context, which the DSL's predicates see one at
   * a time.
   */
  private record SessionFault(State from) implements Transition<State, Event> {

    @Override
    public State target() {
      return State.ReactivatingWait;
    }

    @Override
    public boolean matches(FsmContext<State, Event> ctx, State state, Event event) {
      return state == from
          && event instanceof Event.ServiceFault fault
          && fault.concerns(KEY_SESSION.get(ctx));
    }
  }

  /**
   * Get the exception a request failed with, without the {@link CompletionException}s a future
   * chain wrapped it in.
   */
  private static Throwable unwrapCompletionException(Throwable failure) {
    Throwable cause = failure;

    while (cause instanceof CompletionException && cause.getCause() != null) {
      cause = cause.getCause();
    }

    return cause;
  }

  /**
   * Run {@code notification} for each {@link SessionActivityListener} on the listeners' sequential
   * executor, so listeners see notifications in the order the transitions that queued them ran. A
   * listener that throws is logged and the others are still notified.
   */
  private static void notifySessionActivityListeners(
      FsmContext<State, Event> ctx, Consumer<SessionActivityListener> notification) {

    SessionFsm.SessionActivityListeners sessionActivityListeners =
        KEY_SESSION_ACTIVITY_LISTENERS.get(ctx);

    String instanceId = ctx.getUserContext().toString();

    sessionActivityListeners.executor.execute(
        () -> {
          for (SessionActivityListener listener :
              sessionActivityListeners.sessionActivityListeners) {
            try {
              notification.accept(listener);
            } catch (Throwable t) {
              try (MDCCloseable ignored = MDC.putCloseable("instance-id", instanceId)) {
                LOGGER.warn("SessionActivityListener failed: {}", listener, t);
              }
            }
          }
        });
  }

  private static CompletableFuture<Unit> closeSession(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      OpcUaSession session,
      @Nullable Channel sessionChannel) {

    return closeSession(
        ctx.getUserContext().toString(),
        client,
        session.getSessionId(),
        session.getAuthenticationToken(),
        true,
        sessionChannel);
  }

  /**
   * Close the established Session in {@link SessionFsm#KEY_SESSION} best-effort, without deleting
   * its Subscriptions, and forget it along with its channel.
   */
  private static void abandonEstablishedSession(FsmContext<State, Event> ctx, OpcUaClient client) {
    OpcUaSession session = KEY_SESSION.remove(ctx);
    Channel sessionChannel = KEY_SESSION_CHANNEL.remove(ctx);

    if (session != null) {
      abandonSession(
          ctx, client, session.getSessionId(), session.getAuthenticationToken(), sessionChannel);
    }
  }

  private static CompletableFuture<Unit> abandonSession(
      FsmContext<State, Event> ctx, OpcUaClient client, PendingSession session) {

    CreateSessionResponse response = session.response();

    return abandonSession(
        ctx, client, response.getSessionId(), response.getAuthenticationToken(), session.channel());
  }

  /**
   * Close a Session best-effort, without deleting its Subscriptions, if the channel it is bound to
   * can still carry CloseSession.
   *
   * @param sessionChannel the channel the Session is bound to, or {@code null} if it is unknown.
   */
  private static CompletableFuture<Unit> abandonSession(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      NodeId sessionId,
      NodeId authToken,
      @Nullable Channel sessionChannel) {

    boolean channelAvailable;
    if (client.getTransport() instanceof ChannelBoundTransport) {
      channelAvailable = sessionChannel != null && sessionChannel.isActive();
    } else {
      channelAvailable = isChannelConnected(client);
    }

    if (!channelAvailable) {
      try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
          MDCCloseable ignoredSessionId = putSessionId(sessionId)) {

        LOGGER.debug("Skipping abandon CloseSession: Session's SecureChannel is not available");
      }
      return completedFuture(Unit.VALUE);
    }

    return closeSession(
        ctx.getUserContext().toString(), client, sessionId, authToken, false, sessionChannel);
  }

  /**
   * Complete a caller's future on the client's executor, or on a fallback thread if the executor
   * rejects it, so a full executor never leaves the caller waiting.
   */
  private static void completeOnExecutor(OpcUaClient client, Runnable completion) {
    RejectedExecutionFallback.execute(client.getTransport().getConfig().getExecutor(), completion);
  }

  /**
   * Send CloseSession for a Session.
   *
   * <p>Over a {@link ChannelBoundTransport}, the request goes out on {@code sessionChannel} only.
   * When that channel is gone or unknown, it is not sent, and the returned future fails with {@code
   * Bad_ServerNotConnected}.
   *
   * @param sessionChannel the channel the Session is bound to, or {@code null} if it is unknown.
   * @return a future that completes when the Server answers, or fails with the request's failure.
   */
  static CompletableFuture<Unit> closeSession(
      String instanceId,
      OpcUaClient client,
      NodeId sessionId,
      NodeId authToken,
      boolean deleteSubscriptions,
      @Nullable Channel sessionChannel) {

    try {
      CompletableFuture<Unit> closeFuture = new CompletableFuture<>();

      RequestHeader requestHeader = client.newRequestHeader(authToken, uint(5000));

      CloseSessionRequest request = new CloseSessionRequest(requestHeader, deleteSubscriptions);

      try (MDCCloseable ignoredInstanceId = MDC.putCloseable("instance-id", instanceId);
          MDCCloseable ignoredSessionId = putSessionId(sessionId)) {

        LOGGER.debug("Sending CloseSessionRequest...");
      }

      sendOnSessionChannel(client.getTransport(), sessionChannel, request)
          .whenCompleteAsync(
              (csr, ex2) -> {
                if (ex2 != null) {
                  closeFuture.completeExceptionally(unwrapCompletionException(ex2));
                } else {
                  closeFuture.complete(Unit.VALUE);
                }
              },
              RejectedExecutionFallback.wrap(client.getTransport().getConfig().getExecutor()));

      return closeFuture;
    } catch (Exception ex) {
      return failedFuture(ex);
    }
  }

  /**
   * Send a request that belongs to a Session on the channel the Session is bound to.
   *
   * <p>A {@link ChannelBoundTransport} sends it on {@code sessionChannel} and no other. When that
   * channel is no longer active, or is unknown, the request is not sent, and the returned future
   * fails with {@code Bad_ServerNotConnected}. Any other transport sends it on whatever channel it
   * has.
   *
   * @param sessionChannel the channel the Session is bound to, or {@code null} if it is unknown.
   */
  private static CompletableFuture<UaResponseMessageType> sendOnSessionChannel(
      OpcClientTransport transport,
      @Nullable Channel sessionChannel,
      UaRequestMessageType request) {

    if (transport instanceof ChannelBoundTransport channelBound) {
      if (sessionChannel == null) {
        return failedFuture(
            new UaException(StatusCodes.Bad_ServerNotConnected, "Session's channel is unknown"));
      }

      return channelBound.sendRequestMessageOn(sessionChannel, request);
    }

    return transport.sendRequestMessage(request);
  }

  /**
   * Record the channel the Session in {@link SessionFsm#KEY_SESSION} is bound to.
   *
   * @param channel the channel that carried the Session's last successful ActivateSession, or
   *     {@code null} if the transport does not report it.
   */
  private static void setSessionChannel(FsmContext<State, Event> ctx, @Nullable Channel channel) {

    if (channel != null) {
      KEY_SESSION_CHANNEL.set(ctx, channel);
    } else {
      KEY_SESSION_CHANNEL.remove(ctx);
    }
  }

  /**
   * The inputs of one CreateSession attempt, captured when the request is built.
   *
   * @param clientCertificate the client leaf certificate that identifies the client.
   * @param clientCertificateChain the leaf and issuer certificates sent in the request.
   */
  private record CreateSessionAttempt(
      EndpointConfiguration endpoints,
      SecurityPolicy securityPolicy,
      ByteString clientNonce,
      ByteString clientCertificate,
      ByteString clientCertificateChain,
      CreateSessionRequest request) {}

  private static void startCreateSession(
      ActionContext<State, Event> ctx,
      OpcUaClient client,
      Supplier<EndpointConfiguration> endpoints) {

    var attempt = new SessionFsm.SessionAttempt();
    KEY_SESSION_ATTEMPT.set(ctx, attempt);

    createSession(ctx, client, endpoints, attempt)
        .thenAccept(
            event -> {
              if (!attempt.isActive()) {
                return;
              }

              if (event instanceof Event.CreateSessionSuccess success) {
                try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                    MDCCloseable ignoredSessionId = putSessionId(success.response.getSessionId())) {

                  LOGGER.debug("CreateSession succeeded: {}", success.response.getSessionId());
                }
              } else if (event instanceof Event.CreateSessionFailure failure) {
                try (MDCCloseable ignored = putInstanceId(ctx)) {

                  LOGGER.debug(
                      "CreateSession failed: {}",
                      failure.failure != null ? failure.failure.getMessage() : null,
                      failure.failure);
                }
              }

              ctx.fireEvent(event);
            });
  }

  @SuppressWarnings("Duplicates")
  private static CompletableFuture<Event> createSession(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      Supplier<EndpointConfiguration> endpoints,
      SessionFsm.SessionAttempt attempt) {

    // The request is built once the channel is ready, so the endpoint it captures is the one the
    // channel was established with, even if a refresh replaced it while reconnecting.
    var created = new AtomicReference<CreateSessionAttempt>();
    var pendingResponse = new AtomicReference<CreateSessionResponse>();
    IdentityProvider identityProvider = getIdentityProvider(ctx, client);

    Callable<UaRequestMessageType> requestSupplier =
        () -> {
          if (!attempt.isActive()) {
            throw new UaException(StatusCodes.Bad_SessionClosed);
          }
          CreateSessionAttempt built =
              buildCreateSession(ctx, client, endpoints.get(), identityProvider);
          if (!attempt.isActive()) {
            throw new UaException(StatusCodes.Bad_SessionClosed);
          }
          created.set(built);
          return built.request();
        };

    try {
      // Tracked so that abandoning the attempt withdraws a CreateSession not yet written.
      CompletableFuture<UaResponseMessageType> responseFuture =
          attempt.track(
              sendWhenChannelReady(
                  client.getTransport(),
                  requestSupplier,
                  client.getConfig().getRequestTimeout().longValue(),
                  attempt::setChannel));

      return responseFuture
          .thenApply(CreateSessionResponse.class::cast)
          .thenCompose(
              response -> {
                if (!attempt.isActive()) {
                  return failedFuture(new UaException(StatusCodes.Bad_SessionClosed));
                }

                // The Session now exists on the Server; remember it before verification runs so
                // any refusal (UaException or unexpected runtime failure) closes it via
                // handleFailureToOpenSession (OPC 10000-4 §5.7.2.1).
                if (response != null) {
                  pendingResponse.set(response);
                }

                return verifyCreateSessionResponse(client, created.get(), response);
              })
          .handle(
              (csr, ex) -> {
                CreateSessionAttempt built = created.get();
                if (csr != null && built != null) {
                  return new Event.CreateSessionSuccess(
                      attempt,
                      csr,
                      built.endpoints().endpoint(),
                      built.clientNonce(),
                      built.clientCertificate());
                }
                Throwable failure =
                    ex != null
                        ? ex
                        : new UaException(
                            StatusCodes.Bad_UnexpectedError, "CreateSession returned null");
                return new Event.CreateSessionFailure(attempt, failure, pendingResponse.get());
              });
    } catch (Exception e) {
      return completedFuture(new Event.CreateSessionFailure(attempt, e, null));
    }
  }

  private static CreateSessionAttempt buildCreateSession(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      EndpointConfiguration endpointConfiguration,
      IdentityProvider identityProvider)
      throws Exception {

    EndpointDescription endpoint = endpointConfiguration.endpoint();
    SecurityPolicy securityPolicy = SecurityPolicy.fromUri(endpoint.getSecurityPolicyUri());
    Optional<CertificateIdentity> certificateIdentity =
        getRequiredCertificateIdentity(client, securityPolicy);

    String gatewayServerUri = endpoint.getServer().getGatewayServerUri();

    String serverUri;
    if (gatewayServerUri != null && !gatewayServerUri.isEmpty()) {
      serverUri = endpoint.getServer().getApplicationUri();
    } else {
      serverUri = null;
    }

    ByteString clientNonce = NonceUtil.generateNonce(32);

    // The request carries the same chain the SecureChannel sent as its SenderCertificate. The
    // Session keeps only the leaf because the leaf identifies the client application.
    ByteString clientCertificate = ByteString.NULL_VALUE;
    ByteString clientCertificateChain = ByteString.NULL_VALUE;
    if (certificateIdentity.isPresent()) {
      clientCertificate = certificateBytes(certificateIdentity.get().certificate());
      clientCertificateChain =
          CertificateUtil.getCertificateChainBytes(
              Arrays.asList(certificateIdentity.get().certificateChain()));
    }

    ApplicationDescription clientDescription =
        new ApplicationDescription(
            client.resolveApplicationUri(certificateIdentity.orElse(null)),
            client.getConfig().getProductUri(),
            client.getConfig().getApplicationName(),
            ApplicationType.Client,
            null,
            null,
            null);

    RequestHeader requestHeader =
        withAdditionalHeader(
            client.newRequestHeader(),
            buildCreateSessionAdditionalHeader(
                identityProvider, client.getStaticEncodingContext(), endpoint));

    CreateSessionRequest request =
        new CreateSessionRequest(
            requestHeader,
            clientDescription,
            serverUri,
            endpoint.getEndpointUrl(),
            client.getConfig().getSessionName().get(),
            clientNonce,
            clientCertificateChain,
            client.getConfig().getSessionTimeout().doubleValue(),
            client.getConfig().getMaxResponseMessageSize());

    try (MDCCloseable ignored = putInstanceId(ctx)) {
      LOGGER.debug("Sending CreateSessionRequest...");
    }

    return new CreateSessionAttempt(
        endpointConfiguration,
        securityPolicy,
        clientNonce,
        clientCertificate,
        clientCertificateChain,
        request);
  }

  private static CompletableFuture<CreateSessionResponse> verifyCreateSessionResponse(
      OpcUaClient client, CreateSessionAttempt attempt, CreateSessionResponse response) {

    EndpointConfiguration endpointConfiguration = attempt.endpoints();
    EndpointDescription endpoint = endpointConfiguration.endpoint();
    SecurityPolicy securityPolicy = attempt.securityPolicy();
    ByteString clientNonce = attempt.clientNonce();
    ByteString clientCertificate = attempt.clientCertificate();

    try {
      if (securityPolicy != SecurityPolicy.None) {
        if (response.getServerCertificate() == null
            || response.getServerCertificate().isNullOrEmpty()) {
          throw new UaException(
              StatusCodes.Bad_SecurityChecksFailed,
              "Certificate missing from CreateSessionResponse");
        }

        List<X509Certificate> serverCertificateChain =
            CertificateUtil.decodeCertificates(response.getServerCertificate().bytesOrEmpty());

        X509Certificate serverCertificate = serverCertificateChain.get(0);

        X509Certificate certificateFromEndpoint =
            CertificateUtil.decodeCertificate(endpoint.getServerCertificate().bytesOrEmpty());

        if (!serverCertificate.equals(certificateFromEndpoint)) {
          throw new UaException(
              StatusCodes.Bad_SecurityChecksFailed,
              "Certificate from CreateSessionResponse did not "
                  + "match certificate from EndpointDescription!");
        }

        client
            .getConfig()
            .getCertificateValidator()
            .validateCertificateChain(
                serverCertificateChain,
                endpoint.getServer().getApplicationUri(),
                new String[] {EndpointUtil.getHost(endpoint.getEndpointUrl())},
                securityPolicy.getProfile());

        verifyServerSignature(
            securityPolicy,
            serverCertificate,
            client.getTransport().getChannelThumbprint(),
            clientNonce,
            certificateBytes(certificateFromEndpoint),
            clientCertificate,
            attempt.clientCertificateChain(),
            response.getServerNonce(),
            response.getServerSignature());
      }

      if (client.getConfig().isSessionEndpointValidationEnabled()) {
        validateSessionEndpoints(
            endpoint.getTransportProfileUri(),
            endpointConfiguration.discoveryEndpoints(),
            List.of(
                Objects.requireNonNullElse(
                    response.getServerEndpoints(), new EndpointDescription[0])));
      }

      return completedFuture(response);
    } catch (UaException e) {
      return failedFuture(e);
    }
  }

  /**
   * Verify the CreateSession {@code serverSignature}.
   *
   * <p>Legacy policies sign the client certificate plus the client nonce. Part 4 §6.1.8 lets the
   * server sign either the client leaf or the chain sent in the request, and has the verifier try
   * the leaf first and then the chain. Policies with SecureChannel enhancements hash only the leaf,
   * so they get a single attempt.
   *
   * @param securityPolicy the SecurityPolicy of the session endpoint.
   * @param serverCertificate the server leaf certificate whose key made the signature.
   * @param channelThumbprint the SecureChannel thumbprint, used by enhanced policies.
   * @param clientNonce the client nonce sent in the request.
   * @param serverChannelCertificate the server leaf certificate used by the SecureChannel.
   * @param clientCertificate the client leaf certificate.
   * @param clientCertificateChain the client certificate chain sent in the request.
   * @param serverNonce the server nonce returned in the response.
   * @param serverSignature the signature returned in the response.
   * @throws UaException if no accepted input verifies the signature.
   */
  static void verifyServerSignature(
      SecurityPolicy securityPolicy,
      X509Certificate serverCertificate,
      ByteString channelThumbprint,
      ByteString clientNonce,
      ByteString serverChannelCertificate,
      ByteString clientCertificate,
      ByteString clientCertificateChain,
      ByteString serverNonce,
      SignatureData serverSignature)
      throws UaException {

    byte[] dataBytes =
        ChannelBoundSignatureData.serverSignatureData(
            securityPolicy.getProfile(),
            channelThumbprint,
            clientNonce,
            serverChannelCertificate,
            clientCertificate,
            serverNonce,
            clientCertificate);

    try {
      ChannelBoundSignatureData.verify(
          securityPolicy, serverCertificate, dataBytes, serverSignature);
    } catch (UaException e) {
      if (securityPolicy.getProfile().secureChannelEnhancements()
          || clientCertificate.equals(clientCertificateChain)) {
        throw e;
      }

      byte[] chainDataBytes =
          ChannelBoundSignatureData.serverSignatureData(
              securityPolicy.getProfile(),
              channelThumbprint,
              clientNonce,
              serverChannelCertificate,
              clientCertificate,
              serverNonce,
              clientCertificateChain);

      ChannelBoundSignatureData.verify(
          securityPolicy, serverCertificate, chainDataBytes, serverSignature);
    }
  }

  static ExtensionObject buildCreateSessionAdditionalHeader(
      IdentityProvider identityProvider, EncodingContext context, EndpointDescription endpoint)
      throws Exception {

    return identityProvider.getCreateSessionAdditionalHeader(context, endpoint);
  }

  /**
   * Build the ActivateSession request AdditionalHeader requesting a fresh enhanced user-token key.
   *
   * <p>Part 6, 6.8.2 requires the receiver EphemeralKey to be single-use. The client repeats the
   * negotiated {@code ECDHPolicyUri} on every ActivateSession so the server rotates the key and
   * returns a fresh one in the response. Returns {@code null} for legacy/non-enhanced policies so
   * those requests carry no AdditionalHeader.
   */
  private static ExtensionObject buildActivateSessionAdditionalHeader(
      EncodingContext context, Optional<SecurityPolicy> userTokenSecurityPolicy) throws Exception {

    if (userTokenSecurityPolicy.isEmpty()
        || !userTokenSecurityPolicy.get().getProfile().usesEnhancedUserTokenSecret()) {
      return null;
    }

    return EnhancedUserTokenAdditionalHeader.createRequest(context, userTokenSecurityPolicy.get());
  }

  private static RequestHeader withAdditionalHeader(
      RequestHeader requestHeader, ExtensionObject additionalHeader) {

    if (additionalHeader == null) {
      return requestHeader;
    }

    return new RequestHeader(
        requestHeader.getAuthenticationToken(),
        requestHeader.getTimestamp(),
        requestHeader.getRequestHandle(),
        requestHeader.getReturnDiagnostics(),
        requestHeader.getAuditEntryId(),
        requestHeader.getTimeoutHint(),
        additionalHeader);
  }

  /**
   * Validate the Session endpoints against the endpoints from discovery.
   *
   * <p>Client shall compare only the following parameters:
   *
   * <ul>
   *   <li>server.applicationUri
   *   <li>endpointUrl
   *   <li>securityMode
   *   <li>securityPolicyUri
   *   <li>userIdentityTokens
   *   <li>transportProfileUri
   *   <li>securityLevel
   * </ul>
   *
   * @param transportProfileUri the transport profile URI to filter endpoints by. Only endpoints
   *     with matching transport profile URIs will be compared.
   * @param discoveryEndpoints the list of endpoints obtained during the discovery process that will
   *     be used as the reference for validation.
   * @param sessionEndpoints the list of endpoints from the session that need to be validated
   *     against the discovery endpoints.
   * @throws SessionEndpointMismatchException if the session endpoints do not match the discovery
   *     endpoints for {@code transportProfileUri}.
   */
  static void validateSessionEndpoints(
      String transportProfileUri,
      List<EndpointDescription> discoveryEndpoints,
      List<EndpointDescription> sessionEndpoints)
      throws SessionEndpointMismatchException {

    List<EndpointDescription> filteredDiscoveryEndpoints =
        discoveryEndpoints.stream()
            .filter(e -> Objects.equals(transportProfileUri, e.getTransportProfileUri()))
            .toList();

    List<EndpointDescription> filteredSessionEndpoints =
        sessionEndpoints.stream()
            .filter(e -> Objects.equals(transportProfileUri, e.getTransportProfileUri()))
            .collect(Collectors.toList());

    if (filteredDiscoveryEndpoints.isEmpty()) {
      return;
    }

    if (filteredDiscoveryEndpoints.size() != filteredSessionEndpoints.size()) {
      throw new SessionEndpointMismatchException();
    }

    for (EndpointDescription discoveryEndpoint : filteredDiscoveryEndpoints) {
      boolean matched = false;
      for (EndpointDescription sessionEndpoint : filteredSessionEndpoints) {
        if (checkEndpointEquivalence(sessionEndpoint, discoveryEndpoint)) {
          filteredSessionEndpoints.remove(sessionEndpoint);
          matched = true;
          break;
        }
      }
      if (!matched) {
        throw new SessionEndpointMismatchException();
      }
    }
  }

  private static boolean checkEndpointEquivalence(
      EndpointDescription endpoint1, EndpointDescription endpoint2) {

    ApplicationDescription server1 = endpoint1.getServer();
    ApplicationDescription server2 = endpoint2.getServer();

    if (server1 == null || server2 == null) {
      return false;
    }

    return Objects.equals(server1.getApplicationUri(), server2.getApplicationUri())
        && Objects.equals(endpoint1.getEndpointUrl(), endpoint2.getEndpointUrl())
        && Objects.equals(endpoint1.getSecurityMode(), endpoint2.getSecurityMode())
        && Objects.equals(endpoint1.getSecurityPolicyUri(), endpoint2.getSecurityPolicyUri())
        && Arrays.equals(endpoint1.getUserIdentityTokens(), endpoint2.getUserIdentityTokens())
        && Objects.equals(endpoint1.getTransportProfileUri(), endpoint2.getTransportProfileUri())
        && Objects.equals(endpoint1.getSecurityLevel(), endpoint2.getSecurityLevel());
  }

  static Optional<ByteString> verifyCreateSessionEnhancedUserTokenKey(
      OpcUaClient client,
      EndpointDescription endpoint,
      CreateSessionResponse response,
      SecurityPolicy userTokenSecurityPolicy)
      throws Exception {

    return verifyCreateSessionEnhancedUserTokenKey(
        client.getStaticEncodingContext(),
        client.getConfig().getCertificateValidator(),
        endpoint,
        response,
        userTokenSecurityPolicy);
  }

  static Optional<ByteString> verifyCreateSessionEnhancedUserTokenKey(
      EncodingContext encodingContext,
      CertificateValidator certificateValidator,
      EndpointDescription endpoint,
      CreateSessionResponse response,
      SecurityPolicy userTokenSecurityPolicy)
      throws Exception {

    if (userTokenSecurityPolicy == null
        || !userTokenSecurityPolicy.getProfile().usesEnhancedUserTokenSecret()) {
      return Optional.empty();
    }

    ByteString responseServerCertificate = response.getServerCertificate();
    ByteString endpointServerCertificate = endpoint.getServerCertificate();

    if (responseServerCertificate == null
        || responseServerCertificate.isNullOrEmpty()
        || endpointServerCertificate == null
        || endpointServerCertificate.isNullOrEmpty()) {

      throw new UaException(
          StatusCodes.Bad_ConfigurationError,
          "enhanced user-token negotiation requires an advertised server certificate");
    }

    EphemeralKeyType ephemeralKey =
        EnhancedUserTokenAdditionalHeader.decodeResponse(
                encodingContext,
                response.getResponseHeader().getAdditionalHeader(),
                userTokenSecurityPolicy)
            .orElseThrow(
                () ->
                    new UaException(
                        StatusCodes.Bad_SecurityChecksFailed,
                        "server did not return enhanced user-token key material"));

    /*
     * The signed ephemeral key is only meaningful if it is anchored to the endpoint certificate the
     * client selected. SecureChannel validation already covers this for secured endpoints; None and
     * HTTPS-style token-encryption paths need the same explicit certificate match and trust check
     * before the username secret is encrypted.
     */
    List<X509Certificate> serverCertificateChain =
        CertificateUtil.decodeCertificates(responseServerCertificate.bytesOrEmpty());
    X509Certificate serverCertificate = serverCertificateChain.get(0);

    X509Certificate certificateFromEndpoint =
        CertificateUtil.decodeCertificate(endpointServerCertificate.bytesOrEmpty());

    if (!serverCertificate.equals(certificateFromEndpoint)) {
      throw new UaException(
          StatusCodes.Bad_SecurityChecksFailed,
          "Certificate from CreateSessionResponse did not match certificate from"
              + " EndpointDescription!");
    }

    SecurityPolicy endpointSecurityPolicy = SecurityPolicy.fromUri(endpoint.getSecurityPolicyUri());
    if (endpointSecurityPolicy == SecurityPolicy.None
        || !Stack.TCP_UASC_UABINARY_TRANSPORT_URI.equals(endpoint.getTransportProfileUri())) {

      certificateValidator.validateCertificateChain(
          serverCertificateChain,
          endpoint.getServer().getApplicationUri(),
          new String[] {EndpointUtil.getHost(endpoint.getEndpointUrl())},
          userTokenSecurityPolicy.getProfile());
    }

    EccEncryptedSecret.verifyEphemeralKey(
        userTokenSecurityPolicy.getProfile(), serverCertificate, ephemeralKey);

    return Optional.of(ephemeralKey.getPublicKey());
  }

  /**
   * Decode and verify a refreshed enhanced user-token ephemeral key from an ActivateSession
   * response.
   *
   * <p>Part 6, 6.8.2 makes the receiver EphemeralKey single-use: each successful ActivateSession
   * returns a fresh signed key that the client must use for the next activation. Unlike
   * CreateSession, an ActivateSession response carries no server certificate, so the key signature
   * is verified against the certificate advertised by the selected endpoint, which was already
   * matched and trusted during CreateSession.
   *
   * @param encodingContext the client encoding context.
   * @param endpoint the selected endpoint whose advertised certificate signed the key.
   * @param response the ActivateSession response that may carry a refreshed key.
   * @param userTokenSecurityPolicy the negotiated enhanced user-token policy, or {@code null}.
   * @return the refreshed receiver public key, or empty when the server returned no fresh key.
   * @throws Exception if the header is malformed or the key signature fails verification.
   */
  static Optional<ByteString> verifyActivateSessionEnhancedUserTokenKey(
      EncodingContext encodingContext,
      EndpointDescription endpoint,
      ActivateSessionResponse response,
      SecurityPolicy userTokenSecurityPolicy)
      throws Exception {

    if (userTokenSecurityPolicy == null
        || !userTokenSecurityPolicy.getProfile().usesEnhancedUserTokenSecret()) {
      return Optional.empty();
    }

    Optional<EphemeralKeyType> ephemeralKey =
        EnhancedUserTokenAdditionalHeader.decodeResponse(
            encodingContext,
            response.getResponseHeader().getAdditionalHeader(),
            userTokenSecurityPolicy);

    if (ephemeralKey.isEmpty()) {
      // The server did not rotate the key on this activation; the caller keeps the most recent key.
      return Optional.empty();
    }

    ByteString endpointServerCertificate = endpoint.getServerCertificate();
    if (endpointServerCertificate == null || endpointServerCertificate.isNullOrEmpty()) {
      throw new UaException(
          StatusCodes.Bad_ConfigurationError,
          "enhanced user-token negotiation requires an advertised server certificate");
    }

    X509Certificate signingCertificate =
        CertificateUtil.decodeCertificate(endpointServerCertificate.bytesOrEmpty());

    EccEncryptedSecret.verifyEphemeralKey(
        userTokenSecurityPolicy.getProfile(), signingCertificate, ephemeralKey.get());

    return Optional.of(ephemeralKey.get().getPublicKey());
  }

  private static IdentityProviderContext buildIdentityProviderContext(
      OpcUaClient client,
      EndpointDescription endpoint,
      ByteString serverNonce,
      SecurityPolicy userTokenSecurityPolicy,
      ByteString receiverEphemeralPublicKey,
      ByteString serverCertificate,
      ByteString clientNonce)
      throws UaException {

    SecurityPolicy endpointSecurityPolicy = SecurityPolicy.fromUri(endpoint.getSecurityPolicyUri());
    SecurityPolicy certificateSecurityPolicy =
        userTokenSecurityPolicy != null && userTokenSecurityPolicy != SecurityPolicy.None
            ? userTokenSecurityPolicy
            : endpointSecurityPolicy;

    Optional<CertificateIdentity> certificateIdentity =
        certificateSecurityPolicy != SecurityPolicy.None
            ? client.getCertificateIdentity(certificateSecurityPolicy.getProfile())
            : Optional.empty();

    KeyPair keyPair = certificateIdentity.map(CertificateIdentity::keyPair).orElse(null);

    X509Certificate[] certificateChain =
        certificateIdentity.map(CertificateIdentity::certificateChain).orElse(null);

    // Resolve the SecureChannel-bound signature inputs the same way buildClientSignature does, so a
    // channel-bound user-token signature (enhanced policies) reconstructs identically on the
    // server.
    ByteString serverChannelCertificate = resolveServerChannelCertificateBytes(client, endpoint);

    ChannelSignatureInputs channelSignatureInputs =
        new ChannelSignatureInputs(
            client.getTransport().getChannelThumbprint(),
            clientNonce,
            serverCertificate,
            serverChannelCertificate,
            getClientCertificate(client, endpointSecurityPolicy));

    return new IdentityProviderContext(
        endpoint,
        serverNonce,
        userTokenSecurityPolicy,
        receiverEphemeralPublicKey,
        keyPair,
        certificateChain,
        channelSignatureInputs,
        client.getConfig().getCertificateValidator());
  }

  @SuppressWarnings("Duplicates")
  private static CompletableFuture<OpcUaSession> activateSession(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      PendingSession pendingSession,
      EndpointDescription endpoint,
      ByteString clientNonce,
      ByteString clientCertificate) {

    try {
      CreateSessionResponse csr = pendingSession.response();
      IdentityProvider identityProvider = getIdentityProvider(ctx, client);

      ByteString csrNonce = csr.getServerNonce();
      Optional<SecurityPolicy> userTokenSecurityPolicy =
          identityProvider.getEnhancedUserTokenSecurityPolicy(endpoint);
      Optional<ByteString> receiverEphemeralPublicKey =
          verifyCreateSessionEnhancedUserTokenKey(
              client, endpoint, csr, userTokenSecurityPolicy.orElse(null));

      SignedIdentityToken signedIdentityToken =
          identityProvider.getIdentityToken(
              buildIdentityProviderContext(
                  client,
                  endpoint,
                  csrNonce,
                  userTokenSecurityPolicy.orElse(null),
                  receiverEphemeralPublicKey.orElse(null),
                  csr.getServerCertificate(),
                  clientNonce));

      UserIdentityToken userIdentityToken = signedIdentityToken.getToken();
      SignatureData userTokenSignature = signedIdentityToken.getSignature();

      ActivateSessionRequest request =
          new ActivateSessionRequest(
              withAdditionalHeader(
                  client.newRequestHeader(csr.getAuthenticationToken()),
                  buildActivateSessionAdditionalHeader(
                      client.getStaticEncodingContext(), userTokenSecurityPolicy)),
              buildClientSignature(
                  client, endpoint, csr.getServerCertificate(), csrNonce, clientNonce),
              new SignedSoftwareCertificate[0],
              client.getConfig().getSessionLocaleIds(),
              ExtensionObject.encode(client.getStaticEncodingContext(), userIdentityToken),
              userTokenSignature);

      try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
          MDCCloseable ignoredSessionId = putSessionId(csr.getSessionId())) {

        LOGGER.debug("Sending ActivateSessionRequest...");
      }

      return sendOnSessionChannel(client.getTransport(), pendingSession.channel(), request)
          .thenApply(ActivateSessionResponse.class::cast)
          .thenCompose(
              asr -> {
                try {
                  ByteString asrNonce = asr.getServerNonce();

                  // TODO check for repeated nonce?

                  OpcUaSession session =
                      new OpcUaSession(
                          csr.getAuthenticationToken(),
                          csr.getSessionId(),
                          client.getConfig().getSessionName().get(),
                          csr.getRevisedSessionTimeout(),
                          csr.getMaxRequestMessageSize(),
                          csr.getServerCertificate(),
                          csr.getServerSoftwareCertificates(),
                          endpoint,
                          clientCertificate);

                  session.setLastActivateSessionServiceResult(
                      asr.getResponseHeader().getServiceResult());
                  session.setClientNonce(clientNonce);
                  session.setServerNonce(asrNonce);

                  // OPC 10000-6 §6.8.2: EphemeralKeys are single-use. Store only a freshly rotated
                  // key returned by the Server; never re-cache the CreateSession key that this
                  // ActivateSession just consumed.
                  Optional<ByteString> refreshedKey =
                      verifyActivateSessionEnhancedUserTokenKey(
                          client.getStaticEncodingContext(),
                          endpoint,
                          asr,
                          userTokenSecurityPolicy.orElse(null));
                  if (userTokenSecurityPolicy.isPresent() && refreshedKey.isPresent()) {
                    session.setUserTokenReceiverEphemeralPublicKey(
                        refreshedKey.get(), userTokenSecurityPolicy.get());
                  }

                  return completedFuture(session);
                } catch (Exception ex) {
                  return SessionFsmFactory.<OpcUaSession>failedActivation(ex);
                }
              });
    } catch (Exception ex) {
      return failedFuture(ex);
    }
  }

  private static <T> CompletableFuture<T> failedActivation(Throwable ex) {
    return failedFuture(ex);
  }

  private static CompletableFuture<OpcUaSession> reactivateSession(
      FsmContext<State, Event> ctx, OpcUaClient client, SessionFsm.SessionAttempt attempt) {

    try {
      OpcUaSession session = KEY_SESSION.get(ctx);
      assert session != null;

      IdentityProvider identityProvider = getIdentityProvider(ctx, client);
      EndpointDescription endpoint = session.getEndpoint().orElse(client.getConfig().getEndpoint());

      ByteString serverNonce = session.getServerNonce();
      Optional<SecurityPolicy> userTokenSecurityPolicy =
          identityProvider.getEnhancedUserTokenSecurityPolicy(endpoint);

      // Reactivation may have to await an in-progress reconnection, so build the request (and
      // therefore the channel-bound client and user-token signatures) only once the new channel is
      // ready. Reading getChannelThumbprint() before the handshake completes would sign over the
      // dead channel's thumbprint and be rejected. The user-token signature is built here too
      // because enhanced (ECC or RSA-DH) policies bind it to the same channel thumbprint.
      Callable<UaRequestMessageType> requestSupplier =
          () -> {
            if (!attempt.isActive()) {
              throw new UaException(StatusCodes.Bad_SessionClosed);
            }

            ByteString originalClientCertificate = session.getClientCertificate().orElse(null);
            if (originalClientCertificate != null
                && !originalClientCertificate.equals(
                    getClientCertificate(
                        client, SecurityPolicy.fromUri(endpoint.getSecurityPolicyUri())))) {
              // Part 4 6.7: a different application certificate requires a new Session. Both sides
              // are leaf certificates, so a change to the issuer chain alone is not a change.
              throw new UaException(
                  StatusCodes.Bad_SessionIdInvalid, "client application certificate changed");
            }
            Optional<ByteString> receiverKey =
                resolveReceiverEphemeralPublicKey(session, userTokenSecurityPolicy);
            if (userTokenSecurityPolicy.isPresent() && receiverKey.isEmpty()) {
              // OPC 10000-6 §6.8.2: no single-use EphemeralKey remains for the enhanced policy
              // (for example, it was consumed by a failed ActivateSession or omitted by the
              // server). Escalate to CreatingWait so CreateSession negotiates a fresh key.
              throw new UaException(
                  StatusCodes.Bad_SessionIdInvalid,
                  "missing receiver ephemeral public key for enhanced user-token reactivation");
            }

            SignedIdentityToken signedIdentityToken =
                identityProvider.getIdentityToken(
                    buildIdentityProviderContext(
                        client,
                        endpoint,
                        serverNonce,
                        userTokenSecurityPolicy.orElse(null),
                        receiverKey.orElse(null),
                        session.getServerCertificate(),
                        session.getClientNonce()));

            ActivateSessionRequest request =
                new ActivateSessionRequest(
                    withAdditionalHeader(
                        client.newRequestHeader(session.getAuthenticationToken()),
                        buildActivateSessionAdditionalHeader(
                            client.getStaticEncodingContext(), userTokenSecurityPolicy)),
                    buildClientSignature(
                        client,
                        endpoint,
                        session.getServerCertificate(),
                        serverNonce,
                        session.getClientNonce()),
                    new SignedSoftwareCertificate[0],
                    client.getConfig().getSessionLocaleIds(),
                    ExtensionObject.encode(
                        client.getStaticEncodingContext(), signedIdentityToken.getToken()),
                    signedIdentityToken.getSignature());

            if (!attempt.isActive()) {
              throw new UaException(StatusCodes.Bad_SessionClosed);
            }

            // Discard the consumed single-use key before sending so a failure cannot leave a
            // burned key cached on the Session.
            if (userTokenSecurityPolicy.isPresent()) {
              session.clearUserTokenReceiverEphemeralPublicKey();
            }

            return request;
          };

      try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
          MDCCloseable ignoredSessionId = putSessionId(session)) {

        LOGGER.debug("Sending ActivateSessionRequest...");
      }

      // Tracked so that abandoning the attempt, as disconnectAsync() does, withdraws an
      // ActivateSession not yet written.
      CompletableFuture<UaResponseMessageType> responseFuture =
          attempt.track(
              sendWhenChannelReady(
                  client.getTransport(),
                  requestSupplier,
                  client.getConfig().getRequestTimeout().longValue(),
                  attempt::setChannel));

      return responseFuture
          .thenApply(ActivateSessionResponse.class::cast)
          .thenCompose(
              asr -> {
                if (!attempt.isActive()) {
                  return failedFuture(new UaException(StatusCodes.Bad_SessionClosed));
                }

                try {
                  session.setLastActivateSessionServiceResult(
                      asr.getResponseHeader().getServiceResult());
                  session.setServerNonce(asr.getServerNonce());

                  // OPC 10000-6 §6.8.2: store only a freshly rotated key returned by the Server;
                  // never retain a consumed single-use key when the Server omits a replacement.
                  Optional<ByteString> refreshedKey =
                      verifyActivateSessionEnhancedUserTokenKey(
                          client.getStaticEncodingContext(),
                          endpoint,
                          asr,
                          userTokenSecurityPolicy.orElse(null));
                  if (userTokenSecurityPolicy.isPresent() && refreshedKey.isPresent()) {
                    session.setUserTokenReceiverEphemeralPublicKey(
                        refreshedKey.get(), userTokenSecurityPolicy.get());
                  } else {
                    session.clearUserTokenReceiverEphemeralPublicKey();
                  }

                  return completedFuture(session);
                } catch (Exception ex) {
                  return SessionFsmFactory.<OpcUaSession>failedActivation(ex);
                }
              });
    } catch (Exception ex) {
      return failedFuture(ex);
    }
  }

  private static Optional<ByteString> resolveReceiverEphemeralPublicKey(
      OpcUaSession session, Optional<SecurityPolicy> userTokenSecurityPolicy) {

    if (userTokenSecurityPolicy.isEmpty()) {
      return Optional.empty();
    }

    SecurityPolicy policy = userTokenSecurityPolicy.get();
    return session
        .getUserTokenReceiverEphemeralPublicKey(policy)
        .or(
            () ->
                session.getUserTokenReceiverEphemeralPublicKeyPolicy().isEmpty()
                    ? session.getUserTokenReceiverEphemeralPublicKey()
                    : Optional.empty());
  }

  private static void startChangeIdentity(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      OpcUaSession session,
      IdentityProvider currentProvider,
      SessionFsm.ChangeIdentityAttempt attempt) {

    try {
      EndpointDescription endpoint = session.getEndpoint().orElse(client.getConfig().getEndpoint());
      IdentityProvider newProvider = attempt.event.identityProvider;

      Optional<SecurityPolicy> currentEnhancedPolicy =
          currentProvider.getEnhancedUserTokenSecurityPolicy(endpoint);
      Optional<SecurityPolicy> newEnhancedPolicy =
          newProvider.getEnhancedUserTokenSecurityPolicy(endpoint);

      if (newEnhancedPolicy.isPresent()
          && session.getUserTokenReceiverEphemeralPublicKey(newEnhancedPolicy.get()).isEmpty()) {
        // OPC 10000-6 §6.8.2: obtain a receiver EphemeralKey for the target enhanced policy via a
        // pre-negotiation ActivateSession under the current identity before encrypting the new
        // user identity token.
        preNegotiateEnhancedUserTokenKey(
            ctx,
            client,
            session,
            endpoint,
            currentProvider,
            currentEnhancedPolicy,
            attempt,
            newEnhancedPolicy.get());
        return;
      }

      Optional<ByteString> existingKey =
          newEnhancedPolicy.flatMap(session::getUserTokenReceiverEphemeralPublicKey);

      sendChangeIdentityActivateSession(
          ctx,
          client,
          session,
          endpoint,
          currentEnhancedPolicy,
          attempt,
          session.getServerNonce(),
          newEnhancedPolicy,
          existingKey);
    } catch (Exception ex) {
      fireChangeIdentityFailure(ctx, session, attempt, ex, false);
    }
  }

  private static void preNegotiateEnhancedUserTokenKey(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      OpcUaSession session,
      EndpointDescription endpoint,
      IdentityProvider currentProvider,
      Optional<SecurityPolicy> currentEnhancedPolicy,
      SessionFsm.ChangeIdentityAttempt attempt,
      SecurityPolicy targetEnhancedPolicy) {

    ActivateSessionRequest request;
    try {
      ByteString serverNonce = session.getServerNonce();
      Optional<ByteString> currentKey =
          resolveReceiverEphemeralPublicKey(session, currentEnhancedPolicy);

      if (currentEnhancedPolicy.isPresent() && currentKey.isEmpty()) {
        // The retained enhanced identity has no remaining single-use EphemeralKey on this Session,
        // so neither pre-negotiation nor reactivation can succeed without establishing a fresh
        // Session.
        fireChangeIdentityFailure(
            ctx,
            session,
            attempt,
            new UaException(
                StatusCodes.Bad_SecurityChecksFailed,
                "missing receiver ephemeral public key for current enhanced user-token policy"),
            true);
        return;
      }

      SignedIdentityToken signedIdentityToken =
          currentProvider.getIdentityToken(
              buildIdentityProviderContext(
                  client,
                  endpoint,
                  serverNonce,
                  currentEnhancedPolicy.orElse(null),
                  currentKey.orElse(null),
                  session.getServerCertificate(),
                  session.getClientNonce()));

      request =
          new ActivateSessionRequest(
              withAdditionalHeader(
                  client.newRequestHeader(session.getAuthenticationToken()),
                  buildActivateSessionAdditionalHeader(
                      client.getStaticEncodingContext(), Optional.of(targetEnhancedPolicy))),
              buildClientSignature(
                  client,
                  endpoint,
                  session.getServerCertificate(),
                  serverNonce,
                  session.getClientNonce()),
              new SignedSoftwareCertificate[0],
              client.getConfig().getSessionLocaleIds(),
              ExtensionObject.encode(
                  client.getStaticEncodingContext(), signedIdentityToken.getToken()),
              signedIdentityToken.getSignature());

      // Discard the consumed single-use key before sending so a failure cannot leave a burned key
      // cached on the Session.
      if (currentEnhancedPolicy.isPresent()) {
        session.clearUserTokenReceiverEphemeralPublicKey();
      }
    } catch (Exception ex) {
      fireChangeIdentityFailure(ctx, session, attempt, ex, false);
      return;
    }

    try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
        MDCCloseable ignoredSessionId = putSessionId(session)) {

      LOGGER.debug(
          "Sending pre-negotiation ActivateSessionRequest for enhanced user-token policy {}...",
          targetEnhancedPolicy.getUri());
    }

    final boolean burnedCurrentEnhancedKey = currentEnhancedPolicy.isPresent();

    CompletableFuture<UaResponseMessageType> responseFuture;
    try {
      responseFuture = sendIdentityChangeRequest(ctx, client, attempt, request);
    } catch (Exception ex) {
      fireChangeIdentityFailure(ctx, session, attempt, ex, true);
      return;
    }

    responseFuture
        .thenApply(ActivateSessionResponse.class::cast)
        .whenComplete(
            (asr, ex) -> {
              if (!attempt.isActive()) {
                return;
              }

              if (ex != null) {
                Throwable cause = unwrapCompletionException(ex);
                boolean recoverSession =
                    !isIdentityChangeNotApplied(cause) || burnedCurrentEnhancedKey;
                fireChangeIdentityFailure(ctx, session, attempt, cause, recoverSession);
                return;
              }

              try {
                ByteString nextServerNonce = asr.getServerNonce();
                ByteString negotiatedKey =
                    verifyActivateSessionEnhancedUserTokenKey(
                            client.getStaticEncodingContext(), endpoint, asr, targetEnhancedPolicy)
                        .orElseThrow(
                            () ->
                                new UaException(
                                    StatusCodes.Bad_SecurityChecksFailed,
                                    "server did not return enhanced user-token key material"));

                // Do not mutate session.serverNonce or receiverEphemeralPublicKey on the transport
                // callback thread; commit them via the FSM actor while this attempt is active.
                ctx.fireEvent(
                    new Event.ChangeIdentityPreNegotiationSuccess(
                        attempt,
                        session,
                        endpoint,
                        currentEnhancedPolicy.orElse(null),
                        nextServerNonce,
                        targetEnhancedPolicy,
                        negotiatedKey));
              } catch (Exception verifyEx) {
                // The Server already accepted step 1 and rotated serverNonce, so recover the
                // Session rather than leaving it Active with a stale nonce or invalid key.
                fireChangeIdentityFailure(ctx, session, attempt, verifyEx, true);
              }
            });
  }

  private static void sendChangeIdentityActivateSession(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      OpcUaSession session,
      EndpointDescription endpoint,
      Optional<SecurityPolicy> retainedEnhancedPolicy,
      SessionFsm.ChangeIdentityAttempt attempt,
      ByteString serverNonce,
      Optional<SecurityPolicy> newEnhancedPolicy,
      Optional<ByteString> receiverEphemeralPublicKey) {

    ActivateSessionRequest request;
    try {
      IdentityProvider newProvider = attempt.event.identityProvider;

      SignedIdentityToken signedIdentityToken =
          newProvider.getIdentityToken(
              buildIdentityProviderContext(
                  client,
                  endpoint,
                  serverNonce,
                  newEnhancedPolicy.orElse(null),
                  receiverEphemeralPublicKey.orElse(null),
                  session.getServerCertificate(),
                  session.getClientNonce()));

      request =
          new ActivateSessionRequest(
              withAdditionalHeader(
                  client.newRequestHeader(session.getAuthenticationToken()),
                  buildActivateSessionAdditionalHeader(
                      client.getStaticEncodingContext(), newEnhancedPolicy)),
              buildClientSignature(
                  client,
                  endpoint,
                  session.getServerCertificate(),
                  serverNonce,
                  session.getClientNonce()),
              new SignedSoftwareCertificate[0],
              client.getConfig().getSessionLocaleIds(),
              ExtensionObject.encode(
                  client.getStaticEncodingContext(), signedIdentityToken.getToken()),
              signedIdentityToken.getSignature());

      // Part 6 §6.8.2: once sent, the single-use EphemeralKey may be consumed by the Server even if
      // authentication fails. Clear it before sending so a refused change never reuses a burned
      // key; on success only a freshly rotated key from the Server is committed in the FSM
      // transition.
      if (newEnhancedPolicy.isPresent()) {
        session.clearUserTokenReceiverEphemeralPublicKey();
      }
    } catch (Exception ex) {
      // If step-1 pre-negotiation already replaced the retained enhanced provider's key before
      // step-2 token construction failed, recover a fresh Session so the retained provider is not
      // left without its single-use key.
      boolean recoverSession =
          retainedEnhancedPolicy.isPresent()
              && resolveReceiverEphemeralPublicKey(session, retainedEnhancedPolicy).isEmpty();
      fireChangeIdentityFailure(ctx, session, attempt, ex, recoverSession);
      return;
    }

    try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
        MDCCloseable ignoredSessionId = putSessionId(session)) {

      LOGGER.debug("Sending identity-change ActivateSessionRequest...");
    }

    CompletableFuture<UaResponseMessageType> responseFuture;
    try {
      responseFuture = sendIdentityChangeRequest(ctx, client, attempt, request);
    } catch (Exception ex) {
      fireChangeIdentityFailure(ctx, session, attempt, ex, true);
      return;
    }

    responseFuture
        .thenApply(ActivateSessionResponse.class::cast)
        .whenComplete(
            (asr, ex) -> {
              if (!attempt.isActive()) {
                return;
              }

              if (ex != null) {
                Throwable cause = unwrapCompletionException(ex);
                boolean recoverSession;
                if (!isIdentityChangeNotApplied(cause)) {
                  // Ambiguous outcome (for example, a transport timeout or post-commit response
                  // encoding fault like Bad_ResponseTooLarge) or a session-level fault: recover
                  // the Session under the retained provider before exposing it as Active again.
                  recoverSession = true;
                } else {
                  // Definitive pre-commit refusal, or never sent because the Session's channel was
                  // already gone: the Server retained currentProvider. Recover to a fresh Session
                  // only if currentProvider itself requires an enhanced EphemeralKey that was just
                  // consumed, since this Session can no longer reactivate or pre-negotiate under
                  // currentProvider.
                  recoverSession =
                      retainedEnhancedPolicy.isPresent()
                          && resolveReceiverEphemeralPublicKey(session, retainedEnhancedPolicy)
                              .isEmpty();
                }

                fireChangeIdentityFailure(ctx, session, attempt, cause, recoverSession);
                return;
              }

              try {
                Optional<ByteString> refreshedKey =
                    verifyActivateSessionEnhancedUserTokenKey(
                        client.getStaticEncodingContext(),
                        endpoint,
                        asr,
                        newEnhancedPolicy.orElse(null));

                // OPC 10000-6 §6.8.2: never restore the consumed single-use key when the Server
                // omits a replacement.
                ByteString nextKey =
                    newEnhancedPolicy.isPresent() ? refreshedKey.orElse(null) : null;
                SecurityPolicy nextPolicy = nextKey != null ? newEnhancedPolicy.orElse(null) : null;

                try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                    MDCCloseable ignoredSessionId = putSessionId(session)) {

                  LOGGER.debug("Session identity changed: {}", session);
                }

                ctx.fireEvent(
                    new Event.ChangeIdentitySuccess(
                        attempt,
                        session,
                        asr.getResponseHeader().getServiceResult(),
                        asr.getServerNonce(),
                        nextKey,
                        nextPolicy));
              } catch (Exception verifyEx) {
                // The Server already accepted the identity change and rotated serverNonce, but
                // local response verification failed. Recover under the retained previous provider
                // so subsequent calls cannot run under the new identity.
                fireChangeIdentityFailure(ctx, session, attempt, verifyEx, true);
              }
            });
  }

  /**
   * Send an identity-change ActivateSession on the Session's own SecureChannel, tracked by {@code
   * attempt}.
   *
   * <p>Over a {@link ChannelBoundTransport}, the request never waits for or moves to another
   * channel: when the Session's channel is gone, it is not sent, and the returned future fails with
   * {@code Bad_ServerNotConnected}. Aborting the change cancels the returned future, which
   * withdraws the request if the transport has not written it yet.
   */
  private static CompletableFuture<UaResponseMessageType> sendIdentityChangeRequest(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      SessionFsm.ChangeIdentityAttempt attempt,
      ActivateSessionRequest request) {

    Channel sessionChannel = KEY_SESSION_CHANNEL.get(ctx);

    return attempt.track(sendOnSessionChannel(client.getTransport(), sessionChannel, request));
  }

  /**
   * Return {@code true} when {@code failure} shows the Server did not apply an identity change:
   * either it refused the change before replacing the Session's identity, or the request was never
   * sent.
   */
  private static boolean isIdentityChangeNotApplied(Throwable failure) {
    return isDefinitiveIdentityChangeRefusal(failure) || wasNotSent(failure);
  }

  /**
   * Return {@code true} when {@code failure} is a {@link ChannelBoundTransport}'s refusal to send a
   * request because its channel is no longer active: a {@code Bad_ServerNotConnected} raised by the
   * client, not a fault the Server returned.
   */
  private static boolean wasNotSent(Throwable failure) {
    return UaException.extract(failure)
        .filter(ex -> !(ex instanceof UaServiceFaultException))
        .map(ex -> ex.getStatusCode().value() == StatusCodes.Bad_ServerNotConnected)
        .orElse(false);
  }

  /**
   * Return {@code true} only when {@code failure} is a {@link UaServiceFaultException} carrying an
   * OPC 10000-4 §5.7.3.3 rejection status code that proves the Server rejected {@code
   * ActivateSession} before replacing the Session's identity. Post-commit response faults (such as
   * {@link StatusCodes#Bad_ResponseTooLarge}), session faults, and unknown status codes return
   * {@code false} so the client recovers the Session under its retained provider.
   */
  private static boolean isDefinitiveIdentityChangeRefusal(Throwable failure) {
    return UaException.extract(failure)
        .filter(UaServiceFaultException.class::isInstance)
        .map(
            ex -> {
              long code = ex.getStatusCode().value();
              return code == StatusCodes.Bad_IdentityTokenInvalid
                  || code == StatusCodes.Bad_IdentityTokenRejected
                  || code == StatusCodes.Bad_UserAccessDenied
                  || code == StatusCodes.Bad_UserSignatureInvalid
                  || code == StatusCodes.Bad_IdentityChangeNotSupported
                  || code == StatusCodes.Bad_ApplicationSignatureInvalid
                  || code == StatusCodes.Bad_SecurityPolicyRejected;
            })
        .orElse(false);
  }

  private static void fireChangeIdentityFailure(
      FsmContext<State, Event> ctx,
      OpcUaSession session,
      SessionFsm.ChangeIdentityAttempt attempt,
      Throwable failure,
      boolean recoverSession) {

    if (!attempt.isActive()) {
      return;
    }

    try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
        MDCCloseable ignoredSessionId = putSessionId(session)) {

      LOGGER.debug(
          "ChangeIdentity failed (recoverSession={}): {}",
          recoverSession,
          failure.getMessage(),
          failure);
    }

    ctx.fireEvent(new Event.ChangeIdentityFailure(attempt, failure, recoverSession));
  }

  /**
   * Send a request whose contents may bind to the carrying SecureChannel, building it only once the
   * transport's channel is ready.
   *
   * <p>A channel-bound request built eagerly (e.g. an enhanced-policy ActivateSession signature
   * over {@link OpcClientTransport#getChannelThumbprint()}) could sign over a dead channel's
   * thumbprint during a reconnect; UASC transports invoke {@code requestSupplier} only once a
   * channel is ready. Non-UASC transports build immediately. The initial ActivateSession does not
   * use this: it goes out on the channel that carried CreateSession, which is known to be ready
   * when the request is built.
   *
   * <p>A {@link ChannelBoundTransport} also reports the channel the request is written to, so the
   * caller can bind a Session to it.
   *
   * @param transport the {@link OpcClientTransport} to send on.
   * @param requestSupplier supplies the request to send, invoked once the channel is ready; any
   *     exception it throws completes the returned future exceptionally.
   * @param channelTimeoutMillis the maximum wait for a channel, or zero for no deadline.
   * @param carryingChannel receives the channel the request is written to, after the request is
   *     built and before it is written; not called by a transport that doesn't report it.
   * @return a {@link CompletableFuture} that completes successfully with the {@link
   *     UaResponseMessageType} or completes exceptionally if an error occurred.
   */
  static CompletableFuture<UaResponseMessageType> sendWhenChannelReady(
      OpcClientTransport transport,
      Callable<UaRequestMessageType> requestSupplier,
      long channelTimeoutMillis,
      Consumer<Channel> carryingChannel) {

    if (transport instanceof ChannelBoundTransport channelBound) {
      return channelBound.sendRequestMessage(
          channel -> {
            UaRequestMessageType request = requestSupplier.call();
            carryingChannel.accept(channel);
            return request;
          },
          channelTimeoutMillis);
    }

    return transport.sendRequestMessage(requestSupplier, channelTimeoutMillis);
  }

  @SuppressWarnings("Duplicates")
  private static CompletableFuture<Unit> transferSubscriptions(
      FsmContext<State, Event> ctx, OpcUaClient client, OpcUaSession session) {

    List<OpcUaSubscription> subscriptions = client.getSubscriptions();

    if (subscriptions.isEmpty()) {
      return completedFuture(Unit.VALUE);
    }

    // Pair each Subscription with its SubscriptionId once, up front. A concurrent reset() removes a
    // Subscription from the client before clearing its id, so the id is an unsynchronized read that
    // can disappear between the snapshot above and the request below; deriving the ids separately
    // would leave the results indexed against a list the request was not built from, shifting every
    // position at or after a dropped Subscription.
    record Transferable(OpcUaSubscription subscription, UInteger subscriptionId) {}

    List<Transferable> transferable =
        subscriptions.stream()
            .flatMap(s -> s.getSubscriptionId().map(id -> new Transferable(s, id)).stream())
            .toList();

    if (transferable.isEmpty()) {
      return completedFuture(Unit.VALUE);
    }

    CompletableFuture<Unit> transferFuture = new CompletableFuture<>();

    UInteger[] subscriptionIdsArray =
        transferable.stream().map(Transferable::subscriptionId).toArray(UInteger[]::new);

    TransferSubscriptionsRequest request =
        new TransferSubscriptionsRequest(
            client.newRequestHeader(session.getAuthenticationToken()), subscriptionIdsArray, true);

    try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
        MDCCloseable ignoredSessionId = putSessionId(session)) {

      LOGGER.debug("Sending TransferSubscriptionsRequest...");
    }

    client
        .getTransport()
        .sendRequestMessage(request)
        .thenApply(TransferSubscriptionsResponse.class::cast)
        .whenComplete(
            (tsr, ex) -> {
              if (tsr != null) {
                TransferResult[] results = requireNonNull(tsr.getResults());

                try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                    MDCCloseable ignoredSessionId = putSessionId(session)) {

                  LOGGER.debug(
                      "TransferSubscriptions supported: {}",
                      tsr.getResponseHeader().getServiceResult());

                  if (LOGGER.isDebugEnabled()) {
                    try {
                      Stream<UInteger> subscriptionIds = Stream.of(subscriptionIdsArray);
                      Stream<StatusCode> statusCodes =
                          Stream.of(results).map(TransferResult::getStatusCode);

                      //noinspection UnstableApiUsage
                      String[] ss =
                          Streams.zip(
                                  subscriptionIds,
                                  statusCodes,
                                  (i, s) -> {
                                    assert s != null;
                                    return String.format(
                                        "id=%s/%s",
                                        i,
                                        StatusCodes.lookup(s.value())
                                            .map(sa -> sa[0])
                                            .orElse(s.toString()));
                                  })
                              .toArray(String[]::new);

                      LOGGER.debug("TransferSubscriptions results: {}", Arrays.toString(ss));
                    } catch (Throwable t) {
                      LOGGER.error("error logging TransferSubscription results", t);
                    }
                  }
                }

                // Part 4 §5.14.7.1: a successful TransferResult carries "the sequence numbers
                // of the NotificationMessages that are available for retransmission", which is
                // what tells the client which NotificationMessages the Republish loop Part 4
                // §6.7 requires before Publish resumes can still collect. Recorded here, inline,
                // rather than dispatched: the loop runs when this Session becomes Active, and
                // the list has to be in place before it does. Indexed against the
                // SubscriptionIds the request was built from, which is what the results are a
                // "list of results for the subscriptions to transfer" of.
                for (int i = 0; i < results.length && i < subscriptionIdsArray.length; i++) {
                  TransferResult result = results[i];

                  if (result.getStatusCode().isGood()) {
                    client
                        .getPublishingManager()
                        .notifySubscriptionTransferred(
                            session, subscriptionIdsArray[i], result.getAvailableSequenceNumbers());
                  }
                }

                // Bounded by the requested Subscriptions as well: Part 4 §5.14.7.2 defines results
                // as one per requested SubscriptionId, but a Server returning a longer list must
                // not reach past the end of them.
                for (int i = 0; i < results.length && i < transferable.size(); i++) {
                  TransferResult result = results[i];

                  if (!result.getStatusCode().isGood()) {
                    handleTransferFailure(
                        ctx, session, transferable.get(i).subscription(), result.getStatusCode());
                  }
                }

                // Failed Subscriptions must be reset and unregistered before this completion can
                // move the FSM through Initializing and into Active. Otherwise reconnect recovery
                // can still see them and issue Republish requests for SubscriptionIds that were
                // not transferred to this Session.
                transferFuture.complete(Unit.VALUE);
              } else {
                StatusCode statusCode =
                    UaException.extract(ex).map(UaException::getStatusCode).orElse(StatusCode.BAD);

                try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                    MDCCloseable ignoredSessionId = putSessionId(session)) {

                  LOGGER.debug("TransferSubscriptions not supported: {}", statusCode);
                }

                for (OpcUaSubscription subscription : subscriptions) {
                  handleTransferFailure(ctx, session, subscription, statusCode);
                }

                // Bad_ServiceUnsupported is the correct response when transfers aren't
                // supported but server implementations interpret the spec differently.
                if (statusCode.value() == StatusCodes.Bad_NotImplemented
                    || statusCode.value() == StatusCodes.Bad_NotSupported
                    || statusCode.value() == StatusCodes.Bad_OutOfService
                    || statusCode.value() == StatusCodes.Bad_ServiceUnsupported) {

                  // One of the expected responses; continue moving through the FSM.

                  transferFuture.complete(Unit.VALUE);
                } else {
                  // An unexpected response; complete exceptionally and start over.
                  // Subsequent runs through the FSM will not attempt transfer because
                  // transferFailed() has been called for all the existing subscriptions.
                  // This will prevent us from getting stuck in a "loop" attempting to
                  // reconnect to a defective server that responds with a channel-level
                  // Error message to subscription transfer requests instead of an
                  // application-level ServiceFault.

                  transferFuture.completeExceptionally(ex);
                }
              }
            })
        // The whenComplete above has its own result future discarded, so a response its handling
        // can't make sense of - e.g. a Good response carrying no results at all - would otherwise
        // leave transferFuture uncompleted and the FSM parked in Transferring with no event
        // pending and no timeout. A no-op when the callback completed transferFuture itself.
        .exceptionally(
            ex -> {
              transferFuture.completeExceptionally(ex);
              return null;
            });

    return transferFuture;
  }

  /**
   * Reset and unregister a Subscription that was not transferred to {@code session}.
   *
   * <p>{@link OpcUaSubscription#handleTransferFailure(StatusCode)} performs non-overridable local
   * teardown synchronously and dispatches the overridable notification separately. Contain internal
   * failures here so one Subscription cannot leave the Session FSM in {@link State#Transferring} or
   * prevent the remaining failed Subscriptions from being reset.
   */
  private static void handleTransferFailure(
      FsmContext<State, Event> ctx,
      OpcUaSession session,
      OpcUaSubscription subscription,
      StatusCode statusCode) {

    try {
      subscription.handleTransferFailure(statusCode);
    } catch (Exception e) {
      try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
          MDCCloseable ignoredSessionId = putSessionId(session)) {

        LOGGER.warn(
            "Subscription transfer-failure cleanup failed: id={}",
            subscription.getSubscriptionId().orElse(null),
            e);
      }
    }
  }

  private static CompletableFuture<Unit> initialize(
      FsmContext<State, Event> ctx, OpcUaClient client, OpcUaSession session) {

    LinkedList<SessionFsm.SessionInitializer> initializers =
        new LinkedList<>(KEY_SESSION_INITIALIZERS.get(ctx).sessionInitializers);

    if (initializers.isEmpty()) {
      return completedFuture(Unit.VALUE);
    } else {
      return runSequentially(ctx, client, session, initializers);
    }
  }

  private static CompletableFuture<Unit> runSequentially(
      FsmContext<State, Event> ctx,
      OpcUaClient client,
      OpcUaSession session,
      LinkedList<SessionFsm.SessionInitializer> initializers) {

    if (initializers.isEmpty()) {
      return CompletableFuture.completedFuture(Unit.VALUE);
    } else {
      SessionFsm.SessionInitializer initializer = initializers.removeFirst();

      return initializer
          .initialize(client, session)
          .exceptionally(
              ex -> {
                try (MDCCloseable ignoredInstanceId = putInstanceId(ctx);
                    MDCCloseable ignoredSessionId = putSessionId(session)) {

                  LOGGER.error(
                      "Uncaught initialization error: {}",
                      initializer.getClass().getSimpleName(),
                      ex);
                }

                return Unit.VALUE;
              })
          .thenCompose(u -> runSequentially(ctx, client, session, initializers));
    }
  }

  private static CompletableFuture<ReadResponse> sendKeepAlive(
      OpcUaClient client, OpcUaSession session) {
    ReadRequest keepAliveRequest = createKeepAliveRequest(client, session);

    return client
        .getTransport()
        .sendRequestMessage(keepAliveRequest)
        .thenApply(ReadResponse.class::cast);
  }

  private static ReadRequest createKeepAliveRequest(OpcUaClient client, OpcUaSession session) {
    RequestHeader requestHeader =
        client.newRequestHeader(
            session.getAuthenticationToken(), client.getConfig().getKeepAliveTimeout());

    return new ReadRequest(
        requestHeader,
        0.0,
        TimestampsToReturn.Neither,
        new ReadValueId[] {
          new ReadValueId(
              NodeIds.Server_ServerStatus_State,
              AttributeId.Value.uid(),
              null,
              QualifiedName.NULL_VALUE)
        });
  }

  @SuppressWarnings("Duplicates")
  private static ByteString getClientCertificate(OpcUaClient client, SecurityPolicy securityPolicy)
      throws UaException {

    Optional<X509Certificate> certificate =
        getRequiredCertificateIdentity(client, securityPolicy)
            .map(CertificateIdentity::certificate);

    // A genuinely absent certificate yields NULL_VALUE; an encoding failure on a present
    // certificate is surfaced (like certificateBytes) rather than being swallowed into a silently
    // wrong signature.
    return certificate.isPresent() ? certificateBytes(certificate.get()) : ByteString.NULL_VALUE;
  }

  /**
   * Get the client identity for {@code securityPolicy}: empty on {@link SecurityPolicy#None},
   * otherwise the selected identity.
   *
   * @throws UaException with {@code Bad_ConfigurationError} if the policy is secured and the client
   *     has no compatible identity.
   */
  private static Optional<CertificateIdentity> getRequiredCertificateIdentity(
      OpcUaClient client, SecurityPolicy securityPolicy) throws UaException {

    if (securityPolicy == SecurityPolicy.None) {
      return Optional.empty();
    }

    Optional<CertificateIdentity> certificateIdentity =
        client.getCertificateIdentity(securityPolicy.getProfile());

    if (certificateIdentity.isEmpty()) {
      String reason =
          client.getConfig().getCertificateGroup().isEmpty()
              ? "no certificate group configured"
              : "no configured certificate identity is compatible";

      throw new UaException(
          StatusCodes.Bad_ConfigurationError,
          reason + " for security policy: " + securityPolicy.getUri());
    }

    return certificateIdentity;
  }

  private static ByteString certificateBytes(X509Certificate certificate) throws UaException {
    try {
      return ByteString.of(certificate.getEncoded());
    } catch (CertificateEncodingException e) {
      throw new UaException(StatusCodes.Bad_CertificateInvalid, e);
    }
  }

  /**
   * Build the ActivateSession {@code clientSignature} over the channel-bound signature data.
   *
   * <p>{@code serverCertificate} is the certificate returned by CreateSession, which may be a
   * chain. For legacy (non-enhancement) policies the client signs only its first (leaf) certificate
   * plus {@code serverNonce}. Part 4 §6.1.8 has verifiers try the leaf first and then the chain,
   * but some servers only check the leaf. Enhancement policies hash the CreateSession bytes
   * unchanged.
   */
  @SuppressWarnings("Duplicates")
  private static SignatureData buildClientSignature(
      OpcUaClient client,
      EndpointDescription endpoint,
      ByteString serverCertificate,
      ByteString serverNonce,
      ByteString clientNonce)
      throws Exception {

    SecurityPolicy securityPolicy = SecurityPolicy.fromUri(endpoint.getSecurityPolicyUri());

    if (securityPolicy == SecurityPolicy.None) {
      return new SignatureData(null, null);
    } else {
      PrivateKey privateKey =
          getRequiredCertificateIdentity(client, securityPolicy)
              .map(CertificateIdentity::keyPair)
              .map(KeyPair::getPrivate)
              .orElseThrow(
                  () ->
                      new UaException(
                          StatusCodes.Bad_ConfigurationError,
                          "client certificate identity is required for session signature"));
      ByteString clientCertificate = getClientCertificate(client, securityPolicy);
      ByteString serverChannelCertificate = resolveServerChannelCertificateBytes(client, endpoint);
      ByteString signedServerCertificate =
          securityPolicy.getProfile().secureChannelEnhancements()
              ? serverCertificate
              : certificateBytes(
                  CertificateUtil.decodeCertificate(serverCertificate.bytesOrEmpty()));

      byte[] dataToSign =
          ChannelBoundSignatureData.clientSignatureData(
              securityPolicy.getProfile(),
              client.getTransport().getChannelThumbprint(),
              serverNonce,
              signedServerCertificate,
              serverChannelCertificate,
              clientCertificate,
              clientNonce);

      // ECC policies sign with ECDSA/EdDSA, RSA-DH and legacy policies with the policy's algorithm;
      // the wire algorithm URI is populated only for legacy policies (Part 4 §7.36).
      return ChannelBoundSignatureData.sign(securityPolicy, privateKey, dataToSign);
    }
  }

  /**
   * Resolve the {@code ServerChannelCertificate} bytes for the channel-bound session signatures:
   * the established channel's leaf certificate, or {@link ByteString#NULL_VALUE} for an unsecured
   * channel. Shared by {@link #buildIdentityProviderContext} and {@link #buildClientSignature} so
   * both fill the slot identically.
   */
  private static ByteString resolveServerChannelCertificateBytes(
      OpcUaClient client, EndpointDescription endpoint) throws UaException {
    if (client.getTransport() instanceof OpcTcpClientTransport tcp) {
      return tcp.getSecureChannel()
          .orElseThrow(() -> new UaException(StatusCodes.Bad_SecureChannelClosed))
          .getRemoteCertificateBytes();
    }
    return resolveServerChannelCertificateBytes(endpoint);
  }

  private static ByteString resolveServerChannelCertificateBytes(EndpointDescription endpoint)
      throws UaException {

    ByteString serverCertificate = endpoint.getServerCertificate();

    if (serverCertificate == null || serverCertificate.isNullOrEmpty()) {
      return ByteString.NULL_VALUE;
    }

    return certificateBytes(CertificateUtil.decodeCertificate(serverCertificate.bytesOrEmpty()));
  }

  private static class SessionFaultListener implements ServiceFaultListener {

    private static final Predicate<StatusCode> SECURE_CHANNEL_ERROR =
        statusCode -> {
          long status = statusCode.value();

          return status == StatusCodes.Bad_SecureChannelIdInvalid
              || status == StatusCodes.Bad_SecurityChecksFailed
              || status == StatusCodes.Bad_TcpSecureChannelUnknown
              || status == StatusCodes.Bad_RequestTypeInvalid;
        };

    private final Logger logger = LoggerFactory.getLogger(SessionFsm.LOGGER_NAME);

    private final Fsm<State, Event> fsm;

    private SessionFaultListener(Fsm<State, Event> fsm) {
      this.fsm = fsm;
    }

    @Override
    public void onServiceFault(ServiceFault serviceFault) {
      // OpcUaClient reports faults through the overload that carries the request. Without the
      // request there is no telling which Session a session fault is about.
    }

    @Override
    public void onServiceFault(UaRequestMessageType request, ServiceFault serviceFault) {
      StatusCode serviceResult = serviceFault.getResponseHeader().getServiceResult();

      if (SECURE_CHANNEL_ERROR.test(serviceResult)) {
        logger.debug("ServiceFault: {}", serviceResult);

        // The request went out on the current SecureChannel, whichever Session it named.
        fsm.fireEvent(Event.ServiceFault.channelFault(serviceResult));
      } else if (SESSION_ERROR.test(serviceResult)) {
        logger.debug("ServiceFault: {}", serviceResult);

        NodeId authenticationToken = request.getRequestHeader().getAuthenticationToken();

        fsm.fireEvent(Event.ServiceFault.sessionFault(serviceResult, authenticationToken));
      }
    }
  }
}
