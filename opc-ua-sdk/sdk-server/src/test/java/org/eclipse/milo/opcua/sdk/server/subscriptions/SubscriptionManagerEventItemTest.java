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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedEventItemParameters;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.DataItemListener;
import org.eclipse.milo.opcua.sdk.server.EventListener;
import org.eclipse.milo.opcua.sdk.server.EventNotifier;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SubscriptionListener;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.FilterOperator;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElement;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElementResult;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateMonitoredItemsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteSubscriptionsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilterResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ModifyMonitoredItemsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateResult;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemModifyRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SetMonitoringModeRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests the handling of event items whose filter validates with errors, through the
 * CreateMonitoredItems registration path and the SetMonitoringMode registration toggle.
 */
class SubscriptionManagerEventItemTest {

  private static final UInteger SUBSCRIPTION_ID = uint(1);

  private Subscription subscription;

  private final OpcUaServer server = mock(OpcUaServer.class);
  private final AccessController accessController = mock(AccessController.class);
  private final AddressSpaceManager addressSpaceManager = mock(AddressSpaceManager.class);
  private final EventNotifier eventNotifier = mock(EventNotifier.class);
  private final Session session = mock(Session.class);
  private final ServiceRequestContext context = mock(ServiceRequestContext.class);

  private final ReadValueId itemToMonitor =
      new ReadValueId(
          NodeIds.Server, AttributeId.EventNotifier.uid(), null, QualifiedName.NULL_VALUE);

  private SubscriptionManager manager;

  @BeforeEach
  void setUp() {
    OpcUaServerConfigLimits limits =
        new OpcUaServerConfigLimits() {
          @Override
          public UInteger getMaxMonitoredItems() {
            return uint(100);
          }

          @Override
          public UInteger getMaxMonitoredItemsPerSession() {
            return uint(100);
          }
        };

    OpcUaServerConfig config = mock(OpcUaServerConfig.class);
    when(config.getExecutor()).thenReturn(mock(ExecutorService.class));
    when(config.getLimits()).thenReturn(limits);

    when(server.getConfig()).thenReturn(config);
    when(server.getAccessController()).thenReturn(accessController);
    when(server.getAddressSpaceManager()).thenReturn(addressSpaceManager);
    when(server.getDataItemListener()).thenReturn(new DataItemListener() {});
    when(server.getEventNotifier()).thenReturn(eventNotifier);
    when(server.getStaticEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);
    when(server.getMonitoredItemCount()).thenReturn(new AtomicLong());

    when(server.getSubscriptionListener()).thenReturn(new SubscriptionListener() {});
    when(server.getSubscriptions()).thenReturn(new HashMap<>());

    manager = new SubscriptionManager(session, server);
    subscription = new Subscription(manager, SUBSCRIPTION_ID, 1000d, 3, 10, 0, true, 0);
    server.getSubscriptions().put(SUBSCRIPTION_ID, subscription);
    manager.addSubscription(subscription);

    when(accessController.checkReadAccess(eq(session), anyList()))
        .thenReturn(Map.of(itemToMonitor, AccessResult.ALLOWED));
    when(addressSpaceManager.read(any(), eq(0.0), eq(TimestampsToReturn.Neither), anyList()))
        .thenReturn(
            List.of(
                new DataValue(new Variant(NodeClass.Object)),
                new DataValue(new Variant(ubyte(1))),
                new DataValue(new Variant(NodeIds.BaseDataType)),
                new DataValue(new Variant(0.0))));
    when(addressSpaceManager.onCreateEventItem(itemToMonitor, uint(1)))
        .thenReturn(new RevisedEventItemParameters(uint(1)));
  }

  // A filter that validates with an operand error is reported in the EventFilterResult of a Good
  // item result; the item is registered with the EventNotifier like any other but delivers nothing.
  @Test
  void itemWithRejectedFilterOperandIsCreatedRegisteredAndDeliversNothing() throws Exception {
    CreateMonitoredItemsResponse response =
        manager.createMonitoredItems(context, createRequest(createItem(badOperandEventFilter())));

    MonitoredItemCreateResult result = requireNonNull(response.getResults())[0];
    assertEquals(StatusCode.GOOD, result.getStatusCode());

    EventFilterResult filterResult =
        (EventFilterResult) result.getFilterResult().decode(DefaultEncodingContext.INSTANCE);
    ContentFilterElementResult elementResult =
        requireNonNull(filterResult.getWhereClauseResult().getElementResults())[0];
    assertEquals(
        StatusCodes.Bad_FilterOperandInvalid,
        requireNonNull(elementResult.getOperandStatusCodes())[0].value());

    MonitoredEventItem item =
        assertInstanceOf(
            MonitoredEventItem.class,
            subscription.getMonitoredItems().get(result.getMonitoredItemId()));
    verify(eventNotifier).register(item);

    item.onEvent(mock(BaseEventTypeNode.class));

    var notifications = new ArrayList<UaStructuredType>();
    item.getNotifications(notifications, Integer.MAX_VALUE);
    assertEquals(0, notifications.size());
  }

