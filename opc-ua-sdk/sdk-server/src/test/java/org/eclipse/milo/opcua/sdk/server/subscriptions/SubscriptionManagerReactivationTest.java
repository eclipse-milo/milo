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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.server.DataItemListener;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SubscriptionListener;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue.PendingPublish;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.SecureChannel;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Part 4 §5.7.3.1: once ActivateSession moves a Session to a new SecureChannel, the Server rejects
 * requests sent via the old one.
 */
class SubscriptionManagerReactivationTest {

  // A Publish request can pass getSession on the old SecureChannel just before ActivateSession
  // moves the Session. If publish() went on to handle it, the request would take the status change
  // that tells the client a Subscription was transferred away, and the client would never see it:
  // the response goes to a channel the client has left.
  @Test
  void publishFromThePreviousChannelLeavesTheTransferStatusChangeForTheCurrentOne()
      throws Exception {

    var channelId = new AtomicLong(1);
    Session session = mock(Session.class);
    when(session.getSecureChannelId()).thenAnswer(invocation -> channelId.get());

    SubscriptionManager manager = newSubscriptionManager(session);

    Subscription transferred = mock(Subscription.class);
    manager.sendStatusChangeNotification(
        transferred, new StatusCode(StatusCodes.Good_SubscriptionTransferred));

    channelId.set(2);

    CompletableFuture<PublishResponse> previous =
        manager.publish(requestContext(1), newPublishRequest(1));
    CompletableFuture<PublishResponse> current =
        manager.publish(requestContext(2), newPublishRequest(2));

    ExecutionException e =
        assertThrows(ExecutionException.class, () -> previous.get(0, TimeUnit.SECONDS));
    UaException cause = assertInstanceOf(UaException.class, e.getCause());
    assertEquals(StatusCodes.Bad_SecureChannelIdInvalid, cause.getStatusCode().value());

    ArgumentCaptor<PendingPublish> pending = ArgumentCaptor.forClass(PendingPublish.class);
    ArgumentCaptor<StatusCode> status = ArgumentCaptor.forClass(StatusCode.class);
    verify(transferred).publishStatusChangeNotification(pending.capture(), status.capture());

    assertSame(current, pending.getValue().responseFuture);
    assertEquals(StatusCodes.Good_SubscriptionTransferred, status.getValue().value());
  }

  private static SubscriptionManager newSubscriptionManager(Session session) {
    OpcUaServerConfig config = mock(OpcUaServerConfig.class);
    when(config.getExecutor()).thenReturn(mock(ExecutorService.class));

    OpcUaServer server = mock(OpcUaServer.class);
    when(server.getConfig()).thenReturn(config);

    return new SubscriptionManager(
        session, server, new SubscriptionListener() {}, new DataItemListener() {});
  }

  private static ServiceRequestContext requestContext(long secureChannelId) {
    SecureChannel secureChannel = mock(SecureChannel.class);
    when(secureChannel.getChannelId()).thenReturn(secureChannelId);

    ServiceRequestContext context = mock(ServiceRequestContext.class);
    when(context.getSecureChannel()).thenReturn(secureChannel);

    return context;
  }

  private static PublishRequest newPublishRequest(long requestHandle) {
    var requestHeader =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(requestHandle), uint(0), null, uint(0), null);

    return new PublishRequest(requestHeader, null);
  }
}
