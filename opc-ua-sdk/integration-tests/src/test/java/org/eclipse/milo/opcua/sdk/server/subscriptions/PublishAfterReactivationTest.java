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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.Channel;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport;
import org.junit.jupiter.api.Test;

public class PublishAfterReactivationTest extends AbstractClientServerTest {

  private static final int INITIAL_VALUE = 1;
  private static final int CHANGED_VALUE = 2;

  private UaVariableNode node;

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    namespace.configure(
        (context, nodeManager) ->
            node =
                UaVariableNode.build(
                    context,
                    b -> {
                      b.setNodeId(newNodeId("Value"));
                      b.setBrowseName(newQualifiedName("Value"));
                      b.setDisplayName(LocalizedText.english("Value"));
                      b.setDataType(NodeIds.Int32);
                      b.setValue(new DataValue(new Variant(INITIAL_VALUE)));
                      b.setAccessLevel(AccessLevel.READ_WRITE);
                      b.setUserAccessLevel(AccessLevel.READ_WRITE);
                      return b.buildAndAdd();
                    }));
  }

  /**
   * Issue #2401: the Publish requests a client left queued on its previous SecureChannel stayed at
   * the head of the Session's queue after ActivateSession moved the Session to a new one. A quiet
   * Subscription spent its next notification and keep-alives on them, so the first value change
   * after the reconnect reached the client only once every stale request had been used up, one
   * keep-alive interval (10 s with the client's defaults) apiece.
   */
  @Test
  void firstValueChangeAfterReactivationArrivesWithoutWaitingForKeepAlives() throws Exception {
    var values = new LinkedBlockingQueue<DataValue>();

    var subscription = new OpcUaSubscription(client);
    subscription.setPublishingInterval(100.0);
    subscription.create();

    try {
      OpcUaMonitoredItem item = OpcUaMonitoredItem.newDataItem(newNodeId("Value"));
      item.setSamplingInterval(100.0);
      item.setDataValueListener((i, v) -> values.add(v));
      subscription.addMonitoredItem(item);
      subscription.synchronizeMonitoredItems();

      DataValue initial = values.poll(5, TimeUnit.SECONDS);
      assertNotNull(initial, "the initial value arrives");
      assertEquals(INITIAL_VALUE, initial.value().value());

      Session session = serverSession();
      long previousChannelId = session.getSecureChannelId();
      long republishes = republishCount(session);

      dropConnection();

      // The client reactivates the Session on a new SecureChannel, then runs the Part 4 §6.7
      // Republish loop before it resumes publishing.
      awaitTrue(
          () -> session.getSecureChannelId() != previousChannelId,
          "the Session moves to a new SecureChannel");
      awaitTrue(
          () -> republishCount(session) > republishes,
          "the client calls Republish after reactivating");

      node.setValue(new DataValue(new Variant(CHANGED_VALUE)));

      DataValue changed = values.poll(5, TimeUnit.SECONDS);
      assertNotNull(changed, "the first value change after the reconnect arrives promptly");
      assertEquals(CHANGED_VALUE, changed.value().value());
    } finally {
      subscription.delete();
    }
  }

  private Session serverSession() throws Exception {
    NodeId sessionId = client.getSession().getSessionId();

    return server.getSessionManager().getAllSessions().stream()
        .filter(s -> s.getSessionId().equals(sessionId))
        .findFirst()
        .orElseThrow();
  }

  private void dropConnection() throws Exception {
    var transport = (OpcTcpClientTransport) client.getTransport();
    Channel channel = transport.getChannelFsm().getChannel().get(5, TimeUnit.SECONDS);

    channel.close().sync();
  }

  private static long republishCount(Session session) {
    return session
        .getSessionDiagnostics()
        .getRepublishCount()
        .getServiceCounter()
        .getTotalCount()
        .longValue();
  }

  private static void awaitTrue(BooleanSupplier condition, String message)
      throws InterruptedException {

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);

    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }

    assertTrue(condition.getAsBoolean(), message);
  }
}
