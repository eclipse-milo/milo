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
import static org.eclipse.milo.opcua.stack.core.util.NonceUtil.generateNonce;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity.SecurityKeys;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder.EncodedMessage;
import org.eclipse.milo.opcua.stack.core.channel.ExceptionHandler;
import org.eclipse.milo.opcua.stack.core.channel.MessageAbortException;
import org.eclipse.milo.opcua.stack.core.channel.MessageDecodeException;
import org.eclipse.milo.opcua.stack.core.channel.MessageEncodeException;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeysListener;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeyset;
import org.eclipse.milo.opcua.stack.core.channel.ServerSecureChannel;
import org.eclipse.milo.opcua.stack.core.channel.headers.AsymmetricSecurityHeader;
import org.eclipse.milo.opcua.stack.core.channel.headers.HeaderDecoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateCompatibility;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.SecurityTokenRequestType;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.core.util.BufferUtil;
import org.eclipse.milo.opcua.stack.core.util.DigestUtil;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;
import org.eclipse.milo.opcua.stack.transport.server.EndpointSelectionKey;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class UascServerAsymmetricHandler extends ByteToMessageDecoder implements HeaderDecoder {

  static final AttributeKey<EndpointDescription> ENDPOINT_KEY = AttributeKey.valueOf("endpoint");

  private static final Logger LOGGER = LoggerFactory.getLogger(UascServerAsymmetricHandler.class);

  private ServerSecureChannel secureChannel;
  private ScheduledFuture<?> secureChannelTimeout;

  private final SecurityTokenDeadlines tokenDeadlines = new SecurityTokenDeadlines();

  private boolean symmetricHandlerAdded = false;

  // Set once the connection is to be closed, or has closed. Input still arrives until then, and
  // Netty hands over what is unread even while the channel closes. All of it is discarded. Decoded,
  // an OpenSecureChannel request behind a refused one would open a channel nobody uses.
  private boolean failed = false;

  private final ChunkBufferAccumulator chunkBuffers = new ChunkBufferAccumulator();

  private final AtomicReference<AsymmetricSecurityHeader> headerRef = new AtomicReference<>();

  private final OpcUaBinaryEncoder binaryEncoder;
  private final OpcUaBinaryDecoder binaryDecoder;
  private final ChunkEncoder chunkEncoder;
  private final ChunkDecoder chunkDecoder;

  private final int maxChunkCount;
  private final int maxChunkSize;

  private final UascServerConfig config;
  private final ServerApplicationContext application;
  private final TransportProfile transportProfile;
  private final ChannelParameters channelParameters;

  UascServerAsymmetricHandler(
      UascServerConfig config,
      ServerApplicationContext application,
      TransportProfile transportProfile,
      ChannelParameters channelParameters) {

    this.config = config;
    this.application = application;
    this.transportProfile = transportProfile;
    this.channelParameters = channelParameters;

    binaryEncoder = new OpcUaBinaryEncoder(application.getEncodingContext());
    binaryDecoder = new OpcUaBinaryDecoder(application.getEncodingContext());

    // The symmetric handler encodes with this encoder too, so every response over the client's
    // MaxChunkCount is refused with the status Part 6 7.1.2.3 names.
    chunkEncoder = new ChunkEncoder(channelParameters, StatusCodes.Bad_ResponseTooLarge);
    chunkDecoder =
        new ChunkDecoder(channelParameters, application.getEncodingContext().getEncodingLimits());

    maxChunkCount = channelParameters.getLocalMaxChunkCount();
    maxChunkSize = channelParameters.getLocalReceiveBufferSize();
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    failed = true;
    chunkBuffers.releaseAll();

    if (secureChannelTimeout != null) {
      secureChannelTimeout.cancel(false);
      secureChannelTimeout = null;
    }

    super.channelInactive(ctx);
  }

  @Override
  protected void handlerRemoved0(ChannelHandlerContext ctx) throws Exception {
    chunkBuffers.releaseAll();

    super.handlerRemoved0(ctx);
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
    failed = true;
    chunkBuffers.releaseAll();

    //noinspection DuplicatedCode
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
    if (failed) {
      buffer.skipBytes(buffer.readableBytes());
      return;
    }

    if (buffer.readableBytes() >= HEADER_LENGTH) {
      int messageLength = getMessageLength(buffer, maxChunkSize);

      if (buffer.readableBytes() >= messageLength) {
        MessageType messageType =
            MessageType.fromMediumInt(buffer.getMediumLE(buffer.readerIndex()));

        switch (messageType) {
          case OpenSecureChannel:
            onOpenSecureChannel(ctx, buffer.readSlice(messageLength));
            break;

          case CloseSecureChannel:
            LOGGER.debug("Received CloseSecureChannelRequest");

            buffer.skipBytes(messageLength);

            if (secureChannelTimeout != null) {
              secureChannelTimeout.cancel(false);
              secureChannelTimeout = null;
            }

            failed = true;
            ctx.close();
            break;

          default:
            throw new UaException(
                StatusCodes.Bad_TcpMessageTypeInvalid, "unexpected MessageType: " + messageType);
        }
      }
    }
  }

  private void onOpenSecureChannel(ChannelHandlerContext ctx, ByteBuf buffer) throws UaException {
    buffer.skipBytes(3); // Skip messageType

    char chunkType = (char) buffer.readByte();

    buffer.skipBytes(4); // Skip messageSize

    final long secureChannelId = buffer.readUnsignedIntLE();

    final AsymmetricSecurityHeader header =
        AsymmetricSecurityHeader.decode(
            buffer, application.getEncodingContext().getEncodingLimits());

    AsymmetricSecurityHeader acceptedHeader = headerRef.get();

    if (acceptedHeader != null && !header.equals(acceptedHeader)) {
      throw new UaException(
          StatusCodes.Bad_SecurityChecksFailed,
          "subsequent AsymmetricSecurityHeader did not match");
    }

    if (secureChannelId != 0) {
      if (secureChannel == null) {
        throw new UaException(
            StatusCodes.Bad_TcpSecureChannelUnknown,
            "unknown secure channel id: " + secureChannelId);
      }

      if (secureChannelId != secureChannel.getChannelId()) {
        throw new UaException(
            StatusCodes.Bad_TcpSecureChannelUnknown,
            "unknown secure channel id: " + secureChannelId);
      }
    }

    if (secureChannel == null) {
      secureChannel = createSecureChannel(header);
    }

    // Set only after the checks above, so a header they refuse never counts as accepted.
    headerRef.set(header);

    // Before attempting decryption, ensure the SecurityPolicy used in the
    // AsymmetricSecurityHeader is one that is supported by the configured
    // endpoints. An established channel has passed this check already.
    if (!isForEstablishedChannel(header)) {
      requireMatchingEndpoint(ctx, header);
    }

    //noinspection DuplicatedCode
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
      headerRef.set(null);

      ByteBuf message;
      long requestId;
      byte[] requestSignature;

      try {
        ChunkDecoder.DecodedMessage decodedMessage =
            chunkDecoder.decodeAsymmetric(secureChannel, buffersToDecode);

        message = decodedMessage.getMessage();
        requestId = decodedMessage.getRequestId();
        requestSignature = decodedMessage.getSignature();
      } catch (MessageAbortException e) {
        LOGGER.warn(
            "Received message abort chunk; error={}, reason={}", e.getStatusCode(), e.getMessage());
        return;
      } catch (MessageDecodeException e) {
        LOGGER.error("Error decoding asymmetric message", e);

        failed = true;
        ctx.executor()
            .schedule(() -> ctx.close(), new Random().nextInt(1000), TimeUnit.MILLISECONDS);

        return;
      }

      OpenSecureChannelRequest request = null;

      try {
        request = decodeOpenSecureChannelRequest(message);

        LOGGER.debug(
            "Received OpenSecureChannelRequest ({}, id={}).",
            request.getRequestType(),
            secureChannelId);

        if (request.getRequestType() == SecurityTokenRequestType.Renew) {
          if (secureChannelId == 0L) {
            throw new UaException(
                StatusCodes.Bad_SecurityChecksFailed,
                "secure channel renewal for secureChannelId=0");
          }
        } else if (request.getRequestType() == SecurityTokenRequestType.Issue
            && secureChannel.getChannelSecurity() != null) {
          // An established channel can only be renewed, never re-issued. A second Issue would be
          // chained off the current input key material on the renewal derivation path while the
          // peer believes it performed a fresh issue, and would re-bind the channel
          // thumbprint/security-mode contrary to the first-response-only binding of Part 6 6.7.5.
          // Reject here, before any such mutation, so the original binding stays effective.
          throw new UaException(
              StatusCodes.Bad_SecurityChecksFailed,
              "secure channel issue for an already-established channel");
        }

        sendOpenSecureChannelResponse(ctx, requestId, header, request, requestSignature);
      } catch (UaException e) {
        UInteger requestHandle =
            request != null ? request.getRequestHeader().getRequestHandle() : uint(0);

        sendOpenSecureChannelFault(ctx, requestId, requestHandle, requestSignature, e);
      } catch (Throwable t) {
        LOGGER.error("Error handling OpenSecureChannelRequest", t);

        failed = true;
        ctx.close();
      } finally {
        message.release();
        buffersToDecode.clear();
      }
    }
  }

  /**
   * Whether {@code header} is for the certificate that the current, established channel was opened
   * with.
   *
   * <p>Part 6 6.7.4: a channel keeps that certificate until it closes, so the client renews the
   * channel with it even after every endpoint has been given a new one.
   */
  private boolean isForEstablishedChannel(AsymmetricSecurityHeader header) throws UaException {
    return secureChannel.getChannelSecurity() != null
        && secureChannel.getLocalCertificateThumbprint().equals(header.getReceiverThumbprint());
  }

  /**
   * Require an endpoint with the channel's SecurityPolicy and the certificate in {@code header}.
   */
  private void requireMatchingEndpoint(ChannelHandlerContext ctx, AsymmetricSecurityHeader header)
      throws UaException {

    String endpointUrl = ctx.channel().attr(UascServerHelloHandler.ENDPOINT_URL_KEY).get();

    if (application.getEndpointDescriptions().stream()
        .noneMatch(e -> {
          boolean transportMatch =
              Objects.equals(e.getTransportProfileUri(), transportProfile.getUri());

          boolean pathMatch =
              Objects.equals(
                  EndpointUtil.getPath(e.getEndpointUrl()), EndpointUtil.getPath(endpointUrl));

          boolean securityPolicyMatch =
              Objects.equals(e.getSecurityPolicyUri(), secureChannel.getSecurityPolicy().getUri());

          boolean thumbprintMatch = true;
          if (!header.getReceiverThumbprint().isNullOrEmpty()) {
            thumbprintMatch =
                Arrays.equals(
                    DigestUtil.sha1(e.getServerCertificate().bytesOrEmpty()),
                    header.getReceiverThumbprint().bytesOrEmpty());
          }

          // allow a matched endpoint OR any unsecured connection, regardless of the
          // endpoint security, so that the receiving ServerApplication can decide if
          // it wants to allow unsecured Discovery services.
          return transportMatch
              && pathMatch
              && thumbprintMatch
              && (securityPolicyMatch || secureChannel.getSecurityPolicy() == SecurityPolicy.None);
        })) {

      String message =
          String.format(
              "no matching endpoint found: "
                  + "transportProfile=%s, endpointUrl=%s, securityPolicy=%s",
              transportProfile, endpointUrl, secureChannel.getSecurityPolicy());

      throw new UaException(StatusCodes.Bad_SecurityChecksFailed, message);
    }
  }

  /**
   * Decode the body of an OpenSecureChannel message whose chunks passed their security checks.
   *
   * @param message the decoded message body.
   * @return the OpenSecureChannelRequest it holds.
   * @throws UaException with the decoder's status, or {@code Bad_DecodingError}, if the body does
   *     not decode to an OpenSecureChannelRequest.
   */
  private OpenSecureChannelRequest decodeOpenSecureChannelRequest(ByteBuf message)
      throws UaException {

    UaMessageType decoded;
    try {
      decoded = binaryDecoder.setBuffer(message).decodeMessage(null);
    } catch (UaSerializationException e) {
      throw new UaException(e);
    } catch (RuntimeException e) {
      // A truncated body fails in a primitive read, with an IndexOutOfBoundsException.
      throw new UaException(StatusCodes.Bad_DecodingError, e);
    }

    if (decoded instanceof OpenSecureChannelRequest request) {
      return request;
    } else {
      throw new UaException(
          StatusCodes.Bad_DecodingError,
          "expected OpenSecureChannelRequest: " + decoded.getClass().getSimpleName());
    }
  }

  /**
   * Create the channel for a client's first OpenSecureChannel message.
   *
   * @param header the header of the message's first chunk.
   * @return a channel with the SecurityPolicy and, if that isn't None, the certificates and key
   *     pair {@code header} calls for.
   * @throws UaException if the SecurityPolicy, the thumbprint of the server's certificate, or the
   *     client's certificate chain isn't accepted.
   */
  private ServerSecureChannel createSecureChannel(AsymmetricSecurityHeader header)
      throws UaException {

    var channel = new ServerSecureChannel();
    channel.setChannelId(application.getNextSecureChannelId());

    String securityPolicyUri = header.getSecurityPolicyUri();
    SecurityPolicy securityPolicy = SecurityPolicy.fromUri(securityPolicyUri);

    channel.setSecurityPolicy(securityPolicy);

    if (securityPolicy != SecurityPolicy.None) {
      if (header.getReceiverThumbprint().isNullOrEmpty()) {
        // Part 6 6.7.2.3: the receiver certificate thumbprint identifies the public key used
        // to encrypt the message and is required whenever the OPN is asymmetrically secured.
        // Reject explicitly rather than relying on certificate or endpoint lookups to fail,
        // so the client receives an ERR message identifying the actual problem.
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed,
            "receiverCertificateThumbprint must be present when SecurityPolicy is not None");
      }

      CertificateManager certificateManager = application.getCertificateManager();

      Optional<X509Certificate[]> localCertificateChain =
          certificateManager.getCertificateChain(header.getReceiverThumbprint());

      Optional<KeyPair> keyPair = certificateManager.getKeyPair(header.getReceiverThumbprint());

      if (localCertificateChain.isPresent() && keyPair.isPresent()) {
        channel.setRemoteCertificate(header.getSenderCertificate().bytesOrEmpty());

        CertificateGroup certificateGroup =
            application
                .getCertificateManager()
                .getCertificateGroup(header.getReceiverThumbprint())
                .orElseThrow(() ->
                    new UaException(
                        StatusCodes.Bad_SecurityChecksFailed,
                        "no certificate group for provided thumbprint"));

        CertificateValidator certificateValidator = certificateGroup.getCertificateValidator();

        certificateValidator.validateCertificateChain(
            channel.getRemoteCertificateChain(), null, null, securityPolicy.getProfile());

        X509Certificate[] chain = localCertificateChain.get();
        if (securityPolicy.getProfile().secureChannelEnhancements()) {
          CertificateCompatibility.checkCompatible(securityPolicy.getProfile(), chain[0]);
        }

        channel.setLocalCertificate(chain[0]);
        channel.setLocalCertificateChain(chain);
        channel.setKeyPair(keyPair.get());
      } else {
        throw new UaException(
            StatusCodes.Bad_CertificateInvalid, "no certificate for provided thumbprint");
      }
    }

    return channel;
  }

  /**
   * Answer an OpenSecureChannel request refused after its security was verified, then close the
   * channel.
   *
   * <p>Part 6 §6.7.4: "If an error occurs after the Server has verified Message security it shall
   * return a ServiceFault instead of a OpenSecureChannel response." The fault is secured as the
   * response would have been, so the client can verify it and report its status. The channel closes
   * after a refused Renew too, since a refusal from {@link #openSecureChannel} may come after the
   * channel's nonces were replaced.
   */
  private void sendOpenSecureChannelFault(
      ChannelHandlerContext ctx,
      long requestId,
      UInteger requestHandle,
      byte @Nullable [] requestSignature,
      UaException refusal) {

    LOGGER.debug(
        "[remote={}] OpenSecureChannelRequest refused: {}",
        ctx.channel().remoteAddress(),
        refusal.getStatusCode(),
        refusal);

    failed = true;

    var serviceFault =
        new ServiceFault(
            new ResponseHeader(
                DateTime.now(), requestHandle, refusal.getStatusCode(), null, null, null));

    // Part 6 §6.7.5: the signature of the first OpenSecureChannel response also covers the
    // signature of the first request. A fault that answers the first request is that response.
    // Its type may be unknown, so the channel's own state says whether it is the first.
    byte @Nullable [] additionalSignedBytes =
        secureChannel.getChannelSecurity() == null
                && secureChannel.getSecurityPolicyProfile().secureChannelEnhancements()
            ? requestSignature
            : null;

    ByteBuf messageBuffer = BufferUtil.pooledBuffer();

    try {
      binaryEncoder.setBuffer(messageBuffer);
      binaryEncoder.encodeMessage(null, serviceFault);

      checkMessageSize(messageBuffer);

      EncodedMessage encodedMessage =
          chunkEncoder.encodeAsymmetric(
              secureChannel,
              requestId,
              messageBuffer,
              MessageType.OpenSecureChannel,
              additionalSignedBytes);

      ctx.writeAndFlush(composite(encodedMessage)).addListener(future -> ctx.close());

      // As after an Error, don't wait on a client that isn't reading.
      ctx.executor().schedule(() -> ctx.close(), 2, TimeUnit.SECONDS);
    } catch (MessageEncodeException | UaSerializationException e) {
      LOGGER.error("Error encoding OpenSecureChannel ServiceFault: {}", e.getMessage(), e);

      try {
        ExceptionHandler.sendErrorMessage(ctx, refusal);
      } catch (Exception ex) {
        ctx.close();
      }
    } finally {
      messageBuffer.release();
    }
  }

  private void sendOpenSecureChannelResponse(
      ChannelHandlerContext ctx,
      long requestId,
      AsymmetricSecurityHeader header,
      OpenSecureChannelRequest request,
      byte @Nullable [] requestSignature)
      throws Exception {

    ByteBuf messageBuffer = BufferUtil.pooledBuffer();

    try {
      OpenSecureChannelResponse response = openSecureChannel(ctx, header, request);

      binaryEncoder.setBuffer(messageBuffer);
      binaryEncoder.encodeMessage(null, response);

      checkMessageSize(messageBuffer);

      byte[] additionalSignedBytes = getAdditionalSignedBytes(request, requestSignature);

      EncodedMessage encodedMessage =
          chunkEncoder.encodeAsymmetric(
              secureChannel,
              requestId,
              messageBuffer,
              MessageType.OpenSecureChannel,
              additionalSignedBytes);

      if (additionalSignedBytes != null) {
        byte[] signature = encodedMessage.getSignature();
        if (signature == null) {
          throw new UaException(
              StatusCodes.Bad_SecurityChecksFailed, "missing OpenSecureChannel response signature");
        }
        secureChannel.setChannelThumbprint(ByteString.of(signature));
      }

      if (!symmetricHandlerAdded) {
        var symmetricHandler =
            new UascServerSymmetricHandler(
                config,
                application,
                transportProfile,
                channelParameters,
                chunkEncoder,
                chunkDecoder,
                secureChannel,
                tokenDeadlines);

        ctx.pipeline().addBefore(ctx.name(), null, symmetricHandler);

        symmetricHandlerAdded = true;
      }

      ctx.writeAndFlush(composite(encodedMessage), ctx.voidPromise());

      LOGGER.debug("Sent OpenSecureChannelResponse.");
    } catch (MessageEncodeException e) {
      // This handler answers a failure with an Error, such as the Bad_ResponseTooLarge of Part 6
      // 7.1.2.3. The handlers after it in the pipeline don't answer the client at all.
      LOGGER.error("Error encoding OpenSecureChannelResponse: {}", e.getMessage(), e);
      exceptionCaught(ctx, e);
    } catch (UaSerializationException e) {
      LOGGER.error("Error serializing OpenSecureChannelResponse: {}", e.getMessage(), e);
      exceptionCaught(ctx, e);
    } finally {
      messageBuffer.release();
    }
  }

  private static CompositeByteBuf composite(EncodedMessage encodedMessage) {
    CompositeByteBuf chunkComposite = BufferUtil.compositeBuffer();

    for (ByteBuf chunk : encodedMessage.getMessageChunks()) {
      chunkComposite.addComponent(chunk);
      chunkComposite.writerIndex(chunkComposite.writerIndex() + chunk.readableBytes());
    }

    return chunkComposite;
  }

  private byte @Nullable [] getAdditionalSignedBytes(
      OpenSecureChannelRequest request, byte @Nullable [] requestSignature) throws UaException {

    if (request.getRequestType() != SecurityTokenRequestType.Issue
        || !secureChannel.getSecurityPolicyProfile().secureChannelEnhancements()) {
      return null;
    }

    if (requestSignature == null) {
      throw new UaException(
          StatusCodes.Bad_SecurityChecksFailed, "missing OpenSecureChannel request signature");
    }

    return requestSignature;
  }

  private OpenSecureChannelResponse openSecureChannel(
      ChannelHandlerContext ctx, AsymmetricSecurityHeader header, OpenSecureChannelRequest request)
      throws UaException {

    SecurityTokenRequestType requestType = request.getRequestType();

    if (requestType == SecurityTokenRequestType.Issue) {
      secureChannel.setMessageSecurityMode(request.getSecurityMode());

      String endpointUrl = ctx.channel().attr(UascServerHelloHandler.ENDPOINT_URL_KEY).get();

      SecurityPolicy securityPolicy = secureChannel.getSecurityPolicy();

      EndpointSelectionKey selectionKey =
          EndpointSelectionKey.of(
              transportProfile,
              endpointUrl,
              securityPolicy,
              request.getSecurityMode(),
              header.getReceiverThumbprint());

      Optional<EndpointDescription> endpoint =
          application.selectEndpoint(selectionKey, endpointUrl);

      if (endpoint.isPresent()) {
        ctx.channel().attr(ENDPOINT_KEY).set(endpoint.get());
      } else if (securityPolicy != SecurityPolicy.None) {
        String message =
            String.format(
                "no matching endpoint found: transportProfile=%s, endpointUrl=%s,"
                    + " thumbprint=%s, securityPolicy=%s, securityMode=%s",
                transportProfile,
                endpointUrl,
                header.getReceiverThumbprint(),
                securityPolicy,
                request.getSecurityMode());

        throw new UaException(StatusCodes.Bad_SecurityChecksFailed, message);
      }
      // else: an unsecured channel that matched no explicit SecurityPolicy.None endpoint stays
      // open with no endpoint association. This is a discovery-only state: the receiving
      // ServerApplication decides whether to allow unsecured Discovery services, and no arbitrary
      // secured endpoint is selected to represent the channel. The pre-decryption check in
      // onOpenSecureChannel already guaranteed some endpoint exists for this transport and path.
    } else if (requestType == SecurityTokenRequestType.Renew) {
      if (secureChannel.getMessageSecurityMode() != request.getSecurityMode()) {
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed,
            "secure channel renewal requested a different MessageSecurityMode.");
      }
    }

    long channelLifetime = request.getRequestedLifetime().longValue();

    channelLifetime =
        Math.min(channelLifetime, config.getMaximumSecureChannelLifetime().longValue());
    channelLifetime =
        Math.max(channelLifetime, config.getMinimumSecureChannelLifetime().longValue());

    SecurityKeys newKeys = null;

    if (secureChannel.isSymmetricSigningEnabled()) {
      // Validate the remote nonce; it must be non-null and the correct length for the security
      // algorithm.
      ByteString remoteNonce = request.getClientNonce();

      NonceUtil.validateNonce(remoteNonce, secureChannel.getSecurityPolicy());

      KeyPair localEphemeralKeyPair = null;
      ByteString localNonce;

      SecurityPolicyProfile profile = secureChannel.getSecurityPolicyProfile();
      if (profile.usesEphemeralKeyAgreement()) {
        localEphemeralKeyPair = ChannelSecurity.generateEphemeralKeyPair(profile);
        localNonce = ChannelSecurity.encodeEphemeralPublicKey(profile, localEphemeralKeyPair);
      } else {
        localNonce = generateNonce(secureChannel.getSecurityPolicy());
      }

      secureChannel.setLocalNonce(localNonce);
      secureChannel.setRemoteNonce(remoteNonce);

      if (localEphemeralKeyPair != null) {
        newKeys =
            ChannelSecurity.generateKeyPair(
                secureChannel,
                localEphemeralKeyPair,
                secureChannel.getRemoteNonce(),
                secureChannel.getLocalNonce(),
                remoteNonce);
      } else {
        newKeys =
            ChannelSecurity.generateKeyPair(
                secureChannel, secureChannel.getRemoteNonce(), secureChannel.getLocalNonce());
      }
    }

    // Part 4 5.6.2.2: a token expires once its lifetime, added to its CreatedAt time, has passed.
    // So the token is created only once its keys are made, and its CreatedAt, its expiry and the
    // channel's close all start from this instant. The listener, application code, runs after.
    ChannelSecurityToken newToken =
        new ChannelSecurityToken(
            uint(secureChannel.getChannelId()),
            uint(application.getNextSecureChannelTokenId()),
            DateTime.now(),
            uint(channelLifetime));

    ChannelSecurity oldSecrets = secureChannel.getChannelSecurity();
    SecurityKeys oldKeys = oldSecrets != null ? oldSecrets.getCurrentKeys() : null;
    ChannelSecurityToken oldToken = oldSecrets != null ? oldSecrets.getCurrentToken() : null;

    ChannelSecurity newSecrets = new ChannelSecurity(newKeys, newToken, oldKeys, oldToken);

    secureChannel.setChannelSecurity(newSecrets);
    tokenDeadlines.tokenIssued(newToken.getTokenId().longValue(), channelLifetime);
    scheduleLifetimeClose(ctx, channelLifetime);

    SecurityKeysListener listener = application.getSecurityKeysListener();

    if (listener != null && newKeys != null) {
      listener.onSecurityKeysCreated(SecurityKeyset.from(secureChannel, newKeys, newToken));
    }

    ResponseHeader responseHeader =
        new ResponseHeader(
            DateTime.now(),
            request.getRequestHeader().getRequestHandle(),
            StatusCode.GOOD,
            null,
            null,
            null);

    return new OpenSecureChannelResponse(
        responseHeader, uint(PROTOCOL_VERSION), newToken, secureChannel.getLocalNonce());
  }

  /**
   * Closes the channel once the token just issued has expired and the overlap period has elapsed,
   * unless a Renew issues a newer token first.
   */
  private void scheduleLifetimeClose(ChannelHandlerContext ctx, long lifetime) {
    // Part 4 5.6.2.1: a SecureChannel exists until its last token has expired and the overlap
    // period has elapsed. The overlap is a quarter of the lifetime, the period for which clients
    // accept messages secured with an expired token. It is kept in long: at the largest UInt32
    // lifetime, the close comes after more milliseconds than a UInt32 holds.
    //
    // The close runs on the channel's event loop, the thread that decodes a Renew, so it can't
    // land in the middle of one, and a Renew cancels it even past its deadline. A failed cancel
    // means the close has already run.
    if (secureChannelTimeout == null || secureChannelTimeout.cancel(false)) {
      long closeAfter = lifetime + lifetime / 4;

      secureChannelTimeout =
          ctx.executor()
              .schedule(
                  () -> {
                    LOGGER.debug(
                        "SecureChannel not renewed within its lifetime of {}ms and overlap;"
                            + " closing. id={}, channel={}",
                        lifetime,
                        secureChannel.getChannelId(),
                        ctx.channel());

                    ctx.close();
                  },
                  closeAfter,
                  TimeUnit.MILLISECONDS);
    }
  }

  private void checkMessageSize(ByteBuf messageBuffer) throws UaSerializationException {
    int messageSize = messageBuffer.readableBytes();
    int remoteMaxMessageSize = channelParameters.getRemoteMaxMessageSize();

    if (remoteMaxMessageSize > 0 && messageSize > remoteMaxMessageSize) {
      throw new UaSerializationException(
          StatusCodes.Bad_ResponseTooLarge,
          "response exceeds remote max message size: "
              + messageSize
              + " > "
              + remoteMaxMessageSize);
    }
  }
}
