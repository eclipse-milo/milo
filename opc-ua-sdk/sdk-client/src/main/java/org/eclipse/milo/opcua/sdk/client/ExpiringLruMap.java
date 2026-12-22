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

import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * A map with a limit on the number of its entries and on their age. Beyond the first limit, the
 * least recently used entry goes.
 */
final class ExpiringLruMap<K, V> {

  // Both maps have the same keys, each with the next one to remove in front.
  private final LinkedHashMap<K, V> valuesByLastUse = new LinkedHashMap<>(16, 0.75f, true);
  private final LinkedHashMap<K, Long> writeTimes = new LinkedHashMap<>();

  private final long maximumSize;
  private final long expireAfterNanos;
  private final LongSupplier nanoTime;

  ExpiringLruMap(long maximumSize, Duration expireAfterWrite, LongSupplier nanoTime) {
    if (maximumSize < 0) {
      throw new IllegalArgumentException("maximumSize: " + maximumSize);
    }
    if (expireAfterWrite.isNegative()) {
      throw new IllegalArgumentException("expireAfterWrite: " + expireAfterWrite);
    }

    this.maximumSize = maximumSize;
    this.nanoTime = nanoTime;

    // Duration.toNanos() would fail for a duration of more than 292 years, such as FOREVER.
    this.expireAfterNanos = TimeUnit.NANOSECONDS.convert(expireAfterWrite);
  }

  synchronized @Nullable V get(K key) {
    removeExpired();

    return valuesByLastUse.get(key);
  }

  synchronized void put(K key, V value) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");

    // A new value for a key that is present would keep its old place among the write times.
    remove(key);

    valuesByLastUse.put(key, value);
    writeTimes.put(key, nanoTime.getAsLong());

    // Expired entries go first, so that they don't take the room of one that is still good.
    removeExpired();
    if (valuesByLastUse.size() > maximumSize) {
      remove(valuesByLastUse.keySet().iterator().next());
    }
  }

  synchronized void remove(K key) {
    valuesByLastUse.remove(key);
    writeTimes.remove(key);
  }

  private void removeExpired() {
    long now = nanoTime.getAsLong();

    Iterator<Map.Entry<K, Long>> oldestFirst = writeTimes.entrySet().iterator();
    while (oldestFirst.hasNext()) {
      Map.Entry<K, Long> oldest = oldestFirst.next();

      if (now - oldest.getValue() < expireAfterNanos) {
        break;
      }

      valuesByLastUse.remove(oldest.getKey());
      oldestFirst.remove();
    }
  }
}
