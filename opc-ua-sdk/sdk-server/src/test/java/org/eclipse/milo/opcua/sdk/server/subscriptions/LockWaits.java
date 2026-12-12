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

import static org.junit.jupiter.api.Assertions.fail;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.TimeUnit;

/** Lets a test stop a thread at a lock the test holds, to run another step while it waits. */
final class LockWaits {

  private LockWaits() {}

  /**
   * Wait until {@code thread} is blocked entering a {@code synchronized} block on {@code monitor}.
   *
   * <p>Fails if the thread ends first, or is not blocked on {@code monitor} within 10 seconds. A
   * thread blocked on any other lock doesn't count: the test would go on without the interleaving
   * it was written for.
   *
   * @param thread the thread to wait for.
   * @param monitor the object whose lock the caller holds.
   */
  static void awaitBlockedOn(Thread thread, Object monitor) {
    // The format ThreadInfo.getLockName() documents.
    String lockName =
        monitor.getClass().getName() + '@' + Integer.toHexString(System.identityHashCode(monitor));

    ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

    while (true) {
      ThreadInfo info = threads.getThreadInfo(thread.getId());

      if (info != null
          && info.getThreadState() == Thread.State.BLOCKED
          && lockName.equals(info.getLockName())) {

        return;
      }

      if (!thread.isAlive() || System.nanoTime() - deadline > 0) {
        fail(thread.getName() + " was not blocked on " + lockName + ": " + info);
      }

      Thread.onSpinWait();
    }
  }
}
