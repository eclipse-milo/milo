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

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.logging.LoggingHandler;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.util.Lazy;
import org.eclipse.milo.opcua.stack.transport.CoalescingFlushHandler;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.uasc.UascServerHelloHandler;
import org.slf4j.LoggerFactory;

public class OpcTcpServerTransport implements OpcServerTransport {

  private final Set<InetSocketAddress> boundAddresses = new HashSet<>();
  private final Set<Channel> channelReferences = new HashSet<>();
  private final Set<Channel> childChannelReferences = Collections.synchronizedSet(new HashSet<>());
  private final Lazy<ServerBootstrap> serverBootstrap = new Lazy<>();

  private final OpcTcpServerTransportConfig config;

  public OpcTcpServerTransport(OpcTcpServerTransportConfig config) {
    this.config = config;
  }

  @Override
  public synchronized void bind(
      ServerApplicationContext applicationContext, InetSocketAddress bindAddress) throws Exception {

    ServerBootstrap bootstrap =
        serverBootstrap.get(() ->
            new ServerBootstrap()
                .channel(NioServerSocketChannel.class)
                .group(config.getEventLoop())
                .handler(new LoggingHandler(OpcTcpServerTransport.class))
                .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(
                    new ChannelInitializer<SocketChannel>() {
                      @Override
                      protected void initChannel(SocketChannel channel) {
                        channel.pipeline().addLast(RateLimitingHandler.getInstance());
                        channel.pipeline().addLast(new CoalescingFlushHandler());
                        channel
                            .pipeline()
                            .addLast(
                                new UascServerHelloHandler(
                                    config,
                                    applicationContext,
                                    TransportProfile.TCP_UASC_UABINARY));

                        config.getChannelPipelineCustomizer().accept(channel.pipeline());

                        childChannelReferences.add(channel);
                        channel
                            .closeFuture()
                            .addListener(future -> childChannelReferences.remove(channel));
                      }
                    }));

    assert bootstrap != null;

    config.getBootstrapCustomizer().accept(bootstrap);

    if (!boundAddresses.contains(bindAddress)) {
      Object waterMark =
          bootstrap.config().childOptions().get(ChannelOption.WRITE_BUFFER_WATER_MARK);

      if (waterMark instanceof WriteBufferWaterMark w && w.low() == 0) {
        LoggerFactory.getLogger(getClass())
            .warn(
                "Write buffer low watermark is 0: responses to a client that stops reading are"
                    + " queued without limit and can exhaust direct memory. address={}",
                bindAddress);
      }

      ChannelFuture bindFuture = bootstrap.bind(bindAddress).sync();

      boundAddresses.add(bindAddress);
      channelReferences.add(bindFuture.channel());
    }
  }

  @Override
  public synchronized void unbind() {
    boundAddresses.clear();

    channelReferences.forEach(channel -> channel.close().syncUninterruptibly());
    channelReferences.clear();

    Set<Channel> childChannels;
    synchronized (childChannelReferences) {
      childChannels = new HashSet<>(childChannelReferences);
      childChannelReferences.clear();
    }
    childChannels.forEach(channel -> {
      LoggerFactory.getLogger(getClass()).info("Closing child channel: {}", channel);
      channel.close().syncUninterruptibly();
    });

    serverBootstrap.reset();
  }
}
