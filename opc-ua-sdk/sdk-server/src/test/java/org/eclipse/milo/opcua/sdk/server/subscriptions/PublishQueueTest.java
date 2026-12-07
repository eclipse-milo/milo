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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue.PendingPublish;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.SecureChannel;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.junit.jupiter.api.Test;

class PublishQueueTest {

  // PublishQueue hands a queued Publish request to a waiting Subscription on the server's
  // executor. A hand-off the executor rejected was lost: the request was already off the queue,
  // so it was never answered.
  @Test
  void rejectedHandOffStillReachesTheSubscription() throws Exception {
    ExecutorService executor = mock(ExecutorService.class);
    doThrow(new RejectedExecutionException("saturated")).when(executor).execute(any());

    var queue = new PublishQueue(executor);

    var requestHeader =
        new RequestHeader(NodeId.NULL_VALUE, DateTime.now(), uint(1), uint(0), null, uint(0), null);
    var pending =
        new PendingPublish(
            mock(ServiceRequestContext.class),
            new PublishRequest(requestHeader, null),
            new StatusCode[0]);
    queue.addRequest(pending);

    var thread = new CompletableFuture<String>();
    Subscription subscription = mock(Subscription.class);
    when(subscription.getId()).thenReturn(uint(1));
    doAnswer(invocation -> thread.complete(Thread.currentThread().getName()))
        .when(subscription)
        .onPublish(pending);

    queue.addSubscription(subscription);

    String name = thread.get(5, TimeUnit.SECONDS);
    assertTrue(name.startsWith("milo-rejected-execution-fallback"), "ran on " + name);
  }

  // A request queued while the Session was on one SecureChannel must not be handed to a
  // Subscription after ActivateSession moved the Session to another one.
  @Test
  void requestQueuedBeforeTheSessionMovedIsRejected() throws Exception {
    var channelId = new AtomicLong(1);
    var queue = new PublishQueue(mock(ExecutorService.class), () -> 100, channelId::get);

    PendingPublish pending = newPendingPublish(1, 1);
    queue.addRequest(pending);
    assertEquals(1, queue.size());

    channelId.set(2);

    assertNull(queue.poll());
    assertEquals(0, queue.size());
    assertFailedWith(StatusCodes.Bad_SecureChannelClosed, pending);
  }

  // addRequest hands a request to a waiting Subscription on the executor. The Session can move to
  // another SecureChannel before that task runs; the request must be rejected when it runs, not
  // consume a notification meant for the new channel.
  @Test
  void dispatchedRequestIsRejectedIfTheSessionMovedBeforeItRuns() throws Exception {
    var channelId = new AtomicLong(1);
    var tasks = new ArrayList<Runnable>();

    ExecutorService executor = mock(ExecutorService.class);
    doAnswer(
            invocation -> {
              tasks.add(invocation.getArgument(0));
              return null;
            })
        .when(executor)
        .execute(any());

    var queue = new PublishQueue(executor, () -> 100, channelId::get);

    Subscription subscription = mock(Subscription.class);
    when(subscription.getId()).thenReturn(uint(1));
    queue.addSubscription(subscription);

    PendingPublish pending = newPendingPublish(2, 1);
    queue.addRequest(pending);
    assertEquals(1, tasks.size());

    channelId.set(2);
    tasks.get(0).run();

    verify(subscription, never()).onPublish(pending);
    assertFailedWith(StatusCodes.Bad_SecureChannelClosed, pending);
  }

  private static void assertFailedWith(long statusCode, PendingPublish pending) throws Exception {
    ExecutionException e =
        assertThrows(
            ExecutionException.class, () -> pending.responseFuture.get(1, TimeUnit.SECONDS));

    UaException cause = assertInstanceOf(UaException.class, e.getCause());

    assertEquals(statusCode, cause.getStatusCode().getValue());
  }

  private static PendingPublish newPendingPublish(long requestHandle, long channelId) {
    SecureChannel secureChannel = mock(SecureChannel.class);
    when(secureChannel.getChannelId()).thenReturn(channelId);

    ServiceRequestContext context = mock(ServiceRequestContext.class);
    when(context.getSecureChannel()).thenReturn(secureChannel);

    var requestHeader =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(requestHandle), uint(0), null, uint(0), null);

    return new PendingPublish(context, new PublishRequest(requestHeader, null), new StatusCode[0]);
  }
}
