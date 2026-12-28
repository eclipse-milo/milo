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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingTestItems;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SetTriggeringRequest;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The MonitoredItem services of a Session with one Subscription. */
class SubscriptionManagerMonitoredItemsTest {

  private static final UInteger SUBSCRIPTION_ID = uint(1);

  private final OpcUaServer server = mock(OpcUaServer.class, RETURNS_DEEP_STUBS);
  private final Session session = mock(Session.class, RETURNS_DEEP_STUBS);
  private final ServiceRequestContext context = mock(ServiceRequestContext.class);

  private final MonitoredDataItem triggering = SamplingTestItems.item(server, session, "a");
  private final MonitoredDataItem linked = SamplingTestItems.item(server, session, "b");

  private SubscriptionManager manager;

  @BeforeEach
  void setUp() {
    when(server.getConfig().getLimits()).thenReturn(new OpcUaServerConfigLimits() {});
    when(server.getStaticEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getMonitoredItemCount()).thenReturn(new AtomicLong(2));
    when(server.getSubscriptions()).thenReturn(new ConcurrentHashMap<>());

    manager = new SubscriptionManager(session, server);

    var subscription = new Subscription(manager, SUBSCRIPTION_ID, 1000.0, 3, 10, 0, true, 0);
    subscription.addMonitoredItems(List.of(triggering, linked));
    manager.addSubscription(subscription);
  }

  // A client can send a trigger that isn't one of the DataChangeTrigger values. It decodes to null,
  // and an item created with it failed on its second sample, which ended the delivery of every
  // other sample in the batch.
  @Test
  void aFilterWithAnUnknownTriggerIsRefused() throws Exception {
    when(server.getAccessController().checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(linked.getReadValueId(), AccessResult.ALLOWED));

    // NodeClass, EventNotifier, DataType, MinimumSamplingInterval of an Int32 Variable.
    when(server.getAddressSpaceManager().read(any(), eq(0.0), any(), anyList()))
        .thenReturn(
            List.of(
                new DataValue(new Variant(NodeClass.Variable)),
                new DataValue(Variant.NULL_VALUE),
                new DataValue(new Variant(NodeIds.Int32)),
                new DataValue(new Variant(0.0))));

    var parameters = new MonitoringParameters(uint(1), 100.0, filterWithTrigger(3), uint(1), true);
    var item =
        new MonitoredItemCreateRequest(
            linked.getReadValueId(), MonitoringMode.Reporting, parameters);
    var request =
        new CreateMonitoredItemsRequest(
            header(),
            SUBSCRIPTION_ID,
            TimestampsToReturn.Both,
            new MonitoredItemCreateRequest[] {item});

    var results = requireNonNull(manager.createMonitoredItems(context, request).getResults());

    assertEquals(
        new StatusCode(StatusCodes.Bad_MonitoredItemFilterInvalid), results[0].getStatusCode());
    verify(server.getAddressSpaceManager(), never()).onCreateDataItem(any(), any(), any());
  }

  // Part 4 §5.13.1.6: a link ends when the item it reports is deleted. An item that triggers others
  // for a long time used to keep every one of them, with its queue. The link also ends with the
  // triggering item, whose last value can still arrive after it was deleted.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLinkEndsWhenEitherItemIsDeleted(boolean deleteLinked) throws Exception {
    var link =
        new SetTriggeringRequest(
            header(), SUBSCRIPTION_ID, triggering.getId(), new UInteger[] {linked.getId()}, null);
    manager.setTriggering(context, link).get();
    assertEquals(Map.of(linked.getId(), linked), triggering.getTriggeredItems());

    UInteger deletedId = deleteLinked ? linked.getId() : triggering.getId();
    var delete =
        new DeleteMonitoredItemsRequest(header(), SUBSCRIPTION_ID, new UInteger[] {deletedId});
    manager.deleteMonitoredItems(context, delete).get();

    assertTrue(triggering.getTriggeredItems().isEmpty());
  }

  /** An encoded DataChangeFilter without a deadband, whose trigger is {@code trigger}. */
  private static ExtensionObject filterWithTrigger(int trigger) throws UaException {
    var body = Unpooled.buffer().writeIntLE(trigger).writeIntLE(0).writeDoubleLE(0.0);

    return ExtensionObject.of(
        ByteString.of(ByteBufUtil.getBytes(body)),
        DataChangeFilter.BINARY_ENCODING_ID.toNodeIdOrThrow(
            DefaultEncodingContext.INSTANCE.getNamespaceTable()));
  }

  private static RequestHeader header() {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
  }
}
