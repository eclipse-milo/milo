/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.uasc;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.ByteToMessageCodec;
import io.netty.util.ReferenceCountUtil;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder.DecodedMessage;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder.EncodedMessage;
import org.eclipse.milo.opcua.stack.core.channel.ExceptionHandler;
import org.eclipse.milo.opcua.stack.core.channel.MessageAbortException;
import org.eclipse.milo.opcua.stack.core.channel.MessageDecodeException;
import org.eclipse.milo.opcua.stack.core.channel.MessageEncodeException;
import org.eclipse.milo.opcua.stack.core.channel.ServerSecureChannel;
import org.eclipse.milo.opcua.stack.core.channel.headers.HeaderDecoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.core.util.BufferUtil;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class UascServerSymmetricHandler extends ByteToMessageCodec<UascServiceResponse>
    implements HeaderDecoder {

  private static final Logger LOGGER = LoggerFactory.getLogger(UascServerSymmetricHandler.class);

  private final int maxChunkCount;
  private final int maxChunkSize;
  private final ChunkBufferAccumulator chunkBuffers;

  private final OpcUaBinaryEncoder binaryEncoder;
  private final OpcUaBinaryDecoder binaryDecoder;

  private final UascServerConfig config;
  private final ServerApplicationContext applicationContext;
  private final TransportProfile transportProfile;
  private final ChannelParameters channelParameters;
  private final ChunkEncoder chunkEncoder;
  private final ChunkDecoder chunkDecoder;
  private final ServerSecureChannel secureChannel;
  private final SecurityTokenDeadlines tokenDeadlines;

  // Responses waiting, not yet encoded, for the channel to become writable.
  private final Queue<PendingResponse> pendingResponses = new ArrayDeque<>();
  private final WriteStallTimeout writeStallTimeout = new WriteStallTimeout();
  private boolean sendingResponses;

  // False if the channel's low watermark is 0. Netty makes a channel writable again when fewer
  // bytes than the low watermark are pending, so with 0 it never does, and responses held until
  // then would never be sent.
  private boolean backpressureEnabled = true;

  private boolean readsPaused;
  private boolean autoReadDisabled;
  private boolean readWithheld;

  // Set once the connection fails. Its error is reported once and the channel closes; any input
  // still unread, the failed frame included, is discarded rather than decoded again, and responses
  // not yet sent are dropped. A request whose body alone fails to decode doesn't set it: it gets a
  // ServiceFault, and the channel stays.
  private boolean failed;

  private boolean channelAttributesCached;
  private String cachedEndpointUrl;
  private EndpointDescription cachedEndpoint;

  UascServerSymmetricHandler(
      UascServerConfig config,
      ServerApplicationContext applicationContext,
      TransportProfile transportProfile,
      ChannelParameters channelParameters,
      ChunkEncoder chunkEncoder,
      ChunkDecoder chunkDecoder,
      ServerSecureChannel secureChannel,
      SecurityTokenDeadlines tokenDeadlines) {

    this.config = config;
    this.applicationContext = applicationContext;
    this.transportProfile = transportProfile;
    this.channelParameters = channelParameters;
    this.chunkEncoder = chunkEncoder;
    this.chunkDecoder = chunkDecoder;
    this.secureChannel = secureChannel;
    this.tokenDeadlines = tokenDeadlines;

    binaryEncoder = new OpcUaBinaryEncoder(applicationContext.getEncodingContext());
    binaryDecoder = new OpcUaBinaryDecoder(applicationContext.getEncodingContext());

    maxChunkCount = channelParameters.getLocalMaxChunkCount();
    maxChunkSize = channelParameters.getLocalReceiveBufferSize();

    chunkBuffers = new ChunkBufferAccumulator(maxChunkCount);
  }

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
    backpressureEnabled = ctx.channel().config().getWriteBufferLowWaterMark() > 0;

    ctx.pipeline().addLast(new UascServiceRequestHandler(applicationContext));

    super.handlerAdded(ctx);
  }

  @Override
  public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
    chunkBuffers.releaseAll();
    fail();

    super.handlerRemoved(ctx);
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    chunkBuffers.releaseAll();
    fail();

    super.channelInactive(ctx);
  }

  @Override
  public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
    if (backpressureEnabled) {
      if (sendPendingResponses(ctx)) {
        ctx.flush();
      }

      // Read the state again: sending or flushing can change it, and events can arrive nested.
      if (ctx.channel().isWritable()) {
        writeStallTimeout.stop();
        resumeReads(ctx);
      } else {
        writeStallTimeout.start(ctx);
        pauseReads(ctx);
      }
    }

    super.channelWritabilityChanged(ctx);
  }

  private void pauseReads(ChannelHandlerContext ctx) {
    readsPaused = true;

    // A customizer may have turned autoRead off already. Then it isn't this handler's to restore.
    ChannelConfig config = ctx.channel().config();
    if (config.isAutoRead()) {
      autoReadDisabled = true;
      config.setAutoRead(false);
    }
  }

  private void resumeReads(ChannelHandlerContext ctx) {
    if (readsPaused) {
      readsPaused = false;

      if (autoReadDisabled) {
        autoReadDisabled = false;
        ctx.channel().config().setAutoRead(true);
      } else if (readWithheld) {
        ctx.read();
      }
      readWithheld = false;
    }
  }

  // Turning off autoRead is not enough to pause reads. Netty's decoders ask for another read when
  // the last one produced no message for the next handler, which is what an undecodable request or
  // an OpenSecureChannel request looks like to them. A client could keep sending those, and have
  // their answers queued, without ever reading. The next two methods stop those extra reads: the
  // first comes from this handler's decoder, the second from the asymmetric handler's.

  @Override
  public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
    if (readsPaused) {
      // The decoder can't be asked whether it wanted another read, so assume that it did.
      readWithheld = true;
      ctx.fireChannelReadComplete();
    } else {
      super.channelReadComplete(ctx);
    }
  }

  @Override
  public void read(ChannelHandlerContext ctx) throws Exception {
    if (readsPaused) {
      readWithheld = true;
    } else {
      super.read(ctx);
    }
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
    chunkBuffers.releaseAll();
    fail();

    super.exceptionCaught(ctx, cause);
  }

  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    if (evt instanceof ErrorMessage errorMessage) {
      // ErrorMessage triggered by ServerApplication
      ByteBuf messageBuffer = TcpMessageEncoder.encode(errorMessage);

      ctx.writeAndFlush(messageBuffer).addListener(future -> ctx.close());
    }

    super.userEventTriggered(ctx, evt);
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
      throws Exception {
    if (msg instanceof UascServiceResponse response) {
      sendServiceResponse(ctx, response, promise);
    } else {
      super.write(ctx, msg, promise);
    }
  }

  @Override
  protected void encode(ChannelHandlerContext ctx, UascServiceResponse response, ByteBuf buffer)
      throws Exception {
    // Handled directly in write() to avoid allocating an extra copy buffer.
    throw new UnsupportedOperationException();
  }

  @Override
  protected void decode(ChannelHandlerContext ctx, ByteBuf buffer, List<Object> out)
      throws Exception {
    if (failed) {
      buffer.skipBytes(buffer.readableBytes());
      return;
    }

    if (buffer.readableBytes() >= HEADER_LENGTH) {
      int frameStart = buffer.readerIndex();
      int messageLength = getMessageLength(buffer, maxChunkSize);

      if (buffer.readableBytes() >= messageLength) {
        MessageType messageType = MessageType.fromMediumInt(buffer.getMediumLE(frameStart));

        if (messageType == MessageType.SecureMessage) {
          char chunkType = (char) buffer.getByte(frameStart + 3);
          if (chunkType == 'F'
              && chunkBuffers.isEmpty()
              && messageLength >= ChunkEncoder.SYMMETRIC_HEADER_SIZE
              && (maxChunkCount == 0 || maxChunkCount >= 1)) {
            onSingleChunkSecureMessage(ctx, buffer, frameStart, messageLength, out);
          } else {
            onSecureMessage(ctx, buffer.readSlice(messageLength), out);
          }
        } else {
          if (messageType == MessageType.CloseSecureChannel
              && messageLength >= ChunkEncoder.SYMMETRIC_HEADER_SIZE) {
            // Part 6 7.1.4: a server refuses a CloseSecureChannel that fails its security checks
            // with an Error before it closes the socket.
            checkTokenNotExpired(buffer.getUnsignedIntLE(frameStart + 12));
          }

          ctx.fireChannelRead(buffer.readRetainedSlice(messageLength));
        }
      }
    }
  }

  private void ensureChannelAttributesCached(ChannelHandlerContext ctx) {
    if (!channelAttributesCached) {
      cachedEndpointUrl = ctx.channel().attr(UascServerHelloHandler.ENDPOINT_URL_KEY).get();
      cachedEndpoint = ctx.channel().attr(UascServerAsymmetricHandler.ENDPOINT_KEY).get();
      channelAttributesCached = true;
    }
  }

  private void onSingleChunkSecureMessage(
      ChannelHandlerContext ctx,
      ByteBuf buffer,
      int frameStart,
      int messageLength,
      List<Object> out)
      throws UaException {

    long secureChannelId = buffer.getUnsignedIntLE(frameStart + 8);
    if (secureChannelId != secureChannel.getChannelId()) {
      throw new UaException(
          StatusCodes.Bad_SecureChannelIdInvalid, "invalid secure channel id: " + secureChannelId);
    }

    checkTokenNotExpired(buffer.getUnsignedIntLE(frameStart + 12));

    if (messageLength > maxChunkSize) {
      throw new UaException(
          StatusCodes.Bad_TcpMessageTooLarge,
          String.format("max chunk size exceeded (%s)", maxChunkSize));
    }

    int savedWriterIndex = buffer.writerIndex();
    buffer.setIndex(frameStart, frameStart + messageLength);

    try {
      long requestId = chunkDecoder.decodeSymmetricSingleChunkInPlace(secureChannel, buffer);
      int bodyStart = buffer.readerIndex();

      UaRequestMessageType requestMessage;
      try {
        requestMessage = decodeRequest(buffer);
      } catch (UaException e) {
        sendDecodingFault(ctx, requestId, buffer, bodyStart, e);
        return;
      }

      ensureChannelAttributesCached(ctx);

      out.add(
          new UascServiceRequest(
              cachedEndpointUrl,
              transportProfile,
              ctx.channel(),
              secureChannel,
              cachedEndpoint,
              requestMessage,
              requestId));
    } catch (MessageAbortException e) {
      LOGGER.warn(
          "Received message abort chunk; error={}, reason={}", e.getStatusCode(), e.getMessage());
    } catch (MessageDecodeException e) {
      LOGGER.error("Error decoding symmetric message", e);

      ctx.close();
    } finally {
      buffer.setIndex(frameStart + messageLength, savedWriterIndex);
    }
  }

  private void onSecureMessage(ChannelHandlerContext ctx, ByteBuf buffer, List<Object> out)
      throws UaException {
    buffer.skipBytes(3); // Skip messageType

    char chunkType = (char) buffer.readByte();

    buffer.skipBytes(4); // Skip messageSize

    long secureChannelId = buffer.readUnsignedIntLE();
    if (secureChannelId != secureChannel.getChannelId()) {
      throw new UaException(
          StatusCodes.Bad_SecureChannelIdInvalid, "invalid secure channel id: " + secureChannelId);
    }

    // A chunk too short to hold a TokenId is left for the decoder to reject.
    if (buffer.readableBytes() >= 4) {
      checkTokenNotExpired(buffer.getUnsignedIntLE(buffer.readerIndex()));
    }

    int chunkSize = buffer.readerIndex(0).readableBytes();
    if (chunkSize > maxChunkSize) {
      throw new UaException(
          StatusCodes.Bad_TcpMessageTooLarge,
          String.format("max chunk size exceeded (%s)", maxChunkSize));
    }

    chunkBuffers.add(buffer);

    if (chunkType != 'A' && maxChunkCount > 0 && chunkBuffers.size() > maxChunkCount) {
      throw new UaException(
          StatusCodes.Bad_TcpMessageTooLarge,
          String.format("max chunk count exceeded (%s)", maxChunkCount));
    }

    // Abort terminates a message only after all accumulated chunks pass security and sequence
    // checks. The decoder consumes the Abort sequence number before reporting
    // MessageAbortException.
    if (chunkType == 'F' || chunkType == 'A') {
      final List<ByteBuf> buffersToDecode = chunkBuffers.takeAll();

      ByteBuf message = null;

      try {
        DecodedMessage decodedMessage =
            chunkDecoder.decodeSymmetric(secureChannel, buffersToDecode);

        message = decodedMessage.getMessage();
        long requestId = decodedMessage.getRequestId();
        int bodyStart = message.readerIndex();

        UaRequestMessageType requestMessage;
        try {
          requestMessage = decodeRequest(message);
        } catch (UaException e) {
          sendDecodingFault(ctx, requestId, message, bodyStart, e);
          return;
        }

        ensureChannelAttributesCached(ctx);

        var serviceRequest =
            new UascServiceRequest(
                cachedEndpointUrl,
                transportProfile,
                ctx.channel(),
                secureChannel,
                cachedEndpoint,
                requestMessage,
                requestId);

        out.add(serviceRequest);
      } catch (MessageAbortException e) {
        LOGGER.warn(
            "Received message abort chunk; error={}, reason={}", e.getStatusCode(), e.getMessage());
      } catch (MessageDecodeException e) {
        LOGGER.error("Error decoding symmetric message", e);

        ctx.close();
      } finally {
        if (message != null) {
          message.release();
        }
        buffersToDecode.clear();
      }
    }
  }

  /**
   * Decode the body of a message whose chunks passed their checks.
   *
   * @param message the message body.
   * @return the request it holds.
   * @throws UaException with the decoder's status, or {@code Bad_DecodingError}, if the body does
   *     not decode to a request.
   */
  private UaRequestMessageType decodeRequest(ByteBuf message) throws UaException {
    UaMessageType decoded;
    try {
      decoded = binaryDecoder.setBuffer(message).decodeMessage(null);
    } catch (UaSerializationException e) {
      throw new UaException(e);
    } catch (RuntimeException e) {
      // A truncated body fails in a primitive read, with an IndexOutOfBoundsException.
      throw new UaException(StatusCodes.Bad_DecodingError, e);
    }

    if (decoded instanceof UaRequestMessageType request) {
      return request;
    } else {
      throw new UaException(
          StatusCodes.Bad_DecodingError, "not a request: " + decoded.getClass().getSimpleName());
    }
  }

  /**
   * Answer a request whose body did not decode with a ServiceFault, and keep the channel open.
   *
   * <p>Part 4 §5.3: a Server that can't parse a message "shall return a ServiceFault with result
   * code of Bad_DecodingError or Bad_EncodingLimitsExceeded". The request's chunks passed their
   * security and sequence checks, and the next message starts where this one ends, so the channel
   * is still sound. The fault carries the request's RequestHandle if its RequestHeader decodes on
   * its own, and 0 if it doesn't.
   */
  private void sendDecodingFault(
      ChannelHandlerContext ctx,
      long requestId,
      ByteBuf message,
      int bodyStart,
      UaException failure) {

    LOGGER.debug(
        "[remote={}] Request could not be decoded, requestId={}: {}",
        ctx.channel().remoteAddress(),
        requestId,
        failure.getStatusCode(),
        failure);

    var serviceFault =
        new ServiceFault(
            new ResponseHeader(
                DateTime.now(),
                decodeRequestHandle(message, bodyStart),
                failure.getStatusCode(),
                null,
                null,
                null));

    sendServiceResponse(ctx, new UascServiceResponse(serviceFault, requestId), ctx.newPromise());
    ctx.flush();
  }

  /**
   * Decode only the RequestHeader of a request whose body did not decode.
   *
   * @return its RequestHandle, or 0 if the RequestHeader does not decode either.
   */
  private UInteger decodeRequestHandle(ByteBuf message, int bodyStart) {
    try {
      binaryDecoder.setBuffer(message.readerIndex(bodyStart));
      binaryDecoder.decodeNodeId();

      var requestHeader =
          (RequestHeader) binaryDecoder.decodeStruct("RequestHeader", RequestHeader.TYPE_ID);

      return requestHeader.getRequestHandle();
    } catch (RuntimeException e) {
      return uint(0);
    }
  }

  /**
   * Part 6 6.7.7: "If the Message is secured with symmetric algorithms, then a
   * Bad_SecureChannelTokenUnknown error shall be reported if the TokenId refers to a SecurityToken
   * that has expired". The channel outlives its last token by an overlap that leaves time for a
   * late Renew, but a message secured with an expired token is refused. The decoder refuses a
   * TokenId that names neither the current nor the previous token.
   *
   * <p>A message on a channel with SecurityMode None is not secured with symmetric algorithms, and
   * Part 6 6.7.4 says of that mode: "Receivers shall still ignore invalid or expired TokenIds".
   */
  private void checkTokenNotExpired(long tokenId) throws UaException {
    if (secureChannel.isSymmetricSigningEnabled() && tokenDeadlines.isExpired(tokenId)) {
      throw new UaException(
          StatusCodes.Bad_SecureChannelTokenUnknown,
          "secure channel token has expired: tokenId=" + tokenId);
    }
  }

  /**
   * Send a response now if the channel is writable, or hold it until the channel is.
   *
   * <p>A held response is not encoded, so a client that stops reading ties up no more encoded data
   * than Netty's high watermark plus one response. Without backpressure, every response is sent
   * now.
   */
  private void sendServiceResponse(
      ChannelHandlerContext ctx, UascServiceResponse response, ChannelPromise promise) {

    var pendingResponse = new PendingResponse(response, promise);

    if (failed) {
      pendingResponse.drop();
    } else {
      pendingResponses.add(pendingResponse);
      sendPendingResponses(ctx);
    }
  }

  /**
   * Encode and write pending responses, oldest first, for as long as the channel is writable, or
   * all of them without backpressure.
   *
   * @return {@code true} if any were written and need to be flushed.
   */
  private boolean sendPendingResponses(ChannelHandlerContext ctx) {
    // Writing a chunk can flush, and flushing can make the channel writable again, which calls this
    // method while a response is only partly written. Sending another one then would put its
    // chunks,
    // with later sequence numbers, ahead of the rest of the first one's. The outer call's loop
    // sends it instead.
    if (sendingResponses) {
      return false;
    }

    boolean sent = false;
    sendingResponses = true;
    try {
      while (!pendingResponses.isEmpty() && (!backpressureEnabled || ctx.channel().isWritable())) {

        PendingResponse next = pendingResponses.remove();

        // Netty discards a write whose promise was cancelled. Encoding the response would use up
        // sequence numbers for chunks that are never sent, so rule out cancellation first.
        if (next.promise().setUncancellable()) {
          encodeAndWriteResponse(ctx, next.response(), next.promise());
          sent = true;
        }
      }
    } finally {
      sendingResponses = false;
    }
    return sent;
  }

  /** Stop handling input and drop the responses not yet sent; the channel is closing. */
  private void fail() {
    failed = true;
    writeStallTimeout.stop();

    PendingResponse next;
    while ((next = pendingResponses.poll()) != null) {
      next.drop();
    }
  }

  private void encodeAndWriteResponse(
      ChannelHandlerContext ctx, UascServiceResponse response, ChannelPromise promise) {

    List<ByteBuf> chunksToWrite;
    try {
      chunksToWrite =
          encodeResponseToChunks(
              response.getRequestId(), response.getResponseMessage(), response.getMaxBodySize());
    } catch (MessageEncodeException e) {
      LOGGER.error("Error encoding {}: {}", response, e.getMessage(), e);
      sendServiceFault(ctx, response, promise, e);
      return;
    } catch (UaSerializationException e) {
      LOGGER.error("Error serializing response: {}", e.getStatusCode(), e);
      sendServiceFault(ctx, response, promise, e);
      return;
    } catch (Throwable t) {
      LOGGER.error("Uncaught error sending service response", t);
      sendServiceFault(ctx, response, promise, t);
      return;
    }

    try {
      writeChunks(ctx, chunksToWrite, promise);
    } catch (Throwable t) {
      LOGGER.error("Error writing encoded response chunks; closing channel", t);
      promise.tryFailure(t);
      closeChannelWithError(ctx, t);
    }
  }

  private void sendServiceFault(
      ChannelHandlerContext ctx,
      UascServiceResponse response,
      ChannelPromise promise,
      Throwable fault) {
    StatusCode statusCode;

    if (response.getResponseMessage() instanceof ServiceFault original
        && original.getResponseHeader().getServiceResult() != null
        && original.getResponseHeader().getServiceResult().isBad()) {
      // A ServiceFault that could not be sent, typically because its diagnostics make it too
      // large, is sent again without them. It keeps the status that explains why the request
      // failed instead of reporting the encoding failure.
      statusCode = original.getResponseHeader().getServiceResult();
    } else {
      // A UaSerializationException carries its status but is not a UaException.
      statusCode =
          UaException.extractStatusCode(fault)
              .orElse(new StatusCode(StatusCodes.Bad_InternalError));
    }

    var serviceFault =
        new ServiceFault(
            new ResponseHeader(
                DateTime.now(),
                response.getResponseMessage().getResponseHeader().getRequestHandle(),
                statusCode,
                null,
                null,
                null));

    try {
      // The Session's limit is not applied: this bare ServiceFault is the smallest answer there is,
      // and the client must get one.
      List<ByteBuf> chunksToWrite =
          encodeResponseToChunks(response.getRequestId(), serviceFault, 0L);
      writeChunks(ctx, chunksToWrite, promise);
    } catch (MessageEncodeException | UaSerializationException e) {
      // The ServiceFault could not be framed either. This happens when the outbound stream itself
      // is unusable (for example an AEAD SecureChannel whose sequence stream cannot produce another
      // unique nonce), so the server can never send anything more on this channel. Closing with an
      // Error tells the client to drop the half-dead channel and reconnect instead of waiting for
      // responses that will never arrive.
      LOGGER.error(
          "Error encoding ServiceFault on secure channel id={}; closing channel with Error",
          secureChannel.getChannelId(),
          e);

      promise.tryFailure(e);
      closeChannelWithError(ctx, fault);
    } catch (Throwable t) {
      LOGGER.error("Error writing ServiceFault chunks; closing channel", t);
      promise.tryFailure(t);
      closeChannelWithError(ctx, t);
    }
  }

  /**
   * Encode a response and split it into chunks.
   *
   * @param requestId the id of the request the response answers.
   * @param message the response.
   * @param maxBodySize the largest body the client's Session accepts, or 0 if only the channel's
   *     limits apply.
   * @throws UaSerializationException with Bad_ResponseTooLarge if the body is over either limit.
   */
  private List<ByteBuf> encodeResponseToChunks(
      long requestId, UaResponseMessageType message, long maxBodySize)
      throws MessageEncodeException, UaSerializationException {
    ByteBuf buffer = BufferUtil.pooledBuffer();
    boolean ownershipTransferred = false;

    try {
      buffer.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);

      binaryEncoder.setBuffer(buffer);
      binaryEncoder.encodeMessage(null, message);

      int bodySize = buffer.writerIndex() - ChunkEncoder.SYMMETRIC_HEADER_SIZE;
      checkMessageSize(bodySize, maxBodySize);

      int maxSingleChunkBodySize = chunkEncoder.getMaxSymmetricSingleChunkBodySize(secureChannel);
      if (bodySize > 0 && bodySize <= maxSingleChunkBodySize) {
        chunkEncoder.finishSymmetricSingleChunk(
            secureChannel, requestId, buffer, MessageType.SecureMessage);

        ownershipTransferred = true;
        return List.of(buffer);
      } else {
        buffer.readerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);

        EncodedMessage encodedMessage =
            chunkEncoder.encodeSymmetric(
                secureChannel, requestId, buffer, MessageType.SecureMessage);

        return encodedMessage.getMessageChunks();
      }
    } finally {
      if (!ownershipTransferred) {
        buffer.release();
      }
    }
  }

  private static void writeChunks(
      ChannelHandlerContext ctx, List<ByteBuf> chunks, ChannelPromise promise) {
    int count = chunks.size();
    if (count == 0) {
      promise.trySuccess();
      return;
    }
    if (count == 1) {
      ctx.write(chunks.get(0), promise);
      return;
    }
    for (int i = 0; i < count; i++) {
      ByteBuf chunk = chunks.get(i);
      try {
        ctx.write(chunk, i == count - 1 ? promise : ctx.voidPromise());
      } catch (Throwable t) {
        for (int j = i + 1; j < count; j++) {
          ReferenceCountUtil.safeRelease(chunks.get(j));
        }
        throw t;
      }
    }
  }

  private void closeChannelWithError(ChannelHandlerContext ctx, Throwable cause) {
    fail();

    try {
      ExceptionHandler.sendErrorMessage(ctx, cause);
    } catch (Exception e) {
      LOGGER.error("Error sending Error message; closing channel", e);

      ctx.close();
    }
  }

  /**
   * Check a response body against the client's limits: the MaxMessageSize from its Hello (Part 6
   * §7.1.2.3), and the MaxResponseMessageSize of its Session (Part 4 §5.7.2.2).
   */
  private void checkMessageSize(int messageSize, long maxBodySize) throws UaSerializationException {
    int remoteMaxMessageSize = channelParameters.getRemoteMaxMessageSize();

    if (remoteMaxMessageSize > 0 && messageSize > remoteMaxMessageSize) {
      throw new UaSerializationException(
          StatusCodes.Bad_ResponseTooLarge,
          "response exceeds remote max message size: "
              + messageSize
              + " > "
              + remoteMaxMessageSize);
    }

    if (maxBodySize > 0 && messageSize > maxBodySize) {
      throw new UaSerializationException(
          StatusCodes.Bad_ResponseTooLarge,
          "response exceeds session max response message size: "
              + messageSize
              + " > "
              + maxBodySize);
    }
  }

  private record PendingResponse(UascServiceResponse response, ChannelPromise promise) {

    void drop() {
      // Failing a void promise would report an exception on a channel that is already closing.
      if (!promise.isVoid()) {
        promise.tryFailure(new ClosedChannelException());
      }
    }
  }
}
