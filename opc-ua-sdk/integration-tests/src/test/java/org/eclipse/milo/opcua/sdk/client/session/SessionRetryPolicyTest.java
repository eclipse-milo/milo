/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.session;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.Channel;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.SessionRetryPolicy;
import org.eclipse.milo.opcua.sdk.client.UaSession;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestPortAllocator;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable.ChannelState;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * A client whose {@link SessionRetryPolicy} declines to retry does not send the refused identity
 * again, and disconnects.
 *
 * <p>Each test runs a Server whose identity validator the test switches between accepting and
 * rejecting logins, and counts the logins it rejects. The password travels unencrypted, so the
 * Server rejects it with {@code Bad_UserAccessDenied}.
 */
@Execution(ExecutionMode.CONCURRENT)
class SessionRetryPolicyTest {

  // Issue #2294: a listener told of the refused login ran after the retry had sent it again, and
  // a Server that locks an account after repeated failed logins could lock the client's. The
  // policy is asked before the retry is scheduled, so the refused identity is sent once.
  @Test
  void refusedIdentityAtFirstConnectIsNotSentAgain() throws Exception {
    try (var fixture = new Fixture(SessionRetryPolicy.UNLESS_IDENTITY_REJECTED)) {
      fixture.rejectLogins();

      UaException connectFailure = assertThrows(UaException.class, fixture.client::connect);

      assertEquals(StatusCodes.Bad_UserAccessDenied, connectFailure.getStatusCode().value());
      assertEquals(
          State.Inactive,
          fixture.client.getSessionFsm().getState(),
          "no retry may be scheduled once connect() has failed");

      fixture.awaitClientDisconnected();
      assertEquals(1, fixture.rejectedLogins.get());

      // The client disconnected itself as disconnect() would, so connecting again works.
      fixture.acceptLogins();
      fixture.client.connect();

      DataValue value =
          fixture.client.readValue(
              0, TimestampsToReturn.Neither, NodeIds.Server_ServerStatus_State);
      assertTrue(value.getStatusCode().isGood());
    }
  }

  // Issue #2294: after a connection loss the listener is the application's only signal, and it
  // ran too late to stop the next attempt. The policy stops at the refused reactivation, before a
  // new Session sends the identity again.
  @Test
  void refusedReactivationIsNotSentAgain() throws Exception {
    try (var fixture = new Fixture(SessionRetryPolicy.UNLESS_IDENTITY_REJECTED)) {
      var listener = new RecordingListener();
      fixture.client.addSessionActivityListener(listener);

      fixture.acceptLogins();
      fixture.client.connect();

      fixture.rejectLogins();
      fixture.loseConnection();

      assertEquals(
          List.of(
              "onSessionActive",
              "onSessionInactive",
              "onSessionAttemptFailed(REACTIVATE_SESSION, Bad_UserAccessDenied)"),
          listener.next(3),
          "the declined attempt must still be reported");

      // Listeners hear the failure after the FSM took its transition.
      assertEquals(State.Inactive, fixture.client.getSessionFsm().getState());

      fixture.awaitClientDisconnected();
      assertEquals(1, fixture.rejectedLogins.get());
    }
  }

  // Review of #2359: a listener told of the declined attempt ran before the automatic disconnect
  // started, so a connectAsync() it made was cancelled by that disconnect. With one client thread
  // the listener and the disconnect run in the order they were queued, which makes the race
  // deterministic.
  @Test
  void connectFromTheFailureCallbackIsNotUndoneByTheDisconnect() throws Exception {
    ExecutorService clientExecutor = Executors.newSingleThreadExecutor();

    try (var fixture = new Fixture(SessionRetryPolicy.UNLESS_IDENTITY_REJECTED, clientExecutor)) {
      var reconnected = new CompletableFuture<OpcUaClient>();

      fixture.client.addSessionActivityListener(
          new SessionActivityListener() {
            @Override
            public void onSessionAttemptFailed(AttemptStep step, Throwable failure) {
              fixture.acceptLogins();

              fixture
                  .client
                  .connectAsync()
                  .whenComplete(
                      (client, ex) -> {
                        if (ex != null) {
                          reconnected.completeExceptionally(ex);
                        } else {
                          reconnected.complete(client);
                        }
                      });
            }
          });

      fixture.acceptLogins();
      fixture.client.connect();

      fixture.rejectLogins();
      fixture.loseConnection();

      reconnected.get(10, SECONDS);

      DataValue value =
          fixture.client.readValue(
              0, TimestampsToReturn.Neither, NodeIds.Server_ServerStatus_State);
      assertTrue(value.getStatusCode().isGood());
    } finally {
      clientExecutor.shutdown();
    }
  }

