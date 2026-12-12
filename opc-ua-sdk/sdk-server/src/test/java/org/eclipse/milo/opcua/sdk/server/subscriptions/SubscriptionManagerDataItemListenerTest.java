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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.eventbus.EventBus;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedDataItemParameters;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.DataItemListener;
import org.eclipse.milo.opcua.sdk.server.EventNotifier;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SessionManager;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.items.BaseMonitoredItem;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.sampling.AddressSpaceSamplingGroup;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingManager;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSubscriptionServiceSet;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SetMonitoringModeRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.TransferSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * The server's {@link DataItemListener}s hear about every data item before the owning AddressSpace
 * does, so a server-level component can track items without a hook on each AddressSpace.
 */
class SubscriptionManagerDataItemListenerTest {

  private static final UInteger SUBSCRIPTION_ID = uint(1);

  private final OpcUaServer server = mock(OpcUaServer.class);
  private final AddressSpaceManager addressSpaceManager = mock(AddressSpaceManager.class);
  private final DataItemListener listener = mock(DataItemListener.class);
  private final Session session = mock(Session.class);
  private final ServiceRequestContext context = mock(ServiceRequestContext.class);

  private final ReadValueId itemToMonitor =
      new ReadValueId(
          new NodeId(2, "variable"), AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE);

  private final List<String> callbacks = new ArrayList<>();
  private Runnable afterMove = () -> {};
  private Runnable beforeAdd = () -> {};
  private Runnable afterAdd = () -> {};

  private SubscriptionManager manager;
  private Subscription subscription;

