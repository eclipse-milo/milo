/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.methods;

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceFilter;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceFragment;
import org.eclipse.milo.opcua.sdk.server.SimpleAddressSpaceFilter;
import org.eclipse.milo.opcua.sdk.server.conditions.AcknowledgeableCondition;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterChain;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodResult;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.junit.jupiter.api.Test;

/**
 * Which Method Node's RolePermissions a Call is checked against. The MethodId of a Call may name
 * the Method on the Object's type, and Part 4 §5.12.2.2 says that "independent of the methodId
 * parameter, the RolePermissions are always verified with the Method Node that is the target of a
 * HasComponent from the Node defined by objectId". Every Session gets the Observer Role.
 */
class MethodRolePermissionsTest extends AbstractClientServerTest {

  private static final NodeId OBSERVER = NodeIds.WellKnownRole_Observer;

  private static final StatusCode USER_ACCESS_DENIED =
      new StatusCode(StatusCodes.Bad_UserAccessDenied);

  private final AtomicBoolean restrictedMethodInvoked = new AtomicBoolean();

  private NodeId typeMethodId;
  private NodeId grantedDevice;
  private NodeId grantedDeviceMethodId;
  private NodeId restrictedDevice;
  private NodeId restrictedDeviceMethodId;
  private AcknowledgeableCondition condition;
  private NodelessDevice nodelessDevice;

  @Override
  protected TestServer createTestServer() throws Exception {
    return TestServer.create(b -> b.setRoleMapper(identity -> List.of(OBSERVER)));
  }

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    namespace.configure((context, nodeManager) -> {
      NodeId deviceType = addObjectType(context, "DeviceType", NodeIds.BaseObjectType);
      NodeId pumpType = addObjectType(context, "PumpType", deviceType);

      // Only DeviceType declares the Method. PumpType inherits it.
      typeMethodId = addStartMethod(context, deviceType).getNodeId();

      grantedDevice = addDevice(context, "GrantedDevice", pumpType);
      UaMethodNode grantedMethod = addStartMethod(context, grantedDevice);
      grantedMethod.setRolePermissions(
          observer(PermissionType.Field.Browse, PermissionType.Field.Call));
      grantedDeviceMethodId = grantedMethod.getNodeId();

      restrictedDevice = addDevice(context, "RestrictedDevice", pumpType);
      UaMethodNode restrictedMethod = addStartMethod(context, restrictedDevice);
      restrictedMethod.setRolePermissions(observer(PermissionType.Field.Browse));
      restrictedMethod.setInvocationHandler((accessContext, request) -> {
        restrictedMethodInvoked.set(true);
        return good();
      });
      restrictedDeviceMethodId = restrictedMethod.getNodeId();

      condition = addCondition(context);
    });

