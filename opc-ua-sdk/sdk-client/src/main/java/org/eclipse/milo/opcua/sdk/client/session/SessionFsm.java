/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.session;

import com.digitalpetri.fsm.Fsm;
import com.digitalpetri.fsm.FsmContext;
import com.google.common.util.concurrent.MoreExecutors;
import io.netty.channel.Channel;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaSession;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionResponse;
import org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.jspecify.annotations.Nullable;

public class SessionFsm {

  static final String LOGGER_NAME = "org.eclipse.milo.opcua.sdk.client.SessionFsm";

  private final List<SessionInitializer> sessionInitializers;
  private final List<SessionActivityListener> sessionActivityListeners;
  private final AtomicReference<@Nullable CompletableFuture<OpcUaSession>> activeSessionFutureRef;

  private final Fsm<State, Event> fsm;

  SessionFsm(
      Fsm<State, Event> fsm,
      Executor executor,
      IdentityProvider initialIdentityProvider,
      AtomicReference<@Nullable CompletableFuture<OpcUaSession>> activeSessionFutureRef) {
    this.fsm = fsm;
    this.activeSessionFutureRef = activeSessionFutureRef;

    sessionInitializers =
        fsm.getFromContext(
            ctx -> {
              KEY_SESSION_INITIALIZERS.set(ctx, new SessionInitializers());
              return KEY_SESSION_INITIALIZERS.get(ctx).sessionInitializers;
            });

    sessionActivityListeners =
        fsm.getFromContext(
            ctx -> {
              KEY_SESSION_ACTIVITY_LISTENERS.set(ctx, new SessionActivityListeners(executor));
              return KEY_SESSION_ACTIVITY_LISTENERS.get(ctx).sessionActivityListeners;
            });

    fsm.getFromContext(
        ctx -> {
          KEY_IDENTITY_PROVIDER.set(ctx, initialIdentityProvider);
          return null;
        });
  }

  public CompletableFuture<OpcUaSession> openSession() {
    Event.OpenSession openSession = new Event.OpenSession();

    fsm.fireEvent(openSession);

    return openSession.future;
  }

  public CompletableFuture<Unit> closeSession() {
    Event.CloseSession closeSession = new Event.CloseSession();

    fsm.fireEvent(closeSession);

    return closeSession.future;
  }

  /**
   * Change the user identity of the active Session using {@code identityProvider}.
   *
   * <p>Requires the state machine to be in {@link State#Active}. Calls outside {@code Active} fail
   * immediately without waiting for session establishment or recovery. On success, {@code
   * identityProvider} becomes the active provider for subsequent reactivations and new Sessions.
   *
   * @param identityProvider the new {@link IdentityProvider} to authenticate with.
   * @return a {@link CompletableFuture} that completes with the active {@link OpcUaSession} after
   *     the Server accepts the identity change, or completes exceptionally on failure.
   */
  public CompletableFuture<OpcUaSession> changeIdentity(IdentityProvider identityProvider) {
    Objects.requireNonNull(identityProvider, "identityProvider");

    Event.ChangeIdentity changeIdentity = new Event.ChangeIdentity(identityProvider);

    fsm.fireEvent(changeIdentity);

    return changeIdentity.future;
  }

  public CompletableFuture<OpcUaSession> getSession() {
    CompletableFuture<OpcUaSession> cached = activeSessionFutureRef.get();
    if (cached != null) {
      return cached;
    }

    CompletableFuture<OpcUaSession> future =
        fsm.getFromContext(
            ctx -> {
              State state = ctx.currentState();

              if (state == State.Active || state == State.ChangingIdentity) {
                SessionFuture sf = KEY_SESSION_FUTURE.get(ctx);

                assert sf != null;

                return sf.future;
              } else {
                return null;
              }
            });

    if (future != null) {
      return future;
    } else {
      // "Slow" path... not activated yet.
      Event.GetSession getSession = new Event.GetSession();

      fsm.fireEvent(getSession);

      return getSession.future;
    }
  }

  /**
   * Get the current state of the SessionFsm.
   *
   * @return the current {@link State} of the SessionFsm.
   */
  public State getState() {
    return fsm.getState();
  }

