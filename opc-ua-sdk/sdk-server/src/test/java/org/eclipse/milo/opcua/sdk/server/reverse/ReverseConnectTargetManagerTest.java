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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.BlockingOperationException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttempt;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptEvent;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectAttemptState;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerReverseConnectParameters;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ReverseConnectTargetManagerTest {

  private static final String ENDPOINT_URL = "opc.tcp://localhost:12686/reverse-target-test";
  private static final String LISTENER_URL = "opc.tcp://localhost:12687";

  private ExecutorService listenerExecutor;
  private ScheduledExecutorService scheduler;

  @AfterEach
  void tearDown() {
    if (listenerExecutor != null) {
      listenerExecutor.shutdownNow();
    }
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  /**
   * OPC 10000-6 §7.1.3, Table 78: a server keeps at least one open socket without an active
   * SecureChannel toward each client, and waits before redialing only after a client Error.
   */
  @Nested
  class SpareSocket {

    // #2299: once a SecureChannel is established, the server must open a new socket if none
    // without a SecureChannel exists, so a client has a spare while its Session is active. The
    // spare follows establishment, not Hello, so a client that stalls after Hello gets no more.
    @Test
    void dialsSpareSocketOnceSecureChannelIsEstablished() {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(new EmbeddedChannel());
        assertEquals(1, fixture.transport.attempts.size(), "no spare during the first handshake");

        first.establish();
        assertEquals(2, fixture.transport.attempts.size(), "a spare follows the SecureChannel");
        assertTrue(fixture.scheduledTasks.isEmpty(), "the spare is dialed at once");

        fixture.transport.attempt(1).reverseHelloSent();
        assertEquals(2, fixture.transport.attempts.size(), "one parked spare is enough");
        assertEquals(1, fixture.snapshot().activeChannelCount());
      }
    }

    // #2299: a socket that closes after Hello without a client Error gives the server no
    // allowance to wait, so it redials at once instead of after registrationPeriod. A client
    // Error does wait for the retry policy.
    @Test
    void redialsAtOnceWhenHandshakeClosesWithoutError() {
      var policy = new RecordingRetryPolicy(30_000L);
      try (Fixture fixture = new Fixture(target(policy))) {
        fixture.manager.startup();

        var channel = new EmbeddedChannel();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(channel);

        channel.close();

        assertEquals(2, fixture.transport.attempts.size(), "redialed at once");
        assertTrue(policy.states.isEmpty(), "a clean close does not consult the retry policy");

        fixture.transport.attempt(1).clientError();

        assertEquals(List.of(ReverseConnectAttemptState.CLIENT_ERROR), policy.states);
        assertEquals(List.of(30_000L), fixture.scheduledDelays);
        assertEquals(2, fixture.transport.attempts.size(), "a client Error waits for the policy");
      }
    }

    // Dialing while a handshake is unfinished would let a client that stalls after Hello pile up
    // sockets. Neither trigger(), resume(), nor a SecureChannel closing may dial past one.
    @Test
    void neverHasMoreThanOneUnfinishedHandshake() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var firstChannel = new EmbeddedChannel();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(firstChannel);

        fixture.handle().trigger().get(5, TimeUnit.SECONDS);
        fixture.handle().resume().get(5, TimeUnit.SECONDS);
        assertEquals(1, fixture.transport.attempts.size(), "trigger() and resume() wait");

        first.establish();
        FakeAttempt second = fixture.transport.attempt(1);
        second.reverseHelloSent();
        second.handoff(new EmbeddedChannel());

        firstChannel.close();
        assertEquals(2, fixture.transport.attempts.size(), "the second handshake is unfinished");

        second.establish();
        assertEquals(3, fixture.transport.attempts.size());
        assertEquals(1, fixture.transport.unfinishedCount());
      }
    }

    // Table 78 lets the server delay reconnecting after a client Error. A Session closing during
    // that delay must not cut it short, or a client that keeps refusing spares is redialed in a
    // loop.
    @Test
    void secureChannelCloseDuringBackoffWaitsForTheBackoff() {
      try (Fixture fixture = new Fixture(target(new RecordingRetryPolicy(30_000L)))) {
        fixture.manager.startup();

        var channel = new EmbeddedChannel();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(channel);
        first.establish();
        fixture.transport.attempt(1).clientError();

        channel.close();
        assertEquals(2, fixture.transport.attempts.size(), "the backoff holds the next dial");

        fixture.fireTimer();
        assertEquals(3, fixture.transport.attempts.size());
      }
    }

    // A client that fails each handshake at once, as one that rejects the server's certificate
    // does, would otherwise drive a tight loop through the immediate redial. Redials are paced
    // after a burst, a close cannot skip the pacer, and a quiet interval restores the burst.
    @Test
    void pacesRapidRedials() {
      ReverseConnectTarget target =
          ReverseConnectTarget.builder()
              .setClientListenerUrl(LISTENER_URL)
              .setEndpointUrl(ENDPOINT_URL)
              .setRegistrationPeriod(uint(30_000))
              .setConnectTimeout(uint(100))
              .build();

      try (Fixture fixture = new Fixture(target)) {
        fixture.manager.startup();

        for (int i = 0; i < ReverseConnectTargetManager.PACER_BURST; i++) {
          fixture.transport.attempt(i).failHandshake();
        }
        assertEquals(ReverseConnectTargetManager.PACER_BURST, fixture.transport.attempts.size());
        assertEquals(
            List.of(ReverseConnectTargetManager.PACER_MAX_INTERVAL_MILLIS),
            fixture.scheduledDelays,
            "the burst is spent, so the next redial waits");

        fixture.advanceMillis(ReverseConnectTargetManager.PACER_MAX_INTERVAL_MILLIS);
        fixture.fireTimer();
        int paced = fixture.transport.attempts.size();
        fixture.transport.attempt(paced - 1).failHandshake();
        assertEquals(paced, fixture.transport.attempts.size(), "still paced");

        fixture.advanceMillis(
            ReverseConnectTargetManager.PACER_MAX_INTERVAL_MILLIS
                * (ReverseConnectTargetManager.PACER_BURST + 1));
        fixture.fireTimer();
        fixture.transport.attempt(paced).failHandshake();
        assertEquals(paced + 2, fixture.transport.attempts.size(), "redials at once again");
      }
    }

    // A retry policy may ask for no delay at all, but every automatic dial passes the pacer: a
    // client that keeps refusing cannot drive a tight dial loop, and the pacer's debt stays within
    // one interval, so the spare after a SecureChannel still follows promptly.
    @Test
    void retriesArePacedWithoutDelayingTheNextSpare() {
      try (Fixture fixture = new Fixture(target((target, event) -> 0L))) {
        fixture.manager.startup();

        for (int i = 0; i < 20; i++) {
          FakeAttempt last = fixture.transport.attempt(fixture.transport.attempts.size() - 1);
          if (!last.settled) {
            last.connectFailed();
          }
          fixture.fireTimer();
        }
        assertEquals(
            ReverseConnectTargetManager.PACER_BURST,
            fixture.transport.attempts.size(),
            "a burst at one instant, then paced");

        fixture.advanceMillis(ReverseConnectTargetManager.PACER_MAX_INTERVAL_MILLIS);
        fixture.fireTimer();

        FakeAttempt accepted = fixture.transport.attempt(ReverseConnectTargetManager.PACER_BURST);
        accepted.reverseHelloSent();
        accepted.handoff(new EmbeddedChannel());
        accepted.establish();

        long spareDelay = fixture.scheduledDelays.get(fixture.scheduledDelays.size() - 1);
        assertTrue(
            spareDelay <= ReverseConnectTargetManager.PACER_MAX_INTERVAL_MILLIS,
            "the spare waits at most one interval, not " + spareDelay + " ms");
      }
    }

    // An operator's trigger() dials at once and does not count against the pacer, so repeated
    // triggers cannot push back the spare that follows a SecureChannel.
    @Test
    void triggersDoNotDelayTheNextSpare() throws Exception {
      try (Fixture fixture = new Fixture(target(new RecordingRetryPolicy(30_000L)))) {
        fixture.manager.startup();

        for (int i = 0; i < 10; i++) {
          fixture.transport.attempt(i).connectFailed();
          fixture.handle().trigger().get(5, TimeUnit.SECONDS);
        }
        assertEquals(11, fixture.transport.attempts.size(), "each trigger dials at once");

        FakeAttempt accepted = fixture.transport.attempt(10);
        accepted.reverseHelloSent();
        accepted.handoff(new EmbeddedChannel());
        accepted.establish();

        assertEquals(12, fixture.transport.attempts.size(), "the spare dials at once");
      }
    }
  }

  @Nested
  class ClosingSockets {

    // A new configuration may advertise a different endpoint, so update() closes the old
    // configuration's spare. Sockets past Hello belong to a client and stay, and the target
    // keeps its one unfinished handshake while it switches.
    @Test
    void updateClosesOnlyThePreviousConfigurationsSpare() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var established = new EmbeddedChannel();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(established);
        first.establish();
        FakeAttempt spare = fixture.transport.attempt(1);
        spare.reverseHelloSent();
        spare.holdClose = true;

        ReverseConnectTarget replacement = replacement(fixture.target, "opc.tcp://localhost:12698");
        fixture.manager.update(replacement).get(5, TimeUnit.SECONDS);

        assertEquals(1, spare.closeCalls.get(), "the old spare closes");
        assertTrue(established.isOpen(), "the established socket stays");
        assertEquals(
            2, fixture.transport.attempts.size(), "no dial until the old spare has closed");

        spare.releaseClose();
        assertEquals(
            replacement.getClientListenerUrl(), fixture.transport.attempt(2).listenerUrl());

        var negotiating = new EmbeddedChannel();
        fixture.transport.attempt(2).reverseHelloSent();
        fixture.transport.attempt(2).handoff(negotiating);

        ReverseConnectTarget next = replacement(fixture.target, "opc.tcp://localhost:12699");
        fixture.manager.update(next).get(5, TimeUnit.SECONDS);

        assertTrue(negotiating.isOpen(), "a socket past Hello stays");
        assertEquals(3, fixture.transport.attempts.size(), "no dial beside the handshake");

        fixture.transport.attempt(2).establish();
        assertEquals(next.getClientListenerUrl(), fixture.transport.attempt(3).listenerUrl());
      }
    }

    // A pause or removal can reach the manager after the client's Hello has handed the socket
    // to the server, but before the manager hears of it; the stack then ignores the close. A
    // pause must keep that client's connection, and removal must still close it.
    @Test
    void socketWhoseHelloRacesTheCloseIsKeptByPauseAndClosedByRemoval() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var kept = new EmbeddedChannel();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(kept, () -> fixture.handle().pause());

        assertEquals(1, first.closeCalls.get(), "the pause tried to close it");
        assertTrue(kept.isOpen(), "the pause keeps the handed-off socket");
        assertEquals(1, fixture.snapshot().activeChannelCount());

        fixture.handle().resume().get(5, TimeUnit.SECONDS);
        first.establish();

        var closed = new EmbeddedChannel();
        CompletableFuture<ReverseConnectTargetSnapshot> removed = new CompletableFuture<>();
        FakeAttempt spare = fixture.transport.attempt(1);
        spare.reverseHelloSent();
        spare.handoff(
            closed,
            () -> fixture.manager.remove(fixture.target.getId()).thenAccept(removed::complete));

        assertFalse(closed.isOpen(), "removal closes the handed-off socket");
        assertFalse(kept.isOpen());
        assertEquals(0, removed.get(5, TimeUnit.SECONDS).activeChannelCount());
      }
    }

    // The stack's attempt handle reaches the manager only after connectReverse() returns, so a
    // pause, update, removal, or shutdown can land while a dial is still in flight. That attempt
    // must close when its handle arrives, and the target must not be left without a socket.
    @ParameterizedTest(name = "{0}")
    @MethodSource(
        "org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetManagerTest#lifecycleChanges")
    void dialInFlightDuringLifecycleChangeClosesAndTargetRecovers(
        String name, Consumer<Fixture> change, Consumer<Fixture> recover) {

      try (Fixture fixture = new Fixture()) {
        fixture.transport.beforeConnect =
            () -> {
              fixture.transport.beforeConnect = () -> {};
              change.accept(fixture);
            };

        fixture.manager.startup();

        assertEquals(1, fixture.transport.attempt(0).closeCalls.get(), "the late attempt closes");

        recover.accept(fixture);

        assertEquals(2, fixture.transport.attempts.size(), "the target dials again");
        assertEquals(0, fixture.transport.attempt(1).closeCalls.get());
      }
    }

    // remove() promises the target's sockets are closed when it completes, and
    // onTargetRemoved is the target's last callback; a socket's close can take time.
    @Test
    void removeCompletesOnlyWhenItsSocketsHaveClosed() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var heldClose = new HeldClose();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(new EmbeddedChannel(heldClose));
        first.establish();
        fixture.transport.attempt(1).reverseHelloSent();
        fixture.listener.drain();

        CompletableFuture<ReverseConnectTargetSnapshot> removed =
            fixture.manager.remove(fixture.target.getId());

        assertTrue(heldClose.requested());
        assertEquals(1, fixture.transport.attempt(1).closeCalls.get());
        assertTrue(fixture.manager.snapshot(fixture.target.getId()).isEmpty());
        assertFalse(removed.isDone(), "the established socket has not closed yet");
        assertFalse(fixture.listener.drain().contains("removed"));

        heldClose.release();

        assertEquals(0, removed.get(5, TimeUnit.SECONDS).activeChannelCount());
        List<String> notifications = fixture.listener.drain();
        assertEquals("removed", notifications.get(notifications.size() - 1));
      }
    }

    // shutdown() returns once the sockets it closes have closed, so the server's teardown after
    // it no longer races reverse sockets still closing.
    @Test
    void shutdownReturnsOnlyWhenSocketsHaveClosed() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var heldClose = new HeldClose();
        var channel = new EmbeddedChannel(heldClose);
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(channel);
        first.establish();
        fixture.transport.attempt(1).reverseHelloSent();

        CompletableFuture<Void> shutdown = CompletableFuture.runAsync(fixture.manager::shutdown);

        waitUntil(
            () -> heldClose.requested() && fixture.transport.attempt(1).closeCalls.get() == 1);
        assertThrows(TimeoutException.class, () -> shutdown.get(100, TimeUnit.MILLISECONDS));

        heldClose.release();

        shutdown.get(5, TimeUnit.SECONDS);
        assertFalse(channel.isOpen());
      }
    }

    // The stack settles a pre-Hello attempt before its socket finishes closing. Removal and
    // shutdown promise closed sockets, so they wait for the attempt's close future, not for the
    // event that reports how the attempt ended.
    @ParameterizedTest(name = "{0}")
    @MethodSource(
        "org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetManagerTest#closingOperations")
    void closingOperationsWaitForAPreHelloSocketToClose(
        String name, Function<Fixture, CompletableFuture<?>> operation) throws Exception {

      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        FakeAttempt spare = fixture.transport.attempt(0);
        spare.reverseHelloSent();
        spare.holdClose = true;

        CompletableFuture<?> closing = operation.apply(fixture);

        assertEquals(1, spare.closeCalls.get());
        assertEquals(
            ReverseConnectAttemptState.CLOSED,
            fixture.listener.last().state(),
            "the stack has settled the attempt");
        assertFalse(closing.isDone(), "but its socket has not closed yet");

        spare.releaseClose();
        closing.get(5, TimeUnit.SECONDS);
      }
    }

    // A pipeline handler can refuse a channel's close, and Netty then leaves the channel open. A
    // removal or shutdown promises the socket has closed, so the manager closes a handed-off
    // channel
    // through the transport, which closes it past the pipeline, and the removal or shutdown
    // completes
    // after that one request.
    @ParameterizedTest(name = "{0}")
    @MethodSource(
        "org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetManagerTest#closingOperations")
    void closingOperationsCloseAChannelThatRefusesItsClose(
        String name, Function<Fixture, CompletableFuture<?>> operation) throws Exception {

      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var refusesFirstClose = new RefusesFirstClose();
        var channel = new EmbeddedChannel(refusesFirstClose);
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(channel);
        first.establish();

        operation.apply(fixture).get(5, TimeUnit.SECONDS);

        assertFalse(channel.isOpen());
        assertEquals(1, refusesFirstClose.closeRequests.get());
      }
    }

    // A dial is decided on the lane but started by a task on the executor. A pause landing in
    // between must cancel it before it opens a socket: a dial started after pause() completed
    // contacts the client anyway, and after update() it would contact the old endpoint.
    @Test
    void dialCancelledBeforeItsConnectStartsNeverOpensASocket() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.executor.queueTasks();

        CompletableFuture<Void> started = fixture.manager.startupAsync();
        fixture.executor.runNext(); // the lane: startup decides a dial and queues its connect

        CompletableFuture<ReverseConnectTargetSnapshot> paused = fixture.handle().pause();
        fixture.executor.runLast(); // the lane again: the pause lands before the connect starts
        fixture.executor.runAll(); // the connect task, then the callers' completions

        started.get(5, TimeUnit.SECONDS);
        assertTrue(paused.get(5, TimeUnit.SECONDS).paused());
        assertTrue(fixture.transport.attempts.isEmpty(), "the dial never reached the transport");
        assertEquals(ReverseConnectAttemptState.CANCELLED, fixture.listener.last().state());
      }
    }

    // A shutdown is one operation until its sockets have closed. Every caller waits for the same
    // closes, and nothing dials or starts until they finish, so a restart cannot begin a run that
    // the old shutdown then reports as stopped.
    @Test
    void shutdownIsOneOperationUntilItsSocketsHaveClosed() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var heldClose = new HeldClose();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(new EmbeddedChannel(heldClose));
        first.establish();

        CompletableFuture<Void> stopping = fixture.manager.shutdownAsync();
        CompletableFuture<Void> alsoStopping = fixture.manager.shutdownAsync();

        ExecutionException refused =
            assertThrows(
                ExecutionException.class,
                () -> fixture.manager.startupAsync().get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, refused.getCause());
        assertFalse(stopping.isDone());
        assertFalse(alsoStopping.isDone());
        assertEquals(2, fixture.transport.attempts.size(), "nothing dials while it drains");

        heldClose.release();
        stopping.get(5, TimeUnit.SECONDS);
        alsoStopping.get(5, TimeUnit.SECONDS);

        fixture.manager.startup();
        assertEquals(3, fixture.transport.attempts.size());
      }
    }

    // A target removed and added again under the same id is two registrations of one public id.
    // A listener that keys targets by id must hear the old registration's removal before the new
    // one's add, or it drops the live target.
    @Test
    void targetAddedAgainIsAnnouncedAfterTheOldRemoval() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var heldClose = new HeldClose();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(new EmbeddedChannel(heldClose));
        first.establish();
        fixture.listener.drain();

        CompletableFuture<ReverseConnectTargetSnapshot> removed =
            fixture.manager.remove(fixture.target.getId());
        CompletableFuture<ReverseConnectTargetHandle> added =
            fixture.manager.addTargetAsync(fixture.target);
        assertFalse(added.isDone(), "the new registration waits for the old one's sockets");

        heldClose.release();
        removed.get(5, TimeUnit.SECONDS);
        added.get(5, TimeUnit.SECONDS);

        List<String> lifecycle =
            fixture.listener.drain().stream()
                .filter(
                    notification -> notification.equals("added") || notification.equals("removed"))
                .toList();
        assertEquals(List.of("removed", "added"), lifecycle);
        assertTrue(fixture.manager.snapshot(fixture.target.getId()).isPresent());
      }
    }
  }

  /** Blocking forms are for independent callers. They refuse where the wait could never end. */
  @Nested
  class BlockingForms {

    // A blocking form on one of the transport's event loops could wait for a socket's close that
    // needs that very loop, so it refuses at once, pointing to the asynchronous form. An unrelated
    // Netty event loop is an independent caller, and may wait. Both hold before the client's Hello,
    // while the stack's attempt still owns the socket.
    @Test
    void blockingFormsRefuseOnlyOnTheTransportsEventLoops() throws Exception {
      var transportLoop = new DefaultEventLoopGroup(1);
      var unrelatedLoop = new DefaultEventLoop();
      try (Fixture fixture = new Fixture(new FakeTransport(transportLoop))) {
        fixture.manager.startup();

        FakeAttempt spare = fixture.transport.attempt(0);
        spare.reverseHelloSent();

        ReverseConnectTarget added = defaultTarget();
        List<Runnable> blockingForms =
            List.of(
                fixture.manager::startup,
                fixture.manager::validateTargets,
                () -> fixture.manager.addTarget(added),
                fixture.manager::shutdown);

        for (Runnable blockingForm : blockingForms) {
          assertRefused(transportLoop, blockingForm);
        }
        assertEquals(0, spare.closeCalls.get(), "a refused shutdown starts nothing");

        for (Runnable blockingForm : blockingForms) {
          unrelatedLoop.submit(blockingForm).get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, spare.closeCalls.get());
        assertTrue(fixture.manager.snapshot(added.getId()).isPresent());
      } finally {
        transportLoop.shutdownGracefully(0, 5, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS);
        unrelatedLoop.shutdownGracefully(0, 5, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS);
      }
    }

    // The manager's sockets close on the transports they dialed through, which need not be the one
    // it is configured with now. So a transport's event loops refuse while it has a socket of the
    // manager's, even after the server has let it go, and wait like any other loop once its last
    // socket has retired.
    @Test
    void blockingFormsRefuseOnATransportWhileItHasASocket() throws Exception {
      var loopA = new DefaultEventLoopGroup(1);
      var loopB = new DefaultEventLoopGroup(1);
      var transportA = new FakeTransport(loopA);
      var transportB = new FakeTransport(loopB);
      try (Fixture fixture = new Fixture(transportA)) {
        fixture.manager.startup();
        FakeAttempt onA = transportA.attempt(0);
        onA.reverseHelloSent();

        // The manager now dials through B, and A keeps its socket.
        fixture.supplied = transportB;
        fixture.manager.addTargetAsync(defaultTarget()).get(5, TimeUnit.SECONDS);
        FakeAttempt onB = transportB.attempt(0);
        onB.reverseHelloSent();

        assertRefused(loopA, fixture.manager::shutdown);
        assertRefused(loopB, fixture.manager::shutdown);
        assertEquals(
            0, onA.closeCalls.get() + onB.closeCalls.get(), "a refused shutdown closes nothing");

        // A's last socket retires.
        fixture.handle().pause().get(5, TimeUnit.SECONDS);
        assertEquals(1, onA.closeCalls.get());
        loopA.submit(fixture.manager::validateTargets).get(5, TimeUnit.SECONDS);

        // The server lets B go, but B's socket still closes there.
        fixture.supplied = null;
        assertRefused(loopB, fixture.manager::shutdown);
      } finally {
        loopA.shutdownGracefully(0, 5, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS);
        loopB.shutdownGracefully(0, 5, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS);
      }
    }

    // A listener that calls a blocking form on the lane's own thread, as a direct or rejecting
    // executor runs it, would wait for the very lane it occupies. The form refuses instead.
    @Test
    void blockingFormRefusesOnTheLane() {
      try (Fixture fixture = new Fixture()) {
        var outcome = new CompletableFuture<Throwable>();
        fixture.manager.addListener(
            new ReverseConnectTargetListener() {
              @Override
              public void onTargetUpdated(ReverseConnectTargetSnapshot snapshot) {
                if (!outcome.isDone()) {
                  try {
                    fixture.manager.validateTargets();
                    outcome.complete(null);
                  } catch (Throwable t) {
                    outcome.complete(t);
                  }
                }
              }
            });

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> fixture.manager.startup());

        assertInstanceOf(IllegalStateException.class, join(outcome));
      }
    }

    // A listener told of a change must find it in the manager's snapshots, or a listener that
    // reads the registry on each callback acts on a stale view.
    @Test
    void listenerFindsTheChangeItIsToldAbout() {
      try (Fixture fixture = Fixture.empty()) {
        var seen = new CompletableFuture<Optional<ReverseConnectTargetSnapshot>>();
        fixture.manager.addListener(
            new ReverseConnectTargetListener() {
              @Override
              public void onTargetAdded(ReverseConnectTargetSnapshot snapshot) {
                seen.complete(fixture.manager.snapshot(snapshot.targetId()));
              }
            });

        fixture.manager.startup();
        fixture.manager.addTarget(defaultTarget());

        assertTrue(join(seen).isPresent());
      }
    }
  }

  @Nested
  class TargetControl {

    // A paused target skips validation until it is resumed, so resume() must validate it, and an
    // invalid target must stay paused rather than dial an endpoint the server does not offer.
    @Test
    void resumeValidatesPausedTargetBeforeScheduling() {
      String invalidEndpointUrl = "opc.tcp://localhost:12686/not-configured";

      ReverseConnectTarget target =
          ReverseConnectTarget.builder()
              .setClientListenerUrl(LISTENER_URL)
              .setEndpointUrl(invalidEndpointUrl)
              .setRegistrationPeriod(uint(1_000))
              .setConnectTimeout(uint(100))
              .setPaused(true)
              .build();

      listenerExecutor = Executors.newSingleThreadExecutor();
      scheduler = mock(ScheduledExecutorService.class);

      ReverseConnectTargetManager manager =
          new ReverseConnectTargetManager(
              mock(ServerApplicationContext.class),
              () -> List.of(endpointDescription(ENDPOINT_URL)),
              transportProfile ->
                  new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()),
              "urn:eclipse:milo:test:server:reverse-targets",
              listenerExecutor,
              scheduler,
              Set.of(target));

      manager.startup();

      ReverseConnectTargetHandle handle = new ReverseConnectTargetHandle(manager, target.getId());

      ExecutionException exception = assertFailedFuture(handle::resume);
      assertInstanceOf(IllegalArgumentException.class, exception.getCause());
      assertTrue(exception.getCause().getMessage().contains(invalidEndpointUrl));

      ReverseConnectTargetSnapshot snapshot = handle.snapshot().orElseThrow();
      assertTrue(snapshot.paused());
      assertNull(snapshot.nextAttemptTime());

      verify(scheduler, never()).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    // An open channel must not let resume() skip validating a configuration it has not checked.
    @Test
    void resumeValidatesPausedTargetEvenWithActiveChannel() throws Exception {
      String invalidEndpointUrl = "opc.tcp://localhost:12686/not-configured";

      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var channel = new EmbeddedChannel();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(channel);
        first.establish();

        ReverseConnectTarget replacement =
            ReverseConnectTarget.builder()
                .setId(fixture.target.getId())
                .setClientListenerUrl(LISTENER_URL)
                .setEndpointUrl(invalidEndpointUrl)
                .setRegistrationPeriod(fixture.target.getRegistrationPeriod())
                .setConnectTimeout(fixture.target.getConnectTimeout())
                .setPaused(true)
                .build();
        fixture.manager.update(replacement).get(5, TimeUnit.SECONDS);

        ExecutionException exception = assertFailedFuture(fixture.handle()::resume);

        assertInstanceOf(IllegalArgumentException.class, exception.getCause());
        assertTrue(exception.getCause().getMessage().contains(invalidEndpointUrl));
        assertTrue(fixture.snapshot().paused());
        assertEquals(1, fixture.snapshot().activeChannelCount());
      }
    }

    // Listeners hear a target's events in order even on a multi-threaded executor: the first
    // update cannot overtake the add while the add's callback is still running.
    @Test
    void targetAddedCannotBeOvertakenByFirstUpdateOnConcurrentExecutor() throws Exception {
      ReverseConnectTarget target = target(ReverseConnectRetryPolicy.registrationPeriod());
      CountDownLatch addedEntered = new CountDownLatch(1);
      CountDownLatch releaseAdded = new CountDownLatch(1);
      CountDownLatch updatedEntered = new CountDownLatch(1);
      List<String> events = new CopyOnWriteArrayList<>();

      listenerExecutor = Executors.newFixedThreadPool(2);
      scheduler = mock(ScheduledExecutorService.class);
      ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
      when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
          .thenAnswer(invocation -> scheduledFuture);

      ReverseConnectTargetManager manager =
          new ReverseConnectTargetManager(
              mock(ServerApplicationContext.class),
              () -> List.of(endpointDescription(ENDPOINT_URL)),
              transportProfile -> new FailingReverseTransport(),
              "urn:eclipse:milo:test:server:reverse-targets",
              listenerExecutor,
              scheduler,
              Set.of());

      manager.addListener(
          new ReverseConnectTargetListener() {
            @Override
            public void onTargetAdded(ReverseConnectTargetSnapshot snapshot) {
              addedEntered.countDown();
              awaitRelease(releaseAdded);
              events.add("added");
            }

            @Override
            public void onTargetUpdated(ReverseConnectTargetSnapshot snapshot) {
              events.add("updated");
              updatedEntered.countDown();
            }
          });

      try {
        manager.startup();
        manager.addTarget(target);

        assertTrue(addedEntered.await(5, TimeUnit.SECONDS));
        assertFalse(updatedEntered.await(50, TimeUnit.MILLISECONDS));
        assertTrue(events.isEmpty(), "nothing is delivered while the add's callback holds");
      } finally {
        releaseAdded.countDown();
      }

      assertTrue(updatedEntered.await(5, TimeUnit.SECONDS));
      assertEquals(List.of("added", "updated"), List.copyOf(events).subList(0, 2));
    }

    // A handle outlives its target; its methods must fail rather than act on a removed id.
    @Test
    void removedHandleMethodsReturnFailedFutures() throws Exception {
      ReverseConnectTarget target = target(ReverseConnectRetryPolicy.registrationPeriod());

      listenerExecutor = Executors.newSingleThreadExecutor();
      scheduler = Executors.newSingleThreadScheduledExecutor();

      ReverseConnectTargetManager manager =
          new ReverseConnectTargetManager(
              mock(ServerApplicationContext.class),
              List::of,
              transportProfile ->
                  new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()),
              "urn:eclipse:milo:test:server:reverse-targets",
              listenerExecutor,
              scheduler,
              Set.of(target));

      ReverseConnectTargetHandle handle = new ReverseConnectTargetHandle(manager, target.getId());

      handle.remove().get(5, TimeUnit.SECONDS);

      assertUnknownTargetFailure(handle::pause, target.getId());
      assertUnknownTargetFailure(handle::resume, target.getId());
      assertUnknownTargetFailure(handle::trigger, target.getId());
      assertUnknownTargetFailure(handle::remove, target.getId());
    }

    // UUIDs identify public targets, but a removed registration must never own a replacement's
    // channel.
    @Test
    void oldHandoffCannotAttachChannelToReplacementWithSameTargetId() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        FakeAttempt old = fixture.transport.attempt(0);
        old.reverseHelloSent();
        old.handoff(null);
        CompletableFuture<ReverseConnectTargetSnapshot> removed =
            fixture.manager.remove(fixture.target.getId());
        CompletableFuture<ReverseConnectTargetHandle> added =
            fixture.manager.addTargetAsync(fixture.target);

        var oldChannel = new EmbeddedChannel();
        var newChannel = new EmbeddedChannel();

        old.deliverChannel(oldChannel);
        assertFalse(oldChannel.isOpen(), "late channel from the removed registration must close");
        assertEquals(0, removed.get(5, TimeUnit.SECONDS).activeChannelCount());
        added.get(5, TimeUnit.SECONDS);
        assertEquals(0, fixture.snapshot().activeChannelCount());

        FakeAttempt replacement = fixture.transport.attempt(1);
        replacement.reverseHelloSent();
        replacement.handoff(newChannel);
        assertTrue(newChannel.isOpen());
        assertEquals(1, fixture.snapshot().activeChannelCount());
      }
    }

    // The handle's controls and the snapshot fields an operator reads, through one target's life.
    @Test
    void addPauseResumeTriggerRemoveAndSnapshots() throws Exception {
      try (Fixture fixture = Fixture.empty()) {
        fixture.manager.startup();

        ReverseConnectTarget target =
            ReverseConnectTarget.builder()
                .setClientListenerUrl(LISTENER_URL)
                .setEndpointUrl(ENDPOINT_URL)
                .setRegistrationPeriod(uint(250))
                .setConnectTimeout(uint(100))
                .build();
        ReverseConnectTargetHandle handle = fixture.manager.addTarget(target);

        fixture.transport.attempt(0).connectFailed();

        ReverseConnectAttemptEvent firstFailure = fixture.listener.failures().get(0);
        assertEquals(target.getId(), firstFailure.targetId());
        assertEquals(1L, firstFailure.attemptNumber());

        ReverseConnectTargetSnapshot failedSnapshot = handle.snapshot().orElseThrow();
        assertEquals(target.getId(), failedSnapshot.targetId());
        assertNotNull(failedSnapshot.lastAttemptTime());
        assertNotNull(failedSnapshot.nextAttemptTime());
        assertNotNull(failedSnapshot.lastError());
        assertEquals(0, failedSnapshot.activeChannelCount());
        assertEquals(List.of(250L), fixture.scheduledDelays);

        handle.trigger().get(5, TimeUnit.SECONDS);
        assertTrue(fixture.scheduledTasks.isEmpty(), "trigger() replaces the retry timer");
        fixture.transport.attempt(1).connectFailed();
        assertEquals(2L, fixture.listener.failures().get(1).attemptNumber());

        ReverseConnectTargetSnapshot paused = handle.pause().get(5, TimeUnit.SECONDS);
        assertTrue(paused.paused());
        assertNull(paused.nextAttemptTime());
        assertTrue(fixture.scheduledTasks.isEmpty(), "pause must cancel any pending retry timer");

        ReverseConnectTargetSnapshot resumed = handle.resume().get(5, TimeUnit.SECONDS);
        assertFalse(resumed.paused());
        assertEquals(3, fixture.transport.attempts.size(), "resume dials at once");

        fixture.transport.attempt(2).connectFailed();
        assertEquals(3L, fixture.listener.failures().get(2).attemptNumber());

        ReverseConnectTargetSnapshot removed = handle.remove().get(5, TimeUnit.SECONDS);
        assertEquals(target.getId(), removed.targetId());
        assertTrue(fixture.manager.snapshots().isEmpty());
        assertTrue(fixture.scheduledTasks.isEmpty(), "removal cancels the retry timer");
        assertTrue(
            fixture.listener.removed.stream()
                .anyMatch(snapshot -> snapshot.targetId().equals(target.getId())));
      }
    }

    // An update can carry a target out of its paused state, and the target must then dial.
    @Test
    void updatePausedTargetToUnpausedDials() throws Exception {
      ReverseConnectTarget pausedTarget =
          ReverseConnectTarget.builder()
              .setClientListenerUrl(LISTENER_URL)
              .setEndpointUrl(ENDPOINT_URL)
              .setRegistrationPeriod(uint(5_000))
              .setConnectTimeout(uint(100))
              .setPaused(true)
              .build();

      try (Fixture fixture = new Fixture(pausedTarget)) {
        fixture.manager.startup();
        assertTrue(fixture.transport.attempts.isEmpty());

        ReverseConnectTarget unpaused = replacement(pausedTarget, "opc.tcp://localhost:12688");

        ReverseConnectTargetSnapshot updated =
            fixture.manager.update(unpaused).get(5, TimeUnit.SECONDS);
        assertFalse(updated.paused());

        fixture.transport.attempt(0).connectFailed();
        assertEquals(1L, fixture.listener.failures().get(0).attemptNumber());
      }
    }

    // An update replaces a pending retry delay: the next dial uses the new configuration at once,
    // and the next retry delay comes from it.
    @Test
    void updateTargetUsesReplacementForFutureAttempts() throws Exception {
      ReverseConnectTarget initial = target(new RecordingRetryPolicy(5_000L));

      try (Fixture fixture = new Fixture(initial)) {
        fixture.manager.startup();
        fixture.transport.attempt(0).connectFailed();

        ReverseConnectTarget replacement =
            ReverseConnectTarget.builder()
                .setId(initial.getId())
                .setClientListenerUrl("opc.tcp://localhost:12699")
                .setEndpointUrl(ENDPOINT_URL)
                .setRegistrationPeriod(uint(250))
                .setConnectTimeout(uint(100))
                .build();

        ReverseConnectTargetSnapshot updated =
            fixture.manager.update(replacement).get(5, TimeUnit.SECONDS);

        assertEquals(replacement.getClientListenerUrl(), updated.clientListenerUrl());
        assertEquals(replacement.getRegistrationPeriod(), updated.registrationPeriod());
        assertEquals(
            replacement.getClientListenerUrl(), fixture.transport.attempt(1).listenerUrl());

        fixture.transport.attempt(1).connectFailed();

        assertEquals(2L, fixture.listener.failures().get(1).attemptNumber());
        assertEquals(List.of(5_000L, 250L), fixture.scheduledDelays);
      }
    }

    // A retry policy is application code; one that throws must not lose the failure event or
    // strand the target without a retry.
    @Test
    void throwingRetryPolicyDoesNotSuppressTerminalNotifications() throws Exception {
      AtomicBoolean policyInvoked = new AtomicBoolean(false);
      ReverseConnectTarget target =
          ReverseConnectTarget.builder()
              .setClientListenerUrl(LISTENER_URL)
              .setEndpointUrl(ENDPOINT_URL)
              .setRegistrationPeriod(uint(5_000))
              .setConnectTimeout(uint(100))
              .setRetryPolicy(
                  (retryTarget, event) -> {
                    policyInvoked.set(true);
                    throw new RuntimeException("retry policy failure");
                  })
              .build();

      try (Fixture fixture = new Fixture(target)) {
        fixture.manager.startup();
        fixture.listener.drain();

        fixture.transport.attempt(0).connectFailed();

        assertTrue(policyInvoked.get());
        assertEquals(List.of("attempt:FAILED", "updated", "updated"), fixture.listener.drain());
        assertEquals(List.of(5_000L), fixture.scheduledDelays);

        ReverseConnectTargetSnapshot snapshot = fixture.snapshot();
        assertNotNull(snapshot.lastError());
        assertNotNull(snapshot.nextAttemptTime());

        ReverseConnectTargetSnapshot paused = fixture.handle().pause().get(5, TimeUnit.SECONDS);
        assertTrue(paused.paused());
        assertNull(paused.nextAttemptTime());
      }
    }

    // trigger() dials at once unless a socket is already unfinished; it overrides a retry
    // timer, so an operator can cut a backoff short.
    @Test
    void triggerRespectsUnfinishedHandshakeAndOverridesRetryDelay() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var channel = new EmbeddedChannel();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(channel);
        first.establish();

        ReverseConnectTargetSnapshot whileSpareDials =
            fixture.handle().trigger().get(5, TimeUnit.SECONDS);
        assertEquals(1, whileSpareDials.activeChannelCount());
        assertEquals(2, fixture.transport.attempts.size());

        fixture.transport.attempt(1).connectFailed();
        assertEquals(List.of(1_000L), fixture.scheduledDelays);

        ReverseConnectTargetSnapshot triggered =
            fixture.handle().trigger().get(5, TimeUnit.SECONDS);
        assertNull(triggered.nextAttemptTime());
        assertTrue(fixture.scheduledTasks.isEmpty());
        assertEquals(3, fixture.transport.attempts.size());
      }
    }

    // OPC 10000-6 §7.1.3 (#2299): pausing closes the spare while keeping the active channel;
    // resuming dials a fresh spare beside it.
    @Test
    void resumeDialsSpareBesideActiveChannel() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();

        var channel = new EmbeddedChannel();
        FakeAttempt first = fixture.transport.attempt(0);
        first.reverseHelloSent();
        first.handoff(channel);
        first.establish();
        fixture.transport.attempt(1).reverseHelloSent();

        ReverseConnectTargetSnapshot paused = fixture.handle().pause().get(5, TimeUnit.SECONDS);
        assertTrue(paused.paused());
        assertEquals(1, paused.activeChannelCount());
        assertEquals(1, fixture.transport.attempt(1).closeCalls.get());
        assertTrue(channel.isOpen());

        ReverseConnectTargetSnapshot resumed = fixture.handle().resume().get(5, TimeUnit.SECONDS);
        assertFalse(resumed.paused());
        assertEquals(1, resumed.activeChannelCount());
        assertEquals(3, fixture.transport.attempts.size());
      }
    }

    // Pausing closes the spare, and listeners hear that socket's close, after the pause itself.
    @Test
    void pauseClosesSpareAndReportsItsClose() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.manager.startup();
        fixture.transport.attempt(0).reverseHelloSent();
        fixture.listener.drain();

        ReverseConnectTargetSnapshot paused = fixture.handle().pause().get(5, TimeUnit.SECONDS);
        assertTrue(paused.paused());
        assertNull(paused.nextAttemptTime());

        assertEquals(List.of("updated", "attempt:CLOSED", "updated"), fixture.listener.drain());
        assertEquals(1L, fixture.listener.last().attemptNumber());
        assertTrue(fixture.scheduledTasks.isEmpty());
      }
    }

    // A failure can already be on its way when a pause lands. A paused target dials nothing, so
    // the retry policy is not consulted and no timer is armed, but the failure is still reported.
    @Test
    void failureAfterPauseIsReportedWithoutConsultingRetryPolicy() throws Exception {
      var policy = new RecordingRetryPolicy(5_000L);
      try (Fixture fixture = new Fixture(target(policy))) {
        fixture.manager.startup();

        FakeAttempt first = fixture.transport.attempt(0);
        first.connectFailed(() -> fixture.handle().pause());

        assertTrue(policy.states.isEmpty(), "policy must not run for a paused target");
        assertTrue(fixture.scheduledDelays.isEmpty(), "no retry may be scheduled");
        assertEquals(1, fixture.listener.failures().size());
        assertNull(fixture.snapshot().nextAttemptTime());
      }
    }
  }

  /**
   * The manager's lane, connect attempts, and listener callbacks run on the server executor; the
   * scheduler only fires timers. Connect attempts can block resolving the client listener's host.
   */
  @Nested
  class ExecutionBoundaries {

    // Timer callbacks run on the shared scheduler and stack events on Netty threads; neither may
    // run a connect or a retry policy itself.
    @Test
    void timersOnlyPostAndConnectAndRetryPolicyRunOnExecutor() {
      var policy = new RecordingRetryPolicy(5_000L);
      try (Fixture fixture = new Fixture(target(policy))) {
        fixture.manager.startup();

        runAs("transport", () -> fixture.transport.attempt(0).connectFailed());
        fixture.fireTimer();

        assertEquals(List.of("executor"), policy.runners);
        assertEquals(List.of("executor", "executor"), fixture.transport.runners());
      }
    }

    // A connect blocked resolving the listener's host must not hold up the target's control.
    @Test
    void blockedConnectDoesNotBlockPause() throws Exception {
      CountDownLatch connectEntered = new CountDownLatch(1);
      CountDownLatch releaseConnect = new CountDownLatch(1);

      try (Fixture fixture = new Fixture(defaultTarget(), Executors.newFixedThreadPool(2))) {
        fixture.transport.beforeConnect =
            () -> {
              connectEntered.countDown();
              awaitRelease(releaseConnect);
            };

        try {
          fixture.manager.startup();
          assertTrue(connectEntered.await(5, TimeUnit.SECONDS));

          ReverseConnectTargetSnapshot paused = fixture.handle().pause().get(3, TimeUnit.SECONDS);
          assertTrue(paused.paused());
          assertEquals(1, releaseConnect.getCount(), "the pause completed while the connect held");
        } finally {
          releaseConnect.countDown();
        }

        waitUntil(() -> fixture.transport.attempts.size() == 1);
        waitUntil(() -> fixture.transport.attempt(0).closeCalls.get() == 1);
      }
    }

    // A retry policy is application code. When a saturated executor runs the lane on the thread
    // that reported a failure, the policy must not run there; the target waits its registration
    // period instead.
    @Test
    void rejectedRetryEvaluationWaitsTheRegistrationPeriodWithoutThePolicy() {
      var policy = new RecordingRetryPolicy(5_000L);
      try (Fixture fixture = new Fixture(target(policy))) {
        fixture.manager.startup();

        fixture.executor.rejecting.set(true);
        runAs("transport", () -> fixture.transport.attempt(0).connectFailed());
        fixture.executor.rejecting.set(false);

        assertTrue(policy.runners.isEmpty(), "the policy must not run on the reporting thread");
        assertEquals(List.of(1_000L), fixture.scheduledDelays);
      }
    }

    // A saturated executor must leave the target in a defined, recoverable state and still
    // report the failure.
    @Test
    void rejectedConnectReportsFailedAttemptAndRetries() throws Exception {
      try (Fixture fixture = new Fixture()) {
        fixture.executor.rejecting.set(true);
        fixture.manager.startup();

        ReverseConnectAttemptEvent event = fixture.listener.failures().get(0);
        assertEquals(1L, event.attemptNumber());
        assertEquals(new StatusCode(StatusCodes.Bad_ResourceUnavailable), event.statusCode());
        assertInstanceOf(RejectedExecutionException.class, event.exception());

        ReverseConnectTargetSnapshot snapshot = fixture.snapshot();
        assertEquals(
            new StatusCode(StatusCodes.Bad_ResourceUnavailable), snapshot.lastStatusCode());
        assertNotNull(snapshot.nextAttemptTime(), "target must be rescheduled");
        assertEquals(List.of(1_000L), fixture.scheduledDelays);

        fixture.executor.rejecting.set(false);
        fixture.fireTimer();
        assertEquals(1, fixture.transport.attempts.size());

        fixture.transport.attempt(0).connectFailed();
        assertEquals(2L, fixture.listener.failures().get(1).attemptNumber());
      }
    }
  }

  static Stream<Arguments> lifecycleChanges() {
    return Stream.of(
        Arguments.of(
            "pause",
            (Consumer<Fixture>) fixture -> fixture.handle().pause(),
            (Consumer<Fixture>) fixture -> join(fixture.handle().resume())),
        Arguments.of(
            "update",
            (Consumer<Fixture>)
                fixture ->
                    fixture.manager.update(
                        replacement(fixture.target, "opc.tcp://localhost:12699")),
            (Consumer<Fixture>) fixture -> {}),
        Arguments.of(
            "remove",
            (Consumer<Fixture>) fixture -> fixture.manager.remove(fixture.target.getId()),
            (Consumer<Fixture>) fixture -> fixture.manager.addTarget(fixture.target)),
        Arguments.of(
            "shutdown",
            (Consumer<Fixture>) fixture -> fixture.manager.shutdownAsync(),
            (Consumer<Fixture>) fixture -> fixture.manager.startup()));
  }

  static Stream<Arguments> closingOperations() {
    return Stream.of(
        Arguments.of(
            "remove",
            (Function<Fixture, CompletableFuture<?>>)
                fixture -> fixture.manager.remove(fixture.target.getId())),
        Arguments.of(
            "shutdownAsync",
            (Function<Fixture, CompletableFuture<?>>) fixture -> fixture.manager.shutdownAsync()));
  }

  // region Fixture

  private static final ThreadLocal<String> RUNNER = new ThreadLocal<>();

  /**
   * A manager whose executor runs each task at once on the calling thread, so the order of the
   * stack's events is the order the test plays them. The scheduler only records timers, which the
   * test fires, and the pacer reads a clock the test advances.
   */
  private static final class Fixture implements AutoCloseable {

    final TestExecutor executor = new TestExecutor();
    final Queue<Runnable> scheduledTasks = new ConcurrentLinkedQueue<>();
    final List<Long> scheduledDelays = new CopyOnWriteArrayList<>();
    final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    final AtomicLong nanoTime = new AtomicLong();
    final FakeTransport transport;

    /** The transport the manager's lookup returns; {@code null} once the server has let it go. */
    volatile @Nullable OpcTcpServerTransport supplied;

    final RecordingListener listener = new RecordingListener();
    final ReverseConnectTarget target;
    final ReverseConnectTargetManager manager;

    private final @Nullable ExecutorService realExecutor;

    Fixture() {
      this(defaultTarget());
    }

    Fixture(ReverseConnectTarget target) {
      this(Set.of(target), target, null, new FakeTransport());
    }

    Fixture(ReverseConnectTarget target, ExecutorService realExecutor) {
      this(Set.of(target), target, realExecutor, new FakeTransport());
    }

    Fixture(FakeTransport transport) {
      this(defaultTarget(), transport);
    }

    private Fixture(ReverseConnectTarget target, FakeTransport transport) {
      this(Set.of(target), target, null, transport);
    }

    static Fixture empty() {
      return new Fixture(Set.of(), defaultTarget(), null, new FakeTransport());
    }

    private Fixture(
        Set<ReverseConnectTarget> initialTargets,
        ReverseConnectTarget target,
        @Nullable ExecutorService realExecutor,
        FakeTransport transport) {

      this.target = target;
      this.realExecutor = realExecutor;
      this.transport = transport;
      this.supplied = transport;

      when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
          .thenAnswer(
              invocation -> {
                Runnable task = invocation.getArgument(0);
                scheduledTasks.add(task);
                scheduledDelays.add(invocation.getArgument(1));
                ScheduledFuture<?> future = mock(ScheduledFuture.class);
                when(future.cancel(anyBoolean())).thenAnswer(cancel -> scheduledTasks.remove(task));
                return future;
              });

      manager =
          new ReverseConnectTargetManager(
              mock(ServerApplicationContext.class),
              () -> List.of(endpointDescription(ENDPOINT_URL)),
              profile -> supplied,
              "urn:eclipse:milo:test:server:reverse-targets",
              realExecutor != null ? realExecutor : executor,
              scheduler,
              initialTargets,
              nanoTime::get);
      manager.addListener(listener);
    }

    ReverseConnectTargetHandle handle() {
      return new ReverseConnectTargetHandle(manager, target.getId());
    }

    ReverseConnectTargetSnapshot snapshot() {
      return manager.snapshot(target.getId()).orElseThrow();
    }

    /** Run the next timer callback, as the scheduler. */
    void fireTimer() {
      runAs("scheduler", scheduledTasks.remove());
    }

    void advanceMillis(long millis) {
      nanoTime.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    @Override
    public void close() {
      // Bounded, so a socket that never closes fails the test instead of hanging it.
      join(manager.shutdownAsync());
      if (realExecutor != null) {
        realExecutor.shutdownNow();
      }
    }
  }

  /**
   * An executor that runs each task at once on the calling thread, unless told to reject it, or to
   * queue tasks for the test to run in the order it picks.
   */
  private static final class TestExecutor extends AbstractExecutorService {

    final AtomicBoolean rejecting = new AtomicBoolean();
    private final Deque<Runnable> queued = new ConcurrentLinkedDeque<>();
    private volatile boolean queueing = false;

    @Override
    public void execute(Runnable task) {
      if (rejecting.get()) {
        throw new RejectedExecutionException("saturated");
      }
      if (queueing) {
        queued.addLast(task);
      } else {
        runAs("executor", task);
      }
    }

    void queueTasks() {
      queueing = true;
    }

    void runNext() {
      runAs("executor", queued.removeFirst());
    }

    void runLast() {
      runAs("executor", queued.removeLast());
    }

    /** Run every queued task in order, and run later tasks at once again. */
    void runAll() {
      queueing = false;
      Runnable task;
      while ((task = queued.pollFirst()) != null) {
        runAs("executor", task);
      }
    }

    @Override
    public void shutdown() {}

    @Override
    public List<Runnable> shutdownNow() {
      return List.of();
    }

    @Override
    public boolean isShutdown() {
      return false;
    }

    @Override
    public boolean isTerminated() {
      return false;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return false;
    }
  }

  private static final class FakeTransport extends OpcTcpServerTransport {

    final List<FakeAttempt> attempts = new CopyOnWriteArrayList<>();
    volatile Runnable beforeConnect = () -> {};

    FakeTransport() {
      super(OpcTcpServerTransportConfig.newBuilder().build());
    }

    FakeTransport(EventLoopGroup eventLoop) {
      super(OpcTcpServerTransportConfig.newBuilder().setEventLoop(eventLoop).build());
    }

    @Override
    public OpcTcpServerReverseConnectAttempt connectReverse(
        OpcTcpServerReverseConnectParameters parameters) {

      beforeConnect.run();

      var attempt = new FakeAttempt(parameters, String.valueOf(RUNNER.get()));
      attempts.add(attempt);
      attempt.emit(OpcTcpServerReverseConnectAttemptState.CONNECTING, null, null);
      return attempt.handle;
    }

    FakeAttempt attempt(int index) {
      return attempts.get(index);
    }

    List<String> runners() {
      return attempts.stream().map(attempt -> attempt.runner).toList();
    }

    long unfinishedCount() {
      return attempts.stream().filter(FakeAttempt::isUnfinished).count();
    }
  }

  /** Plays the stack's side of one attempt: each method does what the real attempt would. */
  private static final class FakeAttempt {

    final OpcTcpServerReverseConnectAttempt handle = mock(OpcTcpServerReverseConnectAttempt.class);
    final CompletableFuture<Channel> channelFuture = new CompletableFuture<>();
    final CompletableFuture<Channel> secureChannelFuture = new CompletableFuture<>();
    final CompletableFuture<Void> closeFuture = new CompletableFuture<>();
    final AtomicInteger closeCalls = new AtomicInteger();

    /** Hold the close of a socket that never reaches Hello, until {@link #releaseClose()}. */
    volatile boolean holdClose = false;

    final OpcTcpServerReverseConnectParameters parameters;
    final String runner;

    /** Whether the attempt has settled in the stack: handed off, failed, or closed. */
    volatile boolean settled = false;

    FakeAttempt(OpcTcpServerReverseConnectParameters parameters, String runner) {
      this.parameters = parameters;
      this.runner = runner;

      when(handle.channelFuture()).thenReturn(channelFuture);
      when(handle.secureChannelFuture()).thenReturn(secureChannelFuture);
      when(handle.closeFuture()).thenReturn(closeFuture);
      when(handle.closeAsync())
          .thenAnswer(
              invocation -> {
                closeCalls.incrementAndGet();
                if (!settled) {
                  settle(
                      OpcTcpServerReverseConnectAttemptState.CLOSED,
                      new UaException(StatusCodes.Bad_Shutdown, "reverse-connect attempt closed"));
                }
                return closeFuture.copy();
              });
    }

    @Nullable String listenerUrl() {
      return parameters.clientListenerUrl();
    }

    void reverseHelloSent() {
      emit(OpcTcpServerReverseConnectAttemptState.CONNECTED, null, null);
      emit(OpcTcpServerReverseConnectAttemptState.REVERSE_HELLO_SENT, null, null);
      emit(OpcTcpServerReverseConnectAttemptState.HELLO_HANDLER_INSTALLED, null, null);
    }

    void handoff(@Nullable Channel channel) {
      handoff(channel, () -> {});
    }

    /**
     * Hand off on the client's Hello. {@code raced} runs after the stack has settled the attempt
     * but before the manager hears of it.
     */
    void handoff(@Nullable Channel channel, Runnable raced) {
      settled = true;
      raced.run();
      emit(OpcTcpServerReverseConnectAttemptState.HANDOFF, null, null);
      if (channel != null) {
        deliverChannel(channel);
      }
    }

    void deliverChannel(Channel channel) {
      // When the channel closes, the stack fails the SecureChannel future if it is still pending,
      // then completes the close future.
      channel
          .closeFuture()
          .addListener(
              future -> {
                secureChannelFuture.completeExceptionally(
                    new UaException(StatusCodes.Bad_ConnectionClosed));
                closeFuture.complete(null);
              });
      channelFuture.complete(channel);
    }

    void releaseClose() {
      closeFuture.complete(null);
    }

    void establish() {
      secureChannelFuture.complete(channelFuture.join());
    }

    /** Hand off, then close before the SecureChannel opens: a failed handshake. */
    void failHandshake() {
      reverseHelloSent();
      var channel = new EmbeddedChannel();
      handoff(channel);
      channel.close();
    }

    void connectFailed() {
      connectFailed(() -> {});
    }

    void connectFailed(Runnable raced) {
      settled = true;
      raced.run();
      settle(
          OpcTcpServerReverseConnectAttemptState.FAILED,
          new UaException(StatusCodes.Bad_ConnectionRejected, new IOException("refused")));
    }

    void clientError() {
      settle(
          OpcTcpServerReverseConnectAttemptState.CLIENT_ERROR,
          new UaException(StatusCodes.Bad_Timeout, "client rejected reverse connection"));
    }

    boolean isUnfinished() {
      if (secureChannelFuture.isDone()) {
        return false;
      }
      return !channelFuture.isDone() || channelFuture.join().isOpen();
    }

    private void settle(OpcTcpServerReverseConnectAttemptState state, UaException cause) {
      settled = true;
      channelFuture.completeExceptionally(cause);
      secureChannelFuture.completeExceptionally(cause);
      emit(state, cause.getStatusCode(), cause);
      if (!holdClose) {
        closeFuture.complete(null);
      }
    }

    void emit(
        OpcTcpServerReverseConnectAttemptState state,
        @Nullable StatusCode statusCode,
        @Nullable Throwable cause) {

      parameters
          .observer()
          .onStateTransition(
              new OpcTcpServerReverseConnectAttemptEvent(
                  UUID.randomUUID(), state, Instant.now(), statusCode, cause, null));
    }
  }

  /** Holds a channel's close until the test releases it, as a socket's close can take time. */
  private static final class HeldClose extends ChannelOutboundHandlerAdapter {

    private volatile @Nullable ChannelHandlerContext ctx;
    private volatile @Nullable ChannelPromise promise;

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
      this.ctx = ctx;
      this.promise = promise;
    }

    boolean requested() {
      return promise != null;
    }

    void release() {
      ChannelHandlerContext ctx = this.ctx;
      ChannelPromise promise = this.promise;
      assertNotNull(ctx);
      assertNotNull(promise);
      ctx.close(promise);
    }
  }

  /** Fails a channel's first close request, as Netty may, and leaves the channel open. */
  private static final class RefusesFirstClose extends ChannelOutboundHandlerAdapter {

    final AtomicInteger closeRequests = new AtomicInteger();

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
      if (closeRequests.incrementAndGet() == 1) {
        promise.setFailure(new IOException("close refused"));
      } else {
        ctx.close(promise);
      }
    }
  }

  private static final class RecordingRetryPolicy implements ReverseConnectRetryPolicy {

    final List<String> runners = new CopyOnWriteArrayList<>();
    final List<ReverseConnectAttemptState> states = new CopyOnWriteArrayList<>();
    private final long delayMillis;

    RecordingRetryPolicy(long delayMillis) {
      this.delayMillis = delayMillis;
    }

    @Override
    public long getRetryDelayMillis(ReverseConnectTarget target, ReverseConnectAttemptEvent event) {
      runners.add(String.valueOf(RUNNER.get()));
      states.add(event.state());
      return delayMillis;
    }
  }

  private static final class RecordingListener implements ReverseConnectTargetListener {

    final BlockingQueue<String> notifications = new LinkedBlockingQueue<>();
    final List<ReverseConnectAttemptEvent> events = new CopyOnWriteArrayList<>();
    final List<ReverseConnectTargetSnapshot> removed = new CopyOnWriteArrayList<>();

    @Override
    public void onTargetAdded(ReverseConnectTargetSnapshot snapshot) {
      notifications.add("added");
    }

    @Override
    public void onTargetUpdated(ReverseConnectTargetSnapshot snapshot) {
      notifications.add("updated");
    }

    @Override
    public void onTargetRemoved(ReverseConnectTargetSnapshot snapshot) {
      removed.add(snapshot);
      notifications.add("removed");
    }

    @Override
    public void onAttemptEvent(ReverseConnectAttemptEvent event) {
      events.add(event);
      notifications.add("attempt:" + event.state());
    }

    /** Remove and return all notifications recorded so far, in delivery order. */
    List<String> drain() {
      List<String> drained = new ArrayList<>();
      notifications.drainTo(drained);
      return drained;
    }

    List<ReverseConnectAttemptEvent> failures() {
      return events.stream()
          .filter(event -> event.state() == ReverseConnectAttemptState.FAILED)
          .toList();
    }

    ReverseConnectAttemptEvent last() {
      return events.get(events.size() - 1);
    }
  }

  private static final class FailingReverseTransport extends OpcTcpServerTransport {

    private FailingReverseTransport() {
      super(OpcTcpServerTransportConfig.newBuilder().build());
    }

    @Override
    public OpcTcpServerReverseConnectAttempt connectReverse(
        OpcTcpServerReverseConnectParameters parameters) {

      throw new IllegalStateException("reverse attempt intentionally disabled");
    }
  }

  // endregion

  // region Helpers

  private static ReverseConnectTarget defaultTarget() {
    return target(ReverseConnectRetryPolicy.registrationPeriod());
  }

  private static ReverseConnectTarget target(ReverseConnectRetryPolicy retryPolicy) {
    return ReverseConnectTarget.builder()
        .setClientListenerUrl(LISTENER_URL)
        .setEndpointUrl(ENDPOINT_URL)
        .setRegistrationPeriod(uint(1_000))
        .setConnectTimeout(uint(100))
        .setRetryPolicy(retryPolicy)
        .build();
  }

  private static ReverseConnectTarget replacement(
      ReverseConnectTarget target, String clientListenerUrl) {

    return ReverseConnectTarget.builder()
        .setId(target.getId())
        .setClientListenerUrl(clientListenerUrl)
        .setEndpointUrl(target.getEndpointUrl())
        .setRegistrationPeriod(target.getRegistrationPeriod())
        .setConnectTimeout(target.getConnectTimeout())
        .setRetryPolicy(target.getRetryPolicy())
        .build();
  }

  private static EndpointDescription endpointDescription(String endpointUrl) {
    EndpointDescription endpointDescription = mock(EndpointDescription.class);
    when(endpointDescription.getEndpointUrl()).thenReturn(endpointUrl);
    when(endpointDescription.getTransportProfileUri())
        .thenReturn(TransportProfile.TCP_UASC_UABINARY.getUri());
    return endpointDescription;
  }

  private static void runAs(String runner, Runnable task) {
    String previous = RUNNER.get();
    RUNNER.set(runner);
    try {
      task.run();
    } finally {
      RUNNER.set(previous);
    }
  }

  private static void assertRefused(EventLoopGroup eventLoop, Runnable blockingForm) {
    ExecutionException refused =
        assertThrows(
            ExecutionException.class,
            () -> eventLoop.submit(blockingForm).get(5, TimeUnit.SECONDS));
    assertInstanceOf(BlockingOperationException.class, refused.getCause());
  }

  private static <T> T join(CompletableFuture<T> future) {
    return assertDoesNotThrow(() -> future.get(5, TimeUnit.SECONDS));
  }

  private static void assertUnknownTargetFailure(
      Supplier<CompletableFuture<ReverseConnectTargetSnapshot>> operation, Object targetId) {

    ExecutionException exception = assertFailedFuture(operation);
    assertInstanceOf(IllegalArgumentException.class, exception.getCause());
    assertTrue(exception.getCause().getMessage().contains("unknown Reverse Connect target id"));
    assertTrue(exception.getCause().getMessage().contains(targetId.toString()));
  }

  private static ExecutionException assertFailedFuture(
      Supplier<CompletableFuture<ReverseConnectTargetSnapshot>> operation) {

    CompletableFuture<ReverseConnectTargetSnapshot> future = assertDoesNotThrow(operation::get);

    return assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
  }

  /** Hold until the test opens {@code gate}; fail rather than open it by timing out. */
  private static void awaitRelease(CountDownLatch gate) {
    try {
      if (!gate.await(30, TimeUnit.SECONDS)) {
        throw new AssertionError("the gate timed out instead of being released by the test");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void waitUntil(BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() - deadline > 0) {
        throw new AssertionError("timed out waiting for condition");
      }
      Thread.onSpinWait();
    }
  }

  // endregion
}
