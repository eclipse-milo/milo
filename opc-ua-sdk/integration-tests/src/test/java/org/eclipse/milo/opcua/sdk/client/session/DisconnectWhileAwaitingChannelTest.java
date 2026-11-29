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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.digitalpetri.netty.fsm.ChannelFsm;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.client.DiscoveryClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.OpcUaSession;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.UaSession;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.test.TestPortAllocator;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Regression tests for #2296: {@code disconnect()} while {@link SessionFsm} is in {@link
 * State#Reactivating} or {@link State#Creating}, waiting for a channel while {@link ChannelFsm}
 * sits in {@code ReconnectWait}.
 *
 * <p>The client reaches the Server through a TCP relay ("gate") on its own port. Stopping the gate
 * closes that port so every connect attempt is refused immediately, and starting it again on the
 * same port makes the Server reachable again.
 */
@Execution(ExecutionMode.CONCURRENT)
class DisconnectWhileAwaitingChannelTest {

  /**
   * Generous upper bound for a disconnect that must return immediately rather than waiting for the
   * next reconnect (1+ s) or {@code disconnectCloseSessionTimeoutMillis} (5 s).
   */
  private static final long MAX_DISCONNECT_MS = 1_000L;

  // Baseline control for #2268: disconnecting from ReactivatingWait while the channel is down must
  // return immediately without attempting a reconnect.
  @Test
  void disconnectInReactivatingWaitReturnsImmediatelyWithoutReconnecting() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.client.connect();
      fixture.gate.stop();

      fixture.awaitStates(State.ReactivatingWait, 1);
      fixture.awaitInitialSessionInactive();

      DisconnectOutcome outcome = fixture.disconnectAndObserve();

