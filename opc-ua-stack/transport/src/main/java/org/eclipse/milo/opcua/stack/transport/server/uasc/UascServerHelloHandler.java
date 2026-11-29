/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.uasc;

import com.google.common.primitives.Ints;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.util.AttributeKey;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.channel.ExceptionHandler;
import org.eclipse.milo.opcua.stack.core.channel.headers.HeaderDecoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.AcknowledgeMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.HelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageDecoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handles the server side of the UA-TCP {@code Hello}/{@code Acknowledge} exchange before an
 * incoming client SecureChannel is opened.
 *
 * <p>The handler validates the endpoint URL carried by {@code Hello}, negotiates channel parameters
 * with {@code Acknowledge}, and then installs {@link UascServerAsymmetricHandler} for the {@code
 * OpenSecureChannel} phase. For passive listener channels, it also enforces the configured Hello
 * deadline whether it is present before channel activation or attached to a channel that is already
 * active. Server-initiated reverse-connect channels are exempt from the passive Hello deadline
 * because OPC 10000-6 §7.1.3 Table 78 allows clients to park a socket after {@code ReverseHello}
 * before sending {@code Hello}.
 */
public class UascServerHelloHandler extends ByteToMessageDecoder implements HeaderDecoder {

  static final AttributeKey<String> ENDPOINT_URL_KEY = AttributeKey.valueOf("endpoint-url");

  // Matches OpcTcpServerChannelInitializer.REVERSE_CONNECT_KEY across the tcp/uasc package
  // boundary without adding a public constructor or config parameter.
  static final AttributeKey<Boolean> REVERSE_CONNECT_KEY =
      AttributeKey.valueOf("org.eclipse.milo.opcua.stack.transport.server.reverse-connect");

  /** Cumulative count of all connection rejections for the lifetime of the server. */
  @SuppressWarnings("WeakerAccess")
  public static final AtomicLong CUMULATIVE_DEADLINES_MISSED = new AtomicLong(0L);

  public static final int MAX_HELLO_MESSAGE_SIZE = 8 + 20 + 4 + 4096;

  private static final Logger LOGGER = LoggerFactory.getLogger(UascServerHelloHandler.class);

  private final AtomicBoolean helloDeadlineScheduled = new AtomicBoolean(false);
  private final AtomicReference<ScheduledFuture<?>> helloDeadlineFuture = new AtomicReference<>();

  private volatile boolean receivedHello = false;

  private final UascServerConfig config;
  private final ServerApplicationContext application;
  private final TransportProfile transportProfile;

  public UascServerHelloHandler(
      UascServerConfig config,
      ServerApplicationContext application,
      TransportProfile transportProfile) {

    if (transportProfile != TransportProfile.TCP_UASC_UABINARY
        && transportProfile != TransportProfile.WSS_UASC_UABINARY) {

      throw new IllegalArgumentException("transportProfile: " + transportProfile);
    }

    this.config = config;
    this.application = application;
    this.transportProfile = transportProfile;
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    scheduleHelloDeadline(ctx);

    super.channelActive(ctx);
  }

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
    if (ctx.channel().isActive()) {
      scheduleHelloDeadline(ctx);
    }

