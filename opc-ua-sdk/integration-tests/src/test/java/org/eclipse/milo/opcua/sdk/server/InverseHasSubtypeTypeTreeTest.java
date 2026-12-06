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
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.VariableTypeTree;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaReferenceTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableTypeNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.junit.jupiter.api.Test;

/**
 * The server's type trees for types whose HasSubtype Reference is stored in only one direction.
 *
 * <p>{@link UaNodeManager#addReference(Reference)} stores the direction it is given, so these
 * fixtures can hold a HasSubtype Reference on one side only. {@link UaNode#addReference(Reference)}
 * stores both directions.
 */
class InverseHasSubtypeTypeTreeTest extends AbstractClientServerTest {

  private NodeId customInt32;
  private NodeId subCustomInt32;
  private NodeId subCustomInt32Value;
  private NodeId inverseOnlyObjectType;
  private NodeId inverseOnlyVariableType;
  private NodeId inverseOnlyReferenceType;

  private NodeId forwardSupertype;
  private NodeId forwardSupertypeChild;
  private NodeId inverseOnlySupertype;
  private NodeId twoSupertypes;

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    customInt32 = newNodeId("CustomInt32");
    subCustomInt32 = newNodeId("SubCustomInt32");
    subCustomInt32Value = newNodeId("SubCustomInt32Value");
    inverseOnlyObjectType = newNodeId("InverseOnlyObjectType");
    inverseOnlyVariableType = newNodeId("InverseOnlyVariableType");
    inverseOnlyReferenceType = newNodeId("InverseOnlyReferenceType");

    forwardSupertype = newNodeId("ForwardSupertype");
    forwardSupertypeChild = newNodeId("ForwardSupertypeChild");
    inverseOnlySupertype = newNodeId("InverseOnlySupertype");
    twoSupertypes = newNodeId("TwoSupertypes");

    // Build the DataTypeTree before the types below exist, so the Write in the first test takes
    // the rebuild-on-miss path.
    server.getDataTypeTree();

