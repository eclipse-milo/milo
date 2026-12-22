/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.tcp;

import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.ipfilter.AbstractRemoteAddressFilter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.LinkedList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

/**
 * A shared, stack-wide, one-per-application-regardless-of-how-many-server-instances-you-have
 * handler that is added to the beginning of every server pipeline to handle rate limiting and
 * connection limits.
 *
 * <p>Any configuration changes must be made before an {@link OpcTcpServerTransport} is bound the
 * first time, application-wide. Once the instance has been created further configuration changes
 * will have no effect.
 */
@ChannelHandler.Sharable
public class RateLimitingHandler extends AbstractRemoteAddressFilter<InetSocketAddress> {

  /** Cumulative count of all connection rejections for the lifetime of the stack. */
  @SuppressWarnings("WeakerAccess")
  public static final AtomicLong CUMULATIVE_CONNECTIONS_REJECTED = new AtomicLong(0L);

  /**
   * Get the shared {@link RateLimitingHandler} instance.
   *
   * <p>The values of {@link Stack.ConnectionLimits#RATE_LIMIT_ENABLED}, {@link
   * Stack.ConnectionLimits#RATE_LIMIT_MAX_ATTEMPTS}, {@link
   * Stack.ConnectionLimits#RATE_LIMIT_WINDOW_MS}, {@link
   * Stack.ConnectionLimits#RATE_LIMIT_MAX_CONNECTIONS}, and {@link
   * Stack.ConnectionLimits#RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS} will be locked in whenever the
   * first invocation of this method occurs. Those fields start from system properties; see {@link
   * Stack.ConnectionLimits}.
   *
   * @return the shared {@link RateLimitingHandler} instance.
   */
  public static RateLimitingHandler getInstance() {
    return InstanceHolder.INSTANCE;
  }

  private static class InstanceHolder {

    private static final RateLimitingHandler INSTANCE =
        new RateLimitingHandler(
            Stack.ConnectionLimits.RATE_LIMIT_ENABLED,
            Stack.ConnectionLimits.RATE_LIMIT_MAX_ATTEMPTS,
            Stack.ConnectionLimits.RATE_LIMIT_WINDOW_MS,
            Stack.ConnectionLimits.RATE_LIMIT_MAX_CONNECTIONS,
            Stack.ConnectionLimits.RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS);
  }

  private final Logger logger = LoggerFactory.getLogger(getClass());
  private final ConcurrentMap<InetAddress, LinkedList<Long>> timestamps = new ConcurrentHashMap<>();

  private final boolean enabled;
  private final int maxAttempts;
  private final int rateLimitWindowMs;
  private final int maxConnections;
  private final int maxConnectionsPerAddress;

  private final ConcurrentMap<InetAddress, Integer> connections = new ConcurrentHashMap<>();

  /**
   * The total number of live connections, tracked alongside {@link #connections} because adding up
   * its values is O(distinct addresses) on a path that now runs for every inbound connection.
   */
  private final AtomicInteger totalConnections = new AtomicInteger(0);

  private RateLimitingHandler(
      boolean enabled,
      int maxAttempts,
      int rateLimitWindowMs,
      int maxConnections,
      int maxConnectionsPerAddress) {

    this.enabled = enabled;
    this.maxAttempts = maxAttempts;
    this.rateLimitWindowMs = rateLimitWindowMs;
    this.maxConnections = maxConnections;
    this.maxConnectionsPerAddress = maxConnectionsPerAddress;

    // A support log should be able to confirm limits that were changed with system properties.
    Level level = anyLimitPropertySet() ? Level.INFO : Level.DEBUG;

    logger
        .atLevel(level)
        .log(
            "enabled={}, maxAttempts={}, rateLimitWindowMs={}, maxConnections={},"
                + " maxConnectionsPerAddress={}",
            enabled,
            maxAttempts,
            rateLimitWindowMs,
            maxConnections,
            maxConnectionsPerAddress);
  }

  private static boolean anyLimitPropertySet() {
    return Stream.of(
            Stack.ConnectionLimits.RATE_LIMIT_ENABLED_PROPERTY,
            Stack.ConnectionLimits.RATE_LIMIT_MAX_ATTEMPTS_PROPERTY,
            Stack.ConnectionLimits.RATE_LIMIT_WINDOW_MS_PROPERTY,
            Stack.ConnectionLimits.RATE_LIMIT_MAX_CONNECTIONS_PROPERTY,
            Stack.ConnectionLimits.RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS_PROPERTY)
        .anyMatch(name -> System.getProperty(name) != null);
  }

