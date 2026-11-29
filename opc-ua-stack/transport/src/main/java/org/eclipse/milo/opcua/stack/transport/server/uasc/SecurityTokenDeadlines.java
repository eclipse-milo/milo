/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.uasc;

import java.util.concurrent.TimeUnit;

/**
 * When the current and previous SecurityTokens of a server's SecureChannel expire.
 *
 * <p>A token expires its revised lifetime after the server issued it, even once a Renew has issued
 * a newer one. Deadlines are kept on the monotonic clock, so a change to the system clock neither
 * expires a token early nor keeps it valid.
 *
 * <p>Not thread-safe: the channel's handlers use it only on the channel's event loop.
 */
final class SecurityTokenDeadlines {

  private long currentTokenId = -1L;
  private long currentDeadline;

  private long previousTokenId = -1L;
  private long previousDeadline;

  /**
   * Records a token the server has just issued, which makes the current token the previous one.
   *
   * @param tokenId the id of the issued token.
   * @param lifetimeMillis the token's revised lifetime, in milliseconds.
   */
  void tokenIssued(long tokenId, long lifetimeMillis) {
    previousTokenId = currentTokenId;
    previousDeadline = currentDeadline;

    currentTokenId = tokenId;
    currentDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lifetimeMillis);
  }

  /**
   * Returns whether the current or previous token with {@code tokenId} has expired.
   *
   * @param tokenId the TokenId from a symmetric security header.
   * @return {@code true} if {@code tokenId} names the current or previous token and its lifetime
   *     has passed; {@code false} for a valid token or an id that names neither.
   */
  boolean isExpired(long tokenId) {
    long deadline;

    if (tokenId == currentTokenId) {
      deadline = currentDeadline;
    } else if (tokenId == previousTokenId) {
      deadline = previousDeadline;
    } else {
      return false;
    }

    return System.nanoTime() - deadline > 0;
  }
}