    nodelessDevice = new NodelessDevice(server.getNamespaceTable().add("urn:test:nodeless"));
    server.getAddressSpaceManager().register(nodelessDevice);
  }

  // The Method of the type and the Object's own can have different RolePermissions. A Call that
  // names the type's Method invokes the Object's own, so that is the one to check.
  @Test
  void aCallThroughTheTypesMethodIdNeedsCallOnTheObjectsOwnMethod() throws Exception {
    assertEquals(USER_ACCESS_DENIED, call(restrictedDevice, restrictedDeviceMethodId));
    assertEquals(USER_ACCESS_DENIED, call(restrictedDevice, typeMethodId));
    assertFalse(restrictedMethodInvoked.get());

    assertEquals(
        StatusCode.GOOD,
        call(grantedDevice, typeMethodId),
        "the Method is declared on the supertype of the Object's type");
  }

  // Clients call Condition Methods with the MethodId of the standard type (Part 9 §5.7.3), and the
  // ConditionManager handles the Call before the Object's Methods are looked at. The check must
  // still find the Condition's own Method.
  @Test
  void aConditionMethodNeedsCallOnTheConditionsOwnMethod() throws Exception {
    NodeId acknowledge = NodeIds.AcknowledgeableConditionType_Acknowledge;
    var arguments =
        new Variant[] {
          new Variant(condition.currentBranch().getLastEventId()),
          new Variant(LocalizedText.english("acknowledged"))
        };

    UaMethodNode ownMethod = requireNonNull(condition.getNode().getAcknowledgeMethodNode());

    ownMethod.setRolePermissions(observer(PermissionType.Field.Browse));
    assertEquals(USER_ACCESS_DENIED, call(condition.getConditionId(), acknowledge, arguments));

    ownMethod.setRolePermissions(observer(PermissionType.Field.Browse, PermissionType.Field.Call));
    assertEquals(StatusCode.GOOD, call(condition.getConditionId(), acknowledge, arguments));
  }

  // Finding the Method runs application code: the lookup reads BrowseNames through the Nodes'
  // attribute filters. What one of them throws must not fail the other Calls of the request, as it
  // would if it left the access check that covers them all, from the lookup or from the read of
  // the Nodes' attributes after it.
  @Test
  void aFailureToFindOneMethodFailsOnlyItsOwnCall() throws Exception {
    AttributeFilterChain filters =
        server.getAddressSpaceManager().getManagedNode(typeMethodId).orElseThrow().getFilterChain();

    AttributeFilter failing =
        new AttributeFilter() {
          @Override
          public Object getAttribute(AttributeFilterContext ctx, AttributeId attributeId) {
            throw new IllegalStateException("the device description is not available");
          }
        };

    filters.addFirst(failing);
    try {
      var requests =
          List.of(
              new CallMethodRequest(grantedDevice, typeMethodId, new Variant[0]),
              new CallMethodRequest(grantedDevice, grantedDeviceMethodId, new Variant[0]));

      CallMethodResult[] results = requireNonNull(client.call(requests).getResults());

      assertEquals(new StatusCode(StatusCodes.Bad_InternalError), results[0].getStatusCode());
      assertEquals(StatusCode.GOOD, results[1].getStatusCode());
    } finally {
      filters.remove(failing);
    }
  }

  // An AddressSpace can answer Calls for Objects and Methods that no NodeManager holds. There is
  // no Object Node to find the Method from, so the MethodId of the request is what gets checked.
  @Test
  void aMethodWithoutANodeIsCheckedByTheRequestedMethodId() throws Exception {
    assertEquals(
        StatusCode.GOOD, call(nodelessDevice.nodeId("Device"), nodelessDevice.nodeId("Start")));
    assertEquals(
        USER_ACCESS_DENIED, call(nodelessDevice.nodeId("Device"), nodelessDevice.nodeId("Locked")));
  }

  private StatusCode call(NodeId objectId, NodeId methodId, Variant... arguments)
      throws UaException {

    var request = new CallMethodRequest(objectId, methodId, arguments);

    return requireNonNull(client.call(List.of(request)).getResults())[0].getStatusCode();
  }

  private NodeId addObjectType(UaNodeContext context, String name, NodeId superTypeId) {
    UaObjectTypeNode node =
        UaObjectTypeNode.builder(context)
            .setNodeId(newNodeId(name))
            .setBrowseName(newQualifiedName(name))
            .setDisplayName(LocalizedText.english(name))
            .buildAndAdd();

    node.addReference(
        new Reference(
            node.getNodeId(),
            NodeIds.HasSubtype,
            superTypeId.expanded(),
            Reference.Direction.INVERSE));

    return node.getNodeId();
  }

  private NodeId addDevice(UaNodeContext context, String name, NodeId typeDefinition) {
    return UaObjectNode.builder(context)
        .setNodeId(newNodeId(name))
        .setBrowseName(newQualifiedName(name))
        .setDisplayName(LocalizedText.english(name))
        .setTypeDefinition(typeDefinition)
        .buildAndAdd()
        .getNodeId();
  }

  private UaMethodNode addStartMethod(UaNodeContext context, NodeId ownerId) {
    UaMethodNode node =
        UaMethodNode.builder(context)
            .setNodeId(newNodeId(ownerId.getIdentifier() + ".Start"))
            .setBrowseName(newQualifiedName("Start"))
            .setDisplayName(LocalizedText.english("Start"))
            .setExecutable(true)
            .setUserExecutable(true)
            .addReference(
                new Reference(
                    newNodeId(ownerId.getIdentifier() + ".Start"),
                    NodeIds.HasComponent,
                    ownerId.expanded(),
                    Reference.Direction.INVERSE))
            .buildAndAdd();

    node.setInvocationHandler((accessContext, request) -> good());

    return node;
  }

  private AcknowledgeableCondition addCondition(UaNodeContext context) {
    UaObjectNode source =
        UaObjectNode.builder(context)
            .setNodeId(newNodeId("Source"))
            .setBrowseName(newQualifiedName("Source"))
            .setDisplayName(LocalizedText.english("Source"))
            .setTypeDefinition(NodeIds.BaseObjectType)
            .buildAndAdd();

    try {
      AcknowledgeableCondition added =
          AcknowledgeableCondition.create(
              context,
              b ->
                  b.nodeId(newNodeId("Condition"))
                      .browseName(newQualifiedName("Condition"))
                      .conditionSource(source)
                      .severity(ushort(500)));

      server.getConditionManager().register(added);
      added.setAcked(false);

      return added;
    } catch (UaException e) {
      throw new IllegalStateException(e);
    }
  }

  private static CallMethodResult good() {
    return new CallMethodResult(
        StatusCode.GOOD, new StatusCode[0], new DiagnosticInfo[0], new Variant[0]);
  }

  private static RolePermissionType[] observer(PermissionType.Field... fields) {
    return new RolePermissionType[] {new RolePermissionType(OBSERVER, PermissionType.of(fields))};
  }

  /** An Object "Device" with the Methods "Start" and "Locked", none of which has a Node. */
  private static class NodelessDevice implements AddressSpaceFragment {

    private static final Map<String, NodeClass> NODE_CLASSES =
        Map.of(
            "Device", NodeClass.Object,
            "Start", NodeClass.Method,
            "Locked", NodeClass.Method);

    private final UShort namespaceIndex;
    private final AddressSpaceFilter filter;

    NodelessDevice(UShort namespaceIndex) {
      this.namespaceIndex = namespaceIndex;

      filter =
          SimpleAddressSpaceFilter.create(
              nodeId -> nodeId.getNamespaceIndex().equals(namespaceIndex));
    }

    NodeId nodeId(String name) {
      return new NodeId(namespaceIndex, name);
    }

    @Override
    public AddressSpaceFilter getFilter() {
      return filter;
    }

    @Override
    public List<DataValue> read(
        ReadContext context,
        Double maxAge,
        TimestampsToReturn timestamps,
        List<ReadValueId> readValueIds) {

      return readValueIds.stream().map(this::read).toList();
    }

    private DataValue read(ReadValueId readValueId) {
      String name = readValueId.getNodeId().getIdentifier().toString();
      NodeClass nodeClass = NODE_CLASSES.get(name);
      AttributeId attributeId = AttributeId.from(readValueId.getAttributeId()).orElseThrow();

      if (attributeId == AttributeId.NodeClass) {
        return new DataValue(new Variant(nodeClass));
      } else if (attributeId == AttributeId.RolePermissions && name.equals("Locked")) {
        return new DataValue(new Variant(observer(PermissionType.Field.Browse)));
      } else if (attributeId == AttributeId.UserRolePermissions && name.equals("Locked")) {
        return new DataValue(new Variant(observer(PermissionType.Field.Browse)));
      } else if (attributeId == AttributeId.UserExecutable && nodeClass == NodeClass.Method) {
        return new DataValue(new Variant(true));
      } else {
        return new DataValue(StatusCodes.Bad_AttributeIdInvalid);
      }
    }

    @Override
    public List<CallMethodResult> call(CallContext context, List<CallMethodRequest> requests) {
      return requests.stream().map(request -> good()).toList();
    }

    @Override
    public List<StatusCode> write(WriteContext context, List<WriteValue> writeValues) {
      return Collections.nCopies(writeValues.size(), new StatusCode(StatusCodes.Bad_NotWritable));
    }

    @Override
    public List<ReferenceResult> browse(
        BrowseContext context, ViewDescription view, List<NodeId> nodeIds) {

      return Collections.nCopies(nodeIds.size(), ReferenceResult.of(List.of()));
    }

    @Override
    public ReferenceResult.ReferenceList gather(
        BrowseContext context, ViewDescription view, NodeId nodeId) {

      return ReferenceResult.of(List.of());
    }

    @Override
    public void onDataItemsCreated(List<DataItem> dataItems) {}

    @Override
    public void onDataItemsModified(List<DataItem> dataItems) {}

    @Override
    public void onDataItemsDeleted(List<DataItem> dataItems) {}

    @Override
    public void onMonitoringModeChanged(List<MonitoredItem> monitoredItems) {}
  }
}
