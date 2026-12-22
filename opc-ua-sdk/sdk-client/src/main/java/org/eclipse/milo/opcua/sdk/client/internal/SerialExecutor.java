/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.internal;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.eclipse.milo.opcua.stack.core.util.TaskQueue;

/** Runs callbacks one at a time in submission order on the transport's executor. */
public final class SerialExecutor implements Executor {

  private final TaskQueue queue;

  public SerialExecutor(Executor executor) {
    // A worker can hand its next batch back to an executor that consumes interrupts.
    queue = new TaskQueue(batch -> runWithClearInterrupt(() -> executor.execute(batch)));
  }

  @Override
  public void execute(Runnable command) {
    Objects.requireNonNull(command, "command");

    if (!queue.execute(() -> runWithClearInterrupt(command))) {
      throw new RejectedExecutionException("callback queue is full or shut down");
    }
  }

  private static void runWithClearInterrupt(Runnable command) {
    // The worker may run several callbacks on the same thread. Keep an earlier interrupt for
    // the executor, but let this callback start with a clear interrupt status.
    boolean interrupted = Thread.interrupted();
    try {
      command.run();
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
