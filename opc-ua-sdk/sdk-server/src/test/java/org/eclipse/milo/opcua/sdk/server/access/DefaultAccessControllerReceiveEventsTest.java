/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.DefaultAccessController.AccessControlAttributes;
import org.eclipse.milo.opcua.sdk.server.access.DefaultAccessController.AccessControlContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.junit.jupiter.api.Test;

/** How {@link DefaultAccessController} decides the ReceiveEvents Permission for an Event. */
class DefaultAccessControllerReceiveEventsTest {

  private static final NodeId ROLE = new NodeId(1, "Role");

  private final AccessControlContext context = mock(AccessControlContext.class);

  /**
   * A null EventType or SourceNode, or one the AddressSpace does not know, has no RolePermissions
   * to restrict anything, the same as a Node without RolePermissions. Failing closed instead would
   * hold back every Event whose SourceNode lives outside the AddressSpace.
   */
  @Test
  void anUnknownOrNullNodeRestrictsNothing() {
    NodeId eventType = new NodeId(1, "EventType");
    NodeId unknownSource = new NodeId(1, "UnknownSource");

    var receiveEvents =
        new RolePermissionType[] {
          new RolePermissionType(ROLE, PermissionType.of(PermissionType.Field.ReceiveEvents))
        };

    when(context.getRoleIds()).thenReturn(Optional.of(List.of(ROLE)));
    when(context.readAccessControlAttributes(anyList(), any()))
        .thenReturn(
            Map.of(
                eventType,
                new AccessControlAttributes(
                    NodeClass.ObjectType, null, null, null, null, null, receiveEvents),
                unknownSource,
                new AccessControlAttributes(null, null, null, null, null, null, null, null, true)));

    assertEquals(AccessResult.ALLOWED, check(eventType, unknownSource), "unknown SourceNode");
    assertEquals(AccessResult.ALLOWED, check(eventType, null), "null SourceNode");
    assertEquals(AccessResult.ALLOWED, check(eventType, NodeId.NULL_VALUE), "null NodeId");
    assertEquals(AccessResult.ALLOWED, check(null, null), "no EventType or SourceNode");
  }

  private AccessResult check(NodeId eventType, NodeId sourceNode) {
    return DefaultAccessController.checkReceiveEventsAccess(context, eventType, sourceNode);
  }
}