      assertTrue(
          outcome.disconnectMs < MAX_DISCONNECT_MS,
          "disconnect() in ReactivatingWait should return immediately; took "
              + outcome.disconnectMs
              + " ms");
      assertEquals(0, outcome.connectAttemptsAfter, "no TCP connect should run after disconnect()");
      assertEquals(0, outcome.relayedAfter, "no connection should reach the Server");
      assertEquals(
          0, outcome.sessionsActivatedAfter, "no Session should activate after disconnect");
      assertEquals(State.Inactive, fixture.client.getSessionFsm().getState());
      assertEquals(com.digitalpetri.netty.fsm.State.NotConnected, fixture.channelFsm.getState());
      assertEquals(uint(1), fixture.server.getSessionManager().getCurrentSessionCount());
    }
  }

  // Regression for #2296: an application TransitionListener taking 500 ms shifts SessionFsm's
  // reactivation backoff behind ChannelFsm's reconnect delays, so Reactivating asks for a channel
  // while ChannelFsm is in ReconnectWait. Disconnecting must not shelve CloseSession or wait up to
  // 5 s for the next reconnect attempt.
  @ParameterizedTest(name = "after {0} refused connects")
  @ValueSource(ints = {1, 5})
  void disconnectInReactivatingReturnsImmediatelyWithoutReconnecting(int refusedConnects)
      throws Exception {

    try (var fixture = new Fixture()) {
      fixture.addSlowListener();
      fixture.client.connect();
      fixture.gate.stop();

      fixture.awaitStates(State.Reactivating, refusedConnects);
      fixture.awaitInitialSessionInactive();
      CompletableFuture<OpcUaSession> waitingSession = fixture.client.getSessionAsync();

      DisconnectOutcome outcome = fixture.disconnectAndObserve();

      assertTrue(
          outcome.disconnectMs < MAX_DISCONNECT_MS,
          "disconnect() in Reactivating should return immediately; took "
              + outcome.disconnectMs
              + " ms");
      assertEquals(
          0, outcome.connectAttemptsAfter, "no TCP connect should be attempted after disconnect()");
      assertEquals(0, outcome.relayedAfter, "no connection should reach the Server");
      assertEquals(
          0, outcome.sessionsActivatedAfter, "no Session should activate after disconnect");
      assertFailedWithStatus(waitingSession, StatusCodes.Bad_SessionClosed);
      assertEquals(State.Inactive, fixture.client.getSessionFsm().getState());
      assertEquals(com.digitalpetri.netty.fsm.State.NotConnected, fixture.channelFsm.getState());
      assertEquals(uint(1), fixture.server.getSessionManager().getCurrentSessionCount());
    }
  }

  // Regression for #2296: if the Server becomes reachable just before disconnect() is called in
  // Reactivating while ChannelFsm is in ReconnectWait, disconnect() must cancel the pending
  // reconnect so no SecureChannel opens and the Session is not reactivated after disconnect().
  @Test
  void disconnectInReactivatingDoesNotReactivateWhenServerReturns() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.addSlowListener();
      fixture.client.connect();
      fixture.gate.stop();

      fixture.awaitStates(State.Reactivating, 1);
      fixture.awaitInitialSessionInactive();
      fixture.gate.start();

      DisconnectOutcome outcome = fixture.disconnectAndObserve();

      assertTrue(
          outcome.disconnectMs < MAX_DISCONNECT_MS,
          "disconnect() in Reactivating should return immediately; took "
              + outcome.disconnectMs
              + " ms");
      assertEquals(0, outcome.connectAttemptsAfter, "no TCP connect should run after disconnect()");
      assertEquals(0, outcome.relayedAfter, "no connection should reach the Server");
      assertEquals(
          0, outcome.sessionsActivatedAfter, "Session must not be reactivated after disconnect()");
      assertEquals(
          uint(1),
          fixture.server.getSessionManager().getCurrentSessionCount(),
          "original Session should be left to expire rather than reactivated and closed");
      assertEquals(State.Inactive, fixture.client.getSessionFsm().getState());
      assertEquals(com.digitalpetri.netty.fsm.State.NotConnected, fixture.channelFsm.getState());

      // Client must be able to reconnect cleanly afterwards.
      fixture.client.connect();
      assertEquals(State.Active, fixture.client.getSessionFsm().getState());
    }
  }

  // Regression for #2296: connecting while the Server is unreachable leaves SessionFsm in Creating
  // waiting for a channel while ChannelFsm sits in ReconnectWait. Giving up and calling
  // disconnect() must return immediately, cancel further TCP connects, and fail connectAsync().
  @ParameterizedTest(name = "after {0} refused connects")
  @ValueSource(ints = {1, 5})
  void disconnectInCreatingReturnsImmediatelyWithoutReconnecting(int refusedConnects)
      throws Exception {

    try (var fixture = new Fixture(false)) {
      CompletableFuture<OpcUaClient> connect = fixture.client.connectAsync();

      fixture.awaitStates(State.Creating, refusedConnects);

      DisconnectOutcome outcome = fixture.disconnectAndObserve();

      assertTrue(
          outcome.disconnectMs < MAX_DISCONNECT_MS,
          "disconnect() in Creating should return immediately; took "
              + outcome.disconnectMs
              + " ms");
      assertEquals(
          0, outcome.connectAttemptsAfter, "no TCP connect should be attempted after disconnect()");
      assertEquals(0, outcome.relayedAfter, "no connection should reach the Server");
      assertEquals(
          0, outcome.sessionsActivatedAfter, "no Session should activate after disconnect");
      if (refusedConnects == 1) {
        assertFailedWithStatus(connect, StatusCodes.Bad_SessionClosed);
      } else {
        assertThrows(
            ExecutionException.class,
            () -> connect.get(5, SECONDS),
            "abandoned connectAsync() must fail");
      }
      assertEquals(State.Inactive, fixture.client.getSessionFsm().getState());
      assertEquals(com.digitalpetri.netty.fsm.State.NotConnected, fixture.channelFsm.getState());
      assertEquals(uint(0), fixture.server.getSessionManager().getCurrentSessionCount());
    }
  }

  // Regression for #2296: if the Server becomes reachable just before disconnect() cancels a
  // connectAsync() waiting in Creating, disconnect() must prevent the next reconnect from creating
  // a Session and must fail the abandoned connectAsync() with Bad_SessionClosed rather than
  // letting it succeed.
  @Test
  void disconnectInCreatingFailsConnectAndCreatesNoSessionWhenServerReturns() throws Exception {
    try (var fixture = new Fixture(false)) {
      CompletableFuture<OpcUaClient> connect = fixture.client.connectAsync();

      fixture.awaitStates(State.Creating, 1);
      fixture.gate.start();

      DisconnectOutcome outcome = fixture.disconnectAndObserve();

      assertTrue(
          outcome.disconnectMs < MAX_DISCONNECT_MS,
          "disconnect() in Creating should return immediately; took "
              + outcome.disconnectMs
              + " ms");
      assertEquals(0, outcome.connectAttemptsAfter, "no TCP connect should run after disconnect()");
      assertEquals(0, outcome.relayedAfter, "no connection should reach the Server");
      assertEquals(
          0,
          outcome.sessionsActivatedAfter,
          "no Session should be created or activated after disconnect()");
      assertFailedWithStatus(connect, StatusCodes.Bad_SessionClosed);
      assertEquals(uint(0), fixture.server.getSessionManager().getCurrentSessionCount());
      assertEquals(State.Inactive, fixture.client.getSessionFsm().getState());
      assertEquals(com.digitalpetri.netty.fsm.State.NotConnected, fixture.channelFsm.getState());

      // Client must be able to connect cleanly afterwards.
      fixture.client.connect();
      assertEquals(State.Active, fixture.client.getSessionFsm().getState());
    }
  }

  private static void assertFailedWithStatus(CompletableFuture<?> future, long expectedStatusCode) {
    ExecutionException ex =
        assertThrows(
            ExecutionException.class,
            () -> future.get(5, SECONDS),
            "future should fail with status 0x" + Long.toHexString(expectedStatusCode));

    UaException uaException = assertInstanceOf(UaException.class, ex.getCause());
    assertEquals(expectedStatusCode, uaException.getStatusCode().value());
  }

  private record DisconnectOutcome(
      long disconnectMs, int connectAttemptsAfter, int relayedAfter, int sessionsActivatedAfter) {}

  private static final class Fixture implements AutoCloseable {

    final AtomicInteger connectAttempts = new AtomicInteger();
    final AtomicInteger refusedConnects = new AtomicInteger();
    final AtomicInteger sessionsActivated = new AtomicInteger();
    final CountDownLatch initialSessionInactive = new CountDownLatch(1);

    final OpcUaServer server;
    final Gate gate;
    final OpcUaClient client;
    final ChannelFsm channelFsm;

    Fixture() throws Exception {
      this(true);
    }

    Fixture(boolean startGate) throws Exception {
      server = TestServer.create().getServer();
      server.startup().get(10, SECONDS);

      EndpointConfig serverEndpoint =
          server.getConfig().getEndpoints().stream()
              .filter(e -> e.getSecurityPolicy() == SecurityPolicy.None)
              .filter(e -> e.getHostname().equals("localhost"))
              .findFirst()
              .orElseThrow();

      gate = new Gate(serverEndpoint.getBindPort());
      if (startGate) {
        gate.start();
      }

      EndpointDescription endpoint =
          DiscoveryClient.getEndpoints(serverEndpoint.getEndpointUrl()).get(10, SECONDS).stream()
              .filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri()))
              .findFirst()
              .orElseThrow();

      client =
          OpcUaClient.create(
              OpcUaClientConfig.builder()
                  .setApplicationName(LocalizedText.english("disconnect test client"))
                  .setApplicationUri("urn:eclipse:milo:test:disconnect-client")
                  .setEndpoint(EndpointUtil.updateUrl(endpoint, "localhost", gate.port))
                  .build());

      channelFsm = ((OpcTcpClientTransport) client.getTransport()).getChannelFsm();
      channelFsm.addTransitionListener(
          (from, to, via) -> {
            if (to == com.digitalpetri.netty.fsm.State.Connecting
                || (to == com.digitalpetri.netty.fsm.State.Reconnecting && from != to)) {
              connectAttempts.incrementAndGet();
            }
            if (to == com.digitalpetri.netty.fsm.State.ReconnectWait && from != to) {
              refusedConnects.incrementAndGet();
            }
          });

      client.addSessionActivityListener(
          new SessionActivityListener() {
            @Override
            public void onSessionActive(UaSession session) {
              sessionsActivated.incrementAndGet();
            }

            @Override
            public void onSessionInactive(UaSession session) {
              initialSessionInactive.countDown();
            }
          });
    }

    /**
     * Wait for the initial session's {@code onSessionInactive} callback so its preceding
     * asynchronous {@code onSessionActive} cannot arrive after {@link #disconnectAndObserve()}
     * snapshots {@code sessionsActivated}.
     */
    void awaitInitialSessionInactive() throws InterruptedException {
      assertTrue(
          initialSessionInactive.await(5, SECONDS),
          "initial onSessionInactive did not arrive on the listener executor");
    }

    /** An application listener that takes 500 ms when the channel is lost. */
    void addSlowListener() {
      ((OpcTcpClientTransport) client.getTransport())
          .addTransitionListener(
              connected -> {
                if (!connected) {
                  try {
                    Thread.sleep(500);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
              });
    }

    /**
     * Wait until {@link SessionFsm} has stayed in {@code sessionState} for 20 ms while {@link
     * ChannelFsm} is in {@code ReconnectWait}, after at least {@code refused} refused connects.
     */
    void awaitStates(State sessionState, int refused) throws Exception {
      long deadline = System.nanoTime() + 120_000_000_000L;
      long since = 0;

      while (System.nanoTime() < deadline) {
        boolean there =
            refusedConnects.get() >= refused
                && client.getSessionFsm().getState() == sessionState
                && channelFsm.getState() == com.digitalpetri.netty.fsm.State.ReconnectWait;

        if (!there) {
          since = 0;
        } else if (since == 0) {
          since = System.nanoTime();
        } else if (System.nanoTime() - since > 20_000_000L) {
          return;
        }

        Thread.sleep(1);
      }

      throw new AssertionError(
          "SessionFsm never stayed in "
              + sessionState
              + " (current="
              + client.getSessionFsm().getState()
              + ", channel="
              + channelFsm.getState()
              + ", refused="
              + refusedConnects.get()
              + ")");
    }

    DisconnectOutcome disconnectAndObserve() throws Exception {
      int attemptsBefore = connectAttempts.get();
      int relayedBefore = gate.relayed.get();
      int activatedBefore = sessionsActivated.get();

      long start = System.nanoTime();
      client.disconnect();
      long disconnectMs = (System.nanoTime() - start) / 1_000_000L;

      // Observe past the initial 1 s reconnect delay to catch any reconnect attempt still in
      // flight after disconnect() returned.
      Thread.sleep(1_200);

      return new DisconnectOutcome(
          disconnectMs,
          connectAttempts.get() - attemptsBefore,
          gate.relayed.get() - relayedBefore,
          sessionsActivated.get() - activatedBefore);
    }

    @Override
    public void close() throws Exception {
      try {
        client.disconnectAsync().get(10, SECONDS);
      } finally {
        gate.stop();
        server.shutdown().get(10, SECONDS);
      }
    }
  }

  /** A TCP relay to the Server on a port of its own, which it can close and open again. */
  private static final class Gate {

    final AtomicInteger relayed = new AtomicInteger();
    final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    final int serverPort;
    final int port;

    volatile ServerSocket listener;

    Gate(int serverPort) throws IOException {
      this.serverPort = serverPort;
      this.port = TestPortAllocator.allocatePort();
    }

    /** Open the port: the Server is reachable. */
    void start() throws IOException {
      var socket = new ServerSocket();
      socket.setReuseAddress(true);
      socket.bind(new InetSocketAddress(InetAddress.getByName("localhost"), port));
      listener = socket;

      var acceptor = new Thread(() -> accept(socket), "gate-acceptor");
      acceptor.setDaemon(true);
      acceptor.start();
    }

    /** Close the port and every connection through it: the Server's process has stopped. */
    void stop() {
      ServerSocket socket = listener;
      if (socket != null) {
        try {
          socket.close();
        } catch (IOException ignored) {
          // closing anyway
        }
      }
      sockets.forEach(Gate::closeQuietly);
    }

    private void accept(ServerSocket socket) {
      while (!socket.isClosed()) {
        try {
          Socket client = socket.accept();
          Socket server = new Socket(InetAddress.getByName("localhost"), serverPort);
          relayed.incrementAndGet();

          sockets.add(client);
          sockets.add(server);
          relay(client, server);
          relay(server, client);
        } catch (IOException e) {
          // closed
        }
      }
    }

    private void relay(Socket from, Socket to) {
      var thread =
          new Thread(
              () -> {
                try (InputStream in = from.getInputStream();
                    OutputStream out = to.getOutputStream()) {
                  in.transferTo(out);
                } catch (IOException ignored) {
                  // one side closed
                } finally {
                  closeQuietly(from);
                  closeQuietly(to);
                  sockets.remove(from);
                  sockets.remove(to);
                }
              },
              "gate-relay");
      thread.setDaemon(true);
      thread.start();
    }

    private static void closeQuietly(Socket socket) {
      try {
        socket.close();
      } catch (IOException ignored) {
        // closing anyway
      }
    }
  }
}