  Fsm<State, Event> getFsm() {
    return fsm;
  }

  public void addInitializer(SessionInitializer initializer) {
    sessionInitializers.add(initializer);
  }

  public void removeInitializer(SessionInitializer initializer) {
    sessionInitializers.remove(initializer);
  }

  public void addActivityListener(SessionActivityListener listener) {
    sessionActivityListeners.add(listener);
  }

  public void removeActivityListener(SessionActivityListener listener) {
    sessionActivityListeners.remove(listener);
  }

  static final FsmContext.Key<Long> KEY_WAIT_TIME = new FsmContext.Key<>("delay", Long.class);

  static final FsmContext.Key<ScheduledFuture> KEY_WAIT_FUTURE =
      new FsmContext.Key<>("delayFuture", ScheduledFuture.class);

  static final FsmContext.Key<CloseFuture> KEY_CLOSE_FUTURE =
      new FsmContext.Key<>("closeFuture", CloseFuture.class);

  /**
   * A CloseSession that arrived while an attempt was in progress, and waits on the shelf until the
   * attempt ends.
   *
   * <p>Set when a CloseSession is shelved and removed on entry to {@link State#Inactive}, which
   * every route a CloseSession takes ends in. While it is set no attempt is retried, so a failed
   * attempt is not reported to {@link
   * SessionActivityListener#onSessionAttemptFailed(SessionActivityListener.AttemptStep,
   * Throwable)}.
   */
  static final FsmContext.Key<Event.CloseSession> KEY_SHELVED_CLOSE_SESSION =
      new FsmContext.Key<>("shelvedCloseSession", Event.CloseSession.class);

  static final FsmContext.Key<OpcUaSession> KEY_SESSION =
      new FsmContext.Key<>("session", OpcUaSession.class);

  /**
   * A Session that exists on the Server but has not been established yet, i.e. it is not reachable
   * via {@link #KEY_SESSION} because the FSM has not reached {@link State#Active}.
   *
   * <p>Set as soon as the {@link CreateSessionResponse} arrives (before client-side verification
   * runs) and removed when establishment fails or on entry to {@link State#Active}. If verification
   * refuses the response or a later establishment step fails, the Session is closed on the Server
   * rather than left to expire on its own when the Session timeout elapses.
   */
  static final FsmContext.Key<PendingSession> KEY_PENDING_SESSION =
      new FsmContext.Key<>("pendingSession", PendingSession.class);

  static final FsmContext.Key<SessionFuture> KEY_SESSION_FUTURE =
      new FsmContext.Key<>("sessionFuture", SessionFuture.class);

  static final FsmContext.Key<SessionAttempt> KEY_SESSION_ATTEMPT =
      new FsmContext.Key<>("sessionAttempt", SessionAttempt.class);

  /**
   * The number of consecutive keep-alive failures observed during the current Session epoch.
   *
   * <p>A new instance is created on every entry to {@link State#Active}, and the value it holds
   * identifies the epoch it belongs to: a keep-alive that was sent on a previous epoch captures
   * that epoch's instance and can tell, when it eventually completes, that it is no longer the
   * current one.
   */
  static final FsmContext.Key<AtomicLong> KEY_KEEP_ALIVE_FAILURE_COUNT =
      new FsmContext.Key<>("keepAliveFailureCount", AtomicLong.class);

  static final FsmContext.Key<ScheduledFuture> KEY_KEEP_ALIVE_SCHEDULED_FUTURE =
      new FsmContext.Key<>("keepAliveScheduledFuture", ScheduledFuture.class);

  static final FsmContext.Key<ChannelStateObservable.TransitionListener>
      KEY_CHANNEL_STATE_TRANSITION_LISTENER =
          new FsmContext.Key<>(
              "channelStateTransitionListener", ChannelStateObservable.TransitionListener.class);

  static final FsmContext.Key<SessionInitializers> KEY_SESSION_INITIALIZERS =
      new FsmContext.Key<>("sessionInitializers", SessionInitializers.class);

  static final FsmContext.Key<SessionActivityListeners> KEY_SESSION_ACTIVITY_LISTENERS =
      new FsmContext.Key<>("sessionActivityListeners", SessionActivityListeners.class);

