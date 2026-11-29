/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.reverse;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Runtime control handle for one server-side Reverse Connect target.
 *
 * <p>Handles are returned when a target is registered with the server. Each operation addresses the
 * target by its stable id and returns a future, completed on the server executor with the resulting
 * runtime snapshot once the manager has applied the change; {@link #snapshot()} then returns that
 * snapshot or a later one.
 *
 * <pre>{@code
 * ReverseConnectTargetHandle handle = server.addReverseConnectTarget(target);
 * try {
 *   handle.trigger().get();
 * } finally {
 *   handle.remove().get();
 * }
 * }</pre>
 */
public final class ReverseConnectTargetHandle {

  private final ReverseConnectTargetManager manager;
  private final UUID targetId;

  ReverseConnectTargetHandle(ReverseConnectTargetManager manager, UUID targetId) {
    this.manager = manager;
    this.targetId = targetId;
  }

  /**
   * Get the id of the target controlled by this handle.
   *
   * @return the target id.
   */
  public UUID getTargetId() {
    return targetId;
  }

  /**
   * Get the current runtime snapshot for the target.
   *
   * @return the current snapshot, or {@link Optional#empty()} if the target has been removed.
   */
  public Optional<ReverseConnectTargetSnapshot> snapshot() {
    return manager.snapshot(targetId);
  }

  /**
   * Pause the target: cancel a pending dial and close the sockets the client has not yet sent
   * {@code Hello} on.
   *
   * <p>Sockets already handed to the server's SecureChannel path remain open; pausing only stops
   * the target from dialing.
   *
   * @return a future completed with the updated snapshot once the manager has applied the pause and
   *     published that snapshot, or failed if the target has been removed.
   */
  public CompletableFuture<ReverseConnectTargetSnapshot> pause() {
    return manager.pause(targetId);
  }

  /**
   * Resume the target and dial it if the server is running.
   *
   * @return a future completed with the updated snapshot once the manager has applied the request
   *     and published that snapshot, or failed if the target has been removed or cannot be
   *     scheduled.
   */
  public CompletableFuture<ReverseConnectTargetSnapshot> resume() {
    return manager.resume(targetId);
  }

  /**
   * Request an immediate dial for the target when it is schedulable.
   *
   * <p>A dial cancels a pending retry delay. The request is ignored when the target is disabled,
   * paused, the server is stopped, or one of the target's sockets has not yet completed its first
   * {@code OpenSecureChannel}.
   *
   * @return a future completed with the updated snapshot once the manager has applied the request
   *     and published that snapshot, or failed if the target has been removed or cannot be
   *     scheduled.
   */
  public CompletableFuture<ReverseConnectTargetSnapshot> trigger() {
    return manager.trigger(targetId);
  }

  /**
   * Remove the target and close every socket it owns.
   *
   * <p>Removal cancels a pending dial and closes the target's sockets, including those already
   * handed to the server's SecureChannel path. Removing the target again while its sockets are
   * closing joins the removal.
   *
   * @return a future completed with the final snapshot once the target's sockets have closed, or
   *     failed if the target's removal has already finished.
   */
  public CompletableFuture<ReverseConnectTargetSnapshot> remove() {
    return manager.remove(targetId);
  }
}
