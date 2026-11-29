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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue.PendingPublish;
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
}
