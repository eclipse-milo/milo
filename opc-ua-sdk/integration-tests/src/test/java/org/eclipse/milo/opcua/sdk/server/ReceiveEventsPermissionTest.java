/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElement;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.junit.jupiter.api.Test;

/**
 * An Event reaches a Session with Roles only if the Session has the ReceiveEvents Permission on
 * both the Event's EventType and its SourceNode (OPC 10000-3 §8.55). Every Session gets the
 * Observer Role.
 */
class ReceiveEventsPermissionTest extends AbstractClientServerTest {

  private static final NodeId OBSERVER = NodeIds.WellKnownRole_Observer;

  private NodeId receivableSource;
  private NodeId unreceivableSource;
  private NodeId unreceivableEventType;
  private NodeId writableSource;

  @Override
  protected TestServer createTestServer() throws Exception {
    return TestServer.create(b -> b.setRoleMapper(identity -> List.of(OBSERVER)));
  }

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    receivableSource = newNodeId("ReceiveEvents.ReceivableSource");
    unreceivableSource = newNodeId("ReceiveEvents.UnreceivableSource");
    unreceivableEventType = newNodeId("ReceiveEvents.UnreceivableEventType");
    writableSource = newNodeId("ReceiveEvents.WritableSource");

    namespace.configure(
        (context, nodeManager) -> {
          UaObjectNode.builder(context)
              .setNodeId(receivableSource)
              .setBrowseName(newQualifiedName("ReceivableSource"))
              .setDisplayName(LocalizedText.english("ReceivableSource"))
              .setTypeDefinition(NodeIds.BaseObjectType)
              .buildAndAdd()
              .setRolePermissions(
                  observerPermissions(
                      PermissionType.Field.Browse, PermissionType.Field.ReceiveEvents));

          UaObjectNode.builder(context)
              .setNodeId(unreceivableSource)
              .setBrowseName(newQualifiedName("UnreceivableSource"))
              .setDisplayName(LocalizedText.english("UnreceivableSource"))
              .setTypeDefinition(NodeIds.BaseObjectType)
              .buildAndAdd()
              .setRolePermissions(observerPermissions(PermissionType.Field.Browse));

          UaObjectTypeNode eventType =
              UaObjectTypeNode.builder(context)
                  .setNodeId(unreceivableEventType)
                  .setBrowseName(newQualifiedName("UnreceivableEventType"))
                  .setDisplayName(LocalizedText.english("UnreceivableEventType"))
                  .buildAndAdd();
          eventType.addReference(
              new Reference(
                  eventType.getNodeId(),
                  NodeIds.HasSubtype,
                  NodeIds.BaseEventType.expanded(),
                  Reference.Direction.INVERSE));
          eventType.setRolePermissions(observerPermissions(PermissionType.Field.Browse));

          UInteger rolePermissionsWritable = uint(WriteMask.RolePermissions.getValue());
          UaObjectNode writable =
              UaObjectNode.builder(context)
                  .setNodeId(writableSource)
                  .setBrowseName(newQualifiedName("WritableSource"))
                  .setDisplayName(LocalizedText.english("WritableSource"))
                  .setTypeDefinition(NodeIds.BaseObjectType)
                  .buildAndAdd();
          writable.setWriteMask(rolePermissionsWritable);
          writable.setUserWriteMask(rolePermissionsWritable);
          writable.setRolePermissions(
              observerPermissions(
                  PermissionType.Field.Browse,
                  PermissionType.Field.ReceiveEvents,
                  PermissionType.Field.WriteRolePermissions));
        });
  }

  // The bug: the server delivered every Event to every subscribed item, whatever the Session's
  // Permissions. Each Node is checked on its own, so an Event the Session may receive by its type
  // is still held back by its source, and the other way around. BaseEventType has no
  // RolePermissions, so it restricts nothing.
  @Test
  void anEventNeedsReceiveEventsOnBothItsTypeAndItsSource() throws Exception {
    var subscription = new OpcUaSubscription(client, 50.0);
    subscription.create();

    try {
      var messages = new CopyOnWriteArrayList<String>();
      var receivableDelivered = new CountDownLatch(1);

      OpcUaMonitoredItem item = OpcUaMonitoredItem.newEventItem(NodeIds.Server, messageFilter());
      item.setQueueSize(uint(10));
      item.setEventValueListener(
          (monitoredItem, eventFields) -> {
            String message = ((LocalizedText) eventFields[0].value()).text();
            messages.add(message);

            if ("receivable".equals(message)) {
              receivableDelivered.countDown();
            }
          });

      subscription.addMonitoredItem(item);
      subscription.synchronizeMonitoredItems();
      assertTrue(item.getCreateResult().orElseThrow().isGood());

      fireEvent(NodeIds.BaseEventType, unreceivableSource, "unreceivable source");
      fireEvent(unreceivableEventType, receivableSource, "unreceivable type");
      fireEvent(NodeIds.BaseEventType, receivableSource, "receivable");

      // The receivable Event is fired last, and one item's Events arrive in order.
      assertTrue(receivableDelivered.await(5, TimeUnit.SECONDS), "receivable Event delivered");
      assertEquals(List.of("receivable"), messages);
    } finally {
      subscription.delete();
    }
  }

  // The bug: the server cached a Session's ReceiveEvents grant for a source, and a Write that
  // revoked ReceiveEvents in that source's RolePermissions left the grant in place, so the
  // source's Events kept reaching the Session. The Write service now invalidates the Node.
  @Test
  void aRolePermissionsWriteRevokesReceiveEventsForTheNextEvent() throws Exception {
    var subscription = new OpcUaSubscription(client, 50.0);
    subscription.create();

    try {
      var messages = new CopyOnWriteArrayList<String>();
      var beforeDelivered = new CountDownLatch(1);
      var markerDelivered = new CountDownLatch(1);

      OpcUaMonitoredItem item = OpcUaMonitoredItem.newEventItem(NodeIds.Server, messageFilter());
      item.setQueueSize(uint(10));
      item.setEventValueListener(
          (monitoredItem, eventFields) -> {
            String message = ((LocalizedText) eventFields[0].value()).text();
            messages.add(message);

            if ("before".equals(message)) {
              beforeDelivered.countDown();
            } else if ("marker".equals(message)) {
              markerDelivered.countDown();
            }
          });

      subscription.addMonitoredItem(item);
      subscription.synchronizeMonitoredItems();
      assertTrue(item.getCreateResult().orElseThrow().isGood());

      // The Session's grant for the writable source is decided and cached.
      fireEvent(NodeIds.BaseEventType, writableSource, "before");
      assertTrue(beforeDelivered.await(5, TimeUnit.SECONDS), "Event before the revocation");

      StatusCode revoked =
          client.write(
                  List.of(
                      new WriteValue(
                          writableSource,
                          AttributeId.RolePermissions.uid(),
                          null,
                          DataValue.valueOnly(
                              new Variant(
                                  observerPermissions(
                                      PermissionType.Field.Browse,
                                      PermissionType.Field.WriteRolePermissions))))))
              .getResults()[0];
      assertEquals(StatusCode.GOOD, revoked);

      fireEvent(NodeIds.BaseEventType, writableSource, "after");
      fireEvent(NodeIds.BaseEventType, receivableSource, "marker");

      // The marker is fired last, and one item's Events arrive in order.
      assertTrue(markerDelivered.await(5, TimeUnit.SECONDS), "marker Event delivered");
      assertEquals(List.of("before", "marker"), messages);
    } finally {
      subscription.delete();
    }
  }

  // A managed Node derives empty UserRolePermissions when its RolePermissions lookup fails.
  // Caching that as a missing Permission suppressed every later Event from the same source.
  @Test
  void aRolePermissionsTimeoutDeniesOnlyTheCurrentEvent() {
    var source = server.getAddressSpaceManager().getManagedNode(receivableSource).orElseThrow();
    var filter =
        new AttributeFilter() {
          private final AtomicBoolean first = new AtomicBoolean(true);

          @Override
          public Object readAttribute(AttributeFilterContext ctx, AttributeId attributeId)
              throws UaException {
            if (attributeId == AttributeId.RolePermissions && first.getAndSet(false)) {
              throw new UaException(StatusCodes.Bad_Timeout);
            }
            return ctx.readAttribute(attributeId);
          }
        };

    source.getFilterChain().addFirst(filter);
    try {
      Session session = server.getSessionManager().getAllSessions().iterator().next();
      var cache = server.getAccessControlManager().getReceiveEventsAccessCache();

      assertEquals(
          new AccessResult.Denied(StatusCodes.Bad_Timeout),
          cache.getOrCheck(session, null, receivableSource));
      assertTrue(cache.getOrCheck(session, null, receivableSource).isAllowed());
    } finally {
      source.getFilterChain().remove(filter);
    }
  }

  private void fireEvent(NodeId eventType, NodeId sourceNode, String message) throws Exception {
    UUID eventId = UUID.randomUUID();
    BaseEventTypeNode eventNode =
        server
            .getEventInstantiator()
            .createEvent(newNodeId("ReceiveEvents/" + eventId), NodeIds.BaseEventType);

    try {
      eventNode.setBrowseName(newQualifiedName("ReceiveEventsEvent"));
      eventNode.setDisplayName(LocalizedText.english("ReceiveEventsEvent"));
      eventNode.setEventId(ByteString.of(eventId.toString().getBytes()));
      eventNode.setEventType(eventType);
      eventNode.setSourceNode(sourceNode);
      eventNode.setSourceName(sourceNode.getIdentifier().toString());
      eventNode.setTime(DateTime.now());
      eventNode.setReceiveTime(DateTime.NULL_VALUE);
      eventNode.setMessage(LocalizedText.english(message));

      server.getEventNotifier().fire(eventNode);
    } finally {
      eventNode.delete();
    }
  }

  private static EventFilter messageFilter() {
    var message =
        new SimpleAttributeOperand(
            NodeIds.BaseEventType,
            new QualifiedName[] {new QualifiedName(0, "Message")},
            AttributeId.Value.uid(),
            null);

    return new EventFilter(
        new SimpleAttributeOperand[] {message}, new ContentFilter(new ContentFilterElement[0]));
  }

  private static RolePermissionType[] observerPermissions(PermissionType.Field... fields) {
    return new RolePermissionType[] {new RolePermissionType(OBSERVER, PermissionType.of(fields))};
  }
}
