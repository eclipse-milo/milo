/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

/**
 * Establishes, recovers, and updates the Session used by {@link
 * org.eclipse.milo.opcua.sdk.client.OpcUaClient}. The state machine creates and activates Sessions,
 * switches user identity on an active Session, runs initializers, and monitors connectivity. A
 * reactivation can reuse the same Session object, so object identity alone does not identify an
 * activation.
 *
 * <p>Session activity notifications run in transition order on a serial executor backed by the
 * transport's caller-owned executor. The state machine can continue while an earlier notification
 * waits to run. Consumers such as the publishing manager observe inactive before the subsequent
 * active notification, which lets them suspend and recover their work in that order. Rejected
 * dispatch moves to Milo's fallback threads and keeps this lifecycle ordering; the client does not
 * shut down the caller's executor. The state machine itself runs on the same executor, and a
 * rejected step, or a rejected completion of a caller's future, moves to a fallback thread too.
 * Every failed attempt that the state machine would retry is reported in the same order, with the
 * step that failed and its cause, so an application can see why the Session is not coming back. The
 * step is the state the attempt failed in: Creating, Activating, Transferring, Initializing or
 * Reactivating. A SecureChannel that cannot be established fails the step whose request waits for
 * it, Creating or Reactivating. An attempt that fails after the application started to disconnect
 * is not reported, whether it was in progress then or runs over a transport that is disconnected. A
 * listener that throws is logged and does not affect the state machine or the other listeners.
 *
 * <p>Because those notifications run later, a listener cannot stop the next attempt in time. The
 * decision to retry belongs to the client's {@link
 * org.eclipse.milo.opcua.sdk.client.SessionRetryPolicy}, which the state machine asks on its own
 * thread, for the same failures it reports, while it picks the failure's transition. When the
 * policy declines, the failure goes to {@code Inactive} instead of {@code CreatingWait} or {@code
 * ReactivatingWait}, so no retry is scheduled. The failure is still reported, any Session the
 * attempt leaves on the Server is closed best-effort without deleting its Subscriptions, and the
 * client is disconnected as by {@code disconnectAsync()}. That disconnect starts outside the
 * transition, but before the application can react: ahead of the failure on the listeners'
 * executor, and ahead of failing {@code connect()} and {@code getSession()} on the client's
 * executor, whichever runs first. An application that connects again from the listener, or as soon
 * as {@code connect()} fails, waits for the disconnect to finish rather than being undone by it. A
 * policy that throws is logged and treated as one that retries, since an exception while the state
 * machine picks a transition would stop it from processing events.
 *
 * <p>Changing the user identity of an active Session transitions from {@link
 * org.eclipse.milo.opcua.sdk.client.session.State#Active} to {@link
 * org.eclipse.milo.opcua.sdk.client.session.State#ChangingIdentity} and sends {@code
 * ActivateSession} on the Session's current SecureChannel. While the change is in flight, the
 * Session remains active: keep-alives, the transport connection listener, and the publishing
 * pipeline stay attached, and neither {@code onSessionInactive} nor {@code onSessionActive} fires
 * for transitions between {@code Active} and {@code ChangingIdentity}. Leaving that active pair
 * (for {@code Closing} or {@code ReactivatingWait}) aborts the pending identity change, preserves
 * the previous identity provider, tears down keep-alives and listeners, and fires {@code
 * onSessionInactive}. Calls outside {@code Active} fail fast with {@code Bad_SessionClosed} ({@code
 * Inactive}/{@code Closing}), {@code Bad_SessionNotActivated} (creating, activating, transferring,
 * initializing, or reactivating), or {@code Bad_InvalidState} (concurrent change while {@code
 * ChangingIdentity}).
 *
 * <p>The active {@link org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider} is seeded from
 * {@link org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig#getIdentityProvider()} and kept in the
 * state machine context so the client config stays immutable. A successful identity change replaces
 * that active provider for all later reactivations and new Sessions, notifies {@code
 * onSessionIdentityChanged}, and updates the Session's last {@code ActivateSession} service result.
 * A refused identity change returns to {@code Active} under the previous identity without
 * abandoning the Session or firing {@code onSessionAttemptFailed}. When the new provider requires
 * an enhanced user-token policy (ECC or RSA-DH) and the Session does not already hold an ephemeral
 * key for that policy, the state machine first sends a pre-negotiation {@code ActivateSession} with
 * the current identity and the target {@code ECDHPolicyUri} (OPC 10000-6 §6.8.2), then sends the
 * identity-change {@code ActivateSession} encrypted with the returned key.
 *
 * <p>Initializers participate in Session activation. They must complete before operations waiting
 * for an active Session can proceed. Cleanup during initialization must therefore avoid waiting on
 * work that itself needs an active Session.
 *
 * <p>A Session retains its creation endpoint and application certificates. Resolver updates apply
 * to replacement channels and new Sessions. Reactivation keeps the Session's original server
 * certificate and client nonce, but uses the replacement channel certificate and thumbprint for
 * enhanced-policy signature inputs. CreateSession captures the selected endpoint and discovery list
 * together after channel establishment so endpoint comparisons use one resolution result. Once a
 * {@code CreateSessionResponse} arrives, any subsequent client-side verification refusal or
 * activation, transfer, or initialization failure closes that unactivated Session on the Server
 * best-effort while the channel is still connected so refused Sessions are not left to accumulate
 * until timeout. Disconnecting after the Session's SecureChannel has been lost, or while creating a
 * Session without a connected channel, skips {@code CloseSession} and transitions directly to
 * {@code Inactive}, abandoning the in-flight attempt, failing pending open and session futures with
 * {@code Bad_SessionClosed}, and leaving any existing Session to expire on the Server instead of
 * waiting for a reconnect to send a request the Server would reject on the new channel. In {@code
 * Creating}, this check uses {@link
 * org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable}; a transport that does not
 * implement it is treated as connected and keeps the shelved {@code CloseSession} path. In {@code
 * Reactivating}, {@code Active} and {@code ReactivatingWait}, the check is whether the Session's
 * SecureChannel can still carry {@code CloseSession}, as described next.
 *
 * <p>A Session belongs to one SecureChannel: the one that carried its {@code CreateSession}, and
 * after that the one that carried its last successful {@code ActivateSession} (OPC 10000-4
 * §5.7.2.1, §5.7.3.1). The Server rejects the Session's requests on any other channel. Over a
 * transport that implements {@link
 * org.eclipse.milo.opcua.stack.transport.client.ChannelBoundTransport}, as Milo's UASC transports
 * do, the state machine records that channel from the request that carried it, and never takes the
 * transport's current channel in its place. The first {@code ActivateSession}, the {@code
 * ActivateSession} requests of an identity change, and every {@code CloseSession}, including the
 * best-effort close of a refused or abandoned Session, go out on the recorded channel only. When
 * that channel is no longer active, {@code CloseSession} is skipped and the Session is left to
 * expire on the Server; it is never sent on a replacement channel. An identity change is not sent
 * either. It fails with {@code Bad_ServerNotConnected} and is handled like a refusal from the
 * Server: the previous identity stays, and the lost connection, once reported, reactivates the
 * Session. Reaching {@code Active} after the recorded channel was lost counts as a lost connection,
 * and the Session is reactivated on the transport's next channel.
 *
 * <p>A transport without {@code ChannelBoundTransport} gets best effort: {@code CloseSession} goes
 * out on whatever channel the transport has, when its channel state from {@code
 * ChannelStateObservable} is {@code CONNECTED} and, if it implements {@link
 * org.eclipse.milo.opcua.stack.transport.client.CurrentChannelProvider}, its current channel is
 * still the one it had when the Session became active. A transport implementing neither capability
 * always attempts {@code CloseSession}, and a channel change can carry it to a channel the Server
 * rejects it on.
 *
 * <p>An attempt the state machine abandons gives up its request as well as its completions. Leaving
 * {@code Creating} or {@code Reactivating}, or aborting an identity change, cancels the response
 * future of the attempt's request in flight. A UASC transport then withdraws that request if it has
 * not written it yet, so a CreateSession, a reactivation after {@code disconnectAsync()}, or an
 * identity change the caller was told had failed does not reach the Server later, for example on
 * the next channel. A request already written stays written; the attempt ignores its response.
 */
package org.eclipse.milo.opcua.sdk.client.session;