  @Override
  protected synchronized boolean accept(ChannelHandlerContext ctx, InetSocketAddress isa) {
    final InetAddress address = isa.getAddress();

    if (!enabled || address.isLoopbackAddress()) {
      return true;
    }

    int connectionsTotal = totalConnections.get();
    int connectionsFromAddress = connections.getOrDefault(address, 0);

    // Checked for every connection, and before anything is recorded for the address: a rejected
    // connection never reaches channelAccepted(), so nothing would remove its timestamps entry.
    if (connectionsTotal >= maxConnections || connectionsFromAddress >= maxConnectionsPerAddress) {
      logger.debug(
          "Rejecting connection from {}. connectionsTotal={}, connectionsFromAddress={}",
          isa,
          connectionsTotal,
          connectionsFromAddress);

      long cumulativeConnectionsRejected = CUMULATIVE_CONNECTIONS_REJECTED.incrementAndGet();
      logger.debug("cumulativeConnectionsRejected={}", cumulativeConnectionsRejected);

      return false;
    }

    LinkedList<Long> attempts = timestamps.computeIfAbsent(address, ia -> new LinkedList<>());

    long now = System.currentTimeMillis();

    if (attempts.size() >= maxAttempts) {
      // count the number of previous connections from this address
      // that have occurred within the rate limit window.
      int attemptsInWindow = 0;
      for (Long ts : attempts) {
        if (now - ts < rateLimitWindowMs) {
          attemptsInWindow++;
        }
      }

      attempts.addLast(now);
      while (attempts.size() > maxAttempts) {
        attempts.removeFirst();
      }

      boolean accept = attemptsInWindow < maxAttempts;

      if (accept) {
        admit(address);

        logger.debug(
            "Accepting connection from {}. window={}ms, attemptsInWindow={},"
                + " connectionsTotal={}, connectionsFromAddress={}",
            isa,
            rateLimitWindowMs,
            attemptsInWindow,
            connectionsTotal,
            connectionsFromAddress);
      } else {
        logger.debug(
            "Rejecting connection from {}. window={}ms, attemptsInWindow={},"
                + " connectionsTotal={}, connectionsFromAddress={}",
            isa,
            rateLimitWindowMs,
            attemptsInWindow,
            connectionsTotal,
            connectionsFromAddress);

        long cumulativeConnectionsRejected = CUMULATIVE_CONNECTIONS_REJECTED.incrementAndGet();
        logger.debug("cumulativeConnectionsRejected={}", cumulativeConnectionsRejected);
      }

      return accept;
    } else {
      attempts.addLast(now);
      admit(address);

      return true;
    }
  }

  /**
   * Records the connection while {@link #accept} still holds the lock, so that the checks above and
   * this reservation cannot interleave with another admission. Netty calls {@link #channelAccepted}
   * immediately after {@link #accept} returns true, and that is where the connection is released
   * again.
   */
  private void admit(InetAddress address) {
    connections.merge(address, 1, Integer::sum);
    totalConnections.incrementAndGet();
  }

  @Override
  protected void channelAccepted(ChannelHandlerContext ctx, InetSocketAddress remoteAddress) {
    final InetAddress address = remoteAddress.getAddress();

    if (!enabled || address.isLoopbackAddress()) {
      return;
    }

    ctx.channel().closeFuture().addListener(new ChannelCloseListener(address, ctx));
  }

  private class ChannelCloseListener implements ChannelFutureListener {

    private final InetAddress address;
    private final ChannelHandlerContext ctx;

    private ChannelCloseListener(InetAddress address, ChannelHandlerContext ctx) {
      this.address = address;
      this.ctx = ctx;
    }

    @Override
    public void operationComplete(ChannelFuture channelFuture) {
      // Every connection with this listener was counted by admit(), so there is one to take off.
      connections.computeIfPresent(address, (a, count) -> count == 1 ? null : count - 1);
      totalConnections.decrementAndGet();

      if (connections.getOrDefault(address, 0) == 0) {
        logger.debug("Scheduling timestamp removal for {}", address);

        ctx.executor()
            .schedule(
                () -> {
                  // If there's still no connections from the remote address after the rate limit
                  // window remove the timestamps.
                  // Removing them before the window elapses would allow a remote address to
                  // connect/disconnect at an effectively unlimited rate.

                  if (connections.getOrDefault(address, 0) == 0) {
                    timestamps.remove(address);
                    logger.debug("Removed timestamps for {}", address);
                  }
                },
                rateLimitWindowMs,
                TimeUnit.MILLISECONDS);
      }
    }
  }
}
