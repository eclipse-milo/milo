/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.subscriptions;

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.LongStream;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedDataItemParameters;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedEventItemParameters;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSubscriptionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifyMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifySubscriptionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemModifyRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SetMonitoringModeRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.SetPublishingModeRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.SetTriggeringRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.SubscriptionAcknowledgement;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferResult;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatcher;

/**
 * A Session deleting its Subscriptions while another request moves one or makes one.
 *
 * <p>The two run on their own threads, as they do in a server. The first stops at the step its test
 * names. The second then runs until it finishes or waits for the Subscription's lock, which is as
 * far as it can get while the first stands still, so the interleaving is the same on every run.
 * Running the second on the first one's thread would hide the defect: it would re-enter a lock the
 * first holds.
 *
 * <p>Exactly one of the two may win. The loser finds the Subscription moved or gone.
 *
 * <p>The later tests close the Session that a transfer or a CreateSubscription is giving a
 * Subscription to. Both resolve their Session before they change anything, so either can reach a
 * Session that has begun to close meanwhile. Such a Session takes no more Subscriptions, and deals
 * with one it took just before like the ones it already had.
 *
 * <p>Some tests need no second thread. Two delete a Subscription that fails as it closes, which
 * must not leave the deletion half done or keep a closing Session from deleting the others. The
 * others close the new Session from inside a move, on the moving thread, where the close re-enters
 * the Subscription's lock instead of waiting for it.
 *
 * <p>Two tests run requests that used to wait for each other for good: two transfers, and a
 * transfer and a close. Their threads are daemon threads that hold only the test's own objects, and
 * each test fails as soon as the JVM reports them deadlocked, so a failing run neither waits nor
 * keeps the suite from finishing.
 *
 * <p>The last tests let a transfer or a deletion overtake requests that have already looked up
 * their Subscription. Some of the requests call the AddressSpace before they can commit.
 */
class SubscriptionDeletionRaceTest {

  // Ids that the server's own counter does not reach in a test run, so a Subscription that a
  // test creates never takes one of them.
  private static final UInteger ID = uint(1_000_001);
  private static final UInteger OWN_ID = uint(1_000_002);

