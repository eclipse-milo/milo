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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SerialExecutorTest {

  // A transport thread can run several callbacks in succession. An interrupt from one must
  // reach the transport again without making the next callback abort an interruptible operation.
  @Test
  void keepsAnInterruptForTheWorkerAndOutOfTheNextCallback() {
    var work = new ArrayDeque<Runnable>();
    var executor =
        new SerialExecutor(batch -> {
          // A handoff to the next batch can consume the worker's interrupt too.
          Thread.interrupted();
          work.add(batch);
        });
    var events = new ArrayList<String>();

    executor.execute(() -> {
      events.add("first");
      Thread.currentThread().interrupt();
    });
    executor.execute(() -> events.add(Thread.interrupted() ? "interrupted" : "second"));
    executor.execute(() -> events.add(Thread.interrupted() ? "interrupted" : "third"));

    boolean interrupted;
    try {
      while (!work.isEmpty()) {
        work.remove().run();
      }
    } finally {
      interrupted = Thread.interrupted();
    }

    assertEquals(List.of("first", "second", "third"), events);
    assertTrue(interrupted);
  }
}
