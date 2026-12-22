/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;

/**
 * Server-wide listener for the lifecycle of Subscriptions.
 *
 * <p>The SDK notifies these listeners synchronously, on the thread that makes the change, so a
 * listener that keeps its own view of the Subscriptions is current by the time a service call
 * returns. Register with {@link OpcUaServer#addSubscriptionListener}.
 *
 * <p>A Subscription that moves to another Session (Part 4 §5.14.7) is reported as deleted and then
 * as created. Its {@link Subscription#getSession()} already returns the new Session in both. If its
 * old Session has closed without deleting it, it is only reported as created, for the second time.
 * A listener that keeps a view should therefore go by {@link Subscription#getId()} and not count.
 *
 * <p>Several threads can call a listener at the same time, for different Subscriptions. Most calls
 * are made while holding the Subscription's monitor, so a listener must not wait for another thread
 * that uses the Subscription.
 *
 * <p>A listener should not create or delete Subscriptions itself. The listeners after it would hear
 * of that second change before the first one, such as a deletion before the creation.
 *
 * <p>Listeners should return quickly and must not throw; an exception is logged and affects neither
 * the service call nor the other listeners.
 */
public interface SubscriptionListener {

  /**
   * A Subscription has been created, or has joined another Session.
   *
   * @param subscription the {@link Subscription}.
   */
  default void onSubscriptionCreated(Subscription subscription) {}

  /**
   * A Subscription has been deleted, has expired, or has left its Session for another one.
   *
   * @param subscription the {@link Subscription}.
   */
  default void onSubscriptionDeleted(Subscription subscription) {}
}