  private static final StatusCode GONE = new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid);
  private static final StatusCode SESSION_CLOSED = new StatusCode(StatusCodes.Bad_SessionClosed);

  private final OpcUaServer server = mock(OpcUaServer.class, RETURNS_DEEP_STUBS);
  private final ServiceRequestContext context =
      mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
  private final Session source = mock(Session.class, RETURNS_DEEP_STUBS);
  private final Session destination = mock(Session.class, RETURNS_DEEP_STUBS);
  private final MonitoredDataItem item = SamplingTestItems.item(server, source, "item");
  private final AtomicLong monitoredItemCount = new AtomicLong(1);

  /** Runs once, where a deletion is about to take the Subscription off the server. */
  private final AtomicReference<Runnable> onUnregister = new AtomicReference<>();

  /** Runs once, where a transfer has made its checks and is about to move the Subscription. */
  private final AtomicReference<Runnable> onTransferCommit = new AtomicReference<>();

  /** Runs once, in the Subscription's own setter, before the Subscription has its new Session. */
  private final AtomicReference<Runnable> beforeMove = new AtomicReference<>();

  /** Runs once, in the Subscription's own setter, where an application can learn of a move. */
  private final AtomicReference<Runnable> onMove = new AtomicReference<>();

  /** Runs once, where a transfer has resolved its Session and checks read access for it. */
  private final AtomicReference<Runnable> onReadCheck = new AtomicReference<>();

  /** Runs once, where a CreateSubscription has passed its limits and builds the Subscription. */
  private final AtomicReference<Runnable> onCreate = new AtomicReference<>();

  /** Runs once, with the Subscription that a CreateSubscription is putting on the server. */
  private final AtomicReference<Consumer<Subscription>> onRegister = new AtomicReference<>();

  /** Lets an operation that {@link #parkedAt} stopped go on. */
  private final CompletableFuture<Void> resume = new CompletableFuture<>();

  /** Sessions that report closed, as a Session does before its manager hears of the close. */
  private final Set<Session> closed = ConcurrentHashMap.newKeySet();

  private final AtomicBoolean oldSessionNotified = new AtomicBoolean();

  private final Map<UInteger, Subscription> registry =
      new ConcurrentHashMap<>() {
        @Override
        public Subscription put(UInteger key, Subscription value) {
          Consumer<Subscription> hook = onRegister.getAndSet(null);
          if (hook != null) {
            hook.accept(value);
          }
          return super.put(key, value);
        }

        @Override
        public Subscription remove(Object key) {
          runOnce(onUnregister);
          return super.remove(key);
        }

        @Override
        public boolean remove(Object key, Object value) {
          runOnce(onUnregister);
          return super.remove(key, value);
        }
      };

  private Subscription subscription;

  @BeforeEach
  void setUp() throws Exception {
    when(server.getConfig().getLimits()).thenReturn(new OpcUaServerConfigLimits() {});
    when(server.getSubscriptions()).thenReturn(registry);
    when(server.getMonitoredItemCount()).thenReturn(monitoredItemCount);
    when(server.getEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getSessionManager().getSession(eq(context), any())).thenReturn(destination);
    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenAnswer(
            invocation -> {
              runOnce(onReadCheck);
              return Map.of(item.getReadValueId(), AccessResult.ALLOWED);
            });
    var executor = server.getConfig().getExecutor();
    doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(0).run();
              return null;
            })
        .when(executor)
        .execute(any());

    // Both threads of a test call the server mock. Mockito makes a deep stub on its first use,
    // which two threads must not do at once, so every stub that both can reach is made here.
    server.getAddressSpaceManager();
    server.getDataItemListener();
    server.getAccessControlManager();
    server.getInternalEventBus();
    server.getEventNotifier();
    server.getScheduledExecutorService();
    server.getDiagnosticsSummary().getCumulatedSubscriptionCount();

    // The transfer tells the old Session of the move under the Subscription's lock, after its
    // checks and before it takes the Subscription from this manager.
    var sourceManager =
        new SubscriptionManager(source, server) {
          @Override
          public void sendStatusChangeNotification(Subscription subscription, StatusCode status) {
            runOnce(onTransferCommit);
            oldSessionNotified.set(true);
            super.sendStatusChangeNotification(subscription, status);
          }
        };
    var destinationManager = new SubscriptionManager(destination, server);
    when(source.getSubscriptionManager()).thenReturn(sourceManager);
    when(destination.getSubscriptionManager()).thenReturn(destinationManager);

    for (Session session : List.of(source, destination)) {
      when(session.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
      when(session.isClosed()).thenAnswer(invocation -> closed.contains(session));
    }

    subscription =
        new Subscription(sourceManager, ID, 1_000.0, 3, 10, 0, true, 0) {
          @Override
          public synchronized void setSubscriptionManager(SubscriptionManager manager) {
            runOnce(beforeMove);
            super.setSubscriptionManager(manager);
            runOnce(onMove);
          }
        };
    subscription.addMonitoredItems(List.of(item));
    registry.put(ID, subscription);
    sourceManager.addSubscription(subscription);
  }

  // DeleteSubscriptions took the Subscription from its Session's manager, then from the server,
  // then closed it, with no lock held. A transfer that ran between the first two steps still
  // found the Subscription on the server with its owner unchanged. Both services answered Good,
  // and the new Session held a closed Subscription that was no longer on the server. A
  // Subscription that DeleteSubscriptions deletes is gone (Part 4 §5.14.8.1), so the transfer
  // has to fail.
  @Test
  void transferArrivingWhileDeleteSubscriptionsRunsIsRefused() throws Exception {
    CompletableFuture<StatusCode> transfer = transferDuringDeletion();

    assertEquals(StatusCode.GOOD, deleteSubscription());

    assertEquals(GONE, transfer.get(5, TimeUnit.SECONDS));
    assertDeleted();
  }

  // The same window in CloseSession with deleteSubscriptions=true (Part 4 §5.7.4.2), which took
  // every Subscription off the server before it deleted any. A transfer that ran in between
  // moved a live Subscription that the close then took off the server anyway, so a later
  // transfer could not find it.
  @Test
  void transferArrivingWhileTheSessionClosesIsRefused() throws Exception {
    CompletableFuture<StatusCode> transfer = transferDuringDeletion();

    source.getSubscriptionManager().sessionClosed(true);

    assertEquals(GONE, transfer.get(5, TimeUnit.SECONDS));
    assertDeleted();
  }

  // The other winner. A transfer that has made its checks is moving the Subscription, so it no
  // longer belongs to the old Session, and DeleteSubscriptions deletes only Subscriptions that
  // belong to the caller's Session (Part 4 §5.14.8.1). A DeleteSubscriptions that arrived before
  // the transfer had taken the Subscription from the old manager used to claim it there, answer
  // Good, and close it on its new Session.
  @Test
  void deleteSubscriptionsArrivingWhileTheTransferCommitsIsRefused() throws Exception {
    CompletableFuture<StatusCode> deletion = duringTransferCommit(this::deleteSubscription);

    assertEquals(StatusCode.GOOD, transfer());

    assertEquals(GONE, deletion.get(5, TimeUnit.SECONDS));
    assertTransferred();
  }

  // CloseSession with deleteSubscriptions=true deletes the Subscriptions still associated with
  // the Session (Part 4 §5.7.4.2). One that a transfer is moving belongs to the other Session by
  // the time the close can look at it. The close used to take it off the server and close it on
  // its new Session.
  @Test
  void sessionCloseArrivingWhileTheTransferCommitsLeavesTheSubscription() throws Exception {
    CompletableFuture<Void> close =
        duringTransferCommit(
            () -> {
              source.getSubscriptionManager().sessionClosed(true);
              return null;
            });

    assertEquals(StatusCode.GOOD, transfer());

    close.get(5, TimeUnit.SECONDS);
    assertTransferred();
  }

  // A transfer resolves its Session, then checks read access for it outside any lock. The
  // Session closed meanwhile, and the transfer still moved the Subscription to it while the
  // close was sending its Publish faults. A Session that deletes its Subscriptions did not
  // delete this one: it stayed on the server, sampling and holding its items' quota, until its
  // lifetime ran out. A Session that has begun to close takes no more Subscriptions, whether or
  // not it deletes its own, and the transfer learns that before it changes anything on the old
  // Session.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void transferReachingASessionThatHasBegunToCloseIsRefused(boolean delete) throws Exception {
    CompletableFuture<StatusCode> transfer = parkedAt(onReadCheck, this::transfer);

    closeResumingFromAFault(delete, transfer);

    assertEquals(SESSION_CLOSED, transfer.get(5, TimeUnit.SECONDS));
    assertNotTransferred();
  }

  // The same for CreateSubscription: a request that had passed its checks made a Subscription on
  // a Session that closed meanwhile, and it stayed on the server until its lifetime ran out.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void creationReachingASessionThatHasBegunToCloseIsRefused(boolean delete) throws Exception {
    CompletableFuture<StatusCode> creation = parkedAt(onCreate, this::createSubscription);

    closeResumingFromAFault(delete, creation);

    assertEquals(SESSION_CLOSED, creation.get(5, TimeUnit.SECONDS));
    assertTrue(
        Set.of(ID, OWN_ID).containsAll(registry.keySet()),
        "a Subscription was created on a closed Session");
  }

  // A transfer that the new Session admitted before it began to close is still moving the
  // Subscription when the close deletes the Session's Subscriptions. The Session does not list
  // it yet, and the close must not wait for it: the transfer holds the Subscription's lock, and
  // can be waiting for a close itself. The close takes the arrival off the server before it
  // sends a Publish fault. The callback of one then cannot find the arrival, where it would
  // wait for that lock as well, and the close finishes while the transfer is on its way. The
  // transfer has to delete the Subscription as it arrives, or it is left on a closed Session.
  @Test
  void sessionCloseArrivingWhileATransferJoinsItDeletesTheSubscription() throws Exception {
    ServiceRequestContext thirdContext = contextOfAThirdSession();

    // The new Session has a Subscription of its own, and a Publish request that waits for it.
    SubscriptionManager newManager = destination.getSubscriptionManager();
    var own = new Subscription(newManager, OWN_ID, 1_000.0, 3, 10, 0, true, 0);
    registry.put(OWN_ID, own);
    newManager.addSubscription(own);

    var movedOn = new AtomicReference<StatusCode>();
    newManager
        .publish(context, new PublishRequest(header(), null))
        .whenComplete((response, fault) -> movedOn.set(transferFromACallback(thirdContext, ID)));

    CompletableFuture<Void> close =
        duringTransferCommit(
            () -> {
              close(destination, true);
              return null;
            });

    // The close has finished or is waiting for the Subscription's lock by the time the move
    // goes on from where it started the close.
    var closedDuringTheMove = new AtomicBoolean();
    beforeMove.set(() -> closedDuringTheMove.set(close.isDone()));

    assertEquals(StatusCode.GOOD, transfer());

    close.get(5, TimeUnit.SECONDS);
    assertTrue(closedDuringTheMove.get(), "the close waited for the transfer");
    assertEquals(
        GONE,
        movedOn.get(),
        "the closing Session's Publish callback found a Subscription that was on its way");
    assertNull(registry.get(ID), "a Subscription is left on a Session that deleted its own");
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertNull(source.getSubscriptionManager().getSubscription(ID));
    assertEquals(0, monitoredItemCount.get());
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
  }

  // The same for CreateSubscription: the Session closes while the new Subscription is being put
  // on the server. The close used to delete it half made, and the creation then put a closed
  // Subscription on the server for good.
  @Test
  void sessionCloseArrivingWhileASubscriptionIsCreatedDeletesIt() throws Exception {
    var close = new CompletableFuture<Void>();
    onRegister.set(
        created ->
            race(
                () -> {
                  close(destination, true);
                  return null;
                },
                close,
                created));

    assertEquals(StatusCode.GOOD, createSubscription());

    close.get(5, TimeUnit.SECONDS);
    assertEquals(Set.of(ID), registry.keySet(), "a deleted Subscription is on the server");
    assertTrue(destination.getSubscriptionManager().getSubscriptions().isEmpty());
  }

  // The new Session lists a Subscription only once it owns it. Its map is read without the
  // Subscription's lock, by lookups, by the Publish queue and by the diagnostics, so an entry
  // made while the old Session still owned the Subscription would be acted on.
  @Test
  void transferIsNotListedOnTheNewSessionBeforeItOwnsTheSubscription() throws Exception {
    var listedEarly = new AtomicReference<Boolean>();
    onTransferCommit.set(
        () -> {
          SubscriptionManager manager = destination.getSubscriptionManager();
          listedEarly.set(
              manager.getSubscription(ID) != null || !manager.getSubscriptions().isEmpty());
        });

    assertEquals(StatusCode.GOOD, transfer());

    assertEquals(Boolean.FALSE, listedEarly.get(), "listed while the old Session still owned it");
    assertTransferred();
  }

  // A Session that closes without deleting its Subscriptions lets go of them. A transfer it had
  // admitted and that was still moving the Subscription must not list it there again afterwards:
  // the Subscription ends detached, on the server until its lifetime runs out, like the others.
  @Test
  void sessionCloseKeepingSubscriptionsArrivingWhileATransferJoinsItLeavesItDetached()
      throws Exception {
    CompletableFuture<Void> close =
        duringTransferCommit(
            () -> {
              close(destination, false);
              return null;
            });

    assertEquals(StatusCode.GOOD, transfer());

    close.get(5, TimeUnit.SECONDS);
    assertNull(
        destination.getSubscriptionManager().getSubscription(ID),
        "the closed Session lists the Subscription again");
    assertSame(subscription, registry.get(ID));
    assertSame(destination, subscription.getSession());
    assertEquals(1, monitoredItemCount.get());

    for (long i = 0; i < subscription.getLifetimeCount(); i++) {
      subscription.onPublishingTimer();
    }

    assertNull(registry.get(ID), "the detached Subscription did not expire");
    assertEquals(0, monitoredItemCount.get());
  }

  // A Subscription's state listener can belong to the application, and hears that the
  // Subscription closed. A Session that closes detaches the listener first: one that throws
  // would stop the close under the Subscription's lock, after the Subscription had left the
  // server, and nothing would release its items' quota or tell the AddressSpaces.
  @Test
  void sessionCloseDeletesASubscriptionWhoseStateListenerThrows() {
    subscription.setStateListener(
        (s, previous, current) -> {
          throw new IllegalStateException("listener");
        });

    source.getSubscriptionManager().sessionClosed(true);

    assertDeleted();
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
  }

  // DeleteSubscriptions leaves the state listener attached, so the application hears that the
  // Subscription closed, and a listener that throws there fails the request. By then the
  // Subscription has left its Session and the server. It still has to be reported and counted
  // out, once and outside its lock: the deletion event is what removes its diagnostics, and
  // nothing else would release its items' quota or tell the AddressSpaces.
  @Test
  void deleteSubscriptionsReportsASubscriptionWhoseStateListenerThrows() {
    var failure = new IllegalStateException("listener");
    subscription.setStateListener(
        (s, previous, current) -> {
          throw failure;
        });

    var reportedUnderLock = new AtomicBoolean();
    doAnswer(
            invocation -> {
              reportedUnderLock.set(Thread.holdsLock(subscription));
              return null;
            })
        .when(server.getInternalEventBus())
        .post(argThat(deletionOf(subscription)));

    assertSame(failure, assertThrows(IllegalStateException.class, this::deleteSubscription));

    verify(server.getInternalEventBus()).post(argThat(deletionOf(subscription)));
    assertFalse(reportedUnderLock.get(), "the deletion was reported under the Subscription's lock");
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
    assertDeleted();
  }

  // A Session that closes deletes its Subscriptions before it answers its outstanding Publish
  // requests, because the callback of such an answer can transfer a Subscription that is still
  // on the server. A Subscription's timer comes from the application's scheduler, and cancelling
  // it can throw. That stopped the close at the first such Subscription. The ones after it stayed
  // on the server, where a callback moved one to another Session, and the one that failed was
  // never reported. Every Subscription is deleted and reported whether or not it closed cleanly,
  // and the failures reach the caller afterwards.
  @Test
  void sessionCloseDeletesEverySubscriptionWhenClosingOneFails() {
    SubscriptionManager manager = source.getSubscriptionManager();
    var other = new Subscription(manager, OWN_ID, 1_000.0, 3, 10, 0, true, 0);
    registry.put(OWN_ID, other);
    manager.addSubscription(other);

    var failures = List.of(new IllegalStateException("one"), new IllegalStateException("other"));
    doReturn(timerFailingWith(failures.get(0)), timerFailingWith(failures.get(1)))
        .when(server.getScheduledExecutorService())
        .schedule(any(Runnable.class), anyLong(), any());
    subscription.startPublishingTimer();
    other.startPublishingTimer();

    var transfers = new ConcurrentHashMap<UInteger, StatusCode>();
    manager
        .publish(context, new PublishRequest(header(), null))
        .whenComplete(
            (response, fault) -> {
              transfers.put(ID, transferFromACallback(ID));
              transfers.put(OWN_ID, transferFromACallback(OWN_ID));
            });

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> close(source, true));

    assertEquals(
        Map.of(ID, GONE, OWN_ID, GONE),
        transfers,
        "a Publish callback found a Subscription that the close had yet to delete");
    assertTrue(registry.isEmpty(), "a Subscription of the closed Session is on the server");
    verify(server.getInternalEventBus()).post(argThat(deletionOf(subscription)));
    verify(server.getInternalEventBus()).post(argThat(deletionOf(other)));
    assertDeleted();

    var reported = new HashSet<Throwable>(List.of(failure.getSuppressed()));
    reported.add(failure);
    assertEquals(Set.copyOf(failures), reported, "a failure to close a Subscription was lost");
  }

  // The move gives the Subscription its new Session through the Subscription's own setter. An
  // application can override the setter to learn of a move, and it runs under the Subscription's
  // lock. A setter that closes the new Session there, deleting its Subscriptions, runs the close
  // on the moving thread. The close finds a Subscription that has yet to arrive and cannot
  // delete it. The move then listed it on the closed Session, where it stayed on the server
  // until its lifetime ran out, and the callback of the old Session's Publish response, which
  // tells the client of the transfer, could move it on to a third Session. The move deletes such
  // an arrival itself, before that response goes out. It reports the deletion once and outside
  // the Subscription's lock, which a publishing cycle around the transfer still holds when the
  // transfer has let go of it.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void sessionCloseFromTheSubscriptionsSetterDeletesTheArrival(boolean inPublishingCycle)
      throws Exception {

    ServiceRequestContext thirdContext = contextOfAThirdSession();
    onMove.set(() -> close(destination, true));

    // Counts the events that report the deletion once the Subscription's lock is released.
    var deletionsReported = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (!Thread.holdsLock(subscription)) {
                deletionsReported.incrementAndGet();
              }
              return null;
            })
        .when(server.getInternalEventBus())
        .post(argThat(deletionOf(subscription)));

    var reportedUnderLock = new AtomicBoolean();
    doAnswer(
            invocation -> {
              reportedUnderLock.set(Thread.holdsLock(subscription));
              return null;
            })
        .when(server.getAddressSpaceManager())
        .onDataItemsDeleted(any());

    SubscriptionManager oldManager = source.getSubscriptionManager();
    var transferred = new AtomicReference<StatusCode>();
    var transferredInCycle = new AtomicBoolean();
    var movedOn = new AtomicReference<StatusCode>();

    if (inPublishingCycle) {
      // The cycle below answers this request with a keep-alive, under the Subscription's lock.
      oldManager
          .publish(context, new PublishRequest(header(), null))
          .whenComplete(
              (response, fault) -> {
                transferredInCycle.set(Thread.holdsLock(subscription));
                transferred.set(transferFromACallback(context, ID));
              });
    }

    // This request carries Good_SubscriptionTransferred to the old Session's client.
    oldManager
        .publish(context, new PublishRequest(header(), null))
        .whenComplete((response, fault) -> movedOn.set(transferFromACallback(thirdContext, ID)));

    if (inPublishingCycle) {
      subscription.onPublishingTimer();
    } else {
      transferred.set(transfer());
    }

    assertEquals(
        inPublishingCycle,
        transferredInCycle.get(),
        "fixture: the transfer is expected to run inside the publishing cycle");
    assertEquals(StatusCode.GOOD, transferred.get());
    assertEquals(
        GONE,
        movedOn.get(),
        "the old Session's Publish callback found a Subscription that the closed Session had to"
            + " delete");
    assertNull(registry.get(ID), "a Subscription is left on a Session that deleted its own");
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertEquals(0, monitoredItemCount.get(), "the deleted Subscription's item still counts");
    assertEquals(
        1,
        deletionsReported.get(),
        "the deletion was not reported once, outside the Subscription's lock");
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
    assertFalse(
        reportedUnderLock.get(),
        "the AddressSpaces heard of the deletion under the Subscription's lock");
  }

  // A Session that closes from the setter cannot delete the arrival, which it does not list yet,
  // and goes on to answer its own Publish requests with a fault. The arrival was still on the
  // server then, so the callback of such a fault could move it on to a third Session. The first
  // move then finished on the closed Session: it listed the Subscription there, counted its
  // items in, and found a Subscription it could no longer delete. Where the setter closes the
  // Session before the Subscription has it, the first move deleted a Subscription that the
  // third Session went on listing. The closing Session takes such an arrival off the server
  // before it answers its Publish requests, so nothing can move it, and the first move deletes
  // it as before.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void sessionCloseFromTheSubscriptionsSetterKeepsItsPublishFaultsFromMovingTheArrival(
      boolean closedBeforeTheMove) throws Exception {

    ServiceRequestContext thirdContext = contextOfAThirdSession();
    Session third = server.getSessionManager().getSession(thirdContext, header());

    (closedBeforeTheMove ? beforeMove : onMove).set(() -> close(destination, true));

    // The new Session has a Subscription of its own, and a Publish request that waits for it.
    SubscriptionManager newManager = destination.getSubscriptionManager();
    var own = new Subscription(newManager, OWN_ID, 1_000.0, 3, 10, 0, true, 0);
    registry.put(OWN_ID, own);
    newManager.addSubscription(own);

    var movedOn = new AtomicReference<StatusCode>();
    newManager
        .publish(context, new PublishRequest(header(), null))
        .whenComplete((response, fault) -> movedOn.set(transferFromACallback(thirdContext, ID)));

    // Counts the events that report the deletion once the Subscription's lock is released.
    var deletionsReported = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (!Thread.holdsLock(subscription)) {
                deletionsReported.incrementAndGet();
              }
              return null;
            })
        .when(server.getInternalEventBus())
        .post(argThat(deletionOf(subscription)));

    assertEquals(StatusCode.GOOD, transfer());

    assertEquals(
        GONE,
        movedOn.get(),
        "the closing Session's Publish callback moved a Subscription that the Session had to"
            + " delete");
    assertTrue(registry.isEmpty(), "a Subscription of the closed Session is on the server");
    assertTrue(
        third.getSubscriptionManager().getSubscriptions().isEmpty(),
        "the third Session lists a deleted Subscription");
    assertTrue(newManager.getSubscriptions().isEmpty(), "the closed Session lists a Subscription");
    assertNull(source.getSubscriptionManager().getSubscription(ID));
    assertSame(destination, subscription.getSession());
    assertEquals(0, monitoredItemCount.get(), "the deleted Subscription's item still counts");
    assertEquals(
        1,
        deletionsReported.get(),
        "the deletion was not reported once, outside the Subscription's lock");
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
    verify(server.getDataItemListener(), never()).onDataItemsTransferred(any(), any(), eq(third));
  }

  // The setter runs in the middle of the move, under the Subscription's lock, and an application
  // can do anything there. Here it closes the Session that the Subscription has just left, and
  // the callback of that Session's Publish fault asks for the same Subscription for a third
  // Session. That transfer ran inside the first one. It took the Subscription from the new
  // Session, which did not list it yet, and gave it to the third. The first move then went on
  // as if it still had the Subscription: where the new Session closed next and deleted its
  // Subscriptions, the first move closed a Subscription that the third Session went on listing.
  // A Subscription cannot start a second move on the thread that has yet to finish its first.
  @Test
  void transferFromACallbackInsideTheSameSubscriptionsMoveIsRefused() throws Exception {
    ServiceRequestContext thirdContext = contextOfAThirdSession();
    Session third = server.getSessionManager().getSession(thirdContext, header());

    // The old Session's close answers this request with a fault, inside the setter.
    var movedOn = new AtomicReference<StatusCode>();
    source
        .getSubscriptionManager()
        .publish(context, new PublishRequest(header(), null))
        .whenComplete((response, fault) -> movedOn.set(transferFromACallback(thirdContext, ID)));

    var movedOnInsideTheMove = new AtomicBoolean();
    onMove.set(
        () -> {
          close(source, true);
          movedOnInsideTheMove.set(movedOn.get() != null);
          close(destination, true);
        });

    assertEquals(StatusCode.GOOD, transfer());

    assertTrue(
        movedOnInsideTheMove.get(),
        "fixture: the second transfer is expected to be asked for inside the first move");
    assertEquals(GONE, movedOn.get(), "a second transfer ran inside the Subscription's move");
    assertTrue(
        third.getSubscriptionManager().getSubscriptions().isEmpty(),
        "the third Session lists a deleted Subscription");
    assertTrue(registry.isEmpty(), "a Subscription of the closed Session is on the server");
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertEquals(0, monitoredItemCount.get(), "the deleted Subscription's item still counts");
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
    verify(server.getDataItemListener(), never()).onDataItemsTransferred(any(), any(), eq(third));
  }

  // A transfer whose arrival is deleted inside the move has still happened: the old Session was
  // told of it and gave the Subscription up, so the transfer answers Good and counts in the
  // Subscription's diagnostics. It used to go on as if the Subscription had arrived. It gave the
  // deleted Subscription's items the new Session, queued their initial values, checked the
  // messages kept for Republish for a Session that had closed and listed them as available, and
  // told the application that the items were transferred after it had told it that they were
  // deleted. A Subscription that is no longer on the server after the move gets none of that.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void transferWhoseArrivalWasDeletedHandsNothingOver(boolean inPublishingCycle) throws Exception {

    onMove.set(() -> close(destination, true));

    var transferred = new AtomicReference<TransferResult>();
    var transferredInCycle = new AtomicBoolean();

    // The Subscription sends a value and keeps the message for Republish. The callback of the
    // Publish response that carries it runs inside the publishing cycle.
    source
        .getSubscriptionManager()
        .publish(context, new PublishRequest(header(), null))
        .whenComplete(
            (response, fault) -> {
              if (inPublishingCycle) {
                transferredInCycle.set(Thread.holdsLock(subscription));
                transferred.set(transferWithInitialValues());
              }
            });

    item.setValue(new DataValue(new Variant(1)));
    subscription.onPublishingTimer();

    if (!inPublishingCycle) {
      transferred.set(transferWithInitialValues());
    }

    assertEquals(
        inPublishingCycle,
        transferredInCycle.get(),
        "fixture: the transfer is expected to run inside the publishing cycle");
    assertEquals(
        uint(1),
        subscription.getUnacknowledgeMessageCount(),
        "fixture: the Subscription is expected to keep a message for Republish");
    assertNull(registry.get(ID), "fixture: the arrival is expected to be deleted");

    TransferResult result = requireNonNull(transferred.get());
    var diagnostics = subscription.getSubscriptionDiagnostics();

    assertAll(
        () -> assertEquals(StatusCode.GOOD, result.getStatusCode()),
        () -> assertTrue(oldSessionNotified.get(), "the old Session was not told of the transfer"),
        () ->
            assertEquals(
                1, diagnostics.getTransferRequestCount().sum(), "the transfer was not counted"),
        () ->
            assertEquals(
                1,
                diagnostics.getTransferredToAltClientCount().sum()
                    + diagnostics.getTransferredToSameClientCount().sum(),
                "the transfer was not counted for its client"),
        () ->
            assertEquals(
                0,
                requireNonNull(result.getAvailableSequenceNumbers()).length,
                "a message of the deleted Subscription was listed as available"),
        () ->
            assertSame(
                source,
                item.getSession(),
                "the deleted Subscription's item was given the new Session"),
        () ->
            assertTrue(
                SamplingTestItems.drain(item).isEmpty(),
                "an initial value was queued on the deleted Subscription's item"),
        // Once, before the move. The messages kept for Republish are not checked afterwards.
        () ->
            verify(server.getAccessController(), times(1))
                .checkReadAccess(eq(destination), anyList()),
        () ->
            verify(server.getDataItemListener(), never())
                .onDataItemsTransferred(any(), any(), any()),
        () -> verify(server.getAddressSpaceManager(), never()).onDataItemsTransferred(any()),
        () -> verify(server.getAddressSpaceManager()).onDataItemsDeleted(any()));
  }

  // The other outcome of a close from the setter. A Session that closes without deleting its
  // Subscriptions leaves the arrival detached: on the server, where another Session can still
  // transfer it until its lifetime runs out. Such an arrival is handed over in full, so that
  // its items, their values and its kept messages agree with the Session that owns it. Only
  // the server tells the two outcomes apart: the new Session has closed in both, and the
  // Subscription has left the server in one.
  @Test
  void transferWhoseArrivalWasLeftDetachedIsHandedOver() throws Exception {
    onMove.set(() -> close(destination, false));

    CompletableFuture<PublishResponse> sent =
        source.getSubscriptionManager().publish(context, new PublishRequest(header(), null));
    item.setValue(new DataValue(new Variant(1)));
    subscription.onPublishingTimer();
    UInteger kept = sent.get(1, TimeUnit.SECONDS).getNotificationMessage().getSequenceNumber();

    TransferResult result = transferWithInitialValues();

    assertSame(subscription, registry.get(ID), "fixture: the arrival is expected to be detached");
    assertNull(destination.getSubscriptionManager().getSubscription(ID));

    assertEquals(StatusCode.GOOD, result.getStatusCode());
    assertEquals(
        List.of(kept),
        List.of(requireNonNull(result.getAvailableSequenceNumbers())),
        "the detached Subscription's kept message was not listed as available");
    assertSame(destination, item.getSession(), "the detached Subscription's item was left behind");
    assertEquals(1, SamplingTestItems.drain(item).size(), "the initial value was not queued");
    verify(server.getDataItemListener()).onDataItemsTransferred(any(), eq(source), eq(destination));
    verify(server.getAddressSpaceManager()).onDataItemsTransferred(any());
    verify(server.getAddressSpaceManager(), never()).onDataItemsDeleted(any());
    assertEquals(1, monitoredItemCount.get());
  }

  // Two transfers move two Subscriptions in opposite directions, each to the Session the other
  // one leaves, and the setter of each closes the Session its Subscription just left, deleting
  // that Session's Subscriptions. Each close found the other transfer's Subscription on its way
  // in and waited for its lock. The other transfer held that lock while its own close waited
  // for this one's, so neither request ever returned. A closing Session does not wait for a
  // Subscription that is still on its way. It takes it off the server, and the transfer that is
  // moving it deletes it at the end of its move.
  @Test
  void oppositeTransfersWhoseSettersCloseTheSessionTheyLeftBothFinish() throws Exception {
    // Both moves have left their old Sessions before either closes one, and both Sessions have
    // closed before either move ends.
    var step = new CyclicBarrier(2);

    SubscriptionManager newManager = destination.getSubscriptionManager();
    var opposite =
        new Subscription(newManager, OWN_ID, 1_000.0, 3, 10, 0, true, 0) {
          @Override
          public synchronized void setSubscriptionManager(SubscriptionManager manager) {
            super.setSubscriptionManager(manager);

            meet(step);
            close(destination, true);
            meet(step);
          }
        };
    registry.put(OWN_ID, opposite);
    newManager.addSubscription(opposite);

    onMove.set(
        () -> {
          meet(step);
          close(source, true);
          meet(step);
        });

    // Made here, like the stubs in setUp: both threads reach them. Each transfer counts its
    // request on the Session it moves to while the other one still reads that Session.
    ServiceRequestContext oppositeContext = contextOf(source);

    for (Session session : List.of(source, destination)) {
      session.getClientDescription();
      session.getSessionDiagnostics();
    }

    var transfer = new CompletableFuture<StatusCode>();
    var oppositeTransfer = new CompletableFuture<StatusCode>();
    Thread first = start(this::transfer, transfer);
    Thread second = start(() -> transferFromACallback(oppositeContext, OWN_ID), oppositeTransfer);

    awaitUnlessDeadlocked(CompletableFuture.allOf(transfer, oppositeTransfer), first, second);

    assertEquals(StatusCode.GOOD, transfer.get());
    assertEquals(StatusCode.GOOD, oppositeTransfer.get());
    assertTrue(registry.isEmpty(), "a Subscription of a closed Session is on the server");
    assertTrue(source.getSubscriptionManager().getSubscriptions().isEmpty());
    assertTrue(newManager.getSubscriptions().isEmpty());
    assertEquals(0, monitoredItemCount.get(), "the deleted Subscription's item still counts");
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
  }

  // A closing Session must not call a Subscription that is on its way to it, not even for its
  // id. An application can override any of a Subscription's methods and make it take the
  // Subscription's lock, which the moving thread holds. The close read the arrival's id while
  // it held the lock that guards the Session's admissions, and waited there for the moving
  // thread, which needs that same lock to end its move: neither request ever returned. The
  // manager reads a Subscription's id before it takes that lock, and compares Subscriptions by
  // identity under it.
  @Test
  void sessionCloseCallsNothingOnASubscriptionThatATransferIsMoving() throws Exception {
    var close = new CompletableFuture<Void>();

    SubscriptionManager oldManager = source.getSubscriptionManager();
    var guarded =
        new Subscription(oldManager, OWN_ID, 1_000.0, 3, 10, 0, true, 0) {
          @Override
          public synchronized UInteger getId() {
            return super.getId();
          }

          @Override
          public synchronized int hashCode() {
            return super.hashCode();
          }

          @Override
          public synchronized boolean equals(Object other) {
            return super.equals(other);
          }

          @Override
          public synchronized void setSubscriptionManager(SubscriptionManager manager) {
            super.setSubscriptionManager(manager);

            // The close has finished, or waits for this Subscription's lock, when the move
            // goes on.
            race(
                () -> {
                  close(destination, true);
                  return null;
                },
                close,
                this);
          }
        };
    registry.put(OWN_ID, guarded);
    oldManager.addSubscription(guarded);

    var transfer = new CompletableFuture<StatusCode>();
    Thread mover = start(() -> transferFromACallback(OWN_ID), transfer);

    awaitUnlessDeadlocked(transfer, mover);

    assertEquals(StatusCode.GOOD, transfer.get());
    close.get(5, TimeUnit.SECONDS);
    assertNull(registry.get(OWN_ID), "a Subscription is left on a Session that deleted its own");
    assertNull(destination.getSubscriptionManager().getSubscription(OWN_ID));
    assertSame(subscription, registry.get(ID));
  }

  // A move can fail after its new Session closed and deleted its Subscriptions. The setter that
  // closed the Session throws, before or after it gives the Subscription its new Session, or
  // the close itself throws because another of the Session's Subscriptions failed to close. The
  // old Session has given the Subscription up by then, and the closing Session took it off the
  // server so that no callback could transfer it. The move ended there: nothing closed the
  // Subscription, reported it or released its items' quota, and no Session could transfer it
  // any more. A move that has taken the Subscription from its old Session deletes it however
  // the move ends, once, and the failure that ended the move still reaches the caller.
  @ParameterizedTest
  @EnumSource(FailedMove.class)
  void moveThatFailsAfterItsNewSessionDeletedItsSubscriptionsDeletesTheArrival(FailedMove failed) {
    var failure = new IllegalStateException("move");

    if (failed == FailedMove.CLOSE) {
      SubscriptionManager newManager = destination.getSubscriptionManager();
      var own = new Subscription(newManager, OWN_ID, 1_000.0, 3, 10, 0, true, 0);
      registry.put(OWN_ID, own);
      newManager.addSubscription(own);

      doReturn(timerFailingWith(failure))
          .when(server.getScheduledExecutorService())
          .schedule(any(Runnable.class), anyLong(), any());
      own.startPublishingTimer();

      onMove.set(() -> close(destination, true));
    } else {
      (failed == FailedMove.SETTER_BEFORE_THE_MOVE ? beforeMove : onMove)
          .set(
              () -> {
                close(destination, true);
                throw failure;
              });
    }

    var deletionsReported = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (!Thread.holdsLock(subscription)) {
                deletionsReported.incrementAndGet();
              }
              return null;
            })
        .when(server.getInternalEventBus())
        .post(argThat(deletionOf(subscription)));

    UaException thrown = assertThrows(UaException.class, this::transfer);

    assertSame(failure, thrown.getCause(), "the failure that ended the move was lost");
    assertTrue(registry.isEmpty(), "a Subscription of the closed Session is on the server");
    assertNull(source.getSubscriptionManager().getSubscription(ID));
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertEquals(0, monitoredItemCount.get(), "the deleted Subscription's item still counts");
    assertEquals(
        1,
        deletionsReported.get(),
        "the deletion was not reported once, outside the Subscription's lock");
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
  }

  /** Where a move fails once its new Session has closed and deleted its Subscriptions. */
  private enum FailedMove {
    /** The setter closes the Session, and throws before the Subscription has it. */
    SETTER_BEFORE_THE_MOVE,

    /** The setter closes the Session, and throws once the Subscription has it. */
    SETTER_AFTER_THE_MOVE,

    /** The close throws, because another of the Session's Subscriptions failed to close. */
    CLOSE
  }

  // The closing Session takes an arrival off the server from the moment the transfer was
  // admitted, which is before the old Session gives the Subscription up. A move that fails in
  // between has changed nothing: the Subscription is still its old Session's, which lists and
  // publishes it. It was left off the server, where no transfer could find it again. Leaving it
  // on the server through the close instead would let the callback of one of the close's
  // Publish faults move it to a third Session in the middle of the first move.
  @Test
  void moveThatFailsBeforeTheOldSessionGivesTheSubscriptionUpLeavesItThere() throws Exception {
    ServiceRequestContext thirdContext = contextOfAThirdSession();

    // The new Session has a Subscription of its own, and a Publish request that waits for it.
    SubscriptionManager newManager = destination.getSubscriptionManager();
    var own = new Subscription(newManager, OWN_ID, 1_000.0, 3, 10, 0, true, 0);
    registry.put(OWN_ID, own);
    newManager.addSubscription(own);

    var movedOn = new AtomicReference<StatusCode>();
    newManager
        .publish(context, new PublishRequest(header(), null))
        .whenComplete((response, fault) -> movedOn.set(transferFromACallback(thirdContext, ID)));

    var failure = new IllegalStateException("status");
    onTransferCommit.set(
        () -> {
          close(destination, true);
          throw failure;
        });

    UaException thrown = assertThrows(UaException.class, this::transfer);

    assertSame(failure, thrown.getCause(), "the failure that ended the move was lost");
    assertEquals(
        GONE,
        movedOn.get(),
        "the closing Session's Publish callback moved a Subscription in the middle of its move");
    assertNotTransferred();
    verify(server.getAddressSpaceManager(), never()).onDataItemsDeleted(any());
  }

  // The old Session can delete the Subscription in that same interval, while it is told of the
  // transfer and before it gives the Subscription up. Here the new Session closes there and
  // takes the arrival off the server, and the callback of one of its Publish faults closes the
  // old Session, which deletes the Subscription it still owns. A move that failed next put the
  // deleted Subscription back on the server. One that went on gave it to the new Session, and
  // deleted and reported it a second time as it arrived. A Subscription that was deleted before
  // its old Session gave it up is not moved, and stays off the server.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void moveWhoseOldSessionDeletedTheSubscriptionBeforeGivingItUpMovesNothing(boolean moveFails)
      throws Exception {

    // The new Session has a Subscription of its own, and a Publish request that waits for it.
    SubscriptionManager newManager = destination.getSubscriptionManager();
    var own = new Subscription(newManager, OWN_ID, 1_000.0, 3, 10, 0, true, 0);
    registry.put(OWN_ID, own);
    newManager.addSubscription(own);

    newManager
        .publish(context, new PublishRequest(header(), null))
        .whenComplete((response, fault) -> close(source, true));

    var failure = new IllegalStateException("status");
    onTransferCommit.set(
        () -> {
          close(destination, true);

          if (moveFails) {
            throw failure;
          }
        });

    var deletionsReported = new AtomicInteger();
    doAnswer(
            invocation -> {
              deletionsReported.incrementAndGet();
              return null;
            })
        .when(server.getInternalEventBus())
        .post(argThat(deletionOf(subscription)));

    if (moveFails) {
      UaException thrown = assertThrows(UaException.class, this::transfer);

      assertSame(failure, thrown.getCause(), "the failure that ended the move was lost");
    } else {
      assertEquals(GONE, transfer(), "a Subscription that its old Session deleted was moved");
    }

    assertTrue(registry.isEmpty(), "a deleted Subscription is on the server");
    assertNull(source.getSubscriptionManager().getSubscription(ID));
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertSame(source, subscription.getSession(), "a deleted Subscription was moved");
    assertEquals(0, monitoredItemCount.get(), "the deleted Subscription's item was counted twice");
    assertEquals(1, deletionsReported.get(), "the deletion was not reported once");
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
  }

  // Only a Subscription that was deleted stays off the server. Here the old Session closes in
  // that interval without deleting its Subscriptions, so it no longer lists this one, which is
  // detached and alive. A move that fails next has to put it back on the server, where another
  // Session can transfer it until its lifetime runs out. Whether the old Session still lists
  // the Subscription does not tell the two apart.
  @Test
  void moveThatFailsAfterItsOldSessionLetGoOfTheSubscriptionPutsItBackOnTheServer()
      throws Exception {

    SubscriptionManager newManager = destination.getSubscriptionManager();
    var own = new Subscription(newManager, OWN_ID, 1_000.0, 3, 10, 0, true, 0);
    registry.put(OWN_ID, own);
    newManager.addSubscription(own);

    newManager
        .publish(context, new PublishRequest(header(), null))
        .whenComplete((response, fault) -> close(source, false));

    var failure = new IllegalStateException("status");
    onTransferCommit.set(
        () -> {
          close(destination, true);
          throw failure;
        });

    UaException thrown = assertThrows(UaException.class, this::transfer);

    assertSame(failure, thrown.getCause(), "the failure that ended the move was lost");
    assertSame(subscription, registry.get(ID), "a detached Subscription was left off the server");
    assertNull(source.getSubscriptionManager().getSubscription(ID));
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertSame(source, subscription.getSession());
    assertEquals(1, monitoredItemCount.get());
    verify(server.getAddressSpaceManager(), never()).onDataItemsDeleted(any());

    for (long i = 0; i < subscription.getLifetimeCount(); i++) {
      subscription.onPublishingTimer();
    }

    assertNull(registry.get(ID), "the detached Subscription did not expire");
    assertEquals(0, monitoredItemCount.get());
  }

  // The move sends the old Session's Publish responses. TransferSubscriptions holds them back
  // until it has released the Subscription's lock, with a scope that only it can open. A caller
  // without one would run the response callbacks under that lock, in the middle of the move,
  // where a callback that closes the new Session leaves the Subscription on a closed Session.
  // Such a call fails before anything changes.
  @Test
  void moveWithoutDeferredPublishResponsesFailsBeforeAnythingChanges() {
    synchronized (subscription) {
      assertThrows(
          IllegalStateException.class,
          () -> destination.getSubscriptionManager().transferSubscription(subscription, 0L, 0L));
    }

    assertNotTransferred();
  }

  // A delayed disable used to return Good and leave the receiving client with only keep-alives.
  @Test
  void theOldSessionCannotStopPublishingAfterTransfer() throws Exception {
    var request = new SetPublishingModeRequest(header(), false, new UInteger[] {ID});
    CompletableFuture<StatusCode> disabled =
        duringTransferCommit(
            () ->
                source
                    .getSubscriptionManager()
                    .setPublishingMode(request)
                    .get(5, TimeUnit.SECONDS)
                    .getResults()[0]);

    assertEquals(StatusCode.GOOD, transfer());
    StatusCode status = disabled.get(5, TimeUnit.SECONDS);

    item.setValue(new DataValue(new Variant(42)));
    var publish =
        destination.getSubscriptionManager().publish(context, new PublishRequest(header(), null));
    subscription.onPublishingTimer();
    var data = publish.get(5, TimeUnit.SECONDS).getNotificationMessage().getNotificationData();
    assertAll(
        () -> assertEquals(GONE, status),
        () -> assertEquals(1, data.length, "expected a data change"));
  }

  // The delayed request used to replace the publishing interval the new owner inherited.
  @Test
  void theOldSessionCannotModifyTheTransferredSubscription() throws Exception {
    var request =
        new ModifySubscriptionRequest(header(), ID, 5000d, uint(300), uint(3), uint(0), ubyte(0));

    assertOvertaken(() -> source.getSubscriptionManager().modifySubscription(request));
    assertEquals(1000.0, subscription.getPublishingInterval());
  }

  // A stale mode change can stop sampling and clear the queue after a successful transfer.
  @Test
  void theOldSessionCannotDisableMonitoringAfterTransfer() throws Exception {
    var request =
        new SetMonitoringModeRequest(
            header(), ID, MonitoringMode.Disabled, new UInteger[] {item.getId()});

    assertOvertaken(() -> source.getSubscriptionManager().setMonitoringMode(context, request));
    assertEquals(MonitoringMode.Reporting, item.getMonitoringMode());
  }

  // A stale SetTriggering added a link the new owner never requested.
  @Test
  void theOldSessionCannotSetTriggeringAfterTransfer() throws Exception {
    var link = SamplingTestItems.item(server, source, "linked");
    subscription.addMonitoredItems(List.of(link));
    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenReturn(
            Map.of(
                item.getReadValueId(),
                AccessResult.ALLOWED,
                link.getReadValueId(),
                AccessResult.ALLOWED));
    var request =
        new SetTriggeringRequest(header(), ID, item.getId(), new UInteger[] {link.getId()}, null);

    assertOvertaken(() -> source.getSubscriptionManager().setTriggering(context, request));
    assertTrue(item.getTriggeredItems().isEmpty(), "the old Session added a link");
  }

  /** These services fault the whole request if the Subscription moves before they get the lock. */
  private void assertOvertaken(Callable<CompletableFuture<?>> operation) throws Exception {
    var answer = duringTransferCommit(operation);
    assertEquals(StatusCode.GOOD, transfer());

    var response = answer.get(5, TimeUnit.SECONDS);
    var fault = assertThrows(ExecutionException.class, () -> response.get(5, TimeUnit.SECONDS));
    assertEquals(GONE, ((UaException) fault.getCause()).getStatusCode());
  }

  // An acknowledgement waiting for the move used to retire the very message offered for Republish.
  @Test
  void theOldSessionCannotAcknowledgeAMessageAfterTransfer() throws Exception {
    var first =
        source.getSubscriptionManager().publish(context, new PublishRequest(header(), null));
    item.setValue(new DataValue(new Variant(1)));
    subscription.onPublishingTimer();
    var message = first.get(5, TimeUnit.SECONDS).getNotificationMessage();
    var sequenceNumber = message.getSequenceNumber();
    var ack = new SubscriptionAcknowledgement(ID, sequenceNumber);
    var request = new PublishRequest(header(), new SubscriptionAcknowledgement[] {ack});
    var answer =
        duringTransferCommit(() -> source.getSubscriptionManager().publish(context, request));
    assertEquals(StatusCode.GOOD, transfer());
    var response = answer.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS);
    assertAll(
        () -> assertEquals(GONE, response.getResults()[0]),
        () -> assertEquals(message, subscription.republish(sequenceNumber)));
  }

  // The AddressSpace can transfer the Subscription while revising parameters. A late handle
  // change makes the next notification unrecognizable to the receiving client.
  @Test
  void theOldSessionCannotChangeTheClientHandleAfterTransfer() throws Exception {
    long handle = item.getClientHandle();
    stubMonitoringAttributes(NodeClass.Variable);
    var moved = new AtomicReference<StatusCode>();
    doAnswer(
            invocation -> {
              moved.set(transferFromACallback(ID));
              return new RevisedDataItemParameters(100d, uint(1));
            })
        .when(server.getAddressSpaceManager())
        .onModifyDataItem(any(), any(), any());

    assertModificationOvertaken(item.getId(), null, moved);
    assertEquals(handle, item.getClientHandle());
  }

  // Resolving the EventType calls application code. The lookup can move the Subscription before
  // the new filter is installed. Holding the lock across that call also lets two threads deadlock.
  @Test
  void aTransferDuringFilterValidationKeepsTheOriginalEventFilter() throws Exception {
    var node = new ReadValueId(NodeIds.Server, AttributeId.EventNotifier.uid(), null, null);
    var event =
        new MonitoredEventItem(
            server,
            source,
            uint(7287),
            ID,
            node,
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(11),
            0d,
            uint(1),
            true);
    when(server.getStaticEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    event.installFilter(eventFilter(NodeIds.BaseEventType));
    var original = event.getFilterResult();
    subscription.addMonitoredItems(List.of(event));

    stubMonitoringAttributes(NodeClass.Object);
    doReturn(new RevisedEventItemParameters(uint(1)))
        .when(server.getAddressSpaceManager())
        .onModifyEventItem(any(), any());

    var eventType = new NodeId(2, "CustomEvent");
    var moved = new AtomicReference<StatusCode>();
    var locked = new AtomicBoolean();
    doAnswer(
            invocation -> {
              locked.set(Thread.holdsLock(subscription));
              moved.set(transferFromACallback(ID));
              return Optional.empty();
            })
        .when(server.getAddressSpaceManager())
        .getManagedNode(eventType);

    var filter = ExtensionObject.encode(DefaultEncodingContext.INSTANCE, eventFilter(eventType));
    assertModificationOvertaken(event.getId(), filter, moved);
    assertFalse(locked.get(), "filter validation held the Subscription lock");
    assertEquals(11, event.getClientHandle());
    assertEquals(original, event.getFilterResult());
  }

  private static EventFilter eventFilter(NodeId type) {
    var select =
        new SimpleAttributeOperand(
            type,
            new QualifiedName[] {new QualifiedName(0, "Message")},
            AttributeId.Value.uid(),
            null);
    return new EventFilter(new SimpleAttributeOperand[] {select}, new ContentFilter(null));
  }

  private void assertModificationOvertaken(
      UInteger itemId, ExtensionObject filter, AtomicReference<StatusCode> moved) {
    var params = new MonitoringParameters(uint(99999), 100d, filter, uint(1), true);
    var change = new MonitoredItemModifyRequest(itemId, params);
    var request =
        new ModifyMonitoredItemsRequest(
            header(), ID, TimestampsToReturn.Both, new MonitoredItemModifyRequest[] {change});

    UaException fault =
        assertThrows(
            UaException.class,
            () -> source.getSubscriptionManager().modifyMonitoredItems(context, request));
    assertEquals(StatusCode.GOOD, moved.get());
    assertEquals(GONE, fault.getStatusCode());
  }

  private void stubMonitoringAttributes(NodeClass nodeClass) {
    doReturn(
            List.of(
                new DataValue(new Variant(nodeClass)),
                new DataValue(new Variant(ubyte(1))),
                new DataValue(new Variant(NodeIds.BaseDataType)),
                new DataValue(new Variant(1d))))
        .when(server.getAddressSpaceManager())
        .read(any(), eq(0d), eq(TimestampsToReturn.Neither), anyList());
  }

  // DeleteMonitoredItems looked its Subscription up in its Session's manager, then removed the
  // items under the Subscription's lock without looking again. A transfer in between gave the
  // Subscription to another Session, and the old Session's request still answered Good and
  // deleted the other Session's item. The request has to fail as a whole, with the Subscription
  // gone, like one that arrives after the transfer.
  @Test
  void deleteMonitoredItemsOvertakenByATransferIsRefused() throws Exception {
    StatusCode fault = deleteMonitoredItemOvertakenBy(this::transfer);

    assertEquals(GONE, fault);
    assertSame(
        item,
        subscription.getMonitoredItems().get(item.getId()),
        "the old Session deleted an item of the new Session's Subscription");
    assertTransferred();
  }

  // The same request overtaken by a deletion: by DeleteSubscriptions, or by the Session closing
  // and deleting its Subscriptions. The deletion had counted the items out and told the
  // AddressSpaces. The request did both again, and the server's item count stayed one short for
  // good, so the server took more items than its limit allows.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void deleteMonitoredItemsOvertakenByADeletionIsRefused(boolean sessionClose) throws Exception {
    StatusCode fault =
        deleteMonitoredItemOvertakenBy(
            () -> {
              if (sessionClose) {
                close(source, true);
              } else {
                assertEquals(StatusCode.GOOD, deleteSubscription());
              }
              return null;
            });

    assertEquals(GONE, fault);
    assertDeleted();
    verify(server.getAddressSpaceManager()).onDataItemsDeleted(any());
  }

  /** The Subscription is gone from both Sessions and the server, and its item was counted out. */
  private void assertDeleted() {
    assertNull(
        destination.getSubscriptionManager().getSubscription(ID),
        "the new Session holds a deleted Subscription");
    assertNull(source.getSubscriptionManager().getSubscription(ID));
    assertNull(registry.get(ID));
    assertSame(source, item.getSession());
    assertEquals(0, monitoredItemCount.get());
  }

  /** The Subscription is on the new Session and the server, was not deleted, and publishes. */
  private void assertTransferred() throws Exception {
    assertSame(subscription, destination.getSubscriptionManager().getSubscription(ID));
    assertNull(source.getSubscriptionManager().getSubscription(ID));
    assertSame(subscription, registry.get(ID), "a transferred Subscription left the server");
    assertSame(destination, item.getSession());
    assertEquals(1, monitoredItemCount.get());
    verify(server.getAddressSpaceManager(), never()).onDataItemsDeleted(any());

    CompletableFuture<PublishResponse> publish =
        destination.getSubscriptionManager().publish(context, new PublishRequest(header(), null));
    subscription.onPublishingTimer();
    assertEquals(
        ID,
        publish.get(1, TimeUnit.SECONDS).getSubscriptionId(),
        "the transferred Subscription answers its new Session");
  }

  /** Nothing moved: the Subscription is its old Session's, on the server, and never left. */
  private void assertNotTransferred() {
    assertSame(subscription, source.getSubscriptionManager().getSubscription(ID));
    assertNull(destination.getSubscriptionManager().getSubscription(ID));
    assertSame(subscription, registry.get(ID));
    assertSame(source, subscription.getSession());
    assertSame(source, item.getSession());
    assertEquals(1, monitoredItemCount.get());
    assertFalse(oldSessionNotified.get(), "the old Session was told of a transfer");
  }

  private StatusCode deleteSubscription() throws Exception {
    var request = new DeleteSubscriptionsRequest(header(), new UInteger[] {ID});
    var response = source.getSubscriptionManager().deleteSubscriptions(request).get();

    return requireNonNull(response.getResults())[0];
  }

  private StatusCode transfer() throws Exception {
    var request = new TransferSubscriptionsRequest(header(), new UInteger[] {ID}, false);
    var response =
        new DefaultSubscriptionServiceSet(server).onTransferSubscriptions(context, request);

    return requireNonNull(response.getResults())[0].getStatusCode();
  }

  /**
   * TransferSubscriptions for the Subscription to the new Session, with its initial values
   * requested. It declares no checked exception, so a callback can make it.
   *
   * @return the whole result, with the sequence numbers the transfer reports as available.
   */
  private TransferResult transferWithInitialValues() {
    var request = new TransferSubscriptionsRequest(header(), new UInteger[] {ID}, true);

    try {
      var response =
          new DefaultSubscriptionServiceSet(server).onTransferSubscriptions(context, request);

      return requireNonNull(response.getResults())[0];
    } catch (UaException e) {
      throw new AssertionError(e);
    }
  }

  /** TransferSubscriptions for one Subscription to the new Session, from a callback. */
  private StatusCode transferFromACallback(UInteger subscriptionId) {
    return transferFromACallback(context, subscriptionId);
  }

  /**
   * TransferSubscriptions for one Subscription to the Session that {@code context} belongs to, from
   * a callback.
   */
  private StatusCode transferFromACallback(ServiceRequestContext context, UInteger subscriptionId) {

    var request =
        new TransferSubscriptionsRequest(header(), new UInteger[] {subscriptionId}, false);

    try {
      var response =
          new DefaultSubscriptionServiceSet(server).onTransferSubscriptions(context, request);

      return requireNonNull(response.getResults())[0].getStatusCode();
    } catch (UaException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * Add a third Session, with the same user as the other two and no Subscription of its own.
   *
   * @return the context of a request from that Session.
   */
  private ServiceRequestContext contextOfAThirdSession() throws UaException {
    Session third = mock(Session.class, RETURNS_DEEP_STUBS);
    var thirdManager = new SubscriptionManager(third, server);
    when(third.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
    when(third.getSubscriptionManager()).thenReturn(thirdManager);

    ServiceRequestContext thirdContext = mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
    when(server.getSessionManager().getSession(eq(thirdContext), any())).thenReturn(third);
    when(server.getAccessController().checkReadAccess(eq(third), anyList()))
        .thenReturn(Map.of(item.getReadValueId(), AccessResult.ALLOWED));

    return thirdContext;
  }

  /** The context of a request from {@code session}. */
  private ServiceRequestContext contextOf(Session session) throws UaException {
    ServiceRequestContext sessionContext = mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
    when(server.getSessionManager().getSession(eq(sessionContext), any())).thenReturn(session);

    return sessionContext;
  }

  /** Wait at {@code barrier} for the other thread to get as far, for a bounded time. */
  private static void meet(CyclicBarrier barrier) {
    try {
      barrier.await(5, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException("fixture: the other thread did not get this far", e);
    }
  }

  /**
   * Wait until {@code done} completes, and fail at once if {@code threads} wait for each other's
   * locks instead. Such threads never finish. They are daemon threads that hold only this test's
   * objects, so the run goes on without them.
   */
  private static void awaitUnlessDeadlocked(CompletableFuture<?> done, Thread... threads) {
    var threadBean = ManagementFactory.getThreadMXBean();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

    while (!done.isDone()) {
      long[] deadlocked = threadBean.findMonitorDeadlockedThreads();

      if (deadlocked != null) {
        for (Thread thread : threads) {
          assertFalse(
              LongStream.of(deadlocked).anyMatch(id -> id == thread.getId()),
              "the requests wait for each other's locks");
        }
      }

      assertTrue(System.nanoTime() < deadline, "the requests neither finished nor deadlocked");
      Thread.onSpinWait();
    }
  }

  /** A publishing timer whose cancellation fails, as an application's scheduler can make it. */
  private static ScheduledFuture<?> timerFailingWith(RuntimeException failure) {
    ScheduledFuture<?> timer = mock(ScheduledFuture.class);
    when(timer.cancel(false)).thenThrow(failure);

    return timer;
  }

  /** Matches the event that reports the deletion of {@code subscription}. */
  private static ArgumentMatcher<Object> deletionOf(Subscription subscription) {
    return event ->
        event instanceof SubscriptionDeletedEvent deleted
            && deleted.getSubscription() == subscription;
  }

  /** CreateSubscription on the new Session. */
  private StatusCode createSubscription() {
    var request =
        new CreateSubscriptionRequest(
            header(), 1_000.0, uint(10), uint(3), uint(0), true, ubyte(0)) {
          @Override
          public Double getRequestedPublishingInterval() {
            runOnce(onCreate);
            return super.getRequestedPublishingInterval();
          }
        };

    try {
      destination.getSubscriptionManager().createSubscription(request).get();

      return StatusCode.GOOD;
    } catch (ExecutionException e) {
      return ((UaException) e.getCause()).getStatusCode();
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * DeleteMonitoredItems for the Subscription's item, from its old Session, overtaken by another
   * request. The manager reads the item ids from the request once it has looked the Subscription
   * up, and {@code overtaking} runs to its end there, on another thread.
   *
   * @return the status the request failed with as a whole. A response fails the test, whatever
   *     result it holds for the item: a request that lost its Subscription has no item results.
   */
  private <T> StatusCode deleteMonitoredItemOvertakenBy(Callable<T> overtaking) throws Exception {
    var overtaken = new CompletableFuture<T>();
    var afterLookup =
        new AtomicReference<Runnable>(
            () -> {
              race(overtaking, overtaken);
              assertTrue(overtaken.isDone(), "fixture: the overtaking request did not finish");
            });

    var request =
        new DeleteMonitoredItemsRequest(header(), ID, new UInteger[] {item.getId()}) {
          @Override
          public UInteger[] getMonitoredItemIds() {
            runOnce(afterLookup);
            return super.getMonitoredItemIds();
          }
        };

    CompletableFuture<DeleteMonitoredItemsResponse> answer =
        source.getSubscriptionManager().deleteMonitoredItems(context, request);

    overtaken.get(5, TimeUnit.SECONDS);

    ExecutionException fault =
        assertThrows(
            ExecutionException.class,
            () -> answer.get(5, TimeUnit.SECONDS),
            "DeleteMonitoredItems must fail the whole request when it loses the Subscription");

    return ((UaException) fault.getCause()).getStatusCode();
  }

  /** Close {@code session} the way a Session closes: it reports closed, then tells its manager. */
  private void close(Session session, boolean deleteSubscriptions) {
    closed.add(session);
    session.getSubscriptionManager().sessionClosed(deleteSubscriptions);
  }

  /**
   * Start a transfer on another thread at the moment a deletion is about to take the Subscription
   * off the server.
   *
   * @return the transfer's result.
   */
  private CompletableFuture<StatusCode> transferDuringDeletion() {
    var transfer = new CompletableFuture<StatusCode>();
    onUnregister.set(() -> race(this::transfer, transfer));

    return transfer;
  }

  /**
   * Start {@code action} on another thread at the moment a transfer has made its checks and is
   * about to move the Subscription.
   *
   * @return the action's result.
   */
  private <T> CompletableFuture<T> duringTransferCommit(Callable<T> action) {
    var result = new CompletableFuture<T>();
    onTransferCommit.set(
        () -> {
          assertTrue(
              Thread.holdsLock(subscription),
              "fixture: the transfer is expected to commit under the Subscription's lock");
          race(action, result);
        });

    return result;
  }

  /**
   * Start {@code operation} on another thread and return once it has stopped at {@code hook}. It
   * goes on when {@link #resume} completes.
   *
   * @return the operation's result.
   */
  private <T> CompletableFuture<T> parkedAt(AtomicReference<Runnable> hook, Callable<T> operation)
      throws Exception {

    var parked = new CompletableFuture<Void>();
    hook.set(
        () -> {
          parked.complete(null);
          resume.orTimeout(10, TimeUnit.SECONDS).join();
        });

    var result = new CompletableFuture<T>();
    start(operation, result);

    CompletableFuture.anyOf(parked, result).get(5, TimeUnit.SECONDS);
    assertTrue(parked.isDone(), "fixture: the operation finished without reaching its hook");

    return result;
  }

  /**
   * Close the new Session, and let the operation that {@link #parkedAt} stopped go on from the
   * callback of one of the close's Publish faults. The callback waits until it has finished.
   *
   * <p>The Session gets a Subscription of its own first, and a Publish request that waits for it,
   * so the close has a request to fault.
   */
  private void closeResumingFromAFault(boolean deleteSubscriptions, CompletableFuture<?> parked) {
    SubscriptionManager manager = destination.getSubscriptionManager();
    var own = new Subscription(manager, OWN_ID, 1_000.0, 3, 10, 0, true, 0);
    registry.put(OWN_ID, own);
    manager.addSubscription(own);

    manager
        .publish(context, new PublishRequest(header(), null))
        .whenComplete(
            (response, fault) -> {
              resume.complete(null);

              try {
                parked.get(5, TimeUnit.SECONDS);
              } catch (Exception e) {
                // The test reads the operation's result itself.
              }
            });

    close(destination, deleteSubscriptions);
  }

  /**
   * Run {@code action} on another thread to complete {@code result}, and return once it has
   * finished or is waiting for the Subscription's lock.
   */
  private <T> void race(Callable<T> action, CompletableFuture<T> result) {
    race(action, result, subscription);
  }

  /**
   * Run {@code action} on another thread to complete {@code result}, and return once it has
   * finished or is waiting for the lock of {@code locked}.
   */
  private static <T> void race(
      Callable<T> action, CompletableFuture<T> result, Subscription locked) {

    Thread thread = start(action, result);

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!result.isDone() && !isWaitingForLock(thread, locked)) {
      assertTrue(System.nanoTime() < deadline, "the racing thread neither finished nor blocked");
      Thread.onSpinWait();
    }
  }

  private static boolean isWaitingForLock(Thread thread, Subscription locked) {
    ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.getId());
    if (info == null || info.getThreadState() != Thread.State.BLOCKED) {
      return false;
    }

    LockInfo lock = info.getLockInfo();

    return lock != null && lock.getIdentityHashCode() == System.identityHashCode(locked);
  }

  private static <T> Thread start(Callable<T> action, CompletableFuture<T> result) {
    var thread =
        new Thread(
            () -> {
              try {
                result.complete(action.call());
              } catch (Throwable t) {
                result.completeExceptionally(t);
              }
            });
    thread.setDaemon(true);
    thread.start();

    return thread;
  }

  private static void runOnce(AtomicReference<Runnable> hook) {
    Runnable action = hook.getAndSet(null);
    if (action != null) {
      action.run();
    }
  }

  private static RequestHeader header() {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
  }
}
