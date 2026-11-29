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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTarget;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OpcUaServerLifecycleParticipantTest {

  private final List<OpcUaServer> servers = new ArrayList<>();
  private final List<ExecutorService> executors = new ArrayList<>();

  @AfterEach
  void tearDown() throws Exception {
    // Teardown is a real assertion: any server still on this list must shut down cleanly. Tests
    // that deliberately fail shutdown assert on the failure themselves and then remove the server.
    for (OpcUaServer server : servers) {
      server.shutdown().get(5, TimeUnit.SECONDS);
    }
    executors.forEach(ExecutorService::shutdownNow);
  }

  // The participant seam exists specifically to finish application initialization before a
  // transport can expose the server.
  @Test
  void participantStartupCompletesBeforeTransportBind() throws Exception {
    AtomicBoolean participantStarted = new AtomicBoolean();
    RecordingTransport transport = new RecordingTransport();
    transport.onBind = () -> assertTrue(participantStarted.get());
    OpcUaServer server = newServer(transport);

    server.addLifecycleParticipant(
        participant(
            () -> {
              assertTrue(server.getEventInstantiator().isRunning());
              assertTrue(
                  server
                      .getAddressSpaceManager()
                      .isRegistered(server.getOpcUaNamespace().getNodeManager()));
              participantStarted.set(true);
            },
            () -> {}));

    server.startup().get(5, TimeUnit.SECONDS);

    assertTrue(transport.bound);
  }

  @Test
  void participantsStartInRegistrationOrder() throws Exception {
    List<String> events = new ArrayList<>();
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(participant(() -> events.add("start-a"), () -> {}));
    server.addLifecycleParticipant(participant(() -> events.add("start-b"), () -> {}));
    server.addLifecycleParticipant(participant(() -> events.add("start-c"), () -> {}));

    server.startup().get(5, TimeUnit.SECONDS);

    assertEquals(List.of("start-a", "start-b", "start-c"), events);
  }

  // Shutdown must remove external visibility before application components release address-space
  // state, and reverse ordering lets dependent participants unwind safely.
  @Test
  void shutdownUnbindsTransportThenStopsParticipantsInReverseOrder() throws Exception {
    List<String> events = new ArrayList<>();
    RecordingTransport transport = new RecordingTransport(events);
    OpcUaServer server = newServer(transport);
    server.addLifecycleParticipant(
        participant(
            () -> {},
            () -> {
              assertTrue(
                  server
                      .getAddressSpaceManager()
                      .isRegistered(server.getOpcUaNamespace().getNodeManager()));
              events.add("stop-a");
            }));
    server.addLifecycleParticipant(
        participant(
            () -> {},
            () -> {
              assertTrue(
                  server
                      .getAddressSpaceManager()
                      .isRegistered(server.getOpcUaNamespace().getNodeManager()));
              events.add("stop-b");
            }));

    server.startup().get(5, TimeUnit.SECONDS);
    events.clear();
    server.shutdown().get(5, TimeUnit.SECONDS);

    assertEquals(List.of("unbind", "stop-b", "stop-a"), events);
  }

  // Until a transport's last channel has closed, a client can still send requests, and serving them
  // needs the participants, sessions, and namespaces. So the teardown stops those only once the
  // transports have closed their channels, and until then the shutdown is not over for any caller,
  // even after another caller has completed its own future.
  @Test
  void shutdownStopsParticipantsOnlyOnceTheTransportsChannelsHaveClosed() throws Exception {
    var heldClose = new HeldClose();
    var transport =
        new OpcTcpServerTransport(
            OpcTcpServerTransportConfig.newBuilder()
                .setChannelPipelineCustomizer(pipeline -> pipeline.addFirst(heldClose))
                .build());
    var participantStopped = new AtomicBoolean();
    int port = unusedPort();
    OpcUaServer server = newServer(port, transport, config -> {});
    server.addLifecycleParticipant(participant(() -> {}, () -> participantStopped.set(true)));
    server.startup().get(5, TimeUnit.SECONDS);

    try (var client = new Socket("localhost", port)) {
      await(heldClose.installed);

      CompletableFuture<OpcUaServer> first = server.shutdown();
      await(heldClose.requested);

      assertFalse(participantStopped.get(), "a client's channel is still open");
      assertTrue(first.complete(server));
      assertFalse(server.shutdown().isDone(), "one caller's future does not end the shutdown");

      heldClose.release();

      server.shutdown().get(5, TimeUnit.SECONDS);
      assertTrue(participantStopped.get());
    }
  }

  // A transport that fails to unbind, even by throwing at once, must not cut the teardown short:
  // the participants still stop, and the shutdown still finishes, with the failure, for every
  // caller.
  @Test
  void transportThatThrowsFromUnbindDoesNotSkipTheRestOfTheShutdown() throws Exception {
    var participantStopped = new AtomicBoolean();
    OpcUaServer server = newServer(4840, new UnbindThrowsTcpTransport(), config -> {});
    server.addLifecycleParticipant(participant(() -> {}, () -> participantStopped.set(true)));
    server.startup().get(5, TimeUnit.SECONDS);

    CompletableFuture<OpcUaServer> shutdown = assertDoesNotThrow(server::shutdown);

    ExecutionException failure =
        assertThrows(ExecutionException.class, () -> shutdown.get(5, TimeUnit.SECONDS));
    assertEquals("unbind failed", failure.getCause().getMessage());
    assertTrue(participantStopped.get());

    assertThrows(ExecutionException.class, () -> server.shutdown().get(5, TimeUnit.SECONDS));
    servers.remove(server);
  }

  // A pipeline handler can refuse a client's channel close, and Netty then leaves the channel open.
  // A shutdown must not finish, or stop what the client can reach, with that channel open: the
  // transport closes it past the pipeline, and the shutdown completes once it has.
  @Test
  void shutdownClosesAChannelThatRefusesItsClose() throws Exception {
    var refusesFirstClose = new RefusesFirstClose();
    var transport =
        new OpcTcpServerTransport(
            OpcTcpServerTransportConfig.newBuilder()
                .setChannelPipelineCustomizer(pipeline -> pipeline.addFirst(refusesFirstClose))
                .build());
    var participantStops = new AtomicInteger();
    int port = unusedPort();
    OpcUaServer server = newServer(port, transport, config -> {});
    server.addLifecycleParticipant(participant(() -> {}, participantStops::incrementAndGet));
    server.startup().get(5, TimeUnit.SECONDS);

    try (var client = new Socket("localhost", port)) {
      await(refusesFirstClose.installed);

      assertEquals(server, server.shutdown().get(5, TimeUnit.SECONDS));

      assertFalse(refusesFirstClose.channel.isOpen());
      assertEquals(1, refusesFirstClose.closeRequests.get());
      assertEquals(1, participantStops.get());
    }
  }

  @Test
  void participantStartupFailureRollsBackOnlySuccessfulParticipants() throws Exception {
    List<String> events = new ArrayList<>();
    RuntimeException startupFailure = new RuntimeException("start-b");
    RecordingTransport transport = new RecordingTransport(events);
    OpcUaServer server = newServer(transport);
    server.addLifecycleParticipant(
        participant(() -> events.add("start-a"), () -> events.add("stop-a")));
    server.addLifecycleParticipant(
        participant(
            () -> {
              events.add("start-b");
              throw startupFailure;
            },
            () -> events.add("stop-b")));
    server.addLifecycleParticipant(
        participant(() -> events.add("start-c"), () -> events.add("stop-c")));

    CompletableFuture<OpcUaServer> startup = server.startup();
    CompletableFuture<Throwable> callbackFailure = new CompletableFuture<>();
    startup.whenComplete((result, failure) -> callbackFailure.complete(failure));
    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> startup.get(5, TimeUnit.SECONDS));

    assertSame(startupFailure, ex.getCause());
    assertSame(startupFailure, callbackFailure.get(5, TimeUnit.SECONDS));
    assertEquals(List.of("start-a", "start-b", "stop-a"), events);
    assertFalse(transport.bound);

    server.shutdown().get(5, TimeUnit.SECONDS);
    assertEquals(List.of("start-a", "start-b", "stop-a"), events);
  }

  @Test
  void transportStartupFailureRollsBackStartedParticipants() throws Exception {
    List<String> events = new ArrayList<>();
    RecordingTransport transport = new RecordingTransport(events);
    transport.bindFailure = new Exception("bind");
    OpcUaServer server = newServer(transport);
    server.addLifecycleParticipant(
        participant(() -> events.add("participant-start"), () -> events.add("participant-stop")));

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> server.startup().get(5, TimeUnit.SECONDS));

    UaException cause = assertInstanceOf(UaException.class, ex.getCause());
    assertEquals(StatusCodes.Bad_ConfigurationError, cause.getStatusCode().value());
    assertEquals(List.of("participant-start", "bind", "unbind", "participant-stop"), events);
  }

  // The startup exception is the actionable failure; rollback exceptions remain available without
  // preventing later participants from being cleaned up.
  @Test
  void startupRollbackPreservesPrimaryFailureAndSuppressesCleanupFailures() {
    RuntimeException cleanupA = new RuntimeException("cleanup-a");
    RuntimeException cleanupB = new RuntimeException("cleanup-b");
    RuntimeException startupFailure = new RuntimeException("start-c");
    List<String> events = new ArrayList<>();
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(
        participant(
            () -> events.add("start-a"),
            () -> {
              events.add("stop-a");
              throw cleanupA;
            }));
    server.addLifecycleParticipant(
        participant(
            () -> events.add("start-b"),
            () -> {
              events.add("stop-b");
              throw cleanupB;
            }));
    server.addLifecycleParticipant(
        participant(
            () -> {
              throw startupFailure;
            },
            () -> {}));

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> server.startup().get(5, TimeUnit.SECONDS));

    assertSame(startupFailure, ex.getCause());
    assertEquals(List.of(cleanupB, cleanupA), List.of(startupFailure.getSuppressed()));
    assertEquals(List.of("start-a", "start-b", "stop-b", "stop-a"), events);

    // The rollback did not clean up, so the shutdown that ends the server fails too, as an
    // ordinary shutdown would, without stopping the participants a second time.
    ExecutionException shutdownFailure =
        assertThrows(ExecutionException.class, () -> server.shutdown().get(5, TimeUnit.SECONDS));
    assertSame(cleanupB, shutdownFailure.getCause());
    assertEquals(List.of(cleanupA), List.of(cleanupB.getSuppressed()));
    assertEquals(List.of("start-a", "start-b", "stop-b", "stop-a"), events);
    servers.remove(server);
  }

  // A failed startup rolls back, and what the rollback could not clean up is part of the server's
  // shutdown. Here the rollback fails to unbind the transport, so its listener may still accept:
  // neither a shutdown that overlaps the rollback nor a later one may report success, and each
  // reports the unbind's own exception, as an ordinary shutdown would, so a caller handling it by
  // type finds it.
  @Test
  void shutdownReportsWhatTheStartupRollbackCouldNotUnbind() throws Exception {
    var inUnbind = new CountDownLatch(1);
    var releaseUnbind = new CountDownLatch(1);
    var unbinds = new AtomicInteger();
    var unbindFailure = new IllegalStateException("rollback unbind failed");
    var transport =
        new OpcServerTransport() {
          @Override
          public void bind(ServerApplicationContext context, InetSocketAddress bindAddress) {}

          @Override
          public void unbind() {
            unbinds.incrementAndGet();
            inUnbind.countDown();
            await(releaseUnbind);
            throw unbindFailure;
          }
        };
    // The server binds its endpoint, then fails startup on a target its transport cannot dial.
    var target =
        ReverseConnectTarget.builder()
            .setEndpointUrl("opc.tcp://localhost:4840/milo")
            .setClientListenerUrl("opc.tcp://localhost:5000")
            .build();
    OpcUaServer server =
        newServer(4840, transport, config -> config.addReverseConnectTarget(target));

    CompletableFuture<OpcUaServer> startup = server.startup();
    await(inUnbind);
    CompletableFuture<OpcUaServer> overlapping = server.shutdown();
    releaseUnbind.countDown();

    assertThrows(ExecutionException.class, () -> startup.get(5, TimeUnit.SECONDS));
    for (CompletableFuture<OpcUaServer> shutdown : List.of(overlapping, server.shutdown())) {
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> shutdown.get(5, TimeUnit.SECONDS));
      assertSame(unbindFailure, failure.getCause());
    }
    assertEquals(1, unbinds.get());
    servers.remove(server);
  }

  @Test
  void shutdownAttemptsEveryParticipantAndAggregatesFailures() throws Exception {
    RuntimeException cleanupA = new RuntimeException("cleanup-a");
    RuntimeException cleanupB = new RuntimeException("cleanup-b");
    List<String> events = new ArrayList<>();
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(
        participant(
            () -> {},
            () -> {
              events.add("stop-a");
              throw cleanupA;
            }));
    server.addLifecycleParticipant(
        participant(
            () -> {},
            () -> {
              events.add("stop-b");
              throw cleanupB;
            }));
    server.startup().get(5, TimeUnit.SECONDS);

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> server.shutdown().get(5, TimeUnit.SECONDS));

    assertSame(cleanupB, ex.getCause());
    assertEquals(List.of(cleanupA), List.of(cleanupB.getSuppressed()));
    assertEquals(List.of("stop-b", "stop-a"), events);

    // Shutdown ran every teardown step and its single-flight future is permanently failed; remove
    // the server so tearDown stays a strict success assertion for every other test.
    servers.remove(server);
  }

  @Test
  void registrationAndRemovalAreRejectedOnceStartupBegins() throws Exception {
    CountDownLatch startupEntered = new CountDownLatch(1);
    CountDownLatch releaseStartup = new CountDownLatch(1);
    Lifecycle blockingParticipant =
        participant(
            () -> {
              startupEntered.countDown();
              await(releaseStartup);
            },
            () -> {});
    Lifecycle lateParticipant = participant(() -> {}, () -> {});
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(blockingParticipant);

    //noinspection resource
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<CompletableFuture<OpcUaServer>> firstStartup = executor.submit(server::startup);
      assertTrue(startupEntered.await(5, TimeUnit.SECONDS));

      assertThrows(
          IllegalStateException.class, () -> server.addLifecycleParticipant(lateParticipant));
      assertThrows(
          IllegalStateException.class,
          () -> server.removeLifecycleParticipant(blockingParticipant));

      releaseStartup.countDown();
      firstStartup.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS);

      assertThrows(
          IllegalStateException.class, () -> server.addLifecycleParticipant(lateParticipant));
      assertThrows(
          IllegalStateException.class,
          () -> server.removeLifecycleParticipant(blockingParticipant));
    } finally {
      releaseStartup.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void removalBeforeStartupReturnsOwnershipToCaller() throws Exception {
    AtomicInteger starts = new AtomicInteger();
    AtomicInteger stops = new AtomicInteger();
    Lifecycle participant = participant(starts::incrementAndGet, stops::incrementAndGet);
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(participant);

    assertThrows(IllegalArgumentException.class, () -> server.addLifecycleParticipant(participant));
    assertTrue(server.removeLifecycleParticipant(participant));
    assertFalse(server.removeLifecycleParticipant(participant));

    server.startup().get(5, TimeUnit.SECONDS);
    server.shutdown().get(5, TimeUnit.SECONDS);

    assertEquals(0, starts.get());
    assertEquals(0, stops.get());
  }

  // A concurrent caller must join the in-progress startup rather than starting participants a
  // second time.
  @Test
  void concurrentStartupCallsJoinOneStartupAndStartParticipantsOnce() throws Exception {
    CountDownLatch startupEntered = new CountDownLatch(1);
    CountDownLatch releaseStartup = new CountDownLatch(1);
    AtomicInteger starts = new AtomicInteger();
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(
        participant(
            () -> {
              starts.incrementAndGet();
              startupEntered.countDown();
              await(releaseStartup);
            },
            () -> {}));

    //noinspection resource
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<CompletableFuture<OpcUaServer>> firstCall = executor.submit(server::startup);
      assertTrue(startupEntered.await(5, TimeUnit.SECONDS));

      CompletableFuture<OpcUaServer> concurrentCall = server.startup();
      releaseStartup.countDown();
      CompletableFuture<OpcUaServer> originalCall = firstCall.get(5, TimeUnit.SECONDS);

      assertEquals(server, originalCall.get(5, TimeUnit.SECONDS));
      assertEquals(server, concurrentCall.get(5, TimeUnit.SECONDS));
      assertEquals(1, starts.get());
    } finally {
      releaseStartup.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void shutdownBeforeStartupDoesNotInvokeParticipantsAndPreventsLaterStartup() throws Exception {
    AtomicInteger starts = new AtomicInteger();
    AtomicInteger stops = new AtomicInteger();
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(participant(starts::incrementAndGet, stops::incrementAndGet));

    server.shutdown().get(5, TimeUnit.SECONDS);

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> server.startup().get(5, TimeUnit.SECONDS));
    assertInstanceOf(IllegalStateException.class, ex.getCause());
    assertEquals(0, starts.get());
    assertEquals(0, stops.get());
    assertThrows(
        IllegalStateException.class,
        () -> server.addLifecycleParticipant(participant(() -> {}, () -> {})));
  }

  @Test
  void shutdownDuringStartupRollsBackParticipantsBeforeBinding() throws Exception {
    CountDownLatch startupEntered = new CountDownLatch(1);
    CountDownLatch releaseStartup = new CountDownLatch(1);
    List<String> events = new ArrayList<>();
    RecordingTransport transport = new RecordingTransport(events);
    OpcUaServer server = newServer(transport);
    server.addLifecycleParticipant(
        participant(() -> events.add("start-a"), () -> events.add("stop-a")));
    server.addLifecycleParticipant(
        participant(
            () -> {
              events.add("start-b");
              startupEntered.countDown();
              await(releaseStartup);
            },
            () -> events.add("stop-b")));

    //noinspection resource
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<CompletableFuture<OpcUaServer>> startupCall = executor.submit(server::startup);
      assertTrue(startupEntered.await(5, TimeUnit.SECONDS));

      CompletableFuture<OpcUaServer> shutdown = server.shutdown();
      releaseStartup.countDown();

      ExecutionException startupFailure =
          assertThrows(
              ExecutionException.class,
              () -> startupCall.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS));
      assertInstanceOf(IllegalStateException.class, startupFailure.getCause());
      assertEquals(server, shutdown.get(5, TimeUnit.SECONDS));
      assertEquals(List.of("start-a", "start-b", "stop-b", "stop-a"), events);
      assertFalse(transport.bound);
    } finally {
      releaseStartup.countDown();
      executor.shutdownNow();
    }
  }

  // A session listener that is the first shutdown caller while startup is still in flight must not
  // receive the real shutdown future: the deferred teardown later drains the listener queue from
  // the startup thread, so a callback blocked on that future would deadlock the drain.
  @Test
  void shutdownFromSessionListenerCallbackDuringStartupReturnsCompletedFuture() throws Exception {
    CountDownLatch startupEntered = new CountDownLatch(1);
    CountDownLatch releaseStartup = new CountDownLatch(1);
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(
        participant(
            () -> {
              startupEntered.countDown();
              await(releaseStartup);
            },
            () -> {}));

    //noinspection resource
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<CompletableFuture<OpcUaServer>> startupCall = executor.submit(server::startup);
      assertTrue(startupEntered.await(5, TimeUnit.SECONDS));

      List<CompletableFuture<OpcUaServer>> callbackResult = new ArrayList<>();
      server
          .getSessionManager()
          .withSessionListenerCallback(() -> callbackResult.add(server.shutdown()));

      assertTrue(
          callbackResult.get(0).isDone(),
          "a listener callback must not receive a future it can block the listener drain on");

      releaseStartup.countDown();
      ExecutionException startupFailure =
          assertThrows(
              ExecutionException.class,
              () -> startupCall.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS));
      assertInstanceOf(IllegalStateException.class, startupFailure.getCause());

      // The real single-flight future, observed from outside the callback, still completes.
      server.shutdown().get(5, TimeUnit.SECONDS);
    } finally {
      releaseStartup.countDown();
      executor.shutdownNow();
    }
  }

  // A shutdown requested during startup waits for startup to finish. A caller's startup callback
  // may wait for that shutdown in turn, so the shutdown's wait must end before any caller hears
  // how startup ended. Here the shutdown abandons the startup, which rolls back and fails.
  @Test
  void startupCallbackMayWaitForTheShutdownThatAbandonedTheStartup() throws Exception {
    var startupEntered = new CountDownLatch(1);
    var releaseStartup = new CountDownLatch(1);
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(
        participant(
            () -> {
              startupEntered.countDown();
              await(releaseStartup);
            },
            () -> {}));

    ExecutorService executor = Executors.newSingleThreadExecutor();
    executors.add(executor);
    Future<CompletableFuture<OpcUaServer>> firstCall = executor.submit(server::startup);
    await(startupEntered);

    CompletableFuture<OpcUaServer> shutdown = server.shutdown();
    awaitThreadWaiting("milo-server-shutdown");

    CompletableFuture<Boolean> shutdownSeenFromCallback =
        server
            .startup()
            .handle(
                (started, failure) -> {
                  try {
                    server.shutdown().get(5, TimeUnit.SECONDS);
                    return true;
                  } catch (Exception e) {
                    return false;
                  }
                });

    releaseStartup.countDown();

    assertTrue(shutdownSeenFromCallback.get(10, TimeUnit.SECONDS));
    assertEquals(server, shutdown.get(5, TimeUnit.SECONDS));
    assertThrows(
        ExecutionException.class,
        () -> firstCall.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS));
  }

  // A session listener may wait for the shutdown it requests. The shutdown drains listener
  // callbacks, the waiting one included, so the callback gets an already-completed future. On a
  // server whose executor has one worker, the real shutdown needs that worker, and finishes once
  // the callback returns.
  @Test
  void sessionListenerOnTheOnlyWorkerMayWaitForTheShutdownItRequests() throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    executors.add(executor);
    OpcUaServer server =
        newServer(4840, new RecordingTransport(), config -> config.setExecutor(executor));
    server.startup().get(5, TimeUnit.SECONDS);

    executor
        .submit(
            () ->
                server
                    .getSessionManager()
                    .withSessionListenerCallback(
                        () -> assertDoesNotThrow(() -> server.shutdown().get(1, TimeUnit.SECONDS))))
        .get(5, TimeUnit.SECONDS);

    server.shutdown().get(5, TimeUnit.SECONDS);
  }

  // A cancelled or externally completed result is not evidence that the startup callback returned.
  // Each caller has its own future, so one caller's completion misleads neither the shutdown nor
  // another caller.
  @ParameterizedTest
  @ValueSource(strings = {"cancel", "complete", "fail"})
  void publicStartupCompletionCannotReleaseShutdownBarrier(String completion) throws Exception {
    var startupEntered = new CountDownLatch(1);
    var releaseStartup = new CountDownLatch(1);
    var participantStopped = new AtomicBoolean();
    OpcUaServer server = newServer(new RecordingTransport());
    server.addLifecycleParticipant(
        participant(
            () -> {
              startupEntered.countDown();
              await(releaseStartup);
            },
            () -> {
              assertTrue(server.getEventInstantiator().isRunning());
              assertTrue(
                  server
                      .getAddressSpaceManager()
                      .isRegistered(server.getOpcUaNamespace().getNodeManager()));
              participantStopped.set(true);
            }));

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<CompletableFuture<OpcUaServer>> firstCall = executor.submit(server::startup);
      assertTrue(startupEntered.await(5, TimeUnit.SECONDS));
      CompletableFuture<OpcUaServer> result = server.startup();
      switch (completion) {
        case "cancel" -> assertTrue(result.cancel(false));
        case "complete" -> assertTrue(result.complete(server));
        case "fail" ->
            assertTrue(result.completeExceptionally(new IllegalStateException("caller")));
        default -> throw new AssertionError(completion);
      }

      CompletableFuture<OpcUaServer> shutdown = server.shutdown();
      assertFalse(shutdown.isDone(), "shutdown must await the participant callback");
      assertTrue(server.getEventInstantiator().isRunning());
      releaseStartup.countDown();
      // The shutdown abandoned the startup, and the first caller hears that, not the other's word.
      ExecutionException startupFailure =
          assertThrows(
              ExecutionException.class,
              () -> firstCall.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS));
      assertEquals(
          "server shutdown requested during startup", startupFailure.getCause().getMessage());
      shutdown.get(5, TimeUnit.SECONDS);
      assertTrue(participantStopped.get());
    } finally {
      releaseStartup.countDown();
      executor.shutdown();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  // Namespace registration is an earlier child lifecycle and must be removed on later failure.
  @Test
  void failedNamespaceStartupUnregistersItsNodeManager() {
    OpcUaServer server = newServer(new RecordingTransport());
    var failure = new IllegalStateException("namespace child startup");
    var namespace =
        new ManagedNamespaceWithLifecycle(server, "urn:test:failed-namespace") {
          @Override
          public void onDataItemsCreated(List<DataItem> dataItems) {}

          @Override
          public void onDataItemsModified(List<DataItem> dataItems) {}

          @Override
          public void onDataItemsDeleted(List<DataItem> dataItems) {}

          @Override
          public void onMonitoringModeChanged(List<MonitoredItem> monitoredItems) {}
        };
    namespace
        .getLifecycleManager()
        .addStartupTask(
            () -> {
              throw failure;
            });

    assertSame(failure, assertThrows(IllegalStateException.class, namespace::startup));
    assertFalse(server.getAddressSpaceManager().isRegistered(namespace.getNodeManager()));
    namespace.shutdown();
  }

  private OpcUaServer newServer(RecordingTransport transport) {
    return newServer(4840, transport, config -> {});
  }

  private OpcUaServer newServer(
      int port, OpcServerTransport transport, Consumer<OpcUaServerConfigBuilder> customizer) {

    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setBindAddress("127.0.0.1")
            .setBindPort(port)
            .setHostname("localhost")
            .setPath("/milo")
            .setSecurityPolicy(SecurityPolicy.None)
            .setSecurityMode(MessageSecurityMode.None)
            .addTokenPolicy(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS)
            .build();

    OpcUaServerConfigBuilder config =
        OpcUaServerConfig.builder()
            .setApplicationUri("urn:eclipse:milo:test:server")
            .setApplicationName(LocalizedText.english("test server"))
            .setProductUri("urn:eclipse:milo:test")
            .setCertificateManager(new DefaultCertificateManager())
            .setEndpoints(Set.of(endpoint));
    customizer.accept(config);

    OpcUaServer server = new OpcUaServer(config.build(), transportProfile -> transport);
    servers.add(server);
    return server;
  }

  private static Lifecycle participant(Runnable startup, Runnable shutdown) {
    return new Lifecycle() {
      @Override
      public void startup() {
        startup.run();
      }

      @Override
      public void shutdown() {
        shutdown.run();
      }
    };
  }

  /**
   * Wait until the thread with this name is parked, as the shutdown thread does waiting for
   * startup.
   */
  private static void awaitThreadWaiting(String name) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      boolean waiting =
          Thread.getAllStackTraces().keySet().stream()
              .anyMatch(
                  thread ->
                      thread.getName().equals(name) && thread.getState() == Thread.State.WAITING);
      if (waiting) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("timed out waiting for thread " + name + " to wait");
  }

  private static int unusedPort() throws IOException {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("timed out waiting for latch");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted waiting for latch", e);
    }
  }

  private static final class RecordingTransport implements OpcServerTransport {

    private final List<String> events;
    private boolean bound;
    private Runnable onBind = () -> {};
    private Exception bindFailure;

    private RecordingTransport() {
      this(new ArrayList<>());
    }

    private RecordingTransport(List<String> events) {
      this.events = events;
    }

    @Override
    public void bind(ServerApplicationContext applicationContext, InetSocketAddress bindAddress)
        throws Exception {
      events.add("bind");
      onBind.run();
      if (bindFailure != null) {
        throw bindFailure;
      }
      bound = true;
    }

    @Override
    public void unbind() {
      events.add("unbind");
      bound = false;
    }
  }

  /** Holds a channel's close until the test releases it, as a socket's close can take time. */
  private static final class HeldClose extends ChannelOutboundHandlerAdapter {

    private final CountDownLatch installed = new CountDownLatch(1);
    private final CountDownLatch requested = new CountDownLatch(1);

    private volatile ChannelHandlerContext ctx;
    private volatile ChannelPromise promise;

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
      installed.countDown();
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
      this.ctx = ctx;
      this.promise = promise;
      requested.countDown();
    }

    void release() {
      ctx.executor().execute(() -> ctx.close(promise));
    }
  }

  /** Fails a channel's first close request, as Netty may, and leaves the channel open. */
  private static final class RefusesFirstClose extends ChannelOutboundHandlerAdapter {

    private final CountDownLatch installed = new CountDownLatch(1);
    private final AtomicInteger closeRequests = new AtomicInteger();

    private volatile Channel channel;

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
      channel = ctx.channel();
      installed.countDown();
    }

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
      if (closeRequests.incrementAndGet() == 1) {
        promise.setFailure(new IOException("close refused"));
      } else {
        ctx.close(promise);
      }
    }
  }

  /** A TCP transport whose unbind fails at once, in either form. It binds no socket. */
  private static final class UnbindThrowsTcpTransport extends OpcTcpServerTransport {

    private UnbindThrowsTcpTransport() {
      super(OpcTcpServerTransportConfig.newBuilder().build());
    }

    @Override
    public void bind(ServerApplicationContext applicationContext, InetSocketAddress bindAddress) {}

    @Override
    public CompletableFuture<Void> unbindAsync() {
      throw new IllegalStateException("unbind failed");
    }

    @Override
    public void unbind() {
      throw new IllegalStateException("unbind failed");
    }
  }
}