  /**
   * The active {@link IdentityProvider} used for Session creation, activation, reactivation, and
   * identity-change pre-negotiation. Seeded from {@link
   * org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig#getIdentityProvider()} and replaced only
   * when an explicit {@link #changeIdentity(IdentityProvider)} succeeds.
   */
  static final FsmContext.Key<IdentityProvider> KEY_IDENTITY_PROVIDER =
      new FsmContext.Key<>("identityProvider", IdentityProvider.class);

  static final FsmContext.Key<ChangeIdentityAttempt> KEY_CHANGE_IDENTITY_ATTEMPT =
      new FsmContext.Key<>("changeIdentityAttempt", ChangeIdentityAttempt.class);

  /**
   * A Session created on the Server, and the SecureChannel that carried its CreateSession.
   *
   * <p>Until it is activated, the Server accepts the Session's requests only on that channel (OPC
   * 10000-4 §5.7.3.1, §5.7.4.1).
   *
   * @param response the {@link CreateSessionResponse} that created the Session.
   * @param channel the channel that carried CreateSession, or {@code null} if the transport does
   *     not report it.
   */
  record PendingSession(CreateSessionResponse response, @Nullable Channel channel) {}

  /**
   * One attempt at a Session operation that the state machine can abandon. Once deactivated, the
   * attempt's completions are ignored, and the request it has in flight is withdrawn if the
   * transport has not written it yet.
   */
  abstract static class Attempt {
    private final AtomicBoolean active = new AtomicBoolean(true);
    private volatile @Nullable CompletableFuture<?> request;

    boolean isActive() {
      return active.get();
    }

    /**
     * Abandon this attempt and cancel the response future of its request in flight, if any.
     *
     * @return {@code true} if this call abandoned the attempt, {@code false} if it was already
     *     inactive.
     */
    boolean deactivate() {
      if (!active.compareAndSet(true, false)) {
        return false;
      }

      CompletableFuture<?> inFlight = request;
      if (inFlight != null) {
        inFlight.cancel(false);
      }

      return true;
    }

    /**
     * Record {@code response} as the response future of this attempt's request in flight, so {@link
     * #deactivate()} can withdraw the request. If the attempt is already inactive, cancel {@code
     * response} now.
     *
     * @param response the response future the transport returned for the request.
     * @return {@code response}.
     */
    <T> CompletableFuture<T> track(CompletableFuture<T> response) {
      // deactivate() writes active before it reads request, and this writes request before it
      // reads active, so at least one of them sees the other's write and cancels.
      request = response;

      if (!active.get()) {
        response.cancel(false);
      }

      return response;
    }
  }

  static final class SessionAttempt extends Attempt {
    private volatile @Nullable Channel channel;

    /**
     * Get the SecureChannel this attempt's request was built for and written to.
     *
     * @return the channel, or {@code null} before the request is built or if the transport does not
     *     report it.
     */
    @Nullable Channel channel() {
      return channel;
    }

    void setChannel(Channel channel) {
      this.channel = channel;
    }
  }

  static final class ChangeIdentityAttempt extends Attempt {
    final Event.ChangeIdentity event;

    ChangeIdentityAttempt(Event.ChangeIdentity event) {
      this.event = event;
    }
  }

  static class CloseFuture {
    final CompletableFuture<Unit> future = new CompletableFuture<>();
  }

  static class SessionFuture {
    final CompletableFuture<OpcUaSession> future = new CompletableFuture<>();
  }

  static class SessionInitializers {
    private SessionInitializers() {}

    final List<SessionInitializer> sessionInitializers = new CopyOnWriteArrayList<>();
  }

  static class SessionActivityListeners {
    final Executor executor;

    private SessionActivityListeners(Executor delegate) {
      executor = MoreExecutors.newSequentialExecutor(RejectedExecutionFallback.wrap(delegate));
    }

    final List<SessionActivityListener> sessionActivityListeners = new CopyOnWriteArrayList<>();
  }

  public interface SessionInitializer {

    CompletableFuture<Unit> initialize(OpcUaClient client, OpcUaSession session);
  }
}
