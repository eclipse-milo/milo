/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.items;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.List;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.sdk.server.util.DataChangeMonitoringFilter;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DataChangeTrigger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DeadbandType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemNotification;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

/**
 * A MonitoredItem that reports the sampled values of a Node's Attribute.
 *
 * <p>The item carries the result of the most recent read access check for its Session and replaces
 * the values it is given with the denial status while access is denied (Part 4 §5.13.2.1).
 *
 * <p>The queue belongs to the Session as it was when its values were sampled. When that changes,
 * through an ActivateSession that changes the Session's user identity or endpoint or a
 * TransferSubscriptions that moves the item, the queue is held back from Publish from that moment
 * until the SDK has checked the item for the Session as it is now and applied the answer with
 * {@link #setReadAccessResultAfterSessionChange(AccessResult, Session, long, long)} or {@link
 * #setReadAccessResultAfterTransfer}. What survives the change depends on the Session's user:
 *
 * <ul>
 *   <li>The same user, activated again, on another channel, or on another Session after a transfer,
 *       keeps the queued values the check allows, in order. A denial replaces them with the denial
 *       status. A check that decides nothing discards them.
 *   <li>Another user gets none of them, even one who may read the Node. The queued values and the
 *       last value the filter compares against are discarded, so the next sample is reported
 *       whatever its value. A source that samples periodically delivers that sample within one
 *       sampling interval. A source that reports only changes leaves the client without a value
 *       until the Node next changes.
 * </ul>
 *
 * <p>A TransferSubscriptions moves the item with {@link #setSession(Session, long, long, boolean,
 * AccessResult)}. The move says, in one step under this item's lock, whose values the queue holds
 * on the new Session, whether the transfer asked for an initial value, and what the transfer's
 * check answered for the new Session. Whichever check then answers first for the new Session finds
 * all three. It sends the initial value as it releases the queue, and falls back on a denial from
 * the transfer's check if it decides nothing itself.
 */
public class MonitoredDataItem extends BaseMonitoredItem<DataValue> implements DataItem {

  public static final DataChangeFilter DEFAULT_FILTER =
      new DataChangeFilter(DataChangeTrigger.StatusValue, uint(DeadbandType.None.getValue()), 0.0);

  private static final StatusCode NODE_ID_UNKNOWN = new StatusCode(StatusCodes.Bad_NodeIdUnknown);

  private volatile DataValue lastValue = null;
  private volatile DataChangeFilter filter = null;
  private volatile @Nullable Range euRange = null;
  private volatile AccessResult readAccessResult = AccessResult.ALLOWED;

  // Whether a check since the last decision, a denial, found the Node unknown. Guarded by this.
  private boolean nodeUnknown = false;

  /**
   * The value to report once a check allows it, while this item enforces a denial that says the
   * check could not be made: the last one it was given since, or else the last one it reported
   * before the denial took its place. A source that reports only changes does not give it again. It
   * belongs to the queue's user, like the queued values. Guarded by this.
   */
  private @Nullable DataValue withheldValue;

  /**
   * Counts this item's moves to another Session, so that a check from before a move never matches
   * the item after it, even when the item moves back to a Session it was on. Written under this
   * item's lock, together with the Session.
   */
  private volatile long moves = 0L;

  /**
   * What the SDK last checked the queue for. The queue is published only while this is the Session
   * the item is on, at the item's count of moves and that Session's access epoch. Written under
   * this item's lock.
   */
  private volatile Authorization queueAuthorization;

  // The user the queued values and the last value were sampled for: the one queueUserSession had
  // at its user epoch queueUserEpoch, or null if a move did not keep that user. Guarded by this.
  private @Nullable Session queueUserSession;
  private long queueUserEpoch;

  /**
   * The denial the check of the transfer that last moved this item answered for the Session it
   * moved the item to, kept from the move until the first answer releases the queue on that stay.
   * The item neither enforces nor reports it meanwhile. It is what the item falls back on if that
   * first answer decides nothing, since it is then the only answer the item has for its new
   * Session. The move is the only place that sets it, and the answer that releases the queue the
   * only place that uses it. A decision applied meanwhile drops it, and so does a later move.
   * Guarded by this.
   */
  private AccessResult.@Nullable Denied provisionalDenial;

  /**
   * Counts the read access checks the SDK has begun for this item. Those checks run outside this
   * item's lock, so two of them can overlap and answer in either order. The count places each by
   * when it began. Guarded by this.
   */
  private long checksBegun = 0L;

  /**
   * The place in that count of the check whose decision this item last applied. The answer of a
   * check that began before it is superseded. Guarded by this.
   */
  private long decidingCheck = 0L;

  /**
   * The place the check of the transfer that last moved this item takes in that count. The transfer
   * checked the item before it moved it, so before every check begun on the item's present stay.
   * Guarded by this.
   */
  private long transferCheck = 0L;

  /**
   * What the {@link #setSession(Session, long, long, boolean, AccessResult)} call in progress was
   * given, until the move it was made for has used it, or {@code null}. Guarded by this.
   */
  private @Nullable Transfer pendingTransfer;

  /**
   * Whether the transfer that last moved this item asked for an initial value that no check has
   * settled yet. The first answer to release the queue on this stay settles it, and a later move
   * drops it. Guarded by this.
   */
  private boolean initialValueOwed = false;

