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
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFieldList;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RepublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferResult;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * When the NotificationMessages a Subscription keeps for Republish are available to its Session
 * (#2428). Republish used to return a kept message to whoever held the Session or the Subscription
 * at the time of the request.
 *
 * <p>The access checks run outside the Subscription's lock, so some tests change the Subscription
 * from inside a check, where a concurrent request would.
 */
class SubscriptionRepublishAccessTest {

  private static final UInteger ID = uint(1);

  private final OpcUaServer server = mock(OpcUaServer.class, RETURNS_DEEP_STUBS);
  private final Session source = mock(Session.class, RETURNS_DEEP_STUBS);
  private final Session destination = mock(Session.class, RETURNS_DEEP_STUBS);
  private final Session third = mock(Session.class, RETURNS_DEEP_STUBS);
  private final MonitoredDataItem item = SamplingTestItems.item(server, source, "item");

  /** What the AccessController answers for the item's Node. */
  private AccessResult readAccess = AccessResult.ALLOWED;

  /** The SubscriptionManagers the Subscription's one-argument setter was called with. */
  private final List<SubscriptionManager> managersSet = new ArrayList<>();

  /** What the Subscription's one-argument setter does before it calls the superclass. */
  private Executable beforeManagerSet = () -> {};

  /** What the Subscription's one-argument setter does once the superclass has returned. */
  private Executable afterManagerSet = () -> {};

  /** The last value published, so that each one differs from the one before. */
  private int value = 0;

  private Subscription subscription;

  @BeforeEach
  void setUp() {
    when(server.getConfig().getLimits()).thenReturn(new OpcUaServerConfigLimits() {});
    when(server.getSubscriptions()).thenReturn(new HashMap<>());
    when(server.getMonitoredItemCount()).thenReturn(new AtomicLong(1));
    when(server.getEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getAccessController().checkReadAccess(any(), anyList()))
        .thenAnswer(invocation -> Map.of(item.getReadValueId(), readAccess));
    var executor = server.getConfig().getExecutor();
    doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(0).run();
              return null;
            })
        .when(executor)
        .execute(any());

    for (Session session : List.of(source, destination, third)) {
      when(session.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
      var manager = new SubscriptionManager(session, server);
      when(session.getSubscriptionManager()).thenReturn(manager);
    }

    subscription =
        new Subscription(source.getSubscriptionManager(), ID, 1_000.0, 3, 10, 0, true, 0) {
          @Override
          public synchronized void setSubscriptionManager(SubscriptionManager subscriptionManager) {
            managersSet.add(subscriptionManager);

            run(beforeManagerSet);
            super.setSubscriptionManager(subscriptionManager);
            run(afterManagerSet);
          }
        };
    subscription.addMonitoredItems(List.of(item));
    server.getSubscriptions().put(ID, subscription);
    source.getSubscriptionManager().addSubscription(subscription);
  }

  /**
   * A change of the Session's user identity or endpoint advances its access epoch before anything
   * rechecks the kept messages, and without telling the Subscription. Until the recheck has run, a
   * Republish must not return a message sent for the Session as it was, and the available sequence
   * numbers must not list it. The same user on another channel then recovers it (Part 4 §6.7).
   */
  @Test
  void aKeptMessageIsHeldBackFromTheChangeUntilItIsRechecked() throws Exception {
    UInteger sequenceNumber = publish();

    when(source.getAccessEpoch()).thenReturn(1L);

    assertNull(subscription.republish(sequenceNumber));
    assertEquals(0, subscription.getAvailableSequenceNumbers().length);

    assertArrayEquals(new UInteger[] {sequenceNumber}, recheck(source));
    assertNotNull(subscription.republish(sequenceNumber));
    assertArrayEquals(new UInteger[] {sequenceNumber}, subscription.getAvailableSequenceNumbers());
  }

  /**
   * A switch to another user discards the kept messages, and a switch back must not restore them.
   * Two ActivateSession requests can overlap, so the recheck for the first can find the Session
   * back at its first user, with an Identity equal to the one the messages were sent to. The
   * Session's user epoch still says the user changed in between.
   */
  @Test
  void aSwitchToAnotherUserAndBackDiscardsTheKeptMessages() throws Exception {
    UInteger sequenceNumber = publish();

    when(source.getAccessEpoch()).thenReturn(2L);
    when(source.getUserEpoch()).thenReturn(2L);

    assertEquals(0, recheck(source).length);
    assertNull(subscription.republish(sequenceNumber));
    assertEquals(1, subscription.getSubscriptionDiagnostics().getDiscardedMessageCount().sum());
  }

  /**
   * An AccessController answers that it does not know a Node when the Node is gone. An item waits
   * for the Node to return and samples it again, but a kept value cannot be read again, so only an
   * answer that the Session may read the Node keeps the message. Taking everything but a denial
   * handed the value to a Session nothing had allowed it for.
   */
  @Test
  void aValueOfANodeTheControllerDoesNotKnowIsDiscarded() throws Exception {
    UInteger sequenceNumber = publish();

    when(source.getAccessEpoch()).thenReturn(1L);
    readAccess = AccessResult.NODE_UNKNOWN;

    assertEquals(0, recheck(source).length);
    assertNull(subscription.republish(sequenceNumber));
  }

  /**
   * A Subscription that moves away and back is on the Session its messages were sent to, at the
   * access epoch they were sent at, yet it has had another owner since. The messages must stay held
   * back until they are checked for this stay on the Session.
   */
  @Test
  void aSubscriptionBackOnAnEarlierSessionKeepsItsMessagesHeldBack() throws Exception {
    UInteger sequenceNumber = publish();

    move(destination);
    move(source);

    assertNull(subscription.republish(sequenceNumber));
    assertEquals(0, subscription.getAvailableSequenceNumbers().length);

    assertArrayEquals(new UInteger[] {sequenceNumber}, recheck(source));
    assertNotNull(subscription.republish(sequenceNumber));
  }

  /**
   * A recheck asks the AccessController outside the Subscription's lock. If the Subscription moves
   * away and back meanwhile, the answers are for an earlier stay on the Session, and the recheck
   * that follows the last move decides. The overtaken one must not make the messages available.
   */
  @Test
  void aRecheckOvertakenByAMoveAwayAndBackReleasesNothing() throws Exception {
    UInteger sequenceNumber = publish();

    move(destination);

    // Recorded and asserted below: the manager logs what a check throws, an assertion included.
    var checkedUnderLock = new AtomicReference<Boolean>();

    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenAnswer(invocation -> {
          checkedUnderLock.set(Thread.holdsLock(subscription));
          move(third);
          move(destination);
          return Map.of(item.getReadValueId(), AccessResult.ALLOWED);
        });

    assertEquals(0, recheck(destination).length);
    assertEquals(false, checkedUnderLock.get(), "the check ran, outside the Subscription's lock");
    assertNull(subscription.republish(sequenceNumber));
  }

  /**
   * A Republish finds the Subscription on its Session's manager, then asks the Subscription for the
   * message. A transfer can commit in between and make the message available for the Session that
   * now owns the Subscription, so the Session it left must be refused under the Subscription's
   * lock. The manager the Subscription left still lists it here, as that Republish saw it.
   */
  @Test
  void republishIsRefusedForTheSessionTheSubscriptionHasLeft() throws Exception {
    UInteger sequenceNumber = publish();

    move(destination);
    destination.getSubscriptionManager().addSubscription(subscription);

    assertArrayEquals(new UInteger[] {sequenceNumber}, recheck(destination));

    var request = new RepublishRequest(header(), ID, sequenceNumber);

    assertEquals(
        sequenceNumber,
        destination
            .getSubscriptionManager()
            .republish(request)
            .get()
            .getNotificationMessage()
            .getSequenceNumber(),
        "control: the Session that owns the Subscription can republish");

    var refusal =
        assertThrows(
            ExecutionException.class,
            () -> source.getSubscriptionManager().republish(request).get());

    assertEquals(
        StatusCodes.Bad_SubscriptionIdInvalid,
        ((UaException) refusal.getCause()).getStatusCode().getValue());
  }

  /**
   * TransferSubscriptions reports the available sequence numbers after it has released the
   * Subscription's lock, since the check calls the AccessController. Another transfer can move the
   * Subscription on in between. The first transfer happened, so it answers Good, but the messages
   * are now the third Session's: listing them told the second Session of messages it cannot
   * republish.
   */
  @Test
  void anOvertakenTransferReportsNoSequenceNumbers() throws Exception {
    UInteger sequenceNumber = publish();

    ServiceRequestContext toDestination = context(destination);
    ServiceRequestContext toThird = context(third);
    var overtaking = new TransferResult[1];

    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenReturn(Map.of(item.getReadValueId(), AccessResult.ALLOWED))
        .thenAnswer(invocation -> {
          overtaking[0] = transfer(toThird);
          return Map.of(item.getReadValueId(), AccessResult.ALLOWED);
        });

    TransferResult overtaken = transfer(toDestination);

    assertEquals(StatusCode.GOOD, overtaken.getStatusCode());
    assertArrayEquals(new UInteger[0], overtaken.getAvailableSequenceNumbers());

    assertEquals(StatusCode.GOOD, overtaking[0].getStatusCode());
    assertArrayEquals(new UInteger[] {sequenceNumber}, overtaking[0].getAvailableSequenceNumbers());
  }

  /**
   * A transfer compares the users of the two Sessions before it moves the Subscription, and the
   * kept messages are checked for the new Session after the move. The new Session can switch to
   * another user and back in between. Its Identity then equals the one the messages were sent to,
   * on the Session the Subscription left, and comparing the two again made the messages available,
   * though the Session had had another user since. The Subscription now counts the user as the new
   * Session's from the user epoch the transfer read before its comparison, so the switch shows.
   */
  @Test
  void aChangeOfUserOnTheNewSessionDuringATransferDiscardsTheKeptMessages() throws Exception {
    UInteger sequenceNumber = publish();

    ServiceRequestContext toDestination = context(destination);

    // The new Session switches to another user and back while the transfer checks access.
    var epoch = new AtomicLong();
    when(destination.getAccessEpoch()).thenAnswer(invocation -> epoch.get());
    when(destination.getUserEpoch()).thenAnswer(invocation -> epoch.get());
    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenAnswer(invocation -> {
          epoch.set(2L);
          return Map.of(item.getReadValueId(), AccessResult.ALLOWED);
        });

    TransferResult result = transfer(toDestination);

    assertEquals(StatusCode.GOOD, result.getStatusCode());
    assertArrayEquals(new UInteger[0], result.getAvailableSequenceNumbers());
    assertNull(subscription.republish(sequenceNumber));
    assertEquals(1, subscription.getSubscriptionDiagnostics().getDiscardedMessageCount().sum());
  }

  /**
   * The Session a Subscription leaves can change its user after the transfer compared the two users
   * and before the move commits. The comparison was made for the user before that change, so a
   * message sent since, to the next user, is not the new Session's: taking the old Session's
   * current user for the compared one made that message available to a user nobody compared it
   * with.
   */
  @Test
  void aChangeOfUserOnTheOldSessionBeforeTheMoveDiscardsTheKeptMessages() throws Exception {
    // The transfer has read both user epochs, at 0, and found the users equal.
    when(source.getAccessEpoch()).thenReturn(1L);
    when(source.getUserEpoch()).thenReturn(1L);
    UInteger sequenceNumber = publish();

    subscription.setSubscriptionManager(destination.getSubscriptionManager(), 0L, 0L);

    assertEquals(0, recheck(destination).length);
    assertNull(subscription.republish(sequenceNumber));
  }

  /**
   * An Identity is the application's, and so is its equals. The Subscription compares what a kept
   * message was sent for with the Session as it is now under its own lock, for every Republish and
   * for the available sequence numbers of every Publish. That comparison must not reach an
   * Identity: if what the Subscription records for a message held the Identity it was sent to, the
   * comparison would call the application's equals under the lock. The record holds counts only,
   * and the users of two Sessions are compared by the transfer, outside the lock.
   */
  @Test
  void anIdentityIsNeverComparedUnderTheSubscriptionLock() throws Exception {
    var comparedUnderLock = new AtomicBoolean(false);

    class RecordingIdentity extends DefaultUsernameIdentity {

      RecordingIdentity() {
        super("user");
      }

      @Override
      public boolean equalTo(Identity identity) {
        comparedUnderLock.compareAndSet(false, Thread.holdsLock(subscription));

        return super.equalTo(identity);
      }

      @Override
      public boolean equals(Object other) {
        comparedUnderLock.compareAndSet(false, Thread.holdsLock(subscription));

        return other instanceof RecordingIdentity;
      }

      @Override
      public int hashCode() {
        return getUsername().hashCode();
      }
    }

    when(source.getIdentity()).thenReturn(new RecordingIdentity());
    UInteger sequenceNumber = publish();

    // The Session answers with another Identity object for the same user from here on.
    when(source.getIdentity()).thenReturn(new RecordingIdentity());

    subscription.getAvailableSequenceNumbers();
    subscription.republish(sequenceNumber);
    recheck(source);

    assertFalse(comparedUnderLock.get());
  }

  /**
   * A transfer moves a Subscription with the user epochs it compared the two Sessions at, through a
   * method of its own. A subclass that overrides the one-argument setter to learn of the
   * Subscription's moves must still hear of a transfer, as it did when that setter was the only
   * one. The move goes through it, and the same user still recovers the kept messages: the
   * one-argument setter alone would have them discarded.
   *
   * <p>The move is complete when the superclass returns, so a message the Subscription sends right
   * then is sent to the user it has on its new Session. The Subscription used to settle that user
   * only after the subclass's setter had returned. A message sent inside it counted as sent to a
   * user the Subscription never had, and the recheck discarded it after a transfer between two
   * Sessions of one user.
   */
  @Test
  void aTransferMovesTheSubscriptionThroughTheOneArgumentSetter() throws Exception {
    UInteger sentBeforeTheMove = publish();

    var sentInTheSetter = new AtomicReference<UInteger>();
    afterManagerSet = () -> sentInTheSetter.set(publish(destination));

    move(destination);

    assertEquals(List.of(destination.getSubscriptionManager()), managersSet);
    assertArrayEquals(
        new UInteger[] {sentBeforeTheMove, sentInTheSetter.get()}, recheck(destination));
  }

  /**
   * A subclass can run code of its own in the one-argument setter before it calls the superclass,
   * and the Session the Subscription leaves can change its user meanwhile. The Subscription reads
   * that Session's user epoch as it makes the move, not when the transfer asks for the move. Read
   * at the start, the epoch missed the change: a message sent to the next user was counted one user
   * ahead of the Subscription, a single change of user on the new Session brought the Subscription
   * level with it, and that Session's next user could republish the message.
   */
  @Test
  void aTransferReadsTheUserOfTheSessionTheSubscriptionLeavesAsItMoves() throws Exception {
    var sentToTheNextUser = new AtomicReference<UInteger>();
    beforeManagerSet =
        () -> {
          when(source.getAccessEpoch()).thenReturn(1L);
          when(source.getUserEpoch()).thenReturn(1L);
          sentToTheNextUser.set(publish());
        };

    move(destination);

    // The new Session changes its user once before the messages are checked for it.
    when(destination.getAccessEpoch()).thenReturn(1L);
    when(destination.getUserEpoch()).thenReturn(1L);

    assertEquals(0, recheck(destination).length);
    assertNull(subscription.republish(sentToTheNextUser.get()));
  }

  /**
   * The transfer compared the user of the Session the Subscription was on with the user of the
   * Session it asked for. A subclass that takes the Subscription through a third Session on the way
   * makes two moves nobody compared any users for, and the transfer's comparison must not be taken
   * for either: a message sent on the third Session was sent to that Session's user.
   */
  @Test
  void aComparisonOfUsersIsNotTakenForAMoveFromAnotherSession() throws Exception {
    UInteger sentBeforeTheMoves = publish();

    var sentOnTheThird = new AtomicReference<UInteger>();
    beforeManagerSet =
        () -> {
          beforeManagerSet = () -> {};

          subscription.setSubscriptionManager(third.getSubscriptionManager());
          sentOnTheThird.set(publish(third));
        };

    move(destination);

    assertEquals(0, recheck(destination).length);
    assertNull(subscription.republish(sentBeforeTheMoves));
    assertNull(subscription.republish(sentOnTheThird.get()));
  }

  /**
   * A subclass's setter can throw before the Subscription has moved. The comparison of users the
   * transfer made is for that one call: a later call of the one-argument setter, which compares no
   * users, must not find it left behind and keep the messages on the strength of it.
   */
  @Test
  void aTransferThatFailsLeavesItsComparisonOfUsersToNoLaterMove() throws Exception {
    UInteger sequenceNumber = publish();

    beforeManagerSet =
        () -> {
          beforeManagerSet = () -> {};

          throw new IllegalStateException("refused");
        };

    assertThrows(IllegalStateException.class, () -> move(destination));
    subscription.setSubscriptionManager(destination.getSubscriptionManager());

    assertEquals(0, recheck(destination).length);
    assertNull(subscription.republish(sequenceNumber));
  }

  /**
   * A subclass can ask for another move, with a comparison of its own, from inside the setter of
   * the first, and that inner move can come to nothing. The outer transfer's comparison is still
   * the one its own move is made with: the inner call must neither replace it nor take it away as
   * it ends, or a transfer between two Sessions of one user would discard the kept messages.
   */
  @Test
  void aTransferStartedInsideAnotherLeavesTheOuterComparisonOfUsers() throws Exception {
    UInteger sequenceNumber = publish();

    beforeManagerSet =
        () -> {
          // An inner transfer to a third Session, which the inner call of the setter refuses.
          beforeManagerSet =
              () -> {
                beforeManagerSet = () -> {};

                throw new IllegalStateException("refused");
              };

          assertThrows(IllegalStateException.class, () -> move(third));
        };

    move(destination);

    assertArrayEquals(new UInteger[] {sequenceNumber}, recheck(destination));
  }

  /**
   * Setting the SubscriptionManager a Subscription already has moves nothing: its kept messages
   * were sent to the Session it is still on. Counting every call of the setter as a move to another
   * user held them back, with no recheck to follow, and discarded them at the next one.
   */
  @Test
  void settingTheManagerTheSubscriptionHasKeepsItsMessages() throws Exception {
    UInteger sequenceNumber = publish();

    subscription.setSubscriptionManager(source.getSubscriptionManager());

    assertNotNull(subscription.republish(sequenceNumber));
    assertArrayEquals(new UInteger[] {sequenceNumber}, recheck(source));
  }

  /**
   * An event item reports a notification it cannot account for, one a subclass of the item added on
   * its own, as of unknown origin. Nothing says what such a notification was checked for, so a
   * message that holds one cannot be checked for the Session as it is after a change. It is
   * discarded, where the same message without that notification is recovered.
   */
  @Test
  void aMessageWithANotificationOfUnknownOriginIsDiscardedByTheRecheck() throws Exception {
    var gathered = new AtomicBoolean(false);
    var eventItem =
        new MonitoredEventItem(
            server,
            source,
            uint(2),
            ID,
            new ReadValueId(NodeIds.Server, AttributeId.EventNotifier.uid(), null, null),
            MonitoringMode.Reporting,
            TimestampsToReturn.Neither,
            uint(2),
            0.0,
            uint(10),
            true) {

          @Override
          public boolean hasNotifications() {
            return !gathered.get();
          }

          @Override
          public synchronized boolean getNotifications(
              List<UaStructuredType> notifications, int max) {

            gathered.set(true);
            notifications.add(new EventFieldList(uint(2), new Variant[0]));

            return true;
          }
        };
    subscription.addMonitoredItems(List.of(eventItem));

    UInteger sequenceNumber = publish();
    assertNotNull(subscription.republish(sequenceNumber), "control: available before a change");

    when(source.getAccessEpoch()).thenReturn(1L);

    assertEquals(0, recheck(source).length);
    assertNull(subscription.republish(sequenceNumber));
  }

  /**
   * The diagnostics structure used to report the number of Republish requests as the number of
   * messages republished. A Republish that returns no message counts as a request only (Part 5
   * §12.15).
   */
  @Test
  void aRepublishThatReturnsNoMessageIsNotCountedAsARepublishedMessage() throws Exception {
    UInteger sequenceNumber = publish();

    assertNotNull(subscription.republish(sequenceNumber));
    assertNull(subscription.republish(uint(999)));

    var diagnostics =
        subscription.getSubscriptionDiagnostics().getSubscriptionDiagnosticsDataType();

    assertEquals(uint(2), diagnostics.getRepublishRequestCount());
    assertEquals(uint(1), diagnostics.getRepublishMessageCount());
  }

  /** Recheck the kept messages for {@code session}, as the server does after a change. */
  private UInteger[] recheck(Session session) {
    return session
        .getSubscriptionManager()
        .recheckRetainedMessages(subscription, subscription.getMoves());
  }

  /**
   * Move the Subscription to {@code session}, as a transfer does that found the two Sessions to
   * have the same user and neither to have changed it since.
   */
  private void move(Session session) {
    subscription.setSubscriptionManager(
        session.getSubscriptionManager(),
        subscription.getSession().getUserEpoch(),
        session.getUserEpoch());
  }

  /**
   * Publish a value of the item to the source Session, and return the sequence number of the
   * message, which is not acknowledged.
   */
  private UInteger publish() throws Exception {
    return publish(source);
  }

  /**
   * Publish a value of the item to {@code session}, which the Subscription is on, and return the
   * sequence number of the message, which is not acknowledged.
   */
  private UInteger publish(Session session) throws Exception {
    // A manager answers a Publish request only while it lists a Subscription, and a transfer
    // lists the Subscription with its new manager as soon as it has moved it.
    session.getSubscriptionManager().addSubscription(subscription);

    var response =
        session
            .getSubscriptionManager()
            .publish(context(session), new PublishRequest(header(), null));

    item.setValue(new DataValue(new Variant(++value)));
    subscription.onPublishingTimer();

    return response.get(1, TimeUnit.SECONDS).getNotificationMessage().getSequenceNumber();
  }

  /** Run a step of the Subscription's setter, which declares no checked exception. */
  private static void run(Executable step) {
    try {
      step.execute();
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable t) {
      throw new AssertionError(t);
    }
  }

  /** Transfer the Subscription to the Session of {@code context}. */
  private TransferResult transfer(ServiceRequestContext context) throws Exception {
    var request = new TransferSubscriptionsRequest(header(), new UInteger[] {ID}, false);
    var response =
        new DefaultSubscriptionServiceSet(server).onTransferSubscriptions(context, request);

    return requireNonNull(response.getResults())[0];
  }

  /** A request context the server resolves to {@code session}. */
  private ServiceRequestContext context(Session session) throws UaException {
    ServiceRequestContext context = mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
    when(server.getSessionManager().getSession(eq(context), any())).thenReturn(session);

    return context;
  }

  private static RequestHeader header() {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
  }
}