    namespace.configure(
        (context, nodeManager) -> {
          addInverseOnly(nodeManager, dataType(context, customInt32), NodeIds.Int32);
          addInverseOnly(nodeManager, dataType(context, subCustomInt32), customInt32);
          addInverseOnly(
              nodeManager, objectType(context, inverseOnlyObjectType), NodeIds.BaseObjectType);
          addInverseOnly(
              nodeManager,
              variableType(context, inverseOnlyVariableType),
              NodeIds.BaseDataVariableType);
          addInverseOnly(
              nodeManager,
              referenceType(context, inverseOnlyReferenceType),
              NodeIds.NonHierarchicalReferences);

          UaVariableNode.build(
              context,
              b -> {
                b.setNodeId(subCustomInt32Value);
                b.setBrowseName(newQualifiedName("SubCustomInt32Value"));
                b.setDisplayName(LocalizedText.english("SubCustomInt32Value"));
                b.setDataType(subCustomInt32);
                b.setValueRank(ValueRanks.Scalar);
                b.setAccessLevel(AccessLevel.READ_WRITE);
                b.setUserAccessLevel(AccessLevel.READ_WRITE);
                b.setValue(new DataValue(new Variant(0)));
                return b.buildAndAdd();
              });

          addBothWays(nodeManager, objectType(context, forwardSupertype), NodeIds.BaseObjectType);
          addBothWays(nodeManager, objectType(context, forwardSupertypeChild), forwardSupertype);
          addBothWays(
              nodeManager, objectType(context, inverseOnlySupertype), NodeIds.BaseObjectType);

          nodeManager.addNode(objectType(context, twoSupertypes));
          nodeManager.addReference(
              new Reference(
                  forwardSupertypeChild,
                  NodeIds.HasSubtype,
                  twoSupertypes.expanded(),
                  Reference.Direction.FORWARD));
          nodeManager.addReference(
              new Reference(
                  twoSupertypes,
                  NodeIds.HasSubtype,
                  inverseOnlySupertype.expanded(),
                  Reference.Direction.INVERSE));
        });
  }

  // OPC 10000-3 §5.3.3.3, §5.5.2, §5.6.5 and §5.8.3: a server need not store the supertype's
  // forward HasSubtype Reference, only the subtype's inverse one. Types stored that way were
  // missing from all four server type trees, and a Write to a Variable of such a DataType failed
  // with Bad_TypeMismatch (#2322). The DataType is two inverse-only steps below Int32.
  @Test
  void typeLinkedOnlyByInverseHasSubtypeAppearsInServerTypeTrees() throws Exception {
    assertFalse(server.getDataTypeTree().containsType(subCustomInt32), "precondition");

    List<StatusCode> writeResults =
        client.writeValues(
            List.of(subCustomInt32Value), List.of(DataValue.valueOnly(new Variant(42))));

    DataTypeTree dataTypeTree = server.getDataTypeTree();
    ObjectTypeTree objectTypeTree = server.updateObjectTypeTree();
    VariableTypeTree variableTypeTree = server.updateVariableTypeTree();
    ReferenceTypeTree referenceTypeTree = server.updateReferenceTypeTree();

    assertAll(
        () -> assertEquals(StatusCode.GOOD, writeResults.get(0), "Write"),
        () -> assertTrue(dataTypeTree.isSubtypeOf(subCustomInt32, customInt32), "DataType"),
        () -> assertTrue(dataTypeTree.isSubtypeOf(customInt32, NodeIds.Int32), "DataType"),
        () ->
            assertTrue(
                objectTypeTree.isSubtypeOf(inverseOnlyObjectType, NodeIds.BaseObjectType),
                "ObjectType"),
        () ->
            assertTrue(
                variableTypeTree.isSubtypeOf(inverseOnlyVariableType, NodeIds.BaseDataVariableType),
                "VariableType"),
        () ->
            assertTrue(
                referenceTypeTree.isSubtypeOf(
                    inverseOnlyReferenceType, NodeIds.NonHierarchicalReferences),
                "ReferenceType"));
  }

  // A type reachable from the root through forward HasSubtype References stays where the forward
  // walk places it, even when it also names a shallower supertype by an inverse-only Reference.
  // Inverse References add types to a tree; they never move one.
  @Test
  void forwardSupertypeWinsOverInverseOnlySupertype() {
    ObjectTypeTree objectTypeTree = server.updateObjectTypeTree();

    assertTrue(objectTypeTree.isSubtypeOf(twoSupertypes, forwardSupertypeChild));
    assertFalse(objectTypeTree.isSubtypeOf(twoSupertypes, inverseOnlySupertype));
  }

  private static void addInverseOnly(UaNodeManager nodeManager, UaNode node, NodeId supertype) {
    nodeManager.addNode(node);
    nodeManager.addReference(inverseHasSubtype(node.getNodeId(), supertype));
  }

  private static void addBothWays(UaNodeManager nodeManager, UaNode node, NodeId supertype) {
    nodeManager.addNode(node);
    node.addReference(inverseHasSubtype(node.getNodeId(), supertype));
  }

  private static Reference inverseHasSubtype(NodeId subtype, NodeId supertype) {
    return new Reference(
        subtype, NodeIds.HasSubtype, supertype.expanded(), Reference.Direction.INVERSE);
  }

  private UaDataTypeNode dataType(UaNodeContext context, NodeId nodeId) {
    String name = nodeId.getIdentifier().toString();

    return new UaDataTypeNode(
        context,
        nodeId,
        newQualifiedName(name),
        LocalizedText.english(name),
        LocalizedText.NULL_VALUE,
        uint(0),
        uint(0),
        false);
  }

  private UaObjectTypeNode objectType(UaNodeContext context, NodeId nodeId) {
    String name = nodeId.getIdentifier().toString();

    return new UaObjectTypeNode(
        context,
        nodeId,
        newQualifiedName(name),
        LocalizedText.english(name),
        LocalizedText.NULL_VALUE,
        uint(0),
        uint(0),
        false);
  }

  private UaVariableTypeNode variableType(UaNodeContext context, NodeId nodeId) {
    String name = nodeId.getIdentifier().toString();

    return new UaVariableTypeNode(
        context,
        nodeId,
        newQualifiedName(name),
        LocalizedText.english(name),
        LocalizedText.NULL_VALUE,
        uint(0),
        uint(0),
        new DataValue(Variant.NULL_VALUE),
        NodeIds.BaseDataType,
        ValueRanks.Any,
        null,
        false);
  }

  private UaReferenceTypeNode referenceType(UaNodeContext context, NodeId nodeId) {
    String name = nodeId.getIdentifier().toString();

    return new UaReferenceTypeNode(
        context,
        nodeId,
        newQualifiedName(name),
        LocalizedText.english(name),
        LocalizedText.NULL_VALUE,
        uint(0),
        uint(0),
        false,
        false,
        LocalizedText.english("Inverse" + name));
  }
}