  public MonitoredDataItem(
      OpcUaServer server,
      Session session,
      UInteger id,
      UInteger subscriptionId,
      ReadValueId readValueId,
      MonitoringMode monitoringMode,
      TimestampsToReturn timestamps,
      UInteger clientHandle,
      double samplingInterval,
      UInteger queueSize,
      boolean discardOldest) {

    super(
        server,
        session,
        id,
        subscriptionId,
        readValueId,
        monitoringMode,
        timestamps,
        clientHandle,
        samplingInterval,
        queueSize,
        discardOldest);

    // The access epoch first, so the user epoch read after it is never older than it.
    queueAuthorization = new Authorization(session, moves, session.getAccessEpoch());
    queueUserSession = session;
    queueUserEpoch = session.getUserEpoch();
  }

  protected DataValue getLastValue() {
    return lastValue;
  }

  protected void setLastValue(DataValue lastValue) {
    this.lastValue = lastValue;
  }

  protected DataChangeFilter getFilter() {
    return filter;
  }

  protected void setFilter(DataChangeFilter filter) {
    this.filter = filter;
  }

  /**
   * Gets the engineering unit range for this monitored item.
   *
   * <p>The EURange is required for Percent Deadband filtering on AnalogItemType nodes. For other
   * monitoring configurations, this may be null.
   *
   * @return the engineering unit range, or null if not set.
   */
  public @Nullable Range getEuRange() {
    return euRange;
  }

  /**
   * Sets the engineering unit range for this monitored item.
   *
   * <p>Must be set before calling {@link #installFilter(MonitoringFilter)} if the filter uses
   * Percent Deadband. The EURange defines the span of valid values for the analog item and is used
   * to calculate the absolute deadband value from the percentage.
   *
   * @param euRange the engineering unit range, or null if not applicable.
   */
  public void setEuRange(@Nullable Range euRange) {
    this.euRange = euRange;
  }