  @BeforeEach
  void setUp() {
    OpcUaServerConfig config = mock(OpcUaServerConfig.class);
    when(config.getExecutor()).thenReturn(mock(ExecutorService.class));
    when(config.getLimits()).thenReturn(new OpcUaServerConfigLimits() {});

    AccessController accessController = mock(AccessController.class);
    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));

    when(server.getConfig()).thenReturn(config);
    when(server.getAccessController()).thenReturn(accessController);
    when(server.getAddressSpaceManager()).thenReturn(addressSpaceManager);
    when(server.getDataItemListener()).thenReturn(listener);
    when(server.getEventNotifier()).thenReturn(mock(EventNotifier.class));
    when(server.getStaticEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getMonitoredItemCount()).thenReturn(new AtomicLong());

    when(server.getInternalEventBus()).thenReturn(new EventBus());
    when(server.getSubscriptions()).thenReturn(new HashMap<>());

    manager = new SubscriptionManager(session, server);
    subscription =
        new Subscription(manager, SUBSCRIPTION_ID, 1000d, 3, 10, 0, true, 0) {
          @Override
          public synchronized void addMonitoredItems(List<BaseMonitoredItem<?>> items) {
            beforeAdd.run();
            super.addMonitoredItems(items);
            afterAdd.run();
          }

          @Override
          public synchronized void setSubscriptionManager(SubscriptionManager manager) {
            super.setSubscriptionManager(manager);
            afterMove.run();
          }
        };
    server.getSubscriptions().put(SUBSCRIPTION_ID, subscription);
    manager.addSubscription(subscription);

    // NodeClass, EventNotifier, DataType, MinimumSamplingInterval of an Int32 Variable.
    when(addressSpaceManager.read(any(), eq(0.0), eq(TimestampsToReturn.Neither), anyList()))
        .thenReturn(
            List.of(
                new DataValue(new Variant(NodeClass.Variable)),
                new DataValue(Variant.NULL_VALUE),
                new DataValue(new Variant(NodeIds.Int32)),
                new DataValue(new Variant(0.0))));
    when(addressSpaceManager.onCreateDataItem(eq(itemToMonitor), any(), any()))
        .thenReturn(new RevisedDataItemParameters(100.0, uint(1)));
  }

  @Test
  void createdItemsReachTheListenersBeforeTheAddressSpace() throws Exception {
    CreateMonitoredItemsResponse response =
        manager.createMonitoredItems(context, createRequest(createItem()));

    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0].getStatusCode());
    List<DataItem> created =
        List.of((DataItem) subscription.getMonitoredItems().values().iterator().next());

    InOrder inOrder = inOrder(listener, addressSpaceManager);
    inOrder.verify(listener).onDataItemsCreated(created);
    inOrder.verify(addressSpaceManager).onDataItemsCreated(created);
  }

  @Test
  void deletedItemsReachTheListenersBeforeTheAddressSpace() throws Exception {
    MonitoredDataItem dataItem = dataItem(uint(1));
    subscription.addMonitoredItems(List.of(dataItem));

    RequestHeader header = requestHeader();
    manager
        .deleteMonitoredItems(
            context,
            new DeleteMonitoredItemsRequest(
                header, SUBSCRIPTION_ID, new UInteger[] {dataItem.getId()}))
        .get(5, TimeUnit.SECONDS);

    InOrder inOrder = inOrder(listener, addressSpaceManager);
    inOrder.verify(listener).onDataItemsDeleted(List.of(dataItem));
    inOrder.verify(addressSpaceManager).onDataItemsDeleted(List.of(dataItem));
  }

  // A server listener can delete one of the items it is told about. Reporting that deletion
  // to the AddressSpace first left the deleted item sampling beside the one that survived.
  @Test
  void deletingAnItemFromTheListenerLeavesOnlyItsSiblingSampling() throws Exception {
    doAnswer(
            invocation -> {
              List<DataItem> created = invocation.getArgument(0);
              var request =
                  new DeleteMonitoredItemsRequest(
                      requestHeader(), SUBSCRIPTION_ID, new UInteger[] {created.get(0).getId()});
              var answer = manager.deleteMonitoredItems(context, request).get(5, TimeUnit.SECONDS);
              recordDeleteResult(requireNonNull(answer.getResults())[0]);
              return null;
            })
        .when(listener)
        .onDataItemsCreated(anyList());

    var survivor = createAndDelete(createItem(), createItem());

    assertEquals(1, survivor.size());
    assertSame(subscription.getMonitoredItems().get(survivor.get(0).getId()), survivor.get(0));
  }

  // A Subscription override can delete it before addMonitoredItems returns. The lock is
  // reentrant, so creation must already be pending when the override runs.
  @Test
  void deletingTheSubscriptionInsideAddLeavesNothingSampling() throws Exception {
    afterAdd = this::deleteSubscription;

    assertTrue(createAndDelete(createItem()).isEmpty());
  }

  // A deletion before super.addMonitoredItems cannot release the new item's quota. The
  // create call must reject the add and release its own reservation in this order.
  @Test
  void deletingBeforeTheAddRejectsCreationAndReleasesQuota() throws Exception {
    beforeAdd = this::deleteSubscription;

    var response = manager.createMonitoredItems(context, createRequest(createItem()));

    assertEquals(
        new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid),
        requireNonNull(response.getResults())[0].getStatusCode());
    assertEquals(0, server.getMonitoredItemCount().get());
    assertTrue(subscription.getMonitoredItems().isEmpty());
  }

  // The destination closes while taking the Subscription. Its deletion already includes
  // the new item, even though the quota release waits for this publishing cycle to end.
  @Test
  void aDeletionDeferredUntilAfterPublishingReleasesTheItemOnce() throws Exception {
    var destination = mock(Session.class, RETURNS_DEEP_STUBS);
    var incoming = new SubscriptionManager(destination, server);
    var sessions = mock(SessionManager.class);
    when(server.getSessionManager()).thenReturn(sessions);
    when(sessions.getSession(eq(context), any())).thenReturn(destination);
    when(destination.getSubscriptionManager()).thenReturn(incoming);
    when(session.getSubscriptionManager()).thenReturn(manager);
    when(session.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
    when(destination.getIdentity()).thenReturn(new DefaultUsernameIdentity("user"));
    when(server.getAccessController().checkReadAccess(eq(destination), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));
    when(server.getEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);

    afterMove = () -> incoming.sessionClosed(true);
    afterAdd =
        () -> {
          var transfer =
              new TransferSubscriptionsRequest(
                  requestHeader(), new UInteger[] {SUBSCRIPTION_ID}, false);
          try {
            var result =
                new DefaultSubscriptionServiceSet(server)
                    .onTransferSubscriptions(context, transfer);
            assertEquals(StatusCode.GOOD, requireNonNull(result.getResults())[0].getStatusCode());
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        };

    var publish = mock(ServiceRequestContext.class, RETURNS_DEEP_STUBS);
    var created =
        manager
            .publish(publish, new PublishRequest(requestHeader(), null))
            .thenApply(
                response -> {
                  try {
                    return manager.createMonitoredItems(context, createRequest(createItem()));
                  } catch (Exception e) {
                    throw new AssertionError(e);
                  }
                });

    subscription.onPublishingTimer();

    var answer = created.get(5, TimeUnit.SECONDS);
    assertTrue(server.getSubscriptions().isEmpty());
    assertEquals(0, server.getMonitoredItemCount().get());
    assertEquals(StatusCode.GOOD, requireNonNull(answer.getResults())[0].getStatusCode());

    InOrder order = inOrder(addressSpaceManager);
    order.verify(addressSpaceManager).onDataItemsCreated(anyList());
    order.verify(addressSpaceManager).onDataItemsDeleted(anyList());
  }

  private void deleteSubscription() {
    var request = new DeleteSubscriptionsRequest(requestHeader(), new UInteger[] {SUBSCRIPTION_ID});
    var answer = manager.deleteSubscriptions(request).orTimeout(5, TimeUnit.SECONDS).join();
    recordDeleteResult(requireNonNull(answer.getResults())[0]);
  }

  private void recordDeleteResult(StatusCode status) {
    assertEquals(StatusCode.GOOD, status);
    callbacks.add("delete returned");
  }

  /** The listener is synchronous. Only the AddressSpace's deletion waits for its creation. */
  private List<DataItem> createAndDelete(MonitoredItemCreateRequest... items) throws Exception {
    var sampling =
        new SamplingManager(
            server,
            (s, interval) -> new AddressSpaceSamplingGroup(s, addressSpaceManager, interval));

    doAnswer(
            invocation -> {
              callbacks.add("listener deleted");
              return null;
            })
        .when(listener)
        .onDataItemsDeleted(anyList());
    doAnswer(
            invocation -> {
              callbacks.add("created");
              sampling.onDataItemsCreated(invocation.getArgument(0));
              return null;
            })
        .when(addressSpaceManager)
        .onDataItemsCreated(anyList());
    doAnswer(
            invocation -> {
              callbacks.add("deleted");
              sampling.onDataItemsDeleted(invocation.getArgument(0));
              return null;
            })
        .when(addressSpaceManager)
        .onDataItemsDeleted(anyList());

    var response = manager.createMonitoredItems(context, createRequest(items));
    for (var result : requireNonNull(response.getResults())) {
      assertEquals(StatusCode.GOOD, result.getStatusCode());
    }

    assertEquals(List.of("listener deleted", "delete returned", "created", "deleted"), callbacks);
    assertEquals(server.getMonitoredItemCount().get(), sampling.getDataItems().size());
    return sampling.getDataItems();
  }

  // The listener is about data items; event items in the same SetMonitoringMode are left out of
  // its notification but still reach the AddressSpace.
  @Test
  void monitoringModeChangesReachTheListenersWithDataItemsOnly() throws Exception {
    MonitoredDataItem dataItem = dataItem(uint(1));
    MonitoredEventItem eventItem = eventItem(uint(2));
    subscription.addMonitoredItems(List.of(dataItem, eventItem));

    manager
        .setMonitoringMode(
            context,
            new SetMonitoringModeRequest(
                requestHeader(),
                SUBSCRIPTION_ID,
                MonitoringMode.Disabled,
                new UInteger[] {dataItem.getId(), eventItem.getId()}))
        .get(5, TimeUnit.SECONDS);

    assertEquals(MonitoringMode.Disabled, dataItem.getMonitoringMode());

    InOrder inOrder = inOrder(listener, addressSpaceManager);
    inOrder.verify(listener).onMonitoringModeChanged(List.of(dataItem));
    inOrder.verify(addressSpaceManager).onMonitoringModeChanged(List.of(dataItem, eventItem));
  }

  private MonitoredDataItem dataItem(UInteger id) {
    return new MonitoredDataItem(
        server,
        session,
        id,
        SUBSCRIPTION_ID,
        itemToMonitor,
        MonitoringMode.Reporting,
        TimestampsToReturn.Both,
        id,
        100.0,
        uint(1),
        true);
  }

  private MonitoredEventItem eventItem(UInteger id) {
    return new MonitoredEventItem(
        server,
        session,
        id,
        SUBSCRIPTION_ID,
        new ReadValueId(new NodeId(2, "object"), AttributeId.EventNotifier.uid(), null, null),
        MonitoringMode.Reporting,
        TimestampsToReturn.Both,
        id,
        0.0,
        uint(1),
        true);
  }

  private MonitoredItemCreateRequest createItem() {
    return new MonitoredItemCreateRequest(
        itemToMonitor,
        MonitoringMode.Reporting,
        new MonitoringParameters(uint(1), 100.0, null, uint(1), true));
  }

  private static CreateMonitoredItemsRequest createRequest(
      MonitoredItemCreateRequest... itemsToCreate) {

    return new CreateMonitoredItemsRequest(
        requestHeader(), SUBSCRIPTION_ID, TimestampsToReturn.Both, itemsToCreate);
  }

  private static RequestHeader requestHeader() {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
  }
}
