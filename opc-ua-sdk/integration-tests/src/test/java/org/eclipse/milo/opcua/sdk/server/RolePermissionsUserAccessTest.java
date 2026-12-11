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

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.server.methods.AbstractMethodInvocationHandler;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.Argument;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePath;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePath;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePathElement;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.junit.jupiter.api.Test;

/**
 * RolePermissions set on Nodes in an application namespace, with no filter added by hand, decide
 * what a Session may do and what it reads of its user access attributes (OPC 10000-3 §8.55). Every
 * Session gets the Observer Role.
 */
class RolePermissionsUserAccessTest extends AbstractClientServerTest {

  private static final NodeId OBSERVER = NodeIds.WellKnownRole_Observer;

  private static final StatusCode USER_ACCESS_DENIED =
      new StatusCode(StatusCodes.Bad_UserAccessDenied);

  private NodeId noWrite;
  private NodeId noRead;
  private NodeId noBrowse;
  private NodeId onlyNarrowed;
  private NodeId call;
  private NodeId noCall;

  @Override
  protected TestServer createTestServer() throws Exception {
    return TestServer.create(b -> b.setRoleMapper(identity -> List.of(OBSERVER)));
  }

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    noWrite = newNodeId("RolePermissions.NoWrite");
    noRead = newNodeId("RolePermissions.NoRead");
    noBrowse = newNodeId("RolePermissions.NoBrowse");
    onlyNarrowed = newNodeId("RolePermissions.OnlyNarrowed");
    call = newNodeId("RolePermissions.Call()");
    noCall = newNodeId("RolePermissions.NoCall()");