  /**
   * {@inheritDoc}
   *
   * <p>A denial is also queued by the first call after monitoring resumes from {@link
   * MonitoringMode#Disabled}, since nothing has been reported since. Once access is allowed again,
   * the denial is no longer the last value for {@link #maybeSendLastValue()}.
   *
   * <p>If the denial {@linkplain AccessResult#isReadCheckFailure() said the check could not be
   * made}, the last value the item was given since is reported once access is allowed, or the last
   * value it reported before the denial if it was given none. A value given under any other denial
   * is dropped.
   */
  @Override
  public synchronized void setReadAccessResult(AccessResult accessResult) {
    if (!accessResult.isDecision()) {
      // A denied item is not sampled, so nothing else reports that its Node has gone (Part 4
      // §5.13.1.6). Report it in place of the denial, which keeps withholding values.
      if (readAccessResult instanceof AccessResult.Denied) {
        boolean unreported = !nodeUnknown || lastValue == null;
        nodeUnknown = true;

        if (unreported && getMonitoringMode() != MonitoringMode.Disabled) {
          reportWithheld(NODE_ID_UNKNOWN);
        }
      }
      return;
    }

    boolean wasNodeUnknown = nodeUnknown;
    nodeUnknown = false;

    // A decision is a newer answer than the denial a transfer gave the item with its move.
    provisionalDenial = null;

    AccessResult previous = readAccessResult;
    readAccessResult = accessResult;

    if (accessResult instanceof AccessResult.Denied denied) {
      if (!denied.isReadCheckFailure()) {
        withheldValue = null;
      } else if (previous.isAllowed()) {
        // The denial takes the place of the last value, which may still be the current one.
        withheldValue = lastValue;
      }

      // Queue the denial when it is new, or when nothing has been reported since the item was
      // created, monitoring resumed, or its Node was reported unknown. Part 4 §7.23: a Disabled
      // item queues no Notifications.
      boolean unreported = lastValue == null || wasNodeUnknown;
      if ((!denied.equals(previous) || unreported)
          && getMonitoringMode() != MonitoringMode.Disabled) {
        reportWithheld(denied.statusCode());
      }
    } else if (previous instanceof AccessResult.Denied) {
      lastValue = null;

      DataValue withheld = withheldValue;
      withheldValue = null;

      if (withheld != null) {
        setValue(withheld);
      }
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>The comparison and the update happen under this item's lock. The SDK's TransferSubscriptions
   * and identity or endpoint refresh apply their results under the same lock, after moving the item
   * or bumping the epoch. A result applied here does not release a queue the item has held back
   * since such a change; only the SDK's own check for the change does.
   *
   * <p>This form cannot tell the stay a check began on from a later one on the same Session. {@link
   * #setReadAccessResult(AccessResult, Session, long, long)} can.
   */
  @Override
  public synchronized boolean setReadAccessResult(
      AccessResult accessResult, Session session, long accessEpoch) {

    return DataItem.super.setReadAccessResult(accessResult, session, accessEpoch);
  }

  /**
   * Update this item with the result of a read access check, as {@link
   * #setReadAccessResult(AccessResult, Session, long)} does, unless the item has also moved since
   * the check began.
   *
   * <p>Two TransferSubscriptions can move an item to another Session and back while a check is in
   * flight. The item is then on the Session, at the access epoch, the check was made for, so the
   * three-argument form applies the result over the answer of the transfer that brought the item
   * back. A refresher that reads {@link #getMoves()} before its check, with the Session and its
   * access epoch, and passes it here has that result left out. The SDK's sampler does.
   *
   * @param accessResult the result of the read access check.
   * @param session the Session the check was made for, read from {@link #getSession()} before the
   *     check.
   * @param moves this item's {@linkplain #getMoves() count of moves}, read before the check.
   * @param accessEpoch the access epoch of {@code session}, read before the check.
   * @return {@code true} if the result was applied, {@code false} if the item has moved since
   *     {@code moves} was read or the Session's access epoch is no longer {@code accessEpoch}.
   */
  public synchronized boolean setReadAccessResult(
      AccessResult accessResult, Session session, long moves, long accessEpoch) {

    return this.moves == moves && setReadAccessResult(accessResult, session, accessEpoch);
  }

  /**
   * Seed this item with the result of the read access check CreateMonitoredItems made before it
   * created the item, and bind the item's queue to the Session as that check saw it.
   *
   * <p>A denial is enforced from here on, like any the item is given later: it stays in place
   * across a TransferSubscriptions and until a decision replaces it. Only its report is left out.
   * An ActivateSession can change the Session's user identity or endpoint after the create's check
   * and before the item joins its Subscription. A denial queued here would be reported for a
   * Session the item was never on, after the check for the Session as it is had allowed the item.
   * {@link #reportReadAccessResultAtCreation()} queues the report once the item has joined.
   *
   * <p>A grant, or no result, changes nothing: an item starts out allowed.
   *
   * <p>This is for an item that has not joined its Subscription yet. The binding can hold the queue
   * back and never releases it.
   *
   * @param accessResult the result of the check, or {@code null} if it did not answer for this
   *     item, which leaves the item allowed.
   * @param accessEpoch the access epoch of the item's Session, read before the check.
   * @param userEpoch the {@linkplain Session#getUserEpoch() user epoch} of the item's Session, read
   *     before the check and after {@code accessEpoch}.
   */
  public synchronized void setReadAccessResultAtCreation(
      @Nullable AccessResult accessResult, long accessEpoch, long userEpoch) {

    // Only a queue that is not held back is bound, so a seed never releases one.
    if (isQueueReleased()) {
      queueAuthorization = new Authorization(session, moves, accessEpoch);
      queueUserSession = session;
      queueUserEpoch = userEpoch;
    }

    if (accessResult instanceof AccessResult.Denied denied) {
      // Enforced, and not reported until reportReadAccessResultAtCreation() says so.
      readAccessResult = denied;
    }
  }

  /**
   * Report the denial this item enforces since it was {@linkplain #setReadAccessResultAtCreation
   * seeded}, once the item has joined its Subscription.
   *
   * <p>CreateMonitoredItems calls this for every new item. It applies no result: the item already
   * enforces what its create check answered, and a decision applied to the item since then is the
   * newer answer and stands. It queues the report of a denial the item enforces and has not
   * reported yet, if the Session is as the create's check saw it or a later check has answered for
   * the Session as it is.
   *
   * <p>If the Session's user identity or endpoint has changed since the create's check and nothing
   * has answered for the Session as it is, the item reports nothing and its queue stays held back.
   * The caller must then check the item again and apply the answer with {@link
   * #setReadAccessResultAfterSessionChange(AccessResult, Session, long, long)}. A grant replaces
   * the denial, which is then never reported. The item reports the denial it enforces if that check
   * denies it again or decides nothing.
   *
   * <p>An item that a TransferSubscriptions has moved since it was created is left alone: each
   * transfer applies the answer for the item's new Session itself.
   *
   * @return {@code false} if the caller must check the item for the Session as it is now, {@code
   *     true} if there is nothing more to do.
   */
  public synchronized boolean reportReadAccessResultAtCreation() {
    if (moves != 0L) {
      // Moved since it was created. The transfer answers for the item's new Session.
      return true;
    }

    if (!isQueueReleased()) {
      // The Session has changed since the create's check, and nothing has answered for it.
      return false;
    }

    // Anything the item has reported since it was seeded has left a last value.
    if (readAccessResult instanceof AccessResult.Denied denied && lastValue == null) {
      reportWithheld(denied.statusCode());
    }

    return true;
  }

  /**
   * Apply the result of a read access check made because the Session this item reports to changed:
   * a TransferSubscriptions moved the item to another Session, or an ActivateSession changed its
   * Session's user identity or endpoint.
   *
   * <p>A denial discards samples queued for the previous Session, user, or channel, even if this
   * item already enforced the same denial. A pending denial remains reportable. An unchanged denial
   * that the client already received is not queued again.
   *
   * <p>This form does not say which Session, at which access epoch, the check was made for, so it
   * leaves a queue the item has held back since the change as it is. {@link
   * #setReadAccessResultAfterSessionChange(AccessResult, Session, long, long)} releases it.
   *
   * @param accessResult the result of the check for the changed Session.
   */
  public synchronized void setReadAccessResultAfterSessionChange(AccessResult accessResult) {
    boolean replaceQueue = accessResult.isDenied() && !queue.isEmpty();
    if (replaceQueue) {
      queue.clear();
    }

    setReadAccessResult(accessResult);

    // A Status filter can leave a sample with the same status as the denial in lastValue.
    // A transfer with sendInitialValues must never replay its payload.
    if (accessResult instanceof AccessResult.Denied denied
        && lastValue != null
        && lastValue.value().isNotNull()) {
      lastValue = new DataValue(denied.statusCode());
    }

    // setReadAccessResult suppresses an unchanged denial. Restore it only if still pending.
    if (replaceQueue) {
      maybeSendLastValue();
    }
  }

  /**
   * Apply the answer of the read access check the SDK makes for this item because the Session it
   * reports to changed, and release the queue the item has held back since the change.
   *
   * <p>The SDK makes this check after an ActivateSession changed the Session's user identity or
   * endpoint, for an item created while such a change committed, and for an item whose transfer
   * such a change overtook. A sampler applies its own results with {@link
   * #setReadAccessResult(AccessResult, Session, long, long)}, which never releases the queue.
   *
   * <p>The caller reads the Session's access epoch and this item's {@linkplain #getMoves() count of
   * moves} before its check. The answer is applied only if the item is still on {@code session}, on
   * the stay and at the access epoch the check began at. The answer of a check that a later change
   * or transfer has overtaken is therefore never applied over the answer for that change or
   * transfer, also when the item has moved to another Session and back meanwhile.
   *
   * <p>This form does not say when the check began, so the answer takes no place among the checks
   * begun with {@link #beginReadAccessCheck()}: it is applied as it arrives, and neither supersedes
   * their answers nor is superseded by them. It is for a caller whose check cannot overlap another
   * check of the item. The SDK's checks can, and apply their answers with {@link
   * #setReadAccessResultAfterSessionChange(AccessResult, Session, long, long, long)}.
   *
   * <p>What the item queued before the change is published only to the same user, and only if
   * {@code accessResult} allows it:
   *
   * <ul>
   *   <li>If the Session's user has changed since the queued values were sampled, they and the last
   *       value are discarded, whatever {@code accessResult} is. The next sample is then reported
   *       even if it equals the last one.
   *   <li>A denial discards the queued values and reports the denial in their place, unless the
   *       client already received it.
   *   <li>No decision discards the queued values and the last value of a queue held back since the
   *       change, and leaves the last result in place. For an item that a transfer moved with the
   *       denial of its own check, and that no answer has released since, that denial takes that
   *       place first: the item enforces it as a new denial. An item that goes on enforcing a
   *       denial is not sampled, so it reports what the check found:
   *       <ul>
   *         <li>{@code null}, a check that failed or did not answer for this item, says nothing
   *             about the Node. The item reports the denial it enforces, also one it reported
   *             before the change, since that report may have been among the queued values, and
   *             also if a check before the change found the Node unknown: {@code Bad_NodeIdUnknown}
   *             is not reported again until a check finds the Node unknown.
   *         <li>{@link AccessResult#NODE_UNKNOWN} says the Node is gone. The item reports {@code
   *             Bad_NodeIdUnknown} once in place of the denial, as {@link
   *             #setReadAccessResult(AccessResult)} describes, and keeps withholding values. A
   *             denial it has only just fallen back on is not reported first.
   *       </ul>
   * </ul>
   *
   * <p>The first answer applied since a transfer moved the item also settles the initial value that
   * transfer {@linkplain #setSession(Session, long, long, boolean, AccessResult) asked for}. A
   * decision sends the last value again if nothing is queued (Part 4 §5.14.7.2), in the step that
   * releases the queue, so a Publish gathers the queue with the initial value or not at all. Under
   * a denial the last value is the denial status. A check that decided nothing, or a change of
   * user, has discarded the last value, and nothing is sent. Either way the request is settled, and
   * no later answer sends the last value again.
   *
   * @param accessResult the result of the check, or {@code null} if the check failed or did not
   *     answer for this item.
   * @param session the Session the check was made for.
   * @param moves this item's {@linkplain #getMoves() count of moves}, read before the check.
   * @param accessEpoch the access epoch of {@code session}, read before the check.
   * @return {@code true} if the result was applied and the queue released, {@code false} if the
   *     item has moved since {@code moves} was read or the Session's access epoch is no longer
   *     {@code accessEpoch}. The queue then stays held back for the check that follows that move or
   *     change.
   */
  public synchronized boolean setReadAccessResultAfterSessionChange(
      @Nullable AccessResult accessResult, Session session, long moves, long accessEpoch) {

    // Read before the access epoch is compared. If that epoch is still the one the check began
    // at, this is the user the check answered for. Read after the comparison, it could be a user
    // who took the Session over in between, and the answer would be recorded for that user.
    long userEpoch = session.getUserEpoch();

    if (this.session != session || this.moves != moves || session.getAccessEpoch() != accessEpoch) {
      return false;
    }

    boolean sameUser = queueUserSession == session && queueUserEpoch == userEpoch;
    boolean decided = accessResult != null && accessResult.isDecision();

    // A check that decided nothing changes nothing for a queue that was not held back.
    boolean discarded = !sameUser || (!decided && !isQueueReleased());

    if (discarded) {
      queue.clear();
      lastValue = null;
      withheldValue = null;
    }

    AccessResult.Denied fallback = provisionalDenial;
    provisionalDenial = null;

    if (!decided && fallback != null) {
      // Nothing was decided for the Session as it is, and the result the item enforces is the
      // one it carried from the Session it left. The denial of the transfer's check, which the
      // item was moved with, is the only answer for this Session, and new to the client.
      setReadAccessResult(fallback);

      if (accessResult != null && discarded) {
        // The check found the Node unknown, which the item reports below in place of a denial
        // it enforces. The report of the denial is all the queue holds, so it is dropped.
        queue.clear();
        lastValue = null;
      }
    } else if (accessResult == null
        && discarded
        && readAccessResult instanceof AccessResult.Denied denied) {
      // The check failed, so the item goes on enforcing the denial it had. A denied item is not
      // sampled, so nothing else would report the denial: again once its report is discarded, or
      // at all for a new item whose report was still to come. A check before the change may have
      // found the Node unknown. This one says nothing about the Node, so the denial is what the
      // item reports from here on, in place of this report and of every sample after it.
      nodeUnknown = false;

      reportWithheld(denied.statusCode());
    }

    if (accessResult != null) {
      setReadAccessResultAfterSessionChange(accessResult);
    }

    queueUserSession = session;
    queueUserEpoch = userEpoch;
    queueAuthorization = new Authorization(session, moves, accessEpoch);

    if (initialValueOwed) {
      // Settled by the first answer to release the queue, under the lock that releases it. A
      // Publish gathers the queue with the initial value or not at all, and a later answer never
      // repeats a last value that a Publish has sent since.
      initialValueOwed = false;

      // A check that decided nothing has discarded what there was to send.
      if (decided) {
        maybeSendLastValue();
      }
    }

    return true;
  }

  /**
   * Begin a read access check of this item for the Session it is on, and get the check's place
   * among the checks the SDK makes for the item.
   *
   * <p>The SDK checks an item outside the item's lock. The check for an ActivateSession, the one
   * for an item created while such a change committed, and the one for a transfer such a change
   * overtook can therefore overlap on the same stay and at the same access epoch, and answer in
   * either order. The check that began last began after whatever caused the others, so its decision
   * is the one the item keeps: {@link #setReadAccessResultAfterSessionChange(AccessResult, Session,
   * long, long, long)} leaves out the answer of a check that began before the one whose decision
   * the item holds. A transfer's own check began before the transfer moved the item, so it takes
   * the place before every check begun since the move.
   *
   * <p>Call this before calling the AccessController, and after reading the Session's access epoch
   * and {@link #getMoves()}, so that a check for a later change or stay never holds an earlier
   * place than a check for the one before it.
   *
   * @return the place of the check that begins with this call.
   */
  public synchronized long beginReadAccessCheck() {
    return ++checksBegun;
  }

  /**
   * Apply the answer of a read access check the SDK made for this item because the Session it
   * reports to changed, as {@link #setReadAccessResultAfterSessionChange(AccessResult, Session,
   * long, long)} does, unless a check that began later has already decided for the Session as it
   * is.
   *
   * <p>The answer of a check that began before the one whose decision the item holds is superseded
   * and left out, whatever it is. Only a decision takes a place among the checks: a check that
   * failed, left the item out, or does not know the Node decided nothing, so the decision of a
   * check that began before it is applied when it arrives.
   *
   * <p>An answer is left out as superseded only while the queue is released. The check that
   * superseded it released the queue, so leaving the answer out never leaves the queue held back.
   *
   * @param accessResult the result of the check, or {@code null} if the check failed or did not
   *     answer for this item.
   * @param session the Session the check was made for.
   * @param moves this item's {@linkplain #getMoves() count of moves}, read before the check.
   * @param accessEpoch the access epoch of {@code session}, read before the check.
   * @param check the check's place among this item's checks, from {@link #beginReadAccessCheck()}.
   * @return {@code true} if the result was applied and the queue released. {@code false} if the
   *     item has moved since {@code moves} was read or the Session's access epoch is no longer
   *     {@code accessEpoch}: the queue then stays held back for the check that follows that move or
   *     change. Also {@code false} if the answer was superseded: the item keeps the later check's
   *     decision, and its queue is released.
   */
  public synchronized boolean setReadAccessResultAfterSessionChange(
      @Nullable AccessResult accessResult,
      Session session,
      long moves,
      long accessEpoch,
      long check) {

    if (isSuperseded(check)) {
      return false;
    }

    if (!setReadAccessResultAfterSessionChange(accessResult, session, moves, accessEpoch)) {
      return false;
    }

    // A check that decided nothing takes no place, so the decision of a check that began before
    // it still applies when it arrives.
    if (accessResult != null && accessResult.isDecision()) {
      decidingCheck = Math.max(decidingCheck, check);
    }

    return true;
  }

  /**
   * Apply the answer of the read access check a TransferSubscriptions made for the Session it moved
   * this item to, and release the queue the item has held back since it moved.
   *
   * <p>The transfer moved the item with {@link #setSession(Session, long, long, boolean,
   * AccessResult)}, which recorded whose values the queue holds on the new Session and whether an
   * initial value is owed. The answer is applied as {@link
   * #setReadAccessResultAfterSessionChange(AccessResult, Session, long, long)} describes: it keeps
   * the queued values of the same user, discards another user's, and sends the initial value.
   *
   * <p>The transfer checked the item before it moved it, so its answer takes the place before every
   * check {@linkplain #beginReadAccessCheck() begun} since the move. If one of those has already
   * decided, the item keeps that decision and what that check did with the queue and the initial
   * value, and this answer is left out.
   *
   * <p>An answer checked before an identity or endpoint change of the new Session describes the
   * Session as it was. It releases nothing and is not applied: the queue stays held back, with what
   * the item goes on queuing and the initial value it owes, until the SDK has checked the item for
   * the Session as it is and applied that answer with {@link
   * #setReadAccessResultAfterSessionChange(AccessResult, Session, long, long)}. Nothing of the
   * overtaken answer is kept here. The item was given a denial with its move, for the first answer
   * that releases the queue to fall back on, whether that answer arrives before this call or after
   * it. If that answer decides, it stands, and the denial is neither enforced nor reported. If it
   * decides nothing, the item enforces and reports the denial, so an item the transfer's check
   * denied never goes on under the answer it carried from its old Session.
   *
   * @param accessResult the result of the check, as the item was moved with it.
   * @param session the Session the item moved to, and the one the check was made for.
   * @param accessEpoch the access epoch of {@code session}, read before the check.
   * @return {@code true} if the item has an answer for {@code session} as it is: the result was
   *     applied and the queue released, or a check begun since the item moved has already decided
   *     and released it. {@code false} if the item is not on {@code session} or the Session's
   *     access epoch is no longer {@code accessEpoch}. The queue then stays held back for the check
   *     that follows that change.
   */
  public synchronized boolean setReadAccessResultAfterTransfer(
      AccessResult accessResult, Session session, long accessEpoch) {

    if (this.session != session) {
      return false;
    }

    // The transfer checked the item before it moved it here, so before every check begun on this
    // stay. One of those that has decided already is the newer answer. It stands, with what it
    // did with the queue and the initial value. The item needs no other check.
    if (isSuperseded(transferCheck)) {
      return true;
    }

    // An answer for the Session as it was before a change releases nothing and is not applied.
    // A denial is not kept here: the item has had it since it moved, or has dropped it since.
    return setReadAccessResultAfterSessionChange(accessResult, session, moves, accessEpoch);
  }

  @Override
  public AccessResult getReadAccessResult() {
    return readAccessResult;
  }

  /**
   * Get a count of this item's moves to another Session.
   *
   * <p>The count tells one stay on a Session from another, also when the item has moved back to a
   * Session it was on. A read access check reads it before it begins, with {@link #getSession()}
   * and that Session's access epoch, and passes all three with its result, so that the result of a
   * check that began on an earlier stay is not applied.
   *
   * @return the current count of moves.
   */
  public long getMoves() {
    return moves;
  }

  /**
   * Move this item to {@code session}, without saying that it has the user of the Session the item
   * leaves. The queue is held back until the SDK has applied the answer of its check for {@code
   * session}, and that answer discards what the item has queued, and the last value, as another
   * user's. No initial value is owed for the move, and the item has no denial to fall back on if
   * that answer decides nothing.
   *
   * <p>A call with the Session the item is already on is not a move and changes nothing.
   *
   * <p>A TransferSubscriptions, which compares the users of the two Sessions and checks the item
   * for the new one, calls {@link #setSession(Session, long, long, boolean, AccessResult)}, and
   * that method moves the item through this one. A subclass that overrides this method finds the
   * item moved, with everything the transfer gave it recorded, as soon as its call to this method
   * returns.
   *
   * @param session the Session this item is now on.
   */
  @Override
  public synchronized void setSession(Session session) {
    Session previous = this.session;

    if (session == previous) {
      return;
    }

    Transfer transfer = pendingTransfer;

    if (transfer != null && transfer.isFor(previous, session)) {
      // For this move, and no later one.
      pendingTransfer = null;
    } else {
      transfer = null;
    }

    super.setSession(session);

    moves++;

    // The transfer that makes this move checked the item before it, so before every check begun
    // from here on.
    transferCheck = checksBegun;

    // A denial from the check of the transfer that makes this move is kept from here on, for
    // the first answer that releases the queue to fall back on, whenever it arrives. A denial an
    // earlier transfer gave the item was an answer for a Session the item has left.
    provisionalDenial =
        transfer != null && transfer.accessResult() instanceof AccessResult.Denied denied
            ? denied
            : null;

    // The queued values keep their user across the move only if that user is the one the transfer
    // compared: the previous Session's, then and still as the item moves. Recorded with the move,
    // so a check that begins after it finds the queue's user whenever it answers.
    if (transfer != null
        && queueUserSession == previous
        && queueUserEpoch == transfer.previousUserEpoch()
        && previous.getUserEpoch() == transfer.previousUserEpoch()) {

      queueUserSession = session;
      queueUserEpoch = transfer.userEpoch();
    } else {
      queueUserSession = null;
    }

    // Owed for this move only. A request that no check has settled since an earlier move is
    // dropped: the transfer that makes this move says whether it wants an initial value.
    initialValueOwed = transfer != null && transfer.sendInitialValue();
  }

  /**
   * Move this item to {@code session}, which the caller found to have the user of the Session the
   * item leaves, and record what the transfer that makes the move asked for and what its check
   * answered. The queue is held back until the SDK has applied the answer of its check for {@code
   * session}.
   *
   * <p>The caller reads the {@linkplain Session#getUserEpoch() user epoch} of each Session, then
   * compares their users. The comparison holds for the two Sessions at those epochs, and the move
   * ties it to the queue. The queued values and the last value are kept for the user of {@code
   * session} only if they were sampled for the user the Session the item leaves had at {@code
   * previousUserEpoch}, and that Session is still at that epoch as the item moves. They then stay
   * that user's for as long as {@code session} stays at {@code userEpoch}. Otherwise the answer
   * that releases the queue discards them, as another user's. An item that passed through a Session
   * whose user changed keeps nothing, even if every transfer on its way compared equal users.
   *
   * <p>The queue's user is recorded as the item moves, under this item's lock. A check that begins
   * after the move can answer before the transfer applies its own answer with {@link
   * #setReadAccessResultAfterTransfer}, and it finds the same user's values as that user's.
   *
   * <p>With {@code sendInitialValue}, the first answer to release the queue on this stay sends the
   * last value again if nothing is queued (Part 4 §5.14.7.2), as {@link
   * #setReadAccessResultAfterSessionChange(AccessResult, Session, long, long)} describes. The
   * request is for this move: a later move drops a request that no answer has settled.
   *
   * <p>{@code accessResult} is what the transfer's check answered for {@code session} before the
   * move. The transfer applies it after the move, with {@link #setReadAccessResultAfterTransfer},
   * unless a change of {@code session} has overtaken it. A denial is kept from the move on, as what
   * the item falls back on: if the first answer to release the queue on this stay decides nothing,
   * the item enforces and reports that denial instead of going on under the answer it carried from
   * the Session it leaves. A decision applied before then drops the denial, and so does a later
   * move. Nothing brings it back.
   *
   * <p>The move itself is made by {@link #setSession(Session)}, so a subclass that overrides that
   * method to learn of the item's moves is told of this one too. What this call was given is used
   * for one move only, from the Session the item is on when this is called to {@code session}, and
   * only during this call. A call with the Session the item is already on is not a move and changes
   * nothing.
   *
   * @param session the Session this item is now on.
   * @param previousUserEpoch the user epoch of the Session the item leaves, read before the users
   *     were compared.
   * @param userEpoch the user epoch of {@code session}, read before the users were compared.
   * @param sendInitialValue whether the transfer asked for an initial value.
   * @param accessResult the result of the transfer's read access check of this item for {@code
   *     session}.
   */
  public synchronized void setSession(
      Session session,
      long previousUserEpoch,
      long userEpoch,
      boolean sendInitialValue,
      AccessResult accessResult) {

    // A subclass can call this again from its setter. Each call has what it was given, and what
    // the call around it was given is back in place when the inner call is over.
    Transfer outer = pendingTransfer;
    pendingTransfer =
        new Transfer(
            this.session, session, previousUserEpoch, userEpoch, sendInitialValue, accessResult);

    try {
      setSession(session);
    } finally {
      pendingTransfer = outer;
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>An item whose Session has changed since its queue was last checked reports none until the
   * SDK has applied the answer of its check for the Session as it is now.
   */
  @Override
  public boolean hasNotifications() {
    return super.hasNotifications() && isQueueReleased();
  }

  /**
   * {@inheritDoc}
   *
   * <p>Gathers nothing, and reports the item done, while the queue is held back after a change of
   * the Session; the Subscription publishes it on a later cycle.
   */
  @Override
  public synchronized boolean getNotifications(List<UaStructuredType> notifications, int max) {
    if (!queue.isEmpty() && !isQueueReleased()) {
      return true;
    }

    return super.getNotifications(notifications, max);
  }

  /**
   * {@inheritDoc}
   *
   * <p>A value set while the item is {@link MonitoringMode#Disabled}, such as a sample that was in
   * flight when monitoring was disabled, is dropped (Part 4 §7.23).
   */
  @Override
  public synchronized void setValue(DataValue value) {
    if (getMonitoringMode() == MonitoringMode.Disabled) {
      return;
    }

    if (readAccessResult instanceof AccessResult.Denied denied) {
      if (denied.isReadCheckFailure()) {
        withheldValue = value;
      }
      value = new DataValue(nodeUnknown ? NODE_ID_UNKNOWN : denied.statusCode());
    }

    boolean valuePassesFilter =
        DataChangeMonitoringFilter.filter(lastValue, value, filter, euRange);

    if (valuePassesFilter) {
      lastValue = value;

      enqueue(value);

      if (triggeredItems != null) {
        triggeredItems.values().forEach(item -> item.triggered = true);
      }
    }
  }

  /**
   * Report why this item withholds its values. The report goes through {@link
   * #setValue(DataValue)}, like every other, but it is not a value the source gave the item, so it
   * does not become the {@link #withheldValue}. Call under this item's lock.
   */
  private void reportWithheld(StatusCode reason) {
    DataValue withheld = withheldValue;
    try {
      setValue(new DataValue(reason));
    } finally {
      withheldValue = withheld;
    }
  }

  @Override
  protected synchronized void enqueue(@NonNull DataValue value) {
    if (queue.maxSize() == 1) {
      StatusCode statusCode = value.statusCode();
      if (statusCode.isOverflowSet()) {
        value = value.withStatus(statusCode.withoutOverflow());
      }
      queue.add(value);
      return;
    }

    if (queue.size() < queue.maxSize()) {
      queue.add(value);
    } else {
      StatusCode statusCode = value.statusCode();

      if (getQueueSize() > 1) {
        /* Set overflow if queueSize > 1... */
        value = value.withStatus(statusCode.withOverflow());

        Subscription subscription =
            session.getSubscriptionManager().getSubscription(subscriptionId);

        if (subscription != null) {
          subscription.getSubscriptionDiagnostics().getMonitoringQueueOverflowCount().increment();
        }
      } else if (statusCode.isOverflowSet()) {
        /* But make sure it's clear otherwise. */
        value = value.withStatus(statusCode.withoutOverflow());
      }

      if (discardOldest) {
        queue.add(value);
      } else {
        queue.set(queue.maxSize() - 1, value);
      }
    }
  }

  @Override
  public synchronized void setQuality(StatusCode quality) {
    // While a value is withheld, the last value is the status reported in its place.
    DataValue current = withheldValue != null ? withheldValue : lastValue;

    if (current == null) {
      setValue(new DataValue(Variant.NULL_VALUE, quality, DateTime.now(), DateTime.now()));
    } else {
      DataValue value = new DataValue(current.value(), quality, DateTime.now(), DateTime.now());

      setValue(value);
    }
  }

  @Override
  public boolean isSamplingEnabled() {
    return getMonitoringMode() != MonitoringMode.Disabled;
  }

  @Override
  public synchronized void setMonitoringMode(MonitoringMode monitoringMode) {
    if (monitoringMode == MonitoringMode.Disabled) {
      // Nothing has been reported since; the first refresh after resuming reports the current
      // denial, if there is one, rather than a result cached while Disabled.
      lastValue = null;
      withheldValue = null;
    }

    super.setMonitoringMode(monitoringMode);
  }

  public synchronized void maybeSendLastValue() {
    if (queue.isEmpty() && lastValue != null) {
      enqueue(lastValue);
    }
  }

  @Override
  public void installFilter(MonitoringFilter filter) throws UaException {
    if (filter instanceof DataChangeFilter dataChangeFilter) {
      DeadbandType deadbandType = DeadbandType.from(dataChangeFilter.getDeadbandType().intValue());

      if (deadbandType == DeadbandType.Percent) {
        Double deadbandPercent = dataChangeFilter.getDeadbandValue();
        if (deadbandPercent < 0.0 || deadbandPercent > 100.0) {
          throw new UaException(StatusCodes.Bad_DeadbandFilterInvalid);
        }
        if (euRange == null) {
          throw new UaException(
              StatusCodes.Bad_MonitoredItemFilterUnsupported,
              "Percent Deadband requires AnalogItemType with valid EURange property");
        }
      }
      this.filter = dataChangeFilter;
    } else {
      throw new UaException(StatusCodes.Bad_MonitoredItemFilterUnsupported);
    }
  }

  @Override
  public ExtensionObject getFilterResult() {
    // Always null because this isn't going to be a AggregateFilterResult or EventFilterResult.
    return null;
  }

  @Override
  protected MonitoredItemNotification wrapQueueValue(DataValue value) {
    boolean includeSource =
        timestamps == TimestampsToReturn.Source || timestamps == TimestampsToReturn.Both;
    boolean includeServer =
        timestamps == TimestampsToReturn.Server || timestamps == TimestampsToReturn.Both;

    // remove the source timestamp if not requested
    boolean sourceTimeUpdated = false;
    DateTime sourceTime = value.sourceTime();
    UShort sourcePicoseconds = value.sourcePicoseconds();
    if (!includeSource && (sourceTime != null || sourcePicoseconds != null)) {
      sourceTime = null;
      sourcePicoseconds = null;
      sourceTimeUpdated = true;
    }

    // remove the server timestamp if not requested, add if requested but not present
    boolean serverTimeUpdated = false;
    DateTime serverTime = value.serverTime();
    UShort serverPicoseconds = value.serverPicoseconds();
    if (!includeServer && (serverTime != null || serverPicoseconds != null)) {
      serverTime = null;
      serverPicoseconds = null;
      serverTimeUpdated = true;
    } else if (includeServer && serverTime == null) {
      serverTime = DateTime.now();
      serverTimeUpdated = true;
    }

    // create a new DataValue instance if anything changed
    if (sourceTimeUpdated || serverTimeUpdated) {
      value =
          new DataValue(
              value.value(),
              value.statusCode(),
              sourceTime,
              sourcePicoseconds,
              serverTime,
              serverPicoseconds);
    }

    return new MonitoredItemNotification(getClientHandleUInt(), value);
  }

  /**
   * Whether the queue may be published: the SDK last checked it for the Session this item is on, as
   * that Session is now. Read without the lock by {@link #hasNotifications()}, where a stale answer
   * costs at most a publishing cycle, and under it by {@link #getNotifications}.
   */
  private boolean isQueueReleased() {
    Authorization authorization = queueAuthorization;
    Session session = this.session;

    return authorization.session() == session
        && authorization.moves() == moves
        && authorization.accessEpoch() == session.getAccessEpoch();
  }

  /**
   * Whether this item holds the decision of a check that began after the one at {@code check}, for
   * the Session as it is now. That check released the queue, and nothing has held it back since, so
   * an answer left out as superseded never leaves the queue held back. Call under this item's lock.
   */
  private boolean isSuperseded(long check) {
    return check < decidingCheck && isQueueReleased();
  }

  /**
   * What a check of the queue is made for: the Session this item is on, the count of its moves that
   * tells one stay on that Session from another, and the Session's access epoch, which changes with
   * its user identity and endpoint.
   */
  private record Authorization(Session session, long moves, long accessEpoch) {}

  /**
   * What the caller of {@link #setSession(Session, long, long, boolean, AccessResult)} found and
   * asked for: the user {@code previous} had at {@code previousUserEpoch} is the user {@code
   * session} had at {@code userEpoch}, whether the item owes an initial value once it is on {@code
   * session}, and what the caller's read access check answered for {@code session}. It says nothing
   * of a move between any other two Sessions.
   */
  private record Transfer(
      Session previous,
      Session session,
      long previousUserEpoch,
      long userEpoch,
      boolean sendInitialValue,
      AccessResult accessResult) {

    /** Whether this was given for a move between these two Sessions. */
    private boolean isFor(Session previous, Session session) {
      return this.previous == previous && this.session == session;
    }
  }
}
