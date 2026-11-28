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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The sampling framework seen through a namespace that configures its {@link SamplingManager}
 * through {@code ManagedAddressSpace.samplingManagerConfig()}: a cached read access policy, a floor
 * on the sampling interval that the client is told about, and a sampler that fails.
 */
public class SamplingFrameworkTest extends AbstractClientServerTest {

  private static final int INITIAL_VALUE = 42;
  private static final long FLOOR_MILLIS = 50;

  private FrameworkNamespace namespace;
  private OpcUaSubscription subscription;

  @Override
  protected void configureTestNamespace(TestNamespace testNamespace) {
    namespace = new FrameworkNamespace(server);
    namespace.startup();
  }

  @AfterAll
  void shutdownNamespace() {
    if (namespace != null) {
      namespace.shutdown();
    }
  }

  @BeforeEach
  void createSubscription() throws UaException {
    subscription = new OpcUaSubscription(client);
    subscription.setPublishingInterval(100.0);
    subscription.create();
  }

  @AfterEach
  void deleteSubscription() throws UaException {
    subscription.delete();

    namespace.failReads = false;
    namespace.readNanos.clear();
    namespace.readLatch = new CountDownLatch(0);
    namespace.variable.setUserAccessLevel(AccessLevel.toValue(AccessLevel.READ_WRITE));
    namespace.variable.setValue(new DataValue(new Variant(INITIAL_VALUE)));
    server.getAccessControlManager().invalidateReadAccess(namespace.variable.getNodeId());
  }

  /**
   * On the cached policy a revoked right is not noticed until something posts an invalidation,
   * which is the cost the policy trades for a lookup per cycle; once posted, the denial is reported
   * on the next cycle, and the restored right the same way.
   */
  @Test
  void cachedPolicyReportsAStaleAllowedResultUntilInvalidated() throws Exception {
    var values = new LinkedBlockingQueue<DataValue>();
    monitor(namespace.variable.getNodeId(), 100.0, values);

    DataValue initial = values.poll(5, TimeUnit.SECONDS);
    assertNotNull(initial);
    assertEquals(INITIAL_VALUE, initial.value().value());

    namespace.variable.setUserAccessLevel(AccessLevel.toValue(AccessLevel.WRITE_ONLY));

    assertNull(
        values.poll(250, TimeUnit.MILLISECONDS),
        "the cached allowed result stays in force until an invalidation");

    server.getAccessControlManager().invalidateReadAccess(namespace.variable.getNodeId());

    DataValue denied = values.poll(5, TimeUnit.SECONDS);
    assertNotNull(denied, "the invalidation must bring the denial");
    assertEquals(StatusCodes.Bad_UserAccessDenied, denied.statusCode().getValue());

    namespace.variable.setUserAccessLevel(AccessLevel.toValue(AccessLevel.READ_WRITE));
    namespace.variable.setValue(new DataValue(new Variant(INITIAL_VALUE + 1)));
    server.getAccessControlManager().invalidateReadAccess(namespace.variable.getNodeId());

    DataValue restored = values.poll(5, TimeUnit.SECONDS);
    assertNotNull(restored, "the invalidation must bring the restored data");
    assertEquals(StatusCode.GOOD, restored.statusCode());
    assertEquals(INITIAL_VALUE + 1, restored.value().value());
  }

  // A sampler that throws used to stop its group until the next rebuild. The group keeps cycling
  // and delivers again as soon as the sampler recovers.
  @Test
  void aSampleThatThrowsDoesNotStopTheGroup() throws Exception {
    var values = new LinkedBlockingQueue<DataValue>();
    monitor(namespace.variable.getNodeId(), 100.0, values);
    assertNotNull(values.poll(5, TimeUnit.SECONDS));

    namespace.failReadsAndSetValue(new DataValue(new Variant(INITIAL_VALUE + 1)));
    assertNull(values.poll(250, TimeUnit.MILLISECONDS), "nothing is delivered while reads fail");

    namespace.failReads = false;

    DataValue recovered = values.poll(5, TimeUnit.SECONDS);
    assertNotNull(recovered, "the group must still be sampling once reads succeed again");
    assertEquals(INITIAL_VALUE + 1, recovered.value().value());
  }

  /**
   * A requested sampling interval of 0 asks for the fastest practical rate, which used to be a 1 ms
   * poll. The manager floors it at the configured minimum, and the client is told that interval
   * (Part 4 §7.21), not the 0 it asked for. Five reads of the Variable, the initial sample and four
   * cycles, must then span at least four intervals.
   */
  @Test
  void aZeroRequestedIntervalIsRevisedToTheFloorAndSampledThere() throws Exception {
    var values = new LinkedBlockingQueue<DataValue>();
    CountDownLatch fiveReads = namespace.expectReads(5);

    OpcUaMonitoredItem item = monitor(namespace.variable.getNodeId(), 0.0, values);

    assertEquals((double) FLOOR_MILLIS, item.getRevisedSamplingInterval().orElseThrow());
    assertTrue(fiveReads.await(5, TimeUnit.SECONDS), "the item is sampled");

    List<Long> readNanos = namespace.readNanos;
    long spanMillis = TimeUnit.NANOSECONDS.toMillis(readNanos.get(4) - readNanos.get(0));
    assertTrue(
        spanMillis >= 3 * FLOOR_MILLIS,
        "five reads span at least four intervals, less scheduling slack: " + spanMillis + " ms");
  }