    namespace.configure(
        (context, nodeManager) -> {
          addVariable(
              context,
              nodeManager,
              noWrite,
              EnumSet.of(AccessLevel.CurrentRead, AccessLevel.CurrentWrite),
              PermissionType.Field.Browse,
              PermissionType.Field.Read);

          addVariable(
              context,
              nodeManager,
              noRead,
              EnumSet.of(AccessLevel.CurrentRead, AccessLevel.CurrentWrite),
              PermissionType.Field.Browse,
              PermissionType.Field.Write);

          addVariable(
              context,
              nodeManager,
              noBrowse,
              EnumSet.of(AccessLevel.CurrentRead),
              PermissionType.Field.Read,
              PermissionType.Field.ReadRolePermissions);

          addVariable(
              context,
              nodeManager,
              onlyNarrowed,
              EnumSet.of(AccessLevel.CurrentRead, AccessLevel.HistoryWrite),
              PermissionType.Field.Browse,
              PermissionType.Field.Read,
              PermissionType.Field.Write,
              PermissionType.Field.DeleteHistory);

          addMethod(context, call, PermissionType.Field.Browse, PermissionType.Field.Call);
          addMethod(context, noCall, PermissionType.Field.Browse);
        });
  }

  // The bug: an application Node's RolePermissions applied to nothing. Read and Write of the Value
  // now follow the Read and Write Permissions, and other attribute writes follow WriteAttribute.
  // UserAccessLevel and UserWriteMask report the same, and the Session can read its
  // UserRolePermissions.
  @Test
  void valueAndAttributeAccessFollowPermissions() throws Exception {
    assertEquals(Set.of(AccessLevel.CurrentRead), userAccessLevel(noWrite));
    assertEquals(StatusCode.GOOD, read(noWrite, AttributeId.Value).statusCode());
    assertEquals(USER_ACCESS_DENIED, writeValue(noWrite));
    assertEquals(StatusCode.GOOD, read(noWrite, AttributeId.UserRolePermissions).statusCode());

    assertEquals(Set.of(AccessLevel.CurrentWrite), userAccessLevel(noRead));
    assertEquals(USER_ACCESS_DENIED, read(noRead, AttributeId.Value).statusCode());
    assertEquals(StatusCode.GOOD, writeValue(noRead));

    UInteger userWriteMask = (UInteger) read(noWrite, AttributeId.UserWriteMask).value().value();
    assertEquals(WriteMask.NONE, WriteMask.fromMask(userWriteMask));
    assertEquals(USER_ACCESS_DENIED, writeDisplayName(noWrite));
  }

  // #2356: Part 3 §8.55 says Browse "implies that the Client is able to Read to Attributes other
  // than the Value or the RolePermissions Attribute", so without Browse a Session reads only the
  // Value (with Read), RolePermissions (with ReadRolePermissions), and its own
  // UserRolePermissions. NodeId and NodeClass are denied too: leaving them readable so that the
  // client's AddressSpace.getNode() can load a Node the Session can't browse would break the rule.
  @Test
  void attributesOtherThanValueNeedBrowse() throws Exception {
    assertEquals(StatusCode.GOOD, read(noBrowse, AttributeId.Value).statusCode());
    assertEquals(StatusCode.GOOD, read(noBrowse, AttributeId.RolePermissions).statusCode());
    assertEquals(StatusCode.GOOD, read(noBrowse, AttributeId.UserRolePermissions).statusCode());

    List<AttributeId> needBrowse =
        List.of(
            AttributeId.NodeId,
            AttributeId.NodeClass,
            AttributeId.BrowseName,
            AttributeId.DisplayName,
            AttributeId.Description,
            AttributeId.DataType,
            AttributeId.UserAccessLevel);

    for (AttributeId attributeId : needBrowse) {
      assertEquals(
          USER_ACCESS_DENIED, read(noBrowse, attributeId).statusCode(), attributeId.toString());
    }
  }

  // #2391: OPC 10000-3 §4.9.3 answers an operation whose Permission the Session lacks with
  // Bad_UserAccessDenied. Browse and TranslateBrowsePathsToNodeIds that start at a Node without
  // Browse must say so, as a Read of its BrowseName does, instead of answering Good with no
  // references or Bad_NodeIdUnknown.
  @Test
  void browseAndTranslateFromNodeWithoutBrowseAreDenied() throws Exception {
    assertEquals(USER_ACCESS_DENIED, browseStatus(noBrowse));
    assertEquals(USER_ACCESS_DENIED, translateStatus(noBrowse));

    assertEquals(StatusCode.GOOD, browseStatus(noWrite), "the Session may browse NoWrite");
  }

  // Part 3 §8.55: Call affects UserExecutable, so a client is not told it may call a Method that
  // the Call check then refuses.
  @Test
  void userExecutableFollowsCallPermission() throws Exception {
    assertEquals(true, read(call, AttributeId.UserExecutable).value().value());
    assertEquals(StatusCode.GOOD, callMethod(call));

    assertEquals(false, read(noCall, AttributeId.UserExecutable).value().value());
    assertEquals(USER_ACCESS_DENIED, callMethod(noCall));
  }

  // Permissions only take rights away: Write does not add CurrentWrite to a UserAccessLevel that
  // lacks it. HistoryWrite stays because any of InsertHistory, ModifyHistory, and DeleteHistory
  // affects it (Part 3 §8.55).
  @Test
  void permissionsOnlyRemoveUserAccessLevelBits() throws Exception {
    assertEquals(
        Set.of(AccessLevel.CurrentRead, AccessLevel.HistoryWrite), userAccessLevel(onlyNarrowed));
  }

  private Set<AccessLevel> userAccessLevel(NodeId nodeId) throws Exception {
    DataValue value = read(nodeId, AttributeId.UserAccessLevel);

    return AccessLevel.fromValue((UByte) value.value().value());
  }

  private DataValue read(NodeId nodeId, AttributeId attributeId) throws Exception {
    return client.read(
            0.0,
            TimestampsToReturn.Neither,
            List.of(new ReadValueId(nodeId, attributeId.uid(), null, null)))
        .getResults()[0];
  }

  private StatusCode browseStatus(NodeId nodeId) throws Exception {
    var description =
        new BrowseDescription(
            nodeId,
            BrowseDirection.Both,
            NodeIds.References,
            true,
            uint(0),
            uint(BrowseResultMask.All.getValue()));

    return client.browse(description).getStatusCode();
  }

  private StatusCode translateStatus(NodeId startingNode) throws Exception {
    var element =
        new RelativePathElement(
            NodeIds.HierarchicalReferences, false, true, newQualifiedName("Child"));

    var browsePath =
        new BrowsePath(startingNode, new RelativePath(new RelativePathElement[] {element}));

    return client.translateBrowsePaths(List.of(browsePath)).getResults()[0].getStatusCode();
  }

  private StatusCode writeValue(NodeId nodeId) throws Exception {
    var writeValue =
        new WriteValue(
            nodeId, AttributeId.Value.uid(), null, DataValue.valueOnly(Variant.ofInt32(42)));

    return client.write(List.of(writeValue)).getResults()[0];
  }

  private StatusCode writeDisplayName(NodeId nodeId) throws Exception {
    var writeValue =
        new WriteValue(
            nodeId,
            AttributeId.DisplayName.uid(),
            null,
            DataValue.valueOnly(new Variant(LocalizedText.english("renamed"))));

    return client.write(List.of(writeValue)).getResults()[0];
  }

  private StatusCode callMethod(NodeId methodId) throws Exception {
    var request = new CallMethodRequest(NodeIds.ObjectsFolder, methodId, new Variant[0]);

    return client.call(List.of(request)).getResults()[0].getStatusCode();
  }

  private static RolePermissionType[] observerPermissions(PermissionType.Field... fields) {
    return new RolePermissionType[] {new RolePermissionType(OBSERVER, PermissionType.of(fields))};
  }

  private void addVariable(
      UaNodeContext context,
      UaNodeManager nodeManager,
      NodeId nodeId,
      Set<AccessLevel> accessLevel,
      PermissionType.Field... permissions) {

    UaVariableNode node =
        new UaVariableNode.UaVariableNodeBuilder(context)
            .setNodeId(nodeId)
            .setBrowseName(newQualifiedName(nodeId.getIdentifier().toString()))
            .setDisplayName(LocalizedText.english(nodeId.getIdentifier().toString()))
            .setDataType(NodeIds.Int32)
            .setValueRank(ValueRanks.Scalar)
            .setAccessLevel(AccessLevel.toValue(accessLevel))
            .setUserAccessLevel(AccessLevel.toValue(accessLevel))
            .setWriteMask(uint(WriteMask.DisplayName.getValue()))
            .setUserWriteMask(uint(WriteMask.DisplayName.getValue()))
            .build();

    node.setValue(new DataValue(Variant.ofInt32(1)));
    node.setRolePermissions(observerPermissions(permissions));

    nodeManager.addNode(node);
  }

  private void addMethod(
      UaNodeContext context, NodeId methodId, PermissionType.Field... permissions) {

    UaMethodNode.build(
        context,
        b -> {
          b.setNodeId(methodId);
          b.setBrowseName(newQualifiedName(methodId.getIdentifier().toString()));
          b.setDisplayName(LocalizedText.english(methodId.getIdentifier().toString()));
          b.setExecutable(true);
          b.setUserExecutable(true);
          b.addReference(
              new Reference(
                  b.getNodeId(),
                  NodeIds.HasComponent,
                  NodeIds.ObjectsFolder.expanded(),
                  Reference.Direction.INVERSE));

          UaMethodNode methodNode = b.buildAndAdd();
          methodNode.setRolePermissions(observerPermissions(permissions));
          methodNode.setInvocationHandler(
              new AbstractMethodInvocationHandler(methodNode) {
                @Override
                public Argument[] getInputArguments() {
                  return new Argument[0];
                }

                @Override
                public Argument[] getOutputArguments() {
                  return new Argument[0];
                }

                @Override
                protected Variant[] invoke(InvocationContext context, Variant[] inputValues) {
                  return new Variant[0];
                }
              });

          return methodNode;
        });
  }
}
