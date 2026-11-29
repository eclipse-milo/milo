/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.tcp;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.transport.CoalescingFlushHandler;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerHelloHandler;

/**
 * Installs the server-side UA-TCP UASC pipeline on accepted or already-connected channels.
 *
 * <p>Passive listeners use the same rate limiting and passive {@code Hello} deadline that {@link
 * OpcTcpServerTransport} has always applied. Reverse connectors use the reverse path after they
 * open an outbound socket and send {@code ReverseHello}; from that point the peer may hold the
 * spare socket until it sends {@code Hello} and the channel rejoins the existing server
 * SecureChannel flow.
 */
final class OpcTcpServerChannelInitializer {

  // Matches UascServerHelloHandler.REVERSE_CONNECT_KEY across the tcp/uasc package boundary
  // without widening UascServerHelloHandler's public API.
  private static final AttributeKey<Boolean> REVERSE_CONNECT_KEY =
      AttributeKey.valueOf("org.eclipse.milo.opcua.stack.transport.server.reverse-connect");

  private OpcTcpServerChannelInitializer() {}

  /**
   * Initializes a child channel accepted by a passive TCP listener.
   *
   * <p>This path preserves listener behavior by installing inbound rate limiting, the normal {@link
   * UascServerHelloHandler}, and the configured pipeline customizer.
   */
  static void initializePassiveChannel(
      Channel channel,
      OpcTcpServerTransportConfig config,
      ServerApplicationContext applicationContext) {

    channel.pipeline().addLast(RateLimitingHandler.getInstance());
    initializeHelloChannel(channel, config, applicationContext);
  }

  /**
   * Initializes a server-owned outbound channel after {@code ReverseHello} has been sent.
   *
   * <p>Inbound rate limiting and the passive {@code Hello} deadline are intentionally skipped. The
   * server initiated this socket toward a configured client listener, and OPC 10000-6 §7.1.3 Table
   * 78 allows the client to save the socket after {@code ReverseHello} for future use without
   * sending {@code Hello} immediately. Once the client sends {@code Hello}, the server enforces the
   * initial {@code OpenSecureChannel} negotiation deadline on the channel.
   */
  static void initializeReverseChannel(
      Channel channel,
      OpcTcpServerTransportConfig config,
      ServerApplicationContext applicationContext) {

    channel.attr(REVERSE_CONNECT_KEY).set(Boolean.TRUE);
    initializeHelloChannel(channel, config, applicationContext);
  }

  private static void initializeHelloChannel(
      Channel channel,
      OpcTcpServerTransportConfig config,
      ServerApplicationContext applicationContext) {

    channel.pipeline().addLast(new CoalescingFlushHandler());
    channel
        .pipeline()
        .addLast(
            new UascServerHelloHandler(
                config, applicationContext, TransportProfile.TCP_UASC_UABINARY));

    config.getChannelPipelineCustomizer().accept(channel.pipeline());
  }
}
