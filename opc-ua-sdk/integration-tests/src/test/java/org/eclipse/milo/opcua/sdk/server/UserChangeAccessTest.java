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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.identity.Identity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity.UsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.EventTestSupport;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What the MonitoredItems of a Session deliver after an ActivateSession replaces its user. Part 4
 * §5.7.3.1: "A Server shall re-evaluate the permissions of all MonitoredItems in Subscriptions
 * assigned to the Session after a user identity change."
 *
 * <p>The user "admin" has the ConfigureAdmin Role and "user1" the Observer Role. Only
 * ConfigureAdmin has Permissions on the Variable the test monitors.
 */
class UserChangeAccessTest extends AbstractClientServerTest {

  private static final NodeId ADMIN = NodeIds.WellKnownRole_ConfigureAdmin;
  private static final NodeId OBSERVER = NodeIds.WellKnownRole_Observer;

  /** What the RoleMapper gives "user1" in place of the Observer Role. */
  private volatile RoleMapper user1Roles = identity -> List.of(OBSERVER);

  private UaVariableNode variable;
  private OpcUaSubscription subscription;

  @Override
  protected TestServer createTestServer() throws Exception {
    return TestServer.create(b -> b.setRoleMapper(this::getRoleIds));
  }

  private List<NodeId> getRoleIds(Identity identity) {
    if (identity instanceof UsernameIdentity user && user.getUsername().equals("admin")) {
      return List.of(ADMIN);
    } else {
      return user1Roles.getRoleIds(identity);
    }
  }

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    namespace.configure((context, nodeManager) -> {
      variable =
          UaVariableNode.builder(context)
              .setNodeId(newNodeId("UserChange.Variable"))
              .setBrowseName(newQualifiedName("Variable"))
              .setDisplayName(LocalizedText.english("Variable"))
              .setDataType(NodeIds.Int32)
              .setTypeDefinition(NodeIds.BaseDataVariableType)
              .setAccessLevel(AccessLevel.READ_ONLY)
              .setUserAccessLevel(AccessLevel.READ_ONLY)
              .buildAndAdd();
      variable.setRolePermissions(
          grant(ADMIN, PermissionType.Field.Browse, PermissionType.Field.Read));
    });
  }

  @BeforeEach
  void setUp() throws Exception {
    setValue(0);

    client.changeIdentity(new UsernameProvider("admin", "password"));

    subscription = EventTestSupport.newFastSubscription(client);
    subscription.create();
  }

  @AfterEach
  void tearDown() throws Exception {
    subscription.delete();

    user1Roles = identity -> List.of(OBSERVER);
  }

  // If the RoleMapper fails during the change, access can't be evaluated for the new user. The item
  // reports that the check could not be made, and values once a check can be made and allows them.
  @Test
  void aDataItemReportsNoValueWhileTheNewUsersRolesCannotBeMapped() throws Exception {
    var values = new LinkedBlockingQueue<DataValue>();

    OpcUaMonitoredItem item = OpcUaMonitoredItem.newDataItem(variable.getNodeId());
    item.setSamplingInterval(50.0);
    item.setQueueSize(uint(10));
    item.setDataValueListener((monitoredItem, value) -> values.add(value));
    subscription.addMonitoredItem(item);
    subscription.synchronizeMonitoredItems();

    assertEquals(0, next(values).value().value(), "admin may read the Variable");

    user1Roles =
        identity -> {
          throw new IllegalStateException("the directory is not available");
        };
    client.changeIdentity(new UsernameProvider("user1", "password"));

    assertEquals(new StatusCode(StatusCodes.Bad_InternalError), next(values).statusCode());

    setValue(1);
    assertNull(values.poll(500, TimeUnit.MILLISECONDS), "nothing was decided for user1");

    user1Roles = identity -> List.of(ADMIN);

    DataValue resumed = next(values);
    assertEquals(StatusCode.GOOD, resumed.statusCode());
    assertEquals(1, resumed.value().value());
  }

  private static <T> T next(BlockingQueue<T> queue) throws InterruptedException {
    T next = queue.poll(5, TimeUnit.SECONDS);
    assertNotNull(next, "a notification was expected");
    return next;
  }

  private void setValue(int value) {
    variable.setValue(new DataValue(new Variant(value)));
  }

  private static RolePermissionType[] grant(NodeId role, PermissionType.Field... fields) {
    return new RolePermissionType[] {new RolePermissionType(role, PermissionType.of(fields))};
  }
}
