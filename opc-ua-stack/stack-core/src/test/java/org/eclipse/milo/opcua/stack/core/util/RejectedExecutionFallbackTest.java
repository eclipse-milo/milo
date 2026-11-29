/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RejectedExecutionFallbackTest {

  // Fallback threads are shared by every application in the JVM and kept for reuse. A thread made
  // while one application's task was handed off inherited that thread's inheritable thread-locals
  // and its context class loader, and carried them into other applications' callbacks.
  @Test
  void fallbackThreadsInheritNoContextFromTheThreadThatMadeThem() throws Exception {
    Executor rejecting =
        task -> {
          throw new RejectedExecutionException("saturated");
        };

    var marker = new InheritableThreadLocal<String>();
    ClassLoader original = Thread.currentThread().getContextClassLoader();
    ClassLoader applicationLoader = new ClassLoader(original) {};

    // More tasks running at once than any earlier test left idle threads for, so the pool makes
    // new threads here, while this thread carries the marker and the application's class loader.
    int tasks = 16;
    var started = new CountDownLatch(tasks);
    var release = new CountDownLatch(1);
    var seen = new ArrayList<CompletableFuture<String>>();

    marker.set("application A");
    Thread.currentThread().setContextClassLoader(applicationLoader);
    try {
      for (int i = 0; i < tasks; i++) {
        var observed = new CompletableFuture<String>();
        seen.add(observed);
        RejectedExecutionFallback.execute(
            rejecting,
            () -> {
              boolean miloLoader =
                  Thread.currentThread().getContextClassLoader()
                      == RejectedExecutionFallback.class.getClassLoader();
              observed.complete("marker=" + marker.get() + ", milo loader=" + miloLoader);
              started.countDown();
              awaitQuietly(release);
            });
      }
      assertTrue(started.await(5, TimeUnit.SECONDS), "fallback tasks did not start");
    } finally {
      release.countDown();
      marker.remove();
      Thread.currentThread().setContextClassLoader(original);
    }

    List<String> expected = new ArrayList<>();
    List<String> actual = new ArrayList<>();
    for (CompletableFuture<String> observed : seen) {
      expected.add("marker=null, milo loader=true");
      actual.add(observed.get(5, TimeUnit.SECONDS));
    }
    assertEquals(expected, actual);
  }

  // The executor wrap() returns must refuse a null task where it is given, as any Executor does. A
  // queueing executor used to accept the null wrapped for it, and its worker failed later instead.
  @Test
  void wrappedExecutorRefusesANullTask() {
    var queued = new ArrayList<Runnable>();
    Executor wrapped = RejectedExecutionFallback.wrap(queued::add);

    assertThrows(NullPointerException.class, () -> wrapped.execute(null));
    assertTrue(queued.isEmpty(), "nothing must reach the executor");
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