    super.handlerAdded(ctx);
  }

  private void scheduleHelloDeadline(ChannelHandlerContext ctx) {
    if (Boolean.TRUE.equals(ctx.channel().attr(REVERSE_CONNECT_KEY).get())) {
      return;
    }

    if (!helloDeadlineScheduled.compareAndSet(false, true)) {
      return;
    }

    int helloDeadlineMs = config.getHelloDeadline().intValue();

    LOGGER.debug("Scheduling Hello deadline for +{}ms", helloDeadlineMs);

    ScheduledFuture<?> future =
        ctx.executor()
            .schedule(
                () -> {
                  if (!receivedHello) {
                    long cumulativeDeadlinesMissed = CUMULATIVE_DEADLINES_MISSED.incrementAndGet();

                    LOGGER.debug(
                        "No Hello received after {}ms; closing channel."
                            + " cumulativeDeadlinesMissed={}",
                        helloDeadlineMs,
                        cumulativeDeadlinesMissed);

                    ctx.close();
                  }
                },
                helloDeadlineMs,
                TimeUnit.MILLISECONDS);

    helloDeadlineFuture.set(future);
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
    if (cause instanceof IOException) {
      ctx.close();
      LOGGER.debug(
          "[remote={}] IOException caught; channel closed", ctx.channel().remoteAddress(), cause);
    } else {
      ErrorMessage errorMessage = ExceptionHandler.sendErrorMessage(ctx, cause);

      if (cause instanceof UaException) {
        LOGGER.debug(
            "[remote={}] UaException caught; sent {}",
            ctx.channel().remoteAddress(),
            errorMessage,
            cause);
      } else {
        LOGGER.error(
            "[remote={}] Exception caught; sent {}",
            ctx.channel().remoteAddress(),
            errorMessage,
            cause);
      }
    }
  }

  @Override
  protected void decode(ChannelHandlerContext ctx, ByteBuf buffer, List<Object> out)
      throws Exception {
    if (buffer.readableBytes() >= HEADER_LENGTH) {
      int messageLength = getMessageLength(buffer, MAX_HELLO_MESSAGE_SIZE);

      if (buffer.readableBytes() >= messageLength) {
        MessageType messageType =
            MessageType.fromMediumInt(buffer.getMediumLE(buffer.readerIndex()));

        if (messageType == MessageType.Hello) {
          onHello(ctx, buffer.readSlice(messageLength));
        } else {
          throw new UaException(
              StatusCodes.Bad_TcpMessageTypeInvalid, "unexpected MessageType: " + messageType);
        }
      }
    }
  }

  private void onHello(ChannelHandlerContext ctx, ByteBuf buffer) throws UaException {
    LOGGER.debug("[remote={}] Received Hello message.", ctx.channel().remoteAddress());

    receivedHello = true;

    ScheduledFuture<?> deadlineFuture = helloDeadlineFuture.getAndSet(null);
    if (deadlineFuture != null) {
      deadlineFuture.cancel(false);
    }

    final HelloMessage hello = TcpMessageDecoder.decodeHello(buffer);

    String endpointUrl = hello.getEndpointUrl();

    boolean endpointMatch =
        endpointUrl != null
            && application.getEndpointDescriptions().stream()
                .anyMatch(
                    endpoint ->
                        Objects.equals(
                            EndpointUtil.getPath(endpointUrl),
                            EndpointUtil.getPath(endpoint.getEndpointUrl())));

    if (!endpointMatch) {
      throw new UaException(
          StatusCodes.Bad_TcpEndpointUrlInvalid, "unrecognized endpoint url: " + endpointUrl);
    }

    ctx.channel().attr(ENDPOINT_URL_KEY).set(endpointUrl);

    long remoteProtocolVersion = hello.getProtocolVersion();
    long remoteReceiveBufferSize = hello.getReceiveBufferSize();
    long remoteSendBufferSize = hello.getSendBufferSize();
    long remoteMaxMessageSize = hello.getMaxMessageSize();
    long remoteMaxChunkCount = hello.getMaxChunkCount();

    if (remoteProtocolVersion < PROTOCOL_VERSION) {
      throw new UaException(
          StatusCodes.Bad_ProtocolVersionUnsupported,
          "unsupported protocol version: " + remoteProtocolVersion);
    }

    EncodingLimits encodingLimits = application.getEncodingContext().getEncodingLimits();

    /* Our receive buffer size is determined by the remote send buffer size. */
    long localReceiveBufferSize = Math.min(remoteSendBufferSize, encodingLimits.getMaxChunkSize());

    /* Our send buffer size is determined by the remote receive buffer size. */
    long localSendBufferSize = Math.min(remoteReceiveBufferSize, encodingLimits.getMaxChunkSize());

    /* Max chunk count the remote can send us; not influenced by remote configuration. */
    long localMaxChunkCount = encodingLimits.getMaxChunkCount();

    /* Max message size the remote can send us. Determined by our max chunk count and receive buffer size. */
    long localMaxMessageSize =
        Math.min(localReceiveBufferSize * localMaxChunkCount, encodingLimits.getMaxMessageSize());

    var channelParameters =
        new ChannelParameters(
            Ints.saturatedCast(localMaxMessageSize),
            Ints.saturatedCast(localReceiveBufferSize),
            Ints.saturatedCast(localSendBufferSize),
            Ints.saturatedCast(localMaxChunkCount),
            Ints.saturatedCast(remoteMaxMessageSize),
            Ints.saturatedCast(remoteReceiveBufferSize),
            Ints.saturatedCast(remoteSendBufferSize),
            Ints.saturatedCast(remoteMaxChunkCount));

    var asymmetricHandler =
        new UascServerAsymmetricHandler(config, application, transportProfile, channelParameters);

    ctx.pipeline().addLast(asymmetricHandler);
    ctx.pipeline().remove(this);

    LOGGER.debug(
        "[remote={}] Removed HelloHandler, added AsymmetricHandler.",
        ctx.channel().remoteAddress());

    AcknowledgeMessage acknowledge =
        new AcknowledgeMessage(
            PROTOCOL_VERSION,
            localReceiveBufferSize,
            localSendBufferSize,
            localMaxMessageSize,
            localMaxChunkCount);

    ByteBuf messageBuffer = TcpMessageEncoder.encode(acknowledge);

    // Using ctx.executor() is necessary to ensure this handler is removed
    // before the message can be written and another response arrives.
    ctx.executor().execute(() -> ctx.writeAndFlush(messageBuffer));

    LOGGER.debug("[remote={}] Sent Acknowledge message.", ctx.channel().remoteAddress());
  }
}