  // Part 4 §7.21: the server revises up to an interval it supports, never down. With 25 ms buckets
  // a request between two supported intervals gets the slower one.
  @Test
  void aRequestedIntervalIsRevisedUpToTheNextSupportedOne() throws Exception {
    var values = new LinkedBlockingQueue<DataValue>();
    OpcUaMonitoredItem item = monitor(namespace.variable.getNodeId(), 320.0, values);

    assertEquals(325.0, item.getRevisedSamplingInterval().orElseThrow());
    assertNotNull(values.poll(5, TimeUnit.SECONDS));
  }

  private OpcUaMonitoredItem monitor(
      NodeId nodeId, double samplingInterval, Queue<DataValue> values) throws Exception {

    OpcUaMonitoredItem item = OpcUaMonitoredItem.newDataItem(nodeId);
    item.setSamplingInterval(samplingInterval);
    item.setDataValueListener((i, v) -> values.add(v));

    subscription.addMonitoredItem(item);
    subscription.synchronizeMonitoredItems();

    assertEquals(StatusCode.GOOD, item.getCreateResult().orElseThrow());

    return item;
  }

  /** A namespace on the cached policy with a 200 ms floor, whose reads can be made to fail. */
  private static final class FrameworkNamespace extends ManagedNamespaceWithLifecycle {

    /** When each Value read of the Variable happened, in the order the sampler made them. */
    private final List<Long> readNanos = new CopyOnWriteArrayList<>();

    private volatile CountDownLatch readLatch = new CountDownLatch(0);
    private final Object readLock = new Object();
    private volatile boolean failReads = false;
    private UaVariableNode variable;

    /**
     * Makes reads fail from here on and gives the Variable a value only a later read could return.
     *
     * <p>Both happen under the lock that {@code read} holds, so a read already past its failure
     * check finishes with the old value before the new one is set.
     */
    void failReadsAndSetValue(DataValue value) {
      synchronized (readLock) {
        failReads = true;
        variable.setValue(value);
      }
    }

    /** A latch that opens once {@code count} more Value reads of the Variable have happened. */
    CountDownLatch expectReads(int count) {
      readLatch = new CountDownLatch(count);
      return readLatch;
    }

    FrameworkNamespace(OpcUaServer server) {
      super(server, "urn:eclipse:milo:test:sampling-framework");

      getLifecycleManager()
          .addStartupTask(
              () ->
                  variable =
                      UaVariableNode.build(
                          getNodeContext(),
                          b -> {
                            b.setNodeId(newNodeId("Variable"));
                            b.setBrowseName(new QualifiedName(getNamespaceIndex(), "Variable"));
                            b.setDisplayName(LocalizedText.english("Variable"));
                            b.setDataType(NodeIds.Int32);
                            b.setAccessLevel(AccessLevel.READ_WRITE);
                            b.setUserAccessLevel(AccessLevel.READ_WRITE);
                            // Report-by-exception is allowed, so a requested 0 reaches the floor.
                            b.setMinimumSamplingInterval(0.0);
                            b.setValue(new DataValue(new Variant(INITIAL_VALUE)));
                            return b.buildAndAdd();
                          }));
    }

    // The base class samples and revises through this configuration; the four data item callbacks
    // need no override.
    @Override
    protected SamplingManagerConfig samplingManagerConfig() {
      return SamplingManagerConfig.defaults()
          .withMinimumIntervalMillis(FLOOR_MILLIS)
          .withReadAccessPolicy(ReadAccessPolicy.cached());
    }

    @Override
    public List<DataValue> read(
        ReadContext context,
        Double maxAge,
        TimestampsToReturn timestamps,
        List<ReadValueId> readValueIds) {

      // Held across the failure check and the read; see failReadsAndSetValue.
      synchronized (readLock) {
        if (failReads) {
          throw new IllegalStateException("reads are failing");
        }

        // The access check reads other attributes through here too; record only value samples.
        for (ReadValueId id : readValueIds) {
          if (AttributeId.Value.uid().equals(id.getAttributeId())
              && id.getNodeId().equals(variable.getNodeId())) {
            readNanos.add(System.nanoTime());
            readLatch.countDown();
          }
        }

        return super.read(context, maxAge, timestamps, readValueIds);
      }
    }
  }
}
