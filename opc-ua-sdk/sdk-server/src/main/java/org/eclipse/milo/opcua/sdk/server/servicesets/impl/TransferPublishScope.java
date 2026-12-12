/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.servicesets.impl;

import java.util.ArrayList;
import java.util.List;
import org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.jspecify.annotations.Nullable;

/** Defers the former Session's Publish callbacks until the transfer releases the Subscription. */
public final class TransferPublishScope implements AutoCloseable {

  private static final ThreadLocal<@Nullable TransferPublishScope> CURRENT = new ThreadLocal<>();

  private final @Nullable TransferPublishScope previous = CURRENT.get();
  private final PublishQueue queue;
  private final Subscription subscription;
  private final List<Runnable> completions = new ArrayList<>(2);

  TransferPublishScope(PublishQueue queue, Subscription subscription) {
    this.queue = queue;
    this.subscription = subscription;
    CURRENT.set(this);
  }

  /** Run the completion immediately unless this transfer owns both the queue and Subscription. */
  public static void afterTransfer(
      PublishQueue queue, Subscription subscription, Runnable completion) {
    TransferPublishScope owner = outermost(queue, subscription);

    if (owner == null) {
      completion.run();
    } else {
      owner.completions.add(completion);
    }
  }

  /**
   * Whether a transfer on this thread defers the completions that {@code queue} produces for {@code
   * subscription}, so that {@link #afterTransfer} holds them back instead of running them.
   */
  public static boolean isOpenFor(PublishQueue queue, Subscription subscription) {
    return outermost(queue, subscription) != null;
  }

  /**
   * Whether a transfer on this thread has yet to finish with {@code subscription}: it holds the
   * Subscription's lock, or is about to take it, and its move may be under way. The callbacks that
   * {@link #afterTransfer} held back run once that transfer is over.
   */
  static boolean isOpenFor(Subscription subscription) {
    for (TransferPublishScope scope = CURRENT.get(); scope != null; scope = scope.previous) {
      if (scope.subscription == subscription) {
        return true;
      }
    }

    return false;
  }

  private static @Nullable TransferPublishScope outermost(
      PublishQueue queue, Subscription subscription) {

    // A nested transfer can still be inside an outer synchronized block for the same
    // Subscription. Deliver after the outermost matching transfer releases its lock.
    TransferPublishScope owner = null;
    for (TransferPublishScope scope = CURRENT.get(); scope != null; scope = scope.previous) {
      if (scope.queue == queue && scope.subscription == subscription) {
        owner = scope;
      }
    }

    return owner;
  }

  @Override
  public void close() {
    if (previous == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(previous);
    }

    // A callback can initiate another transfer, or throw before later responses are sent.
    RuntimeException failure = null;
    for (Runnable completion : completions) {
      try {
        completion.run();
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else if (failure != e) {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }
}
