/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.subscriptions;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.AddressSpace;
import org.eclipse.milo.opcua.sdk.client.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.client.subscriptions.MonitoredItemSynchronizationException;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.model.variables.AnalogItemTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.InstantiationRequest;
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
import org.eclipse.milo.opcua.stack.core.types.enumerated.DataChangeTrigger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DeadbandType;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class PercentDeadbandTest extends AbstractClientServerTest {

  private static final double FAST_INTERVAL_MS = 50.0;
  private static final long NEGATIVE_POLL_MS = 250;

  private static final String NODE_ID_RANGE_100 = "PercentDeadbandTest_Range100";
  private static final String NODE_ID_ARRAY_DOUBLE = "PercentDeadbandTest_ArrayDouble";
  private static final String NODE_ID_MANY = "PercentDeadbandTest_Many";

  /** One more than the default MaxNodesPerTranslateBrowsePathsToNodeIds. */
  private static final int MANY = 251;

  private OpcUaSubscription subscription;

  @BeforeEach
  void setUp() throws Exception {
    subscription = new OpcUaSubscription(client, FAST_INTERVAL_MS);
    subscription.create();
    resetNodeValues();
  }

  @AfterEach
  void tearDown() throws UaException {
    subscription.delete();
  }

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    try {
      createAnalogItemNode(namespace, NODE_ID_RANGE_100, new Range(0.0, 100.0), 50.0);

      createAnalogItemArrayNode(
          namespace,
          NODE_ID_ARRAY_DOUBLE,
          new Range(0.0, 100.0),
          new Double[] {10.0, 20.0, 30.0},
          NodeIds.Double);

      for (int i = 0; i < MANY; i++) {
        createAnalogItemNode(namespace, NODE_ID_MANY + i, new Range(0.0, 100.0), 50.0);
      }
    } catch (UaException e) {
      throw new RuntimeException(e);
    }
  }

  // The unit tests WithinDeadband, ExactDeadband, and ExceedsDeadband in
  // DataChangeMonitoringFilterTest cover the arithmetic independently. This ordered wire
  // scenario verifies EURange lookup, delivery, and comparison with the last reported value.
  @Test
  void percentDeadbandSuppressesThroughBoundaryAndReportsBeyondIt() throws Exception {
    NodeId nodeId = newNodeId(NODE_ID_RANGE_100);
    var receivedValues = new LinkedBlockingQueue<DataValue>();
    OpcUaMonitoredItem monitoredItem = OpcUaMonitoredItem.newDataItem(nodeId);
    monitoredItem.setSamplingInterval(FAST_INTERVAL_MS);
    monitoredItem.setFilter(
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Percent.getValue()), 10.0));
    monitoredItem.setDataValueListener((item, value) -> receivedValues.add(value));
    subscription.addMonitoredItem(monitoredItem);
    subscription.synchronizeMonitoredItems();

    DataValue initial = receivedValues.poll(5, TimeUnit.SECONDS);
    assertNotNull(initial, "Initial value not received");
    assertEquals(50.0, initial.value().value());

    UaVariableNode variableNode = (UaVariableNode) client.getAddressSpace().getNode(nodeId);
    variableNode.writeValue(new Variant(59.0));
    assertNull(
        receivedValues.poll(NEGATIVE_POLL_MS, TimeUnit.MILLISECONDS),
        "A change below the deadband must be suppressed");

    variableNode.writeValue(new Variant(60.0));
    assertNull(
        receivedValues.poll(NEGATIVE_POLL_MS, TimeUnit.MILLISECONDS),
        "A change equal to the deadband must be suppressed");

    // Suppressed samples must not advance the baseline from the last reported value of 50.
    variableNode.writeValue(new Variant(61.0));
    DataValue reported = receivedValues.poll(5, TimeUnit.SECONDS);
    assertNotNull(reported, "A change beyond the deadband must be reported");
    assertEquals(61.0, reported.value().value());
  }

  // Part 4 §7.22.2: DataChangeFilter is only permitted on the Value attribute.
  @Test
  void testPercentDeadband_NonValueAttribute_FilterNotAllowed() {
    NodeId nodeId = newNodeId(NODE_ID_RANGE_100);

    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Percent.getValue()), 10.0);

    var readValueId =
        new ReadValueId(nodeId, AttributeId.AccessLevel.uid(), null, QualifiedName.NULL_VALUE);

    OpcUaMonitoredItem monitoredItem = new OpcUaMonitoredItem(readValueId);
    monitoredItem.setSamplingInterval(FAST_INTERVAL_MS);
    monitoredItem.setFilter(filter);

    subscription.addMonitoredItem(monitoredItem);

    assertThrows(
        MonitoredItemSynchronizationException.class,
        () -> subscription.synchronizeMonitoredItems());

    assertEquals(
        new StatusCode(StatusCodes.Bad_FilterNotAllowed),
        monitoredItem.getCreateResult().orElseThrow(),
        "Percent Deadband filter on non-Value attribute should return Bad_FilterNotAllowed");
  }

  // Modifying an existing MonitoredItem to attach a PercentDeadband filter must resolve EURange
  // and begin suppressing changes within deadband relative to the last reported value.
  @Test
  void testPercentDeadband_ModifyFilterAfterCreation() throws Exception {
    NodeId nodeId = newNodeId(NODE_ID_RANGE_100);
    var receivedValues = new LinkedBlockingQueue<DataValue>();

    // Phase 1: Create MonitoredItem without filter
    OpcUaMonitoredItem monitoredItem = OpcUaMonitoredItem.newDataItem(nodeId);
    monitoredItem.setSamplingInterval(FAST_INTERVAL_MS);
    monitoredItem.setDataValueListener((item, value) -> receivedValues.add(value));
    subscription.addMonitoredItem(monitoredItem);
    subscription.synchronizeMonitoredItems();

    DataValue initial = receivedValues.poll(5, TimeUnit.SECONDS);
    assertNotNull(initial, "Initial value not received");
    assertEquals(50.0, initial.value().value());

    // Unfiltered small change notifies immediately
    UaVariableNode variableNode = (UaVariableNode) client.getAddressSpace().getNode(nodeId);
    variableNode.writeValue(new Variant(52.0));
    DataValue unfiltered = receivedValues.poll(5, TimeUnit.SECONDS);
    assertNotNull(unfiltered, "Should receive notification for small change when unfiltered");
    assertEquals(52.0, unfiltered.value().value());

    // Phase 2: Modify to add Percent Deadband filter (10% of 100 = 10 units)
    monitoredItem.setFilter(
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Percent.getValue()), 10.0));
    subscription.modifyMonitoredItems();

    // Within deadband from 52.0: 52.0 + 9 = 61.0 (9%)
    variableNode.writeValue(new Variant(61.0));
    assertNull(
        receivedValues.poll(NEGATIVE_POLL_MS, TimeUnit.MILLISECONDS),
        "Should not receive notification for change within deadband after filter applied");

    // Exceeding deadband from 52.0: 52.0 + 11 = 63.0 (11%)
    variableNode.writeValue(new Variant(63.0));
    DataValue afterModify = receivedValues.poll(5, TimeUnit.SECONDS);
    assertNotNull(
        afterModify,
        "Should receive notification for change exceeding deadband after filter applied");
    assertEquals(63.0, afterModify.value().value());
  }

  // Part 4 §7.22.2: PercentDeadband on array values evaluates element-wise against EURange;
  // changes within/at the deadband on all elements are suppressed, while any element exceeding
  // the deadband reports the updated array.
  @Test
  void percentDeadbandArraySuppressesThroughBoundaryAndReportsBeyondIt() throws Exception {
    NodeId nodeId = newNodeId(NODE_ID_ARRAY_DOUBLE);
    var receivedValues = new LinkedBlockingQueue<DataValue>();

    OpcUaMonitoredItem monitoredItem = OpcUaMonitoredItem.newDataItem(nodeId);
    monitoredItem.setSamplingInterval(FAST_INTERVAL_MS);
    monitoredItem.setFilter(
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Percent.getValue()), 10.0));
    monitoredItem.setDataValueListener((item, value) -> receivedValues.add(value));
    subscription.addMonitoredItem(monitoredItem);
    subscription.synchronizeMonitoredItems();

    DataValue initial = receivedValues.poll(5, TimeUnit.SECONDS);
    assertNotNull(initial, "Initial array value not received");

    UaVariableNode variableNode = (UaVariableNode) client.getAddressSpace().getNode(nodeId);

    // All elements within deadband: delta = {0, 9, 9} <= 10
    variableNode.writeValue(new Variant(new Double[] {10.0, 29.0, 39.0}));
    assertNull(
        receivedValues.poll(NEGATIVE_POLL_MS, TimeUnit.MILLISECONDS),
        "Should not notify when all array elements are within deadband");

    // Element exactly at deadband: delta = {0, 0, 10} == 10
    variableNode.writeValue(new Variant(new Double[] {10.0, 20.0, 40.0}));
    assertNull(
        receivedValues.poll(NEGATIVE_POLL_MS, TimeUnit.MILLISECONDS),
        "Should not notify when an array element is exactly at deadband");

    // One element exceeds deadband from last reported {10, 20, 30}: delta = {0, 0, 11} > 10
    Double[] expected = new Double[] {10.0, 20.0, 41.0};
    variableNode.writeValue(new Variant(expected));
    DataValue reported = receivedValues.poll(5, TimeUnit.SECONDS);
    assertNotNull(reported, "Should notify when any array element exceeds deadband");
    assertArrayEquals(expected, (Double[]) reported.value().value());
  }

  // The server looks up the EURange of all items in a request at once, by browse path. When that
  // lookup was held to the limit for a client's TranslateBrowsePathsToNodeIds request, a request
  // for
  // more items than the limit failed for every one of them.
  @Test
  void oneRequestCanCreateMoreItemsThanAClientMayTranslateBrowsePaths() throws Exception {
    for (int i = 0; i < MANY; i++) {
      OpcUaMonitoredItem item = OpcUaMonitoredItem.newDataItem(newNodeId(NODE_ID_MANY + i));
      item.setFilter(
          new DataChangeFilter(
              DataChangeTrigger.StatusValue, uint(DeadbandType.Percent.getValue()), 10.0));
      subscription.addMonitoredItem(item);
    }

    // Throws if any item could not be created.
    subscription.synchronizeMonitoredItems();
  }

  private void createAnalogItemNode(
      TestNamespace namespace, String identifier, Range euRange, double initialValue)
      throws UaException {

    var nodeId = new NodeId(namespace.getNamespaceIndex(), identifier);

    InstantiationRequest<AnalogItemTypeNode> request =
        InstantiationRequest.of(AnalogItemTypeNode.class, NodeIds.AnalogItemType)
            .nodeId(nodeId)
            .browseName(new QualifiedName(namespace.getNamespaceIndex(), identifier))
            .displayName(LocalizedText.english(identifier))
            .rootAttribute(AttributeId.DataType, NodeIds.Double)
            .value(new DataValue(new Variant(initialValue)))
            .rootAttribute(AttributeId.AccessLevel, AccessLevel.toValue(AccessLevel.READ_WRITE))
            .rootAttribute(AttributeId.UserAccessLevel, AccessLevel.toValue(AccessLevel.READ_WRITE))
            .includeAllOptionals()
            .parent(NodeIds.ObjectsFolder, NodeIds.HasComponent)
            .target(namespace.getNodeManager())
            .onNode(euRangeInitializer(euRange))
            .build();

    namespace.getNodeContext().getServer().getNodeInstantiator().instantiate(request);
  }

  private void createAnalogItemArrayNode(
      TestNamespace namespace,
      String identifier,
      Range euRange,
      Object initialValue,
      NodeId dataType)
      throws UaException {

    var nodeId = new NodeId(namespace.getNamespaceIndex(), identifier);

    InstantiationRequest<AnalogItemTypeNode> request =
        InstantiationRequest.of(AnalogItemTypeNode.class, NodeIds.AnalogItemType)
            .nodeId(nodeId)
            .browseName(new QualifiedName(namespace.getNamespaceIndex(), identifier))
            .displayName(LocalizedText.english(identifier))
            .rootAttribute(AttributeId.DataType, dataType)
            .rootAttribute(AttributeId.ValueRank, 1) // One-dimensional array
            .value(new DataValue(new Variant(initialValue)))
            .rootAttribute(AttributeId.AccessLevel, AccessLevel.toValue(AccessLevel.READ_WRITE))
            .rootAttribute(AttributeId.UserAccessLevel, AccessLevel.toValue(AccessLevel.READ_WRITE))
            .includeAllOptionals()
            .parent(NodeIds.ObjectsFolder, NodeIds.HasComponent)
            .target(namespace.getNodeManager())
            .onNode(euRangeInitializer(euRange))
            .build();

    namespace.getNodeContext().getServer().getNodeInstantiator().instantiate(request);
  }

  /** Initializes the EURange property of a staged AnalogItem instance before it is published. */
  private static InstantiationRequest.OnNode euRangeInitializer(Range euRange) {
    return (declaration, node, parent, graph) -> {
      if (declaration != null
          && declaration.browseName().equals(new QualifiedName(0, "EURange"))
          && node instanceof org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode variableNode) {

        variableNode.setValue(new DataValue(new Variant(euRange)));
      }
    };
  }

  private void resetNodeValues() throws Exception {
    AddressSpace addressSpace = client.getAddressSpace();

    UaVariableNode node1 = (UaVariableNode) addressSpace.getNode(newNodeId(NODE_ID_RANGE_100));
    node1.writeValue(new Variant(50.0));

    UaVariableNode node2 = (UaVariableNode) addressSpace.getNode(newNodeId(NODE_ID_ARRAY_DOUBLE));
    node2.writeValue(new Variant(new Double[] {10.0, 20.0, 30.0}));
  }
}
