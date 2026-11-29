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

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerConfig;

public class OpcTcpServerTransportConfigBuilder {

  private EventLoopGroup eventLoop;
  private UInteger helloDeadline = uint(10_000);
  private UInteger openSecureChannelDeadline =
      UascServerConfig.DEFAULT_OPEN_SECURE_CHANNEL_DEADLINE;
  private UInteger minimumSecureChannelLifetime = uint(60_000);
  private UInteger maximumSecureChannelLifetime = uint(60_000 * 60 * 24);
  private Consumer<ServerBootstrap> bootstrapCustomizer = b -> {};
  private Consumer<Bootstrap> reverseConnectBootstrapCustomizer = b -> {};
  private Consumer<ChannelPipeline> channelPipelineCustomizer = p -> {};

  public OpcTcpServerTransportConfigBuilder setEventLoop(EventLoopGroup eventLoop) {
    this.eventLoop = eventLoop;
    return this;
  }

  /**
   * Set a {@link Consumer} that will be given a chance to customize the {@link Bootstrap} used by
   * this transport.
   *
   * @param bootstrapCustomizer a {@link Consumer} that will be given a chance to customize the
   *     {@link ServerBootstrap} used by this transport.
   * @return this {@link OpcTcpServerTransportConfigBuilder}.
   */
  public OpcTcpServerTransportConfigBuilder setBootstrapCustomizer(
      Consumer<ServerBootstrap> bootstrapCustomizer) {

    this.bootstrapCustomizer = bootstrapCustomizer;
    return this;
  }

  /**
   * Set a {@link Consumer} that will be given a chance to customize the outbound {@link Bootstrap}
   * used by internal reverse-connect attempts.
   *
   * @param reverseConnectBootstrapCustomizer a {@link Consumer} that will customize the outbound
   *     {@link Bootstrap}.
   * @return this {@link OpcTcpServerTransportConfigBuilder}.
   */
  public OpcTcpServerTransportConfigBuilder setReverseConnectBootstrapCustomizer(
      Consumer<Bootstrap> reverseConnectBootstrapCustomizer) {

    this.reverseConnectBootstrapCustomizer = reverseConnectBootstrapCustomizer;
    return this;
  }

  /**
   * Set a {@link Consumer} that will be given a chance to customize the {@link ChannelPipeline}
   * used by this transport.
   *
   * @param channelPipelineCustomizer a {@link Consumer} that will be given a chance to customize
   *     the {@link ChannelPipeline} used by this transport.
   * @return this {@link OpcTcpServerTransportConfigBuilder}.
   */
  public OpcTcpServerTransportConfigBuilder setChannelPipelineCustomizer(
      Consumer<ChannelPipeline> channelPipelineCustomizer) {

    this.channelPipelineCustomizer = channelPipelineCustomizer;
    return this;
  }

  public OpcTcpServerTransportConfigBuilder setHelloDeadline(UInteger helloDeadline) {
    this.helloDeadline = helloDeadline;
    return this;
  }

  /**
   * Set the deadline, in milliseconds, for the initial {@code OpenSecureChannel} handshake to
   * complete after {@code Hello} on a server-initiated reverse-connect channel.
   *
   * @param openSecureChannelDeadline the negotiation deadline, in milliseconds; must be greater
   *     than zero.
   * @return this {@link OpcTcpServerTransportConfigBuilder}.
   * @throws IllegalArgumentException if {@code openSecureChannelDeadline} is zero.
   */
  public OpcTcpServerTransportConfigBuilder setOpenSecureChannelDeadline(
      UInteger openSecureChannelDeadline) {

    requireNonNull(openSecureChannelDeadline, "openSecureChannelDeadline");
    if (openSecureChannelDeadline.longValue() <= 0L) {
      throw new IllegalArgumentException("openSecureChannelDeadline must be greater than 0");
    }
    this.openSecureChannelDeadline = openSecureChannelDeadline;
    return this;
  }

  public OpcTcpServerTransportConfigBuilder setMinimumSecureChannelLifetime(
      UInteger minimumSecureChannelLifetime) {
    this.minimumSecureChannelLifetime = minimumSecureChannelLifetime;
    return this;
  }

  public OpcTcpServerTransportConfigBuilder setMaximumSecureChannelLifetime(
      UInteger maximumSecureChannelLifetime) {
    this.maximumSecureChannelLifetime = maximumSecureChannelLifetime;
    return this;
  }

  public OpcTcpServerTransportConfig build() {
    if (eventLoop == null) {
      eventLoop = Stack.sharedEventLoop();
    }

    return new OpcTcpServerTransportConfigImpl(
        eventLoop,
        bootstrapCustomizer,
        reverseConnectBootstrapCustomizer,
        channelPipelineCustomizer,
        helloDeadline,
        openSecureChannelDeadline,
        minimumSecureChannelLifetime,
        maximumSecureChannelLifetime);
  }

  static class OpcTcpServerTransportConfigImpl implements OpcTcpServerTransportConfig {

    private final EventLoopGroup eventLoop;
    private final UInteger helloDeadline;
    private final UInteger openSecureChannelDeadline;
    private final UInteger minimumSecureChannelLifetime;
    private final UInteger maximumSecureChannelLifetime;
    private final Consumer<ServerBootstrap> bootstrapCustomizer;
    private final Consumer<Bootstrap> reverseConnectBootstrapCustomizer;
    private final Consumer<ChannelPipeline> channelPipelineCustomizer;

    public OpcTcpServerTransportConfigImpl(
        EventLoopGroup eventLoop,
        Consumer<ServerBootstrap> bootstrapCustomizer,
        Consumer<Bootstrap> reverseConnectBootstrapCustomizer,
        Consumer<ChannelPipeline> channelPipelineCustomizer,
        UInteger helloDeadline,
        UInteger openSecureChannelDeadline,
        UInteger minimumSecureChannelLifetime,
        UInteger maximumSecureChannelLifetime) {

      this.eventLoop = eventLoop;
      this.bootstrapCustomizer = bootstrapCustomizer;
      this.reverseConnectBootstrapCustomizer = reverseConnectBootstrapCustomizer;
      this.channelPipelineCustomizer = channelPipelineCustomizer;
      this.helloDeadline = helloDeadline;
      this.openSecureChannelDeadline = openSecureChannelDeadline;
      this.minimumSecureChannelLifetime = minimumSecureChannelLifetime;
      this.maximumSecureChannelLifetime = maximumSecureChannelLifetime;
    }

    @Override
    public EventLoopGroup getEventLoop() {
      return eventLoop;
    }

    @Override
    public Consumer<ServerBootstrap> getBootstrapCustomizer() {
      return bootstrapCustomizer;
    }

    @Override
    public Consumer<Bootstrap> getReverseConnectBootstrapCustomizer() {
      return reverseConnectBootstrapCustomizer;
    }

    @Override
    public Consumer<ChannelPipeline> getChannelPipelineCustomizer() {
      return channelPipelineCustomizer;
    }

    @Override
    public UInteger getHelloDeadline() {
      return helloDeadline;
    }

    @Override
    public UInteger getOpenSecureChannelDeadline() {
      return openSecureChannelDeadline;
    }

    @Override
    public UInteger getMinimumSecureChannelLifetime() {
      return minimumSecureChannelLifetime;
    }

    @Override
    public UInteger getMaximumSecureChannelLifetime() {
      return maximumSecureChannelLifetime;
    }
  }
}
