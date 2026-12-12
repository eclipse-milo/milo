/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client.tcp;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.util.HashedWheelTimer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascMessageListener;
import org.jspecify.annotations.Nullable;

public class OpcTcpClientTransportConfigBuilder {

  private UInteger connectTimeout = uint(5_000);
  private UInteger acknowledgeTimeout = uint(5_000);
  private UInteger channelLifetime = uint(60 * 60 * 1000);

  private ExecutorService executor;
  private ScheduledExecutorService scheduledExecutor;
  private EventLoopGroup eventLoop;
  private HashedWheelTimer wheelTimer;
  private Consumer<Bootstrap> bootstrapCustomizer = b -> {};
  private Consumer<ChannelPipeline> channelPipelineCustomizer = p -> {};
  private @Nullable UascMessageListener messageListener;

  public OpcTcpClientTransportConfigBuilder setConnectTimeout(UInteger connectTimeout) {
    this.connectTimeout = connectTimeout;
    return this;
  }

  public OpcTcpClientTransportConfigBuilder setAcknowledgeTimeout(UInteger acknowledgeTimeout) {
    this.acknowledgeTimeout = acknowledgeTimeout;
    return this;
  }

  public OpcTcpClientTransportConfigBuilder setChannelLifetime(UInteger channelLifetime) {
    this.channelLifetime = channelLifetime;
    return this;
  }

  public OpcTcpClientTransportConfigBuilder setExecutor(ExecutorService executor) {
    this.executor = executor;
    return this;
  }

  public OpcTcpClientTransportConfigBuilder setScheduledExecutor(
      ScheduledExecutorService scheduledExecutor) {
    this.scheduledExecutor = scheduledExecutor;
    return this;
  }

  public OpcTcpClientTransportConfigBuilder setEventLoop(EventLoopGroup eventLoop) {
    this.eventLoop = eventLoop;
    return this;
  }

  public OpcTcpClientTransportConfigBuilder setWheelTimer(HashedWheelTimer wheelTimer) {
    this.wheelTimer = wheelTimer;
    return this;
  }

  /**
   * Set a {@link Consumer} that will be given a chance to customize the {@link Bootstrap} used by
   * this transport.
   *
   * @param bootstrapCustomizer a {@link Consumer} that will be given a chance to customize the
   *     {@link Bootstrap} used by this transport.
   * @return this {@link OpcTcpClientTransportConfigBuilder}.
   */
  public OpcTcpClientTransportConfigBuilder setBootstrapCustomizer(
      Consumer<Bootstrap> bootstrapCustomizer) {

    this.bootstrapCustomizer = bootstrapCustomizer;
    return this;
  }

  /**
   * Set a {@link Consumer} that will be given a chance to customize the {@link ChannelPipeline}
   * used by this transport.
   *
   * <p>The customizer runs after the UASC response and acknowledge handlers have been installed, so
   * handlers it adds with {@code pipeline.addLast(...)} sit at the tail of the pipeline. As a
   * consequence, outbound writes initiated by the acknowledge handler (such as the client {@code
   * Hello}) travel toward the head of the pipeline and do <i>not</i> pass through
   * customizer-installed handlers. Customizers that need to observe outbound writes from the
   * acknowledge handler must reach into the pipeline explicitly (for example via {@code
   * pipeline.addFirst(...)}).
   *
   * @param channelPipelineCustomizer a {@link Consumer} that will be given a chance to customize
   *     the {@link ChannelPipeline} used by this transport.
   * @return this {@link OpcTcpClientTransportConfigBuilder}.
   */
  public OpcTcpClientTransportConfigBuilder setChannelPipelineCustomizer(
      Consumer<ChannelPipeline> channelPipelineCustomizer) {

    this.channelPipelineCustomizer = channelPipelineCustomizer;
    return this;
  }

