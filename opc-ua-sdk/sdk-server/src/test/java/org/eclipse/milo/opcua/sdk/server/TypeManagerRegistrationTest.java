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

import static org.junit.jupiter.api.Assertions.assertSame;

import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Test;

/**
 * Tests dual-registration preservation in {@link ObjectTypeManager} and {@link
 * VariableTypeManager}: registering the snapshot form must not discard a tuple registration, and
 * vice versa.
 */
public class TypeManagerRegistrationTest {

  private final NodeId typeId = new NodeId(1, "TestType");

  @Test
  void objectSnapshotRegistrationPreservesExistingTupleRegistration() {
    ObjectTypeManager manager = new ObjectTypeManager();

    ObjectTypeManager.ObjectNodeConstructor tupleConstructor =
        (context,
            nodeId,
            browseName,
            displayName,
            description,
            writeMask,
            userWriteMask,
            rolePermissions,
            userRolePermissions,
            accessRestrictions) -> {
          throw new UnsupportedOperationException("never invoked here");
        };
    ObjectTypeManager.SnapshotConstructor snapshotConstructor =
        (context, nodeId, attributes) -> {
          throw new UnsupportedOperationException("never invoked here");
        };

    // Registering the snapshot form after the tuple form must not disconnect the legacy
    // NodeFactory/EventFactory lookup from its typed constructor, and vice versa.
    manager.registerObjectType(typeId, UaObjectNode.class, tupleConstructor);
    manager.registerObjectType(typeId, UaObjectNode.class, snapshotConstructor);

    assertSame(tupleConstructor, manager.getNodeConstructor(typeId).orElseThrow());
    ObjectTypeManager.RegisteredObjectType registered =
        manager.getRegisteredType(typeId).orElseThrow();
    assertSame(tupleConstructor, registered.nodeConstructor());
    assertSame(snapshotConstructor, registered.snapshotConstructor());
  }

  @Test
  void variableTupleRegistrationPreservesExistingSnapshotRegistration() {
    VariableTypeManager manager = new VariableTypeManager();

    VariableTypeManager.VariableNodeConstructor tupleConstructor =
        (context,
            nodeId,
            browseName,
            displayName,
            description,
            writeMask,
            userWriteMask,
            rolePermissions,
            userRolePermissions,
            accessRestrictions,
            value,
            dataType,
            valueRank,
            arrayDimensions) -> {
          throw new UnsupportedOperationException("never invoked here");
        };
    VariableTypeManager.SnapshotConstructor snapshotConstructor =
        (context, nodeId, attributes) -> {
          throw new UnsupportedOperationException("never invoked here");
        };

    manager.registerVariableType(typeId, UaVariableNode.class, snapshotConstructor);
    manager.registerVariableType(typeId, UaVariableNode.class, tupleConstructor);

    assertSame(tupleConstructor, manager.getNodeConstructor(typeId).orElseThrow());
    VariableTypeManager.RegisteredVariableType registered =
        manager.getRegisteredType(typeId).orElseThrow();
    assertSame(tupleConstructor, registered.nodeConstructor());
    assertSame(snapshotConstructor, registered.snapshotConstructor());
  }
}
