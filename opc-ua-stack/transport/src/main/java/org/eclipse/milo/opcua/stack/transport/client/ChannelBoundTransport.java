/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client;

import io.netty.channel.Channel;
import java.util.concurrent.CompletableFuture;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;

/**
 * Optional client transport capability for sending requests on one particular channel.
 *
 * <p>A Session belongs to one SecureChannel: the one that carried its CreateSession, and after that
 * the one that carried its last successful ActivateSession (OPC 10000-4 §5.7.2.1, §5.7.3.1). The
 * Server rejects the Session's requests on any other channel. A transport that implements this
 * capability tells the caller which channel carries a request, and sends later requests on that
 * channel and no other.
 *
 * <pre>{@code
 * var carrier = new AtomicReference<Channel>();
 *
 * transport
 *     .sendRequestMessage(
 *         channel -> {
 *           carrier.set(channel);
 *           return buildCreateSession();
 *         },
 *         channelTimeoutMillis)
 *     .thenCompose(
 *         response ->
 *             transport.sendRequestMessageOn(carrier.get(), buildActivateSession(response)));
 * }</pre>
 */
public interface ChannelBoundTransport {

  /**
   * Wait for the transport's channel, build a request for it, and send the request on it.
   *
   * <p>{@code builder} runs once a channel is ready, and receives the channel the request will be
   * written to. The request is written to that channel only: if the channel closes before the
   * write, the request fails rather than moving to a replacement channel.
   *
   * <p>Completing or cancelling the returned future before the request is written withdraws it. If
   * that happens while the transport waits for a channel, {@code builder} does not run.
   *
   * @param builder builds the request for the channel it receives; an exception it throws fails the
   *     returned future and nothing is sent.
   * @param channelTimeoutMillis the maximum wait for a channel, or zero for no deadline. Once the
   *     request is built, its header supplies the response timeout.
   * @return the response future.
   */
  CompletableFuture<UaResponseMessageType> sendRequestMessage(
      ChannelRequestBuilder builder, long channelTimeoutMillis);

  /**
   * Send a request on {@code channel} and no other.
   *
   * <ul>
   *   <li>The request never waits for a channel. If {@code channel} is not active, the returned
   *       future fails right away with {@link StatusCodes#Bad_ServerNotConnected}, and the request
   *       is not sent.
   *   <li>The request never moves to another channel. If {@code channel} closes after the request
   *       was handed to it, the request fails as any request on a lost channel does, with {@link
   *       StatusCodes#Bad_ConnectionClosed} or the channel's write failure.
   *   <li>Otherwise the request completes as any other: with the response, or with a failure when
   *       its header's timeout hint elapses.
   * </ul>
   *
   * <p>Only {@link StatusCodes#Bad_ServerNotConnected} means the request was certainly not sent.
   * After any other failure, it may have reached the Server.
   *
   * <p>Completing or cancelling the returned future before the request is written withdraws it.
   * Once the request is written, cancelling only stops the wait for the response, and the request
   * may still reach the Server.
   *
   * @param channel a channel this transport reported, to {@link #sendRequestMessage(
   *     ChannelRequestBuilder, long)} or through {@link CurrentChannelProvider}.
   * @param request the request to send.
   * @return the response future.
   */
  CompletableFuture<UaResponseMessageType> sendRequestMessageOn(
      Channel channel, UaRequestMessageType request);

  /** Builds a request for the channel that will carry it. */
  @FunctionalInterface
  interface ChannelRequestBuilder {

    /**
     * Build the request.
     *
     * @param channel the channel the request will be written to.
     * @return the request to send on {@code channel}.
     * @throws Exception if the request can't be built; nothing is sent.
     */
    UaRequestMessageType build(Channel channel) throws Exception;
  }
}