  /**
   * Set a {@link UascMessageListener} that observes each service request the transport writes, and
   * the response it reads or the failure that ends the request. None is set by default.
   *
   * <p>{@code OpcUaClient.create} and the static {@code DiscoveryClient} methods pass the same
   * configuration to the transports they build for discovery, so the listener also sees
   * GetEndpoints and FindServers. Each callback names the transport that sent the request, so one
   * listener can tell those transports apart.
   *
   * @param messageListener the listener, or {@code null} for none.
   * @return this {@link OpcTcpClientTransportConfigBuilder}.
   */
  public OpcTcpClientTransportConfigBuilder setMessageListener(
      @Nullable UascMessageListener messageListener) {

    this.messageListener = messageListener;
    return this;
  }

  public OpcTcpClientTransportConfig build() {
    if (executor == null) {
      executor = Stack.sharedExecutor();
    }
    if (scheduledExecutor == null) {
      scheduledExecutor = Stack.sharedScheduledExecutor();
    }
    if (eventLoop == null) {
      eventLoop = Stack.sharedEventLoop();
    }
    if (wheelTimer == null) {
      wheelTimer = Stack.sharedWheelTimer();
    }

    return new OpcTcpClientTransportConfigImpl(
        connectTimeout,
        acknowledgeTimeout,
        channelLifetime,
        executor,
        scheduledExecutor,
        eventLoop,
        wheelTimer,
        bootstrapCustomizer,
        channelPipelineCustomizer,
        messageListener);
  }

  static class OpcTcpClientTransportConfigImpl implements OpcTcpClientTransportConfig {

    private final UInteger connectTimeout;
    private final UInteger acknowledgeTimeout;
    private final UInteger channelLifetime;
    private final ExecutorService executor;
    private final ScheduledExecutorService scheduledExecutor;
    private final EventLoopGroup eventLoop;
    private final HashedWheelTimer wheelTimer;
    private final Consumer<Bootstrap> bootstrapCustomizer;
    private final Consumer<ChannelPipeline> channelPipelineCustomizer;
    private final @Nullable UascMessageListener messageListener;

    public OpcTcpClientTransportConfigImpl(
        UInteger connectTimeout,
        UInteger acknowledgeTimeout,
        UInteger channelLifetime,
        ExecutorService executor,
        ScheduledExecutorService scheduledExecutor,
        EventLoopGroup eventLoop,
        HashedWheelTimer wheelTimer,
        Consumer<Bootstrap> bootstrapCustomizer,
        Consumer<ChannelPipeline> channelPipelineCustomizer,
        @Nullable UascMessageListener messageListener) {

      this.connectTimeout = connectTimeout;
      this.acknowledgeTimeout = acknowledgeTimeout;
      this.channelLifetime = channelLifetime;
      this.executor = executor;
      this.scheduledExecutor = scheduledExecutor;
      this.eventLoop = eventLoop;
      this.wheelTimer = wheelTimer;
      this.bootstrapCustomizer = bootstrapCustomizer;
      this.channelPipelineCustomizer = channelPipelineCustomizer;
      this.messageListener = messageListener;
    }

    @Override
    public UInteger getConnectTimeout() {
      return connectTimeout;
    }

    @Override
    public UInteger getAcknowledgeTimeout() {
      return acknowledgeTimeout;
    }

    @Override
    public UInteger getChannelLifetime() {
      return channelLifetime;
    }

    @Override
    public ExecutorService getExecutor() {
      return executor;
    }

    @Override
    public ScheduledExecutorService getScheduledExecutor() {
      return scheduledExecutor;
    }

    @Override
    public EventLoopGroup getEventLoop() {
      return eventLoop;
    }

    @Override
    public HashedWheelTimer getWheelTimer() {
      return wheelTimer;
    }

    @Override
    public Consumer<Bootstrap> getBootstrapCustomizer() {
      return bootstrapCustomizer;
    }

    @Override
    public Consumer<ChannelPipeline> getChannelPipelineCustomizer() {
      return channelPipelineCustomizer;
    }

    @Override
    public @Nullable UascMessageListener getMessageListener() {
      return messageListener;
    }
  }
}