  // SetMonitoringMode toggles EventNotifier registration by sampling state regardless of the
  // filter's validation result.
  @Test
  void monitoringModeTogglesRegistrationOfItemWithRejectedFilterOperand() throws Exception {
    CreateMonitoredItemsResponse response =
        manager.createMonitoredItems(context, createRequest(createItem(badOperandEventFilter())));
    UInteger itemId = requireNonNull(response.getResults())[0].getMonitoredItemId();
    MonitoredEventItem item =
        assertInstanceOf(MonitoredEventItem.class, subscription.getMonitoredItems().get(itemId));

    manager
        .setMonitoringMode(context, setMonitoringModeRequest(MonitoringMode.Disabled, itemId))
        .get();
    verify(eventNotifier).unregister(item);

    manager
        .setMonitoringMode(context, setMonitoringModeRequest(MonitoringMode.Reporting, itemId))
        .get();
    verify(eventNotifier, times(2)).register(item);
  }

  // Deletion can unregister an item just before SetMonitoringMode finishes registering it.
  // The server then holds and notifies a listener the client can no longer delete.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void deletionDuringEnableLeavesNoEventListener(boolean deleteSubscription) throws Exception {
    UInteger id = createReportingItem();
    changeMode(id, MonitoringMode.Disabled);

    var registered = new HashSet<EventListener>();
    doAnswer(
            invocation -> {
              StatusCode status;
              if (deleteSubscription) {
                var request =
                    new DeleteSubscriptionsRequest(
                        requestHeader(), new UInteger[] {SUBSCRIPTION_ID});
                var deleted = manager.deleteSubscriptions(request).get(5, TimeUnit.SECONDS);
                status = requireNonNull(deleted.getResults())[0];
              } else {
                var request =
                    new DeleteMonitoredItemsRequest(
                        requestHeader(), SUBSCRIPTION_ID, new UInteger[] {id});
                var deleted =
                    manager.deleteMonitoredItems(context, request).get(5, TimeUnit.SECONDS);
                status = requireNonNull(deleted.getResults())[0];
              }
              assertEquals(StatusCode.GOOD, status);
              registered.add(invocation.getArgument(0));
              return null;
            })
        .when(eventNotifier)
        .register(any());
    doAnswer(
            invocation -> {
              registered.remove(invocation.<EventListener>getArgument(0));
              return null;
            })
        .when(eventNotifier)
        .unregister(any());

    changeMode(id, MonitoringMode.Reporting);

