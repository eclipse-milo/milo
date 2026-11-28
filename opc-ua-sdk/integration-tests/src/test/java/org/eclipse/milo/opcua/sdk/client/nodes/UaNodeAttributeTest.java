/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.nodes;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelExType;
import org.junit.jupiter.api.Test;

public class UaNodeAttributeTest extends AbstractClientServerTest {

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    AttributeTestHelper.configureDataTypeNode(namespace);
    AttributeTestHelper.configureMethodNode(namespace);
    AttributeTestHelper.configureObjectNode(namespace);
    AttributeTestHelper.configureObjectTypeNode(namespace);
    AttributeTestHelper.configureReferenceTypeNode(namespace);
    AttributeTestHelper.configureVariableNode(namespace);
    AttributeTestHelper.configureVariableTypeNode(namespace);
    AttributeTestHelper.configureViewNode(namespace);
  }

  private void assertCommonCachedAttributes(UaNode node, NodeId nodeId, String name) {
    assertEquals(nodeId, node.getNodeId());
    assertEquals(newQualifiedName(name), node.getBrowseName());
    assertEquals(LocalizedText.english(name), node.getDisplayName());
    assertEquals(LocalizedText.english(name + " Description"), node.getDescription());
    assertEquals(uint(3), node.getWriteMask());
    assertEquals(uint(1), node.getUserWriteMask());
    assertArrayEquals(AttributeTestHelper.ROLE_PERMISSIONS, node.getRolePermissions());
    assertArrayEquals(AttributeTestHelper.USER_ROLE_PERMISSIONS, node.getUserRolePermissions());
    assertEquals(AttributeTestHelper.ACCESS_RESTRICTIONS, node.getAccessRestrictions());
  }

  private void assertCommonReadAttributes(UaNode node, NodeId nodeId, String name)
      throws UaException {
    assertEquals(nodeId, node.readNodeId());
    assertEquals(newQualifiedName(name), node.readBrowseName());
    assertEquals(LocalizedText.english(name), node.readDisplayName());
    assertEquals(LocalizedText.english(name + " Description"), node.readDescription());

    // Distinct stale values expose missed cache updates and updates to the wrong attribute.
    node.setWriteMask(uint(7));
    node.setUserWriteMask(uint(2));
    assertEquals(uint(3), node.readWriteMask());
    assertEquals(uint(3), node.getWriteMask());
    assertEquals(uint(2), node.getUserWriteMask());
    assertEquals(uint(1), node.readUserWriteMask());
    assertEquals(uint(3), node.getWriteMask());
    assertEquals(uint(1), node.getUserWriteMask());

    assertArrayEquals(AttributeTestHelper.ROLE_PERMISSIONS, node.readRolePermissions());
    assertArrayEquals(AttributeTestHelper.USER_ROLE_PERMISSIONS, node.readUserRolePermissions());
    assertEquals(AttributeTestHelper.ACCESS_RESTRICTIONS, node.readAccessRestrictions());
  }

  @Test
  void getDataTypeAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestDataType");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaDataTypeNode) client.getAddressSpace().getNode(nodeId);

    assertCommonCachedAttributes(node, nodeId, "TestDataType");
    assertFalse(node.getIsAbstract());
    assertEquals(AttributeTestHelper.DATA_TYPE_DEFINITION, node.getDataTypeDefinition());
  }

  @Test
  void readDataTypeAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestDataType");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaDataTypeNode) client.getAddressSpace().getNode(nodeId);

    assertCommonReadAttributes(node, nodeId, "TestDataType");
    assertFalse(node.readIsAbstract());
    assertEquals(AttributeTestHelper.DATA_TYPE_DEFINITION, node.readDataTypeDefinition());
  }

  @Test
  void getMethodAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestMethod");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaMethodNode) client.getAddressSpace().getNode(nodeId);

    assertCommonCachedAttributes(node, nodeId, "TestMethod");
    assertTrue(node.isExecutable());
    assertFalse(node.isUserExecutable());
  }

  @Test
  void readMethodAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestMethod");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaMethodNode) client.getAddressSpace().getNode(nodeId);

    assertCommonReadAttributes(node, nodeId, "TestMethod");
    assertTrue(node.readExecutable());
    assertFalse(node.readUserExecutable());
    assertTrue(node.isExecutable());
    assertFalse(node.isUserExecutable());
  }

  @Test
  void getObjectAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestObject");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaObjectNode) client.getAddressSpace().getNode(nodeId);

    assertCommonCachedAttributes(node, nodeId, "TestObject");
    assertEquals(ubyte(0), node.getEventNotifier());
  }

  @Test
  void readObjectAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestObject");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaObjectNode) client.getAddressSpace().getNode(nodeId);

    assertCommonReadAttributes(node, nodeId, "TestObject");
    assertEquals(ubyte(0), node.readEventNotifier());
  }

  @Test
  void getObjectTypeAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestObjectType");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaObjectTypeNode) client.getAddressSpace().getNode(nodeId);

    assertCommonCachedAttributes(node, nodeId, "TestObjectType");
    assertTrue(node.getIsAbstract());
  }

  @Test
  void readObjectTypeAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestObjectType");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaObjectTypeNode) client.getAddressSpace().getNode(nodeId);

    assertCommonReadAttributes(node, nodeId, "TestObjectType");
    assertTrue(node.readIsAbstract());
  }

  @Test
  void getReferenceTypeAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestReferenceType");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaReferenceTypeNode) client.getAddressSpace().getNode(nodeId);

    assertCommonCachedAttributes(node, nodeId, "TestReferenceType");
    assertTrue(node.getIsAbstract());
    assertTrue(node.getSymmetric());
    assertEquals(LocalizedText.english("Inverse"), node.getInverseName());
  }

  @Test
  void readReferenceTypeAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestReferenceType");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaReferenceTypeNode) client.getAddressSpace().getNode(nodeId);

    assertCommonReadAttributes(node, nodeId, "TestReferenceType");
    assertTrue(node.readIsAbstract());
    assertTrue(node.readSymmetric());
    assertEquals(LocalizedText.english("Inverse"), node.readInverseName());
  }

  @Test
  void getVariableAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestVariable");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaVariableNode) client.getAddressSpace().getNode(nodeId);

    assertCommonCachedAttributes(node, nodeId, "TestVariable");
    assertEquals(new Variant(42), node.getValue().value());
    assertEquals(OpcUaDataType.Int32.getNodeId(), node.getDataType());
    assertEquals(-1, node.getValueRank());
    assertNull(node.getArrayDimensions());
    assertEquals(AccessLevel.toValue(AccessLevel.READ_WRITE), node.getAccessLevel());
    assertEquals(AccessLevel.toValue(AccessLevel.READ_WRITE), node.getUserAccessLevel());
    assertEquals(-1.0, node.getMinimumSamplingInterval());
    assertFalse(node.getHistorizing());
    // The server sends AccessLevelEx as a UInt32, which must be wrapped in its OptionSet type
    // the same way AccessRestrictions is.
    assertEquals(new AccessLevelExType(uint(3)), node.getAccessLevelEx());
  }

  @Test
  void readVariableAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestVariable");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaVariableNode) client.getAddressSpace().getNode(nodeId);

    assertCommonReadAttributes(node, nodeId, "TestVariable");
    assertEquals(new Variant(42), node.readValue().value());
    assertEquals(OpcUaDataType.Int32.getNodeId(), node.readDataType());
    assertEquals(-1, node.readValueRank());
    assertNull(node.readArrayDimensions());
    assertEquals(AccessLevel.toValue(AccessLevel.READ_WRITE), node.readAccessLevel());
    assertEquals(AccessLevel.toValue(AccessLevel.READ_WRITE), node.readUserAccessLevel());
    assertEquals(-1.0, node.readMinimumSamplingInterval());
    assertFalse(node.readHistorizing());
    assertEquals(new AccessLevelExType(uint(3)), node.readAccessLevelEx());
  }

  @Test
  void getVariableTypeAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestVariableType");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaVariableTypeNode) client.getAddressSpace().getNode(nodeId);

    assertCommonCachedAttributes(node, nodeId, "TestVariableType");
    assertEquals(new Variant(42), node.getValue().value());
    assertEquals(OpcUaDataType.Int32.getNodeId(), node.getDataType());
    assertEquals(-1, node.getValueRank());
    assertNull(node.getArrayDimensions());
    assertFalse(node.getIsAbstract());
  }

  @Test
  void readVariableTypeAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestVariableType");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaVariableTypeNode) client.getAddressSpace().getNode(nodeId);

    assertCommonReadAttributes(node, nodeId, "TestVariableType");
    assertEquals(new Variant(42), node.readValue().value());
    assertEquals(OpcUaDataType.Int32.getNodeId(), node.readDataType());
    assertEquals(-1, node.readValueRank());
    assertNull(node.readArrayDimensions());
    assertFalse(node.readIsAbstract());
  }

  @Test
  void getViewAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestView");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaViewNode) client.getAddressSpace().getNode(nodeId);

    assertCommonCachedAttributes(node, nodeId, "TestView");
    assertTrue(node.getContainsNoLoops());
    assertEquals(ubyte(0), node.getEventNotifier());
  }

  @Test
  void readViewAttributes() throws UaException {
    NodeId nodeId = newNodeId("TestView");
    client.getAddressSpace().getNodeCache().invalidate(nodeId);
    var node = (UaViewNode) client.getAddressSpace().getNode(nodeId);

    assertCommonReadAttributes(node, nodeId, "TestView");
    assertTrue(node.readContainsNoLoops());
    assertEquals(ubyte(0), node.readEventNotifier());
  }
}
