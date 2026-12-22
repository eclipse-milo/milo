/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The limits of {@link NodeCache}. Without them a client keeps stale Nodes, or every Node. */
class ExpiringLruMapTest {

  private final AtomicLong nanoTime = new AtomicLong();

  private final ExpiringLruMap<String, Integer> map =
      new ExpiringLruMap<>(2, Duration.ofNanos(10), nanoTime::get);

  /** Dropping the oldest entry instead would drop the Nodes that a client uses all the time. */
  @Test
  void theLeastRecentlyUsedEntryGoesFirst() {
    map.put("a", 1);
    map.put("b", 2);
    map.get("a");
    map.put("c", 3);

    assertEquals(1, map.get("a"));
    assertNull(map.get("b"));
    assertEquals(3, map.get("c"));
  }

  /** Reading a Node must not keep it: its attributes may have changed on the server. */
  @Test
  void anEntryExpiresHoweverOftenItIsRead() {
    map.put("a", 1);

    nanoTime.set(9);
    assertEquals(1, map.get("a"));

    nanoTime.set(10);
    assertNull(map.get("a"));
  }

  /**
   * The entry written first is not always the one used least recently. Looking only at the latter
   * would return an expired Node, or drop a good one to make room beside it.
   */
  @Test
  void anExpiredEntryGoesBeforeALessRecentlyUsedOne() {
    map.put("a", 1);
    nanoTime.set(5);
    map.put("b", 2);
    map.get("a");

    nanoTime.set(10);
    map.put("c", 3);

    assertNull(map.get("a"));
    assertEquals(2, map.get("b"));
    assertEquals(3, map.get("c"));
  }

  /** FOREVER is how a caller turns the age limit off, and Duration.toNanos() fails for it. */
  @Test
  void anEntryCanBeKeptForever() {
    var forever =
        new ExpiringLruMap<String, Integer>(2, ChronoUnit.FOREVER.getDuration(), nanoTime::get);
    forever.put("a", 1);

    nanoTime.set(Long.MAX_VALUE - 1);
    assertEquals(1, forever.get("a"));
  }
}