    assertEquals(0, server.getMonitoredItemCount().get());
    assertTrue(registered.isEmpty(), "deleted Event listener still registered");
  }

  // An earlier mode change can reach the notifier last. A late unregister used to leave
  // an item in Reporting mode without a listener, even though both requests returned Good.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theLastModeWinsWhenNotifierCallsFinishInReverseOrder(boolean enableFirst) throws Exception {
    UInteger id = createReportingItem();
    var item = assertInstanceOf(MonitoredEventItem.class, subscription.getMonitoredItems().get(id));
    var registered = new HashSet<EventListener>();
    if (enableFirst) {
      changeMode(id, MonitoringMode.Disabled);
    } else {
      registered.add(item);
    }

    doAnswer(
            invocation -> {
              if (enableFirst) {
                changeMode(id, MonitoringMode.Disabled);
              }
              registered.add(invocation.getArgument(0));
              return null;
            })
        .when(eventNotifier)
        .register(any());
    doAnswer(
            invocation -> {
              if (!enableFirst) {
                changeMode(id, MonitoringMode.Reporting);
              }
              registered.remove(invocation.<EventListener>getArgument(0));
              return null;
            })
        .when(eventNotifier)
        .unregister(any());

    changeMode(id, enableFirst ? MonitoringMode.Reporting : MonitoringMode.Disabled);

    assertEquals(!enableFirst, item.isSamplingEnabled());
    assertEquals(
        item.isSamplingEnabled(),
        registered.contains(item),
        "listener does not match the final mode");
  }

  // Creation can be unregistering a disabled item when another request enables and
  // deletes it. Applying the newer mode afterward used to bring the listener back.
  @Test
  void creationCannotRestoreADeletedEventListener() throws Exception {
    var registered = enableAndDeleteDuringUnregister();
    var params = new MonitoringParameters(uint(2), 0d, badOperandEventFilter(), uint(1), true);
    var item = new MonitoredItemCreateRequest(itemToMonitor, MonitoringMode.Disabled, params);

    var response = manager.createMonitoredItems(context, createRequest(item));

    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0].getStatusCode());
    assertTrue(subscription.getMonitoredItems().isEmpty());
    assertTrue(registered.isEmpty(), "a deleted Event listener was registered again");
  }

  // Modification used to repeat registration despite leaving the mode unchanged.
  // That extra call could race an enable and deletion just as creation could.
  @Test
  void modificationCannotRestoreADeletedEventListener() throws Exception {
    UInteger id = createReportingItem();
    changeMode(id, MonitoringMode.Disabled);
    var registered = enableAndDeleteDuringUnregister();

    when(addressSpaceManager.onModifyEventItem(itemToMonitor, uint(1)))
        .thenReturn(new RevisedEventItemParameters(uint(1)));

    // If Modify leaves registration alone, run the same two requests from its callback.
    doAnswer(
            invocation -> {
              enableAndDeleteIfPresent(id);
              return null;
            })
        .when(addressSpaceManager)
        .onEventItemsModified(anyList());

    var params = new MonitoringParameters(uint(2), 0d, badOperandEventFilter(), uint(1), true);
    var change = new MonitoredItemModifyRequest(id, params);
    var request =
        new ModifyMonitoredItemsRequest(
            requestHeader(),
            SUBSCRIPTION_ID,
            TimestampsToReturn.Both,
            new MonitoredItemModifyRequest[] {change});
    var response = manager.modifyMonitoredItems(context, request);

    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0].getStatusCode());
    assertTrue(subscription.getMonitoredItems().isEmpty());
    assertTrue(registered.isEmpty(), "a deleted Event listener was registered again");
  }

  private Set<EventListener> enableAndDeleteDuringUnregister() {
    var registered = new HashSet<EventListener>();
    doAnswer(
            invocation -> {
              registered.add(invocation.getArgument(0));
              return null;
            })
        .when(eventNotifier)
        .register(any());
    doAnswer(
            invocation -> {
              MonitoredEventItem item = invocation.getArgument(0);
              enableAndDeleteIfPresent(item.getId());
              registered.remove(item);
              return null;
            })
        .when(eventNotifier)
        .unregister(any());

    return registered;
  }

  private void enableAndDeleteIfPresent(UInteger id) throws Exception {
    if (subscription.getMonitoredItems().containsKey(id)) {
      changeMode(id, MonitoringMode.Reporting);
      var request =
          new DeleteMonitoredItemsRequest(requestHeader(), SUBSCRIPTION_ID, new UInteger[] {id});
      var deleted = manager.deleteMonitoredItems(context, request).get(5, TimeUnit.SECONDS);
      assertEquals(StatusCode.GOOD, requireNonNull(deleted.getResults())[0]);
    }
  }

  private UInteger createReportingItem() throws Exception {
    var response =
        manager.createMonitoredItems(context, createRequest(createItem(badOperandEventFilter())));
    var result = requireNonNull(response.getResults())[0];
    assertEquals(StatusCode.GOOD, result.getStatusCode());
    return result.getMonitoredItemId();
  }

  private void changeMode(UInteger id, MonitoringMode mode) throws Exception {
    var response =
        manager
            .setMonitoringMode(context, setMonitoringModeRequest(mode, id))
            .get(5, TimeUnit.SECONDS);
    assertEquals(StatusCode.GOOD, requireNonNull(response.getResults())[0]);
  }

  private static ExtensionObject badOperandEventFilter() {
    var selectClause =
        new SimpleAttributeOperand(
            NodeIds.BaseEventType,
            new QualifiedName[] {new QualifiedName(0, "Message")},
            AttributeId.Value.uid(),
            null);

    ExtensionObject notAFilterOperand =
        ExtensionObject.encode(
            DefaultEncodingContext.INSTANCE,
            new ReadValueId(NodeIds.Server, AttributeId.Value.uid(), null, null));

    var whereClause =
        new ContentFilter(
            new ContentFilterElement[] {
              new ContentFilterElement(
                  FilterOperator.IsNull, new ExtensionObject[] {notAFilterOperand})
            });

    return ExtensionObject.encode(
        DefaultEncodingContext.INSTANCE,
        new EventFilter(new SimpleAttributeOperand[] {selectClause}, whereClause));
  }

  private MonitoredItemCreateRequest createItem(ExtensionObject filter) {
    return new MonitoredItemCreateRequest(
        itemToMonitor,
        MonitoringMode.Reporting,
        new MonitoringParameters(uint(1), 0.0, filter, uint(1), true));
  }

  private static CreateMonitoredItemsRequest createRequest(
      MonitoredItemCreateRequest... itemsToCreate) {

    return new CreateMonitoredItemsRequest(
        requestHeader(), SUBSCRIPTION_ID, TimestampsToReturn.Both, itemsToCreate);
  }

  private static SetMonitoringModeRequest setMonitoringModeRequest(
      MonitoringMode monitoringMode, UInteger... itemIds) {

    return new SetMonitoringModeRequest(requestHeader(), SUBSCRIPTION_ID, monitoringMode, itemIds);
  }

  private static RequestHeader requestHeader() {
    return new RequestHeader(
        NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
  }
}