  /** Records each callback it receives, in the order they arrive. */
  private static final class RecordingListener implements SessionActivityListener {

    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();

    @Override
    public void onSessionActive(UaSession session) {
      events.add("onSessionActive");
    }

    @Override
    public void onSessionInactive(UaSession session) {
      events.add("onSessionInactive");
    }

    @Override
    public void onSessionAttemptFailed(AttemptStep step, Throwable failure) {
      String status =
          UaException.extractStatusCode(failure)
              .flatMap(statusCode -> StatusCodes.lookup(statusCode.value()))
              .map(nameAndDescription -> nameAndDescription[0])
              .orElse("no StatusCode");

      events.add("onSessionAttemptFailed(%s, %s)".formatted(step, status));
    }

    /**
     * Take the next {@code count} events, waiting up to 10 seconds for each; an event that doesn't
     * arrive in time is {@code null}.
     */
    List<String> next(int count) throws InterruptedException {
      var next = new ArrayList<String>();

      while (next.size() < count) {
        next.add(events.poll(10, SECONDS));
      }

      return next;
    }
  }

  /**
   * A running Server whose logins the test controls, and a client, not yet connected, that logs in
   * with a user name and password and asks {@code retryPolicy} before each retry.
   */
  private static final class Fixture implements AutoCloseable {

    private static final UserTokenPolicy USERNAME_UNENCRYPTED =
        new UserTokenPolicy(
            "username", UserTokenType.UserName, null, null, SecurityPolicy.None.getUri());

    private final AtomicInteger rejectedLogins = new AtomicInteger(0);

    private volatile boolean acceptingLogins = false;

    private final OpcUaServer server;
    private final OpcUaClient client;

    Fixture(SessionRetryPolicy retryPolicy) throws Exception {
      this(retryPolicy, null);
    }

    Fixture(SessionRetryPolicy retryPolicy, @Nullable ExecutorService clientExecutor)
        throws Exception {

      int port = TestPortAllocator.allocatePort();

      EndpointConfig endpoint =
          EndpointConfig.newBuilder()
              .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
              .setBindAddress("localhost")
              .setHostname("localhost")
              .setBindPort(port)
              .setPath("/test")
              .setSecurityPolicy(SecurityPolicy.None)
              .setSecurityMode(MessageSecurityMode.None)
              .addTokenPolicy(USERNAME_UNENCRYPTED)
              .build();

      server =
          TestServer.create(
                  port,
                  new OpcUaServerConfigLimits() {},
                  config ->
                      config
                          .setEndpoints(Set.of(endpoint))
                          .setIdentityValidator(
                              new UsernameIdentityValidator(challenge -> answerLogin())))
              .getServer();
      server.startup().get(10, SECONDS);

      client =
          TestClient.create(
              server,
              transportConfig -> {
                if (clientExecutor != null) {
                  transportConfig.setExecutor(clientExecutor);
                }
              },
              config ->
                  config
                      .setIdentityProvider(new UsernameProvider("user1", "password"))
                      .setSessionRetryPolicy(retryPolicy)
                      // No keep-alive within the test's bounds: a keep-alive failure would leave
                      // Active by a different route than the connection loss being scripted.
                      .setKeepAliveInterval(uint(60_000)));
    }

    void acceptLogins() {
      acceptingLogins = true;
    }

    void rejectLogins() {
      acceptingLogins = false;
    }

    /** Drop the SecureChannel, which moves the Session from Active to ReactivatingWait. */
    void loseConnection() throws Exception {
      var transport = (OpcTcpClientTransport) client.getTransport();

      Channel channel = transport.getChannelFsm().getChannel().get(10, SECONDS);
      channel.close().syncUninterruptibly();
    }

    /** Wait for the client's transport to be disconnected, as {@code disconnect()} leaves it. */
    void awaitClientDisconnected() throws InterruptedException {
      var transport = (ChannelStateObservable) client.getTransport();

      long deadline = System.nanoTime() + SECONDS.toNanos(10);

      while (transport.getChannelState() != ChannelState.DISCONNECTED
          && System.nanoTime() < deadline) {

        Thread.sleep(10);
      }

      assertEquals(
          ChannelState.DISCONNECTED,
          transport.getChannelState(),
          "the client must disconnect when its retry policy declines");
    }

    @Override
    public void close() throws Exception {
      try {
        client.disconnectAsync().get(10, SECONDS);
      } finally {
        server.shutdown().get(10, SECONDS);
      }
    }

    private boolean answerLogin() {
      boolean accepted = acceptingLogins;

      if (!accepted) {
        rejectedLogins.incrementAndGet();
      }

      return accepted;
    }
  }
}
