/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.sampling;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.eclipse.milo.opcua.sdk.server.AddressSpace;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.ReadContext;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.util.Lists;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link SamplingGroup} that samples through {@link AddressSpace#read}.
 *
 * <p>Each cycle reads the items of each Session with one Read per Session, split into requests of
 * at most the server's {@code MaxNodesPerRead}, and delivers each value with the timestamps the
 * item asked for. A Read that throws is logged and the other Sessions are still read. This is the
 * group every {@link org.eclipse.milo.opcua.sdk.server.ManagedAddressSpace} uses unless it provides
 * its own factory.
 */
public class AddressSpaceSamplingGroup extends SamplingGroup {

  private final Logger logger = LoggerFactory.getLogger(getClass());

  private final AddressSpace addressSpace;

  // A group runs one Read at a time. Reuse the buffer across batches and sampling cycles.
  private long[] readMoves = new long[0];

  /**
   * Create a group that reads its items from {@code addressSpace}.
   *
   * @param server the server whose executors run the cycle.
   * @param addressSpace the AddressSpace to read from.
   * @param intervalMillis the sampling interval, in milliseconds.
   */
  public AddressSpaceSamplingGroup(
      OpcUaServer server, AddressSpace addressSpace, long intervalMillis) {

    super(server, intervalMillis);

    this.addressSpace = addressSpace;
  }

  @Override
  protected CompletionStage<@Nullable Void> sample(List<DataItem> items) {
    int maxNodesPerRead = getServer().getConfig().getLimits().getMaxNodesPerRead().intValue();
    if (maxNodesPerRead <= 0) {
      maxNodesPerRead = Integer.MAX_VALUE;
    }

    int size = items.size();
    if (size == 0) {
      setRequestCount(0);
      return CompletableFuture.completedFuture(null);
    }

    Session firstSession = items.get(0).getSession();
    boolean singleSession = true;
    for (int i = 1; i < size; i++) {
      if (items.get(i).getSession() != firstSession) {
        singleSession = false;
        break;
      }
    }

    int requestCount = 0;

    if (singleSession) {
      requestCount = sampleSession(firstSession, items, maxNodesPerRead);
    } else {
      var bySession = new LinkedHashMap<Session, List<DataItem>>();
      for (int i = 0; i < size; i++) {
        DataItem item = items.get(i);
        bySession.computeIfAbsent(item.getSession(), s -> new ArrayList<>()).add(item);
      }

      for (Map.Entry<Session, List<DataItem>> entry : bySession.entrySet()) {
        requestCount += sampleSession(entry.getKey(), entry.getValue(), maxNodesPerRead);
      }
    }

    setRequestCount(requestCount);

    return CompletableFuture.completedFuture(null);
  }

  private int sampleSession(Session session, List<DataItem> sessionItems, int maxNodesPerRead) {
    if (sessionItems.size() <= maxNodesPerRead) {
      try {
        read(session, sessionItems);
      } catch (Throwable t) {
        logger.warn(
            "Read failed for the {} ms group, Session {}: {}",
            getIntervalMillis(),
            session.getSessionId(),
            t.getMessage(),
            t);
      }
      return 1;
    }

    int requestCount = 0;

    for (List<DataItem> request : Lists.partition(sessionItems, maxNodesPerRead).toList()) {
      requestCount++;

      try {
        read(session, request);
      } catch (Throwable t) {
        logger.warn(
            "Read failed for the {} ms group, Session {}: {}",
            getIntervalMillis(),
            session.getSessionId(),
            t.getMessage(),
            t);
      }
    }

    return requestCount;
  }

  private void read(Session session, List<DataItem> items) {
    int size = items.size();
    if (readMoves.length < size) {
      readMoves = new long[size];
    }

    long userEpoch = session.getUserEpoch();
    var readValueIds = new ArrayList<ReadValueId>(size);
    for (int i = 0; i < size; i++) {
      DataItem item = items.get(i);
      readMoves[i] = movesOf(item);
      readValueIds.add(item.getReadValueId());
    }

    List<DataValue> values =
        addressSpace.read(
            new ReadContext(getServer(), session), 0d, TimestampsToReturn.Both, readValueIds);

    DateTime deliveryTime = null;
    int count = Math.min(size, values.size());

    for (int i = 0; i < count; i++) {
      DataItem item = items.get(i);
      TimestampsToReturn timestamps = item.getTimestampsToReturn();
      if (deliveryTime == null
          && (timestamps == TimestampsToReturn.Server || timestamps == TimestampsToReturn.Both)) {
        deliveryTime = DateTime.now();
      }

      DataValue value = values.get(i);

      // A change of user can clear the queue while the Read is in flight. Check under the
      // same lock as setValue and the queue refresh, so an old sample cannot follow the clear.
      // A transfer can also take just this item away and back during the Read.
      synchronized (item) {
        if (item.getSession() == session
            && movesOf(item) == readMoves[i]
            && session.getUserEpoch() == userEpoch) {
          deliver(item, value, deliveryTime);
        }
      }
    }
  }
}
