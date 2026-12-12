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

import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.sdk.server.util.DataChangeMonitoringFilter;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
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
          setValue(new DataValue(NODE_ID_UNKNOWN));
        }
      }
      return;
    }

    boolean wasNodeUnknown = nodeUnknown;
    nodeUnknown = false;

    AccessResult previous = readAccessResult;
    readAccessResult = accessResult;

    if (accessResult instanceof AccessResult.Denied denied) {
      // Queue the denial when it is new, or when nothing has been reported since the item was
      // created, monitoring resumed, or its Node was reported unknown. Part 4 §7.23: a Disabled
      // item queues no Notifications.
      boolean unreported = lastValue == null || wasNodeUnknown;
      if ((!denied.equals(previous) || unreported)
          && getMonitoringMode() != MonitoringMode.Disabled) {
        setValue(new DataValue(denied.statusCode()));
      }
    } else if (previous instanceof AccessResult.Denied) {
      lastValue = null;
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>The comparison and the update happen under this item's lock. The SDK's TransferSubscriptions
   * and identity or endpoint refresh apply their results under the same lock, after moving the item
   * or bumping the epoch.
   */
  @Override
  public synchronized boolean setReadAccessResult(
      AccessResult accessResult, Session session, long accessEpoch) {

    return DataItem.super.setReadAccessResult(accessResult, session, accessEpoch);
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

  @Override
  public AccessResult getReadAccessResult() {
    return readAccessResult;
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
    if (lastValue == null) {
      setValue(new DataValue(Variant.NULL_VALUE, quality, DateTime.now(), DateTime.now()));
    } else {
      DataValue value = new DataValue(lastValue.value(), quality, DateTime.now(), DateTime.now());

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
}
