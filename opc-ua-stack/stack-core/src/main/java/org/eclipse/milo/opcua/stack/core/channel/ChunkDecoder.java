/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.channel;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.util.ReferenceCountUtil;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.headers.AsymmetricSecurityHeader;
import org.eclipse.milo.opcua.stack.core.channel.headers.SecureMessageHeader;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.util.BufferUtil;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decodes OPC UA Secure Conversation chunks into complete service payload messages.
 *
 * <p>The decoder mirrors {@link ChunkEncoder}: asymmetric chunks are used for OpenSecureChannel
 * traffic protected with endpoint certificates, and symmetric chunks are used after a channel token
 * has installed directional symmetric keys. The symmetric path accepts the current token and,
 * during token renewal, the previous token retained by {@link ChannelSecurity}.
 *
 * <p>Each chunk is processed in the order required by UASC framing: read the security header,
 * decrypt when needed, verify the signature or authentication data, validate the sequence header,
 * remove padding, and append the body bytes to the decoded message. Abort chunks are surfaced as
 * {@link MessageAbortException}; security and framing failures are surfaced as {@link
 * MessageDecodeException}.
 *
 * <p>AEAD profiles always authenticate the chunk with a nonce derived from the current token id and
 * the last accepted sequence number. In {@code SignAndEncrypt}, the secure message and symmetric
 * security headers are associated data while the SequenceHeader and body are decrypted and
 * authenticated together. In {@code Sign}, the plaintext secure message header, symmetric security
 * header, SequenceHeader, and body are authenticated by a tag-only signature footer. The decoder
 * predicts the nonce before trusting the current SequenceHeader, so replayed or corrupted chunks
 * are rejected before their sequence number can advance the stream.
 *
 * <p>A decoder instance tracks incoming sequence numbers for the stream it is assigned to. Use one
 * decoder per ordered channel stream so sequence validation reflects the peer's actual message
 * order.
 */
public final class ChunkDecoder {

  private final AsymmetricDecoder asymmetricDecoder = new AsymmetricDecoder();
  private final SymmetricDecoder symmetricDecoder = new SymmetricDecoder();

  void setSymmetricCipherForTest(Cipher cipher, long tokenId) {
    symmetricDecoder.cipher = cipher;
    symmetricDecoder.cipherId = tokenId;
  }

  private volatile long lastSequenceNumber = -1L;

  private final ChannelParameters parameters;
  private final EncodingLimits encodingLimits;

  public ChunkDecoder(ChannelParameters parameters, EncodingLimits encodingLimits) {
    this.parameters = parameters;
    this.encodingLimits = encodingLimits;
  }

  /** Decodes one OpenSecureChannel message from chunks carrying asymmetric security headers. */
  public DecodedMessage decodeAsymmetric(SecureChannel channel, List<ByteBuf> chunkBuffers)
      throws MessageAbortException, MessageDecodeException {

    return decodeAsymmetric(channel, chunkBuffers, null);
  }

  /**
   * Decodes one OpenSecureChannel message and, when supplied, appends extra bytes to the
   * application-signature verification input.
   *
   * <p>The extra bytes are not part of the encoded chunk. They are the peer bytes that
   * SecureChannel-enhancement profiles require the asymmetric signature to cover, such as the first
   * OpenSecureChannel request signature when verifying the first response.
   *
   * @param channel the SecureChannel state used for certificates, policy, and nonces.
   * @param chunkBuffers the chunk buffers that make up one OpenSecureChannel message.
   * @param additionalSignedBytes extra bytes expected after the chunk bytes in the signature input.
   * @return the decoded message and the last asymmetric signature, when one was present.
   * @throws MessageAbortException if the peer sent an abort chunk.
   * @throws MessageDecodeException if framing, decryption, or signature verification fails.
   */
  public DecodedMessage decodeAsymmetric(
      SecureChannel channel, List<ByteBuf> chunkBuffers, byte @Nullable [] additionalSignedBytes)
      throws MessageAbortException, MessageDecodeException {

    return decode(asymmetricDecoder, channel, chunkBuffers, additionalSignedBytes);
  }

  /**
   * Decodes one service message from chunks carrying symmetric security headers.
   *
   * <p>Before decoding chunk bodies, this method verifies that every chunk references the channel's
   * current token or previous renewal token.
   */
  public DecodedMessage decodeSymmetric(SecureChannel channel, List<ByteBuf> chunkBuffers)
      throws MessageAbortException, MessageDecodeException {

    boolean validated = false;

    try {
      validateSymmetricSecurityHeaders(channel, chunkBuffers);
      validated = true;
    } catch (UaException e) {
      throw new MessageDecodeException(e);
    } finally {
      if (!validated) {
        releaseAll(chunkBuffers);
      }
    }

    return decode(symmetricDecoder, channel, chunkBuffers, null);
  }

  /**
   * Decodes one single-chunk service message carrying a symmetric security header without
   * allocating an intermediate chunk list or composite buffer.
   *
   * <p>Ownership of {@code chunkBuffer} transfers to this method: on success the returned {@link
   * DecodedMessage#getMessage()} retains it and the caller must release that buffer; on failure
   * this method releases {@code chunkBuffer}.
   */
  public DecodedMessage decodeSymmetric(SecureChannel channel, ByteBuf chunkBuffer)
      throws MessageAbortException, MessageDecodeException {

    boolean decoded = false;
    try {
      validateSymmetricSecurityHeader(channel, chunkBuffer);
      DecodedMessage decodedMessage =
          symmetricDecoder.decodeSingleChunk(channel, chunkBuffer, null);
      decoded = true;
      return decodedMessage;
    } catch (UaException e) {
      throw new MessageDecodeException(e);
    } finally {
      if (!decoded) {
        ReferenceCountUtil.safeRelease(chunkBuffer);
      }
    }
  }

  /**
   * Decode a single symmetric chunk in place within {@code chunkBuffer}'s current readable window
   * ({@code [readerIndex, writerIndex)}) without transferring ownership or allocating a {@link
   * DecodedMessage}.
   *
   * <p>On normal return, {@code chunkBuffer}'s reader and writer indices bound the decoded message
   * body and the request id is returned.
   */
  public long decodeSymmetricSingleChunkInPlace(SecureChannel channel, ByteBuf chunkBuffer)
      throws MessageAbortException, MessageDecodeException {

    try {
      return symmetricDecoder.decodeSingleChunkInPlace(channel, chunkBuffer);
    } catch (UaException e) {
      throw new MessageDecodeException(e);
    }
  }

  private static DecodedMessage decode(
      AbstractDecoder decoder,
      SecureChannel channel,
      List<ByteBuf> chunkBuffers,
      byte @Nullable [] additionalSignedBytes)
      throws MessageAbortException, MessageDecodeException {

    if (chunkBuffers.size() == 1) {
      ByteBuf singleChunk = chunkBuffers.get(0);
      boolean decoded = false;
      try {
        DecodedMessage decodedMessage =
            decoder.decodeSingleChunk(channel, singleChunk, additionalSignedBytes);
        decoded = true;
        return decodedMessage;
      } catch (UaException e) {
        throw new MessageDecodeException(e);
      } finally {
        if (!decoded) {
          ReferenceCountUtil.safeRelease(singleChunk);
        }
      }
    }

    CompositeByteBuf composite = BufferUtil.compositeBuffer();
    List<ByteBuf> buffersToDecode = new ArrayList<>(chunkBuffers);
    boolean decoded = false;

    try {
      DecodedMessage decodedMessage =
          decoder.decode(channel, composite, buffersToDecode, additionalSignedBytes);
      decoded = true;
      return decodedMessage;
    } catch (UaException e) {
      throw new MessageDecodeException(e);
    } finally {
      if (!decoded) {
        ReferenceCountUtil.safeRelease(composite);
        releaseAll(buffersToDecode);
      }
    }
  }

  private static void releaseAll(List<ByteBuf> chunkBuffers) {
    chunkBuffers.forEach(ReferenceCountUtil::safeRelease);
  }

  private static void validateSymmetricSecurityHeader(
      SecureChannel secureChannel, ByteBuf chunkBuffer) throws UaException {

    if (chunkBuffer.readableBytes() < SecureMessageHeader.SECURE_MESSAGE_HEADER_SIZE + 4) {
      throw new UaException(
          StatusCodes.Bad_SecurityChecksFailed,
          "chunk shorter than symmetric security header: " + chunkBuffer.readableBytes());
    }

    ChannelSecurity channelSecurity = secureChannel.getChannelSecurity();
    long currentTokenId =
        channelSecurity != null ? channelSecurity.getCurrentToken().getTokenId().longValue() : 0L;

    // tokenId starts after messageType + chunkType + messageSize + secureChannelId
    long tokenId = chunkBuffer.getUnsignedIntLE(chunkBuffer.readerIndex() + 3 + 1 + 4 + 4);

    if (tokenId != currentTokenId) {
      long previousTokenId =
          channelSecurity != null
              ? channelSecurity.getPreviousToken().map(t -> t.getTokenId().longValue()).orElse(-1L)
              : -1L;

      if (tokenId != previousTokenId) {
        String message =
            String.format(
                "received unknown secure channel token: "
                    + "tokenId=%s currentTokenId=%s previousTokenId=%s",
                tokenId, currentTokenId, previousTokenId);

        throw new UaException(StatusCodes.Bad_SecureChannelTokenUnknown, message);
      }
    }
  }

  private static void validateSymmetricSecurityHeaders(
      SecureChannel secureChannel, List<ByteBuf> chunkBuffers) throws UaException {

    ChannelSecurity channelSecurity = secureChannel.getChannelSecurity();
    long currentTokenId =
        channelSecurity != null ? channelSecurity.getCurrentToken().getTokenId().longValue() : 0L;
    long previousTokenId = -2L;

    for (ByteBuf chunkBuffer : chunkBuffers) {
      if (chunkBuffer.readableBytes() < SecureMessageHeader.SECURE_MESSAGE_HEADER_SIZE + 4) {
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed,
            "chunk shorter than symmetric security header: " + chunkBuffer.readableBytes());
      }

      // tokenId starts after messageType + chunkType + messageSize + secureChannelId
      long tokenId = chunkBuffer.getUnsignedIntLE(chunkBuffer.readerIndex() + 3 + 1 + 4 + 4);

      if (tokenId != currentTokenId) {
        if (previousTokenId == -2L) {
          previousTokenId =
              channelSecurity != null
                  ? channelSecurity
                      .getPreviousToken()
                      .map(t -> t.getTokenId().longValue())
                      .orElse(-1L)
                  : -1L;
        }
        if (tokenId != previousTokenId) {
          String message =
              String.format(
                  "received unknown secure channel token: "
                      + "tokenId=%s currentTokenId=%s previousTokenId=%s",
                  tokenId, currentTokenId, previousTokenId);

          throw new UaException(StatusCodes.Bad_SecureChannelTokenUnknown, message);
        }
      }
    }
  }

  /** A full decoded message, assembled from one or more successfully decoded chunks. */
  public static class DecodedMessage {

    private final ByteBuf message;
    private final long requestId;
    private final byte @Nullable [] signature;

    private DecodedMessage(ByteBuf message, long requestId, byte @Nullable [] signature) {
      this.message = message;
      this.requestId = requestId;
      this.signature = signature;
    }

    public ByteBuf getMessage() {
      return message;
    }

    public long getRequestId() {
      return requestId;
    }

    /**
     * Returns the last application-signature bytes read from this message.
     *
     * <p>OpenSecureChannel issue/response handlers keep this value as the SecureChannel-enhancement
     * binding input. Symmetric and unsigned messages return {@code null}.
     *
     * @return the last asymmetric signature, or {@code null}.
     */
    public byte @Nullable [] getSignature() {
      return signature;
    }
  }

  private abstract class AbstractDecoder {

    DecodedMessage decodeSingleChunk(
        SecureChannel channel, ByteBuf chunkBuffer, byte @Nullable [] additionalSignedBytes)
        throws MessageAbortException, UaException {

      int cipherTextBlockSize = getCipherTextBlockSize(channel);
      boolean encrypted = isEncryptionEnabled(channel);
      boolean signed = isSigningEnabled(channel);
      int signatureSize = signed || encrypted ? getSignatureSize(channel) : 0;
      boolean aead = isAead(channel);
      boolean aeadEncryption = encrypted && aead;

      final char chunkType = (char) chunkBuffer.getByte(3);

      chunkBuffer.skipBytes(SecureMessageHeader.SECURE_MESSAGE_HEADER_SIZE);

      readSecurityHeader(channel, chunkBuffer);

      int encryptedStart = chunkBuffer.readerIndex();
      byte[] lastSignature = null;

      if (!isAsymmetric() && !aead && (encrypted || signed)) {
        unprotectSymmetricCbcChunk(
            channel, chunkBuffer, encrypted, signed, cipherTextBlockSize, signatureSize);
      } else {
        if (encrypted) {
          decryptChunk(channel, chunkBuffer);
        }

        chunkBuffer.readerIndex(0);

        if (signed && !aeadEncryption) {
          lastSignature =
              verifyChunk(channel, chunkBuffer, additionalSignedBytes, lastSequenceNumber);
        }
      }

      chunkBuffer.readerIndex(0);
      final int paddingOverhead = encrypted ? getPaddingOverhead(channel, cipherTextBlockSize) : 0;
      final int paddingSize =
          encrypted ? getPaddingSize(channel, cipherTextBlockSize, signatureSize, chunkBuffer) : 0;
      final int footerSignatureSize = aeadEncryption ? 0 : signatureSize;
      final int bodyEnd =
          chunkBuffer.readableBytes() - footerSignatureSize - paddingOverhead - paddingSize;

      chunkBuffer.readerIndex(encryptedStart);

      long sequenceNumber = chunkBuffer.readUnsignedIntLE();
      long requestId = chunkBuffer.readUnsignedIntLE();

      int bodyStart = chunkBuffer.readerIndex();
      if (bodyEnd < bodyStart) {
        throw new UaException(StatusCodes.Bad_SecurityChecksFailed, "bad padding size");
      }

      if (encrypted) {
        chunkBuffer.readerIndex(bodyEnd);
        verifyPadding(
            channel, cipherTextBlockSize, signatureSize, paddingOverhead, paddingSize, chunkBuffer);
      }

      if (!validateSequenceNumber(
          channel.getSecurityPolicyProfile(), lastSequenceNumber, sequenceNumber)) {
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed,
            String.format(
                "bad sequence number: %s, lastSequenceNumber=%s",
                sequenceNumber, lastSequenceNumber));
      }

      lastSequenceNumber = sequenceNumber;

      chunkBuffer.setIndex(bodyStart, bodyEnd);
      ByteBuf bodyBuffer = chunkBuffer;

      if (chunkType == 'A') {
        ErrorMessage errorMessage = ErrorMessage.decode(bodyBuffer);

        throw new MessageAbortException(
            errorMessage.getReason(), requestId, errorMessage.getError());
      }

      if (parameters.getLocalMaxMessageSize() > 0
          && bodyBuffer.readableBytes() > parameters.getLocalMaxMessageSize()) {

        String errorMessage =
            String.format(
                "message size exceeds configured limit: %s > %s",
                bodyBuffer.readableBytes(), parameters.getLocalMaxMessageSize());

        throw new UaException(StatusCodes.Bad_TcpMessageTooLarge, errorMessage);
      }

      return new DecodedMessage(bodyBuffer, requestId, lastSignature);
    }

    DecodedMessage decode(
        SecureChannel channel,
        CompositeByteBuf composite,
        List<ByteBuf> chunkBuffers,
        byte @Nullable [] additionalSignedBytes)
        throws MessageAbortException, UaException {

      int cipherTextBlockSize = getCipherTextBlockSize(channel);

      boolean encrypted = isEncryptionEnabled(channel);
      boolean signed = isSigningEnabled(channel);
      int signatureSize = signed || encrypted ? getSignatureSize(channel) : 0;
      boolean aead = isAead(channel);
      boolean aeadEncryption = encrypted && aead;

      long requestId = -1L;
      byte[] lastSignature = null;

      for (Iterator<ByteBuf> iterator = chunkBuffers.iterator(); iterator.hasNext(); ) {
        ByteBuf chunkBuffer = iterator.next();
        final char chunkType = (char) chunkBuffer.getByte(3);

        chunkBuffer.skipBytes(SecureMessageHeader.SECURE_MESSAGE_HEADER_SIZE);

        readSecurityHeader(channel, chunkBuffer);

        int encryptedStart = chunkBuffer.readerIndex();

        if (!isAsymmetric() && !aead && (encrypted || signed)) {
          unprotectSymmetricCbcChunk(
              channel, chunkBuffer, encrypted, signed, cipherTextBlockSize, signatureSize);
          chunkBuffer.readerIndex(0);
        } else {
          if (encrypted) {
            decryptChunk(channel, chunkBuffer);
          }

          chunkBuffer.readerIndex(0);

          if (signed && !aeadEncryption) {
            lastSignature =
                verifyChunk(channel, chunkBuffer, additionalSignedBytes, lastSequenceNumber);
          }
        }

        final int paddingOverhead =
            encrypted ? getPaddingOverhead(channel, cipherTextBlockSize) : 0;
        final int paddingSize =
            encrypted
                ? getPaddingSize(channel, cipherTextBlockSize, signatureSize, chunkBuffer)
                : 0;
        final int footerSignatureSize = aeadEncryption ? 0 : signatureSize;
        final int bodyEnd =
            chunkBuffer.readableBytes() - footerSignatureSize - paddingOverhead - paddingSize;

        chunkBuffer.readerIndex(encryptedStart);

        long sequenceNumber = chunkBuffer.readUnsignedIntLE();
        requestId = chunkBuffer.readUnsignedIntLE();

        int bodyStart = chunkBuffer.readerIndex();
        if (bodyEnd < bodyStart) {
          throw new UaException(StatusCodes.Bad_SecurityChecksFailed, "bad padding size");
        }

        ByteBuf bodyBuffer = chunkBuffer.readSlice(bodyEnd - bodyStart);

        if (encrypted) {
          verifyPadding(
              channel,
              cipherTextBlockSize,
              signatureSize,
              paddingOverhead,
              paddingSize,
              chunkBuffer);
        }

        if (!validateSequenceNumber(
            channel.getSecurityPolicyProfile(), lastSequenceNumber, sequenceNumber)) {
          throw new UaException(
              StatusCodes.Bad_SecurityChecksFailed,
              String.format(
                  "bad sequence number: %s, lastSequenceNumber=%s",
                  sequenceNumber, lastSequenceNumber));
        }

        lastSequenceNumber = sequenceNumber;

        if (chunkType == 'A') {
          ErrorMessage errorMessage = ErrorMessage.decode(bodyBuffer);

          throw new MessageAbortException(
              errorMessage.getReason(), requestId, errorMessage.getError());
        }

        iterator.remove();
        composite.addComponent(bodyBuffer);
        composite.writerIndex(composite.writerIndex() + bodyBuffer.readableBytes());
      }

      if (parameters.getLocalMaxMessageSize() > 0
          && composite.readableBytes() > parameters.getLocalMaxMessageSize()) {

        String errorMessage =
            String.format(
                "message size exceeds configured limit: %s > %s",
                composite.readableBytes(), parameters.getLocalMaxMessageSize());

        throw new UaException(StatusCodes.Bad_TcpMessageTooLarge, errorMessage);
      }

      return new DecodedMessage(composite, requestId, lastSignature);
    }

    protected void unprotectSymmetricCbcChunk(
        SecureChannel channel,
        ByteBuf chunkBuffer,
        boolean encrypted,
        boolean signed,
        int cipherTextBlockSize,
        int signatureSize)
        throws UaException {
      throw new UnsupportedOperationException();
    }

    private void decryptChunk(SecureChannel channel, ByteBuf chunkBuffer) throws UaException {
      if (isAead(channel) && chunkBuffer.readableBytes() < getSignatureSize(channel)) {
        // Some versions of the JDK's AES-GCM throw an unchecked exception for this.
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed, "chunk is shorter than its authentication tag");
      }

      int cipherTextBlockSize = getCipherTextBlockSize(channel);
      int blockCount = chunkBuffer.readableBytes() / cipherTextBlockSize;

      int plainTextBufferSize = cipherTextBlockSize * blockCount;

      ByteBuf plainTextBuffer = BufferUtil.pooledBuffer(plainTextBufferSize);

      ByteBuffer plainTextNioBuffer = plainTextBuffer.writerIndex(plainTextBufferSize).nioBuffer();

      ByteBuffer chunkNioBuffer = chunkBuffer.nioBuffer();

      try {
        Cipher cipher = getCipher(channel, chunkBuffer);

        assert (chunkBuffer.readableBytes() % cipherTextBlockSize == 0);

        if (isAsymmetric()) {
          for (int blockNumber = 0; blockNumber < blockCount; blockNumber++) {
            ((Buffer) chunkNioBuffer).limit(chunkNioBuffer.position() + cipherTextBlockSize);

            cipher.doFinal(chunkNioBuffer, plainTextNioBuffer);
          }
        } else {
          cipher.doFinal(chunkNioBuffer, plainTextNioBuffer);
        }

        /* Write plainTextBuffer back into the chunk buffer we decrypted from. */
        ((Buffer) plainTextNioBuffer).flip(); // limit = pos, pos = 0

        chunkBuffer.writerIndex(chunkBuffer.readerIndex());
        chunkBuffer.writeBytes(plainTextNioBuffer);
      } catch (GeneralSecurityException e) {
        throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
      } finally {
        plainTextBuffer.release();
      }
    }

    protected abstract void readSecurityHeader(SecureChannel channel, ByteBuf chunkBuffer)
        throws UaException;

    protected abstract Cipher getCipher(SecureChannel channel, ByteBuf chunkBuffer)
        throws UaException;

    protected abstract int getCipherTextBlockSize(SecureChannel channel);

    protected abstract int getSignatureSize(SecureChannel channel);

    protected abstract byte[] verifyChunk(
        SecureChannel channel,
        ByteBuf chunkBuffer,
        byte @Nullable [] additionalSignedBytes,
        long lastSequenceNumber)
        throws UaException;

    protected abstract int getPaddingOverhead(SecureChannel channel, int cipherTextBlockSize);

    protected abstract int getPaddingSize(
        SecureChannel channel, int cipherTextBlockSize, int signatureSize, ByteBuf buffer);

    protected abstract void verifyPadding(
        SecureChannel channel,
        int cipherTextBlockSize,
        int signatureSize,
        int paddingOverhead,
        int paddingSize,
        ByteBuf buffer)
        throws UaException;

    protected abstract boolean isAsymmetric();

    protected abstract boolean isAead(SecureChannel channel);

    protected abstract boolean isEncryptionEnabled(SecureChannel channel);

    protected abstract boolean isSigningEnabled(SecureChannel channel);
  }

  private final class AsymmetricDecoder extends AbstractDecoder {

    @Override
    public void readSecurityHeader(SecureChannel channel, ByteBuf chunkBuffer) {
      AsymmetricSecurityHeader.decode(chunkBuffer, encodingLimits);
    }

    @Override
    public Cipher getCipher(SecureChannel channel, ByteBuf chunkBuffer) throws UaException {
      return SecureChannelStrategies.asymmetricEncryption(channel.getSecurityPolicyProfile())
          .getDecryptionCipher(
              channel.getSecurityPolicyProfile(), channel.getKeyPair().getPrivate());
    }

    @Override
    public int getCipherTextBlockSize(SecureChannel channel) {
      return channel.getLocalAsymmetricCipherTextBlockSize();
    }

    @Override
    public int getSignatureSize(SecureChannel channel) {
      return channel.getRemoteAsymmetricSignatureSize();
    }

    @Override
    public byte[] verifyChunk(
        SecureChannel channel,
        ByteBuf chunkBuffer,
        byte @Nullable [] additionalSignedBytes,
        long lastSequenceNumber)
        throws UaException {
      int signatureSize = channel.getRemoteAsymmetricSignatureSize();

      ByteBuffer signedBytes = chunkBuffer.nioBuffer(0, chunkBuffer.writerIndex() - signatureSize);
      ByteBuffer signatureBuffer =
          chunkBuffer.nioBuffer(chunkBuffer.writerIndex() - signatureSize, signatureSize);

      byte[] signatureBytes = new byte[signatureSize];
      signatureBuffer.get(signatureBytes);

      SecureChannelStrategies.authentication(channel.getSecurityPolicyProfile())
          .verify(
              channel.getSecurityPolicyProfile(),
              channel.getRemoteCertificate(),
              signatureBytes,
              additionalSignedBytes != null && additionalSignedBytes.length > 0
                  ? new ByteBuffer[] {signedBytes, ByteBuffer.wrap(additionalSignedBytes)}
                  : new ByteBuffer[] {signedBytes});

      return signatureBytes;
    }

    @Override
    protected int getPaddingOverhead(SecureChannel channel, int cipherTextBlockSize) {
      return SecureChannelStrategies.asymmetricEncryption(channel.getSecurityPolicyProfile())
          .paddingOverhead(cipherTextBlockSize);
    }

    @Override
    protected int getPaddingSize(
        SecureChannel channel, int cipherTextBlockSize, int signatureSize, ByteBuf buffer) {

      return SecureChannelStrategies.asymmetricEncryption(channel.getSecurityPolicyProfile())
          .getPaddingSize(cipherTextBlockSize, signatureSize, buffer);
    }

    @Override
    protected void verifyPadding(
        SecureChannel channel,
        int cipherTextBlockSize,
        int signatureSize,
        int paddingOverhead,
        int paddingSize,
        ByteBuf buffer)
        throws UaException {

      SecureChannelStrategies.asymmetricEncryption(channel.getSecurityPolicyProfile())
          .verifyPadding(cipherTextBlockSize, signatureSize, paddingOverhead, paddingSize, buffer);
    }

    @Override
    protected boolean isAsymmetric() {
      return true;
    }

    @Override
    protected boolean isAead(SecureChannel channel) {
      return false;
    }

    @Override
    public boolean isEncryptionEnabled(SecureChannel channel) {
      return channel.isAsymmetricEncryptionEnabled();
    }

    @Override
    public boolean isSigningEnabled(SecureChannel channel) {
      return channel.isAsymmetricSigningEnabled();
    }
  }

  private final class SymmetricDecoder extends AbstractDecoder {

    private static final Logger LOGGER = LoggerFactory.getLogger(SymmetricDecoder.class);

    private volatile ChannelSecurity.SecurityKeys securityKeys;
    private volatile Cipher cipher = null;
    private volatile long cipherId = -1;
    private volatile Mac mac = null;
    private volatile long macId = -1;
    private volatile long receivedTokenId = 0L;

    @Override
    public void readSecurityHeader(SecureChannel channel, ByteBuf chunkBuffer) throws UaException {
      readSecurityHeader(channel, chunkBuffer.readUnsignedIntLE());
    }

    private void readSecurityHeader(SecureChannel channel, long tokenId) throws UaException {
      receivedTokenId = tokenId;

      ChannelSecurity channelSecurity = channel.getChannelSecurity();

      if (channelSecurity == null) {
        if (receivedTokenId != 0L) {
          throw new UaException(
              StatusCodes.Bad_SecureChannelTokenUnknown,
              "unknown secure channel token: " + receivedTokenId);
        }
      } else {
        long currentTokenId = channelSecurity.getCurrentToken().getTokenId().longValue();

        if (receivedTokenId == currentTokenId) {
          securityKeys = channelSecurity.getCurrentKeys();
        } else {
          long previousTokenId =
              channelSecurity.getPreviousToken().map(t -> t.getTokenId().longValue()).orElse(-1L);

          LOGGER.debug("Attempting to use SecurityKeys from previousTokenId={}", previousTokenId);

          if (receivedTokenId != previousTokenId) {
            LOGGER.warn(
                "receivedTokenId={} did not match previousTokenId={}",
                receivedTokenId,
                previousTokenId);

            throw new UaException(
                StatusCodes.Bad_SecureChannelTokenUnknown,
                "unknown secure channel token: " + receivedTokenId);
          }

          securityKeys = channelSecurity.getPreviousKeys().orElse(null);
        }

        boolean encrypted = channel.isSymmetricEncryptionEnabled();
        boolean signed = channel.isSymmetricSigningEnabled();
        if ((encrypted || signed) && !chunkProtection(channel).isAead()) {
          if ((cipher == null || cipherId != receivedTokenId) && encrypted) {
            cipher = initCipher(channel);
            cipherId = receivedTokenId;
          }
          if ((mac == null || macId != receivedTokenId) && signed) {
            mac = initMac(channel);
            macId = receivedTokenId;
          }
        }
      }
    }

    long decodeSingleChunkInPlace(SecureChannel channel, ByteBuf chunkBuffer)
        throws MessageAbortException, UaException {

      int chunkStart = chunkBuffer.readerIndex();
      int chunkSize = chunkBuffer.readableBytes();
      if (chunkSize < ChunkEncoder.SYMMETRIC_HEADER_SIZE) {
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed,
            "chunk shorter than symmetric header: " + chunkSize);
      }

      long tokenId = chunkBuffer.getUnsignedIntLE(chunkStart + 12);
      readSecurityHeader(channel, tokenId);

      boolean encrypted = channel.isSymmetricEncryptionEnabled();
      boolean signed = channel.isSymmetricSigningEnabled();
      char chunkType = (char) chunkBuffer.getByte(chunkStart + 3);

      if (!encrypted && !signed) {
        long sequenceNumber = chunkBuffer.getUnsignedIntLE(chunkStart + 16);
        long requestId = chunkBuffer.getUnsignedIntLE(chunkStart + 20);

        boolean validSequence =
            channel.getSecurityPolicy() == SecurityPolicy.None
                ? LegacySequenceNumberValidator.validateSequenceNumber(
                    lastSequenceNumber, sequenceNumber)
                : validateSequenceNumber(
                    channel.getSecurityPolicyProfile(), lastSequenceNumber, sequenceNumber);

        if (!validSequence) {
          throw new UaException(
              StatusCodes.Bad_SecurityChecksFailed,
              String.format(
                  "bad sequence number: %s, lastSequenceNumber=%s",
                  sequenceNumber, lastSequenceNumber));
        }

        lastSequenceNumber = sequenceNumber;

        int bodyStart = chunkStart + ChunkEncoder.SYMMETRIC_HEADER_SIZE;
        int bodyEnd = chunkStart + chunkSize;
        chunkBuffer.setIndex(bodyStart, bodyEnd);

        if (chunkType == 'A') {
          ErrorMessage errorMessage = ErrorMessage.decode(chunkBuffer);
          throw new MessageAbortException(
              errorMessage.getReason(), requestId, errorMessage.getError());
        }

        int bodyLength = bodyEnd - bodyStart;
        if (parameters.getLocalMaxMessageSize() > 0
            && bodyLength > parameters.getLocalMaxMessageSize()) {
          throw new UaException(
              StatusCodes.Bad_TcpMessageTooLarge,
              String.format(
                  "message size exceeds configured limit: %s > %s",
                  bodyLength, parameters.getLocalMaxMessageSize()));
        }

        return requestId;
      }

      if (isAead(channel)) {
        ByteBuf slice = chunkBuffer.slice(chunkStart, chunkSize);
        DecodedMessage decoded = decodeSingleChunk(channel, slice, null);
        ByteBuf msg = decoded.getMessage();
        chunkBuffer.setIndex(chunkStart + msg.readerIndex(), chunkStart + msg.writerIndex());
        return decoded.getRequestId();
      }

      int cipherTextBlockSize = getCipherTextBlockSize(channel);
      int signatureSize = getSignatureSize(channel);
      int encStartOffset = 16;

      byte[] plainScratch =
          unprotectSymmetricCbcToScratch(
              channel,
              chunkBuffer,
              chunkStart,
              chunkSize,
              encStartOffset,
              encrypted,
              signed,
              cipherTextBlockSize,
              signatureSize);

      int paddingOverhead = encrypted ? getPaddingOverhead(channel, cipherTextBlockSize) : 0;
      int paddingSize = 0;
      if (encrypted) {
        int lastPaddingByteOffset = chunkSize - signatureSize - 1;
        if (lastPaddingByteOffset < ChunkEncoder.SYMMETRIC_HEADER_SIZE
            || (cipherTextBlockSize > 256
                && lastPaddingByteOffset < ChunkEncoder.SYMMETRIC_HEADER_SIZE + 1)) {
          throw new UaException(StatusCodes.Bad_SecurityChecksFailed, "bad padding size");
        }
        paddingSize =
            cipherTextBlockSize <= 256
                ? (plainScratch[lastPaddingByteOffset] & 0xFF)
                : ((plainScratch[lastPaddingByteOffset - 1] & 0xFF)
                    | ((plainScratch[lastPaddingByteOffset] & 0xFF) << 8));
      }

      int bodyEndOffset = chunkSize - signatureSize - paddingOverhead - paddingSize;
      if (bodyEndOffset < ChunkEncoder.SYMMETRIC_HEADER_SIZE) {
        throw new UaException(StatusCodes.Bad_SecurityChecksFailed, "bad padding size");
      }

      if (encrypted) {
        byte expectedPaddingByte = (byte) (paddingSize & 0xFF);
        for (int i = bodyEndOffset; i < bodyEndOffset + paddingSize + 1; i++) {
          if (plainScratch[i] != expectedPaddingByte) {
            throw new UaException(StatusCodes.Bad_SecurityChecksFailed, "bad padding sequence");
          }
        }
      }

      long sequenceNumber = readUnsignedIntLE(plainScratch, 16);
      long requestId = readUnsignedIntLE(plainScratch, 20);

      if (!validateSequenceNumber(
          channel.getSecurityPolicyProfile(), lastSequenceNumber, sequenceNumber)) {
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed,
            String.format(
                "bad sequence number: %s, lastSequenceNumber=%s",
                sequenceNumber, lastSequenceNumber));
      }

      lastSequenceNumber = sequenceNumber;

      if (encrypted) {
        int bodyLen = bodyEndOffset - ChunkEncoder.SYMMETRIC_HEADER_SIZE;
        if (bodyLen > 0) {
          chunkBuffer.setBytes(
              chunkStart + ChunkEncoder.SYMMETRIC_HEADER_SIZE,
              plainScratch,
              ChunkEncoder.SYMMETRIC_HEADER_SIZE,
              bodyLen);
        }
      }

      chunkBuffer.setIndex(
          chunkStart + ChunkEncoder.SYMMETRIC_HEADER_SIZE, chunkStart + bodyEndOffset);

      if (chunkType == 'A') {
        ErrorMessage errorMessage = ErrorMessage.decode(chunkBuffer);
        throw new MessageAbortException(
            errorMessage.getReason(), requestId, errorMessage.getError());
      }

      int bodyLength = bodyEndOffset - ChunkEncoder.SYMMETRIC_HEADER_SIZE;
      if (parameters.getLocalMaxMessageSize() > 0
          && bodyLength > parameters.getLocalMaxMessageSize()) {
        throw new UaException(
            StatusCodes.Bad_TcpMessageTooLarge,
            String.format(
                "message size exceeds configured limit: %s > %s",
                bodyLength, parameters.getLocalMaxMessageSize()));
      }

      return requestId;
    }

    @Override
    protected void unprotectSymmetricCbcChunk(
        SecureChannel channel,
        ByteBuf chunkBuffer,
        boolean encrypted,
        boolean signed,
        int cipherTextBlockSize,
        int signatureSize)
        throws UaException {

      int chunkSize = chunkBuffer.writerIndex();
      int encStart = chunkBuffer.readerIndex();
      byte[] plainScratch =
          unprotectSymmetricCbcToScratch(
              channel,
              chunkBuffer,
              0,
              chunkSize,
              encStart,
              encrypted,
              signed,
              cipherTextBlockSize,
              signatureSize);

      if (encrypted) {
        chunkBuffer.setBytes(encStart, plainScratch, encStart, chunkSize - encStart);
      }
    }

    private byte[] unprotectSymmetricCbcToScratch(
        SecureChannel channel,
        ByteBuf chunkBuffer,
        int chunkStart,
        int chunkSize,
        int encStartOffset,
        boolean encrypted,
        boolean signed,
        int cipherTextBlockSize,
        int signatureSize)
        throws UaException {

      if (chunkSize < ChunkEncoder.SYMMETRIC_HEADER_SIZE) {
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed,
            "chunk shorter than symmetric header: " + chunkSize);
      }
      if (signed && chunkSize < ChunkEncoder.SYMMETRIC_HEADER_SIZE + signatureSize) {
        throw new UaException(
            StatusCodes.Bad_SecurityChecksFailed, "chunk shorter than header and signature");
      }

      SymmetricCryptoScratch scratch = SymmetricCryptoScratch.current();
      byte[] inScratch = scratch.input(chunkSize);
      chunkBuffer.getBytes(chunkStart, inScratch, 0, chunkSize);

      byte[] plainScratch;
      if (encrypted) {
        int encLen = chunkSize - encStartOffset;
        if (encLen <= 0 || encLen % cipherTextBlockSize != 0) {
          throw new UaException(
              StatusCodes.Bad_SecurityChecksFailed, "invalid ciphertext length: " + encLen);
        }
        plainScratch = scratch.output(chunkSize);
        System.arraycopy(inScratch, 0, plainScratch, 0, encStartOffset);

        Cipher decryptionCipher = cipher;
        if (decryptionCipher == null || cipherId != receivedTokenId) {
          decryptionCipher = initCipher(channel);
          cipher = decryptionCipher;
          cipherId = receivedTokenId;
        }

        try {
          // Use distinct input and output arrays so SunJCE CipherCore.prepareInputBuffer skips its
          // per-call overlap copy allocation, and process large chunks in 4 KB L1-resident blocks.
          int plainLen =
              SymmetricCryptoScratch.cipherDoFinalBlocked(
                  decryptionCipher,
                  inScratch,
                  encStartOffset,
                  encLen,
                  plainScratch,
                  encStartOffset,
                  cipherTextBlockSize);
          if (plainLen != encLen) {
            cipher = null;
            cipherId = -1;
            throw new UaException(
                StatusCodes.Bad_SecurityChecksFailed,
                "decrypted length mismatch: " + plainLen + " != " + encLen);
          }
        } catch (GeneralSecurityException e) {
          cipher = null;
          cipherId = -1;
          throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
        }
      } else {
        plainScratch = inScratch;
      }

      if (signed) {
        int signedLen = chunkSize - signatureSize;

        Mac verificationMac = mac;
        if (verificationMac == null || macId != receivedTokenId) {
          verificationMac = initMac(channel);
          mac = verificationMac;
          macId = receivedTokenId;
        }

        byte[] computed = scratch.computedSignature(signatureSize);
        byte[] expected = scratch.expectedSignature(signatureSize);

        try {
          verificationMac.update(plainScratch, 0, signedLen);
          verificationMac.doFinal(computed, 0);
        } catch (GeneralSecurityException e) {
          verificationMac.reset();
          throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
        }

        System.arraycopy(plainScratch, signedLen, expected, 0, signatureSize);

        if (!MessageDigest.isEqual(computed, expected)) {
          throw new UaException(StatusCodes.Bad_SecurityChecksFailed, "could not verify signature");
        }
      }

      return plainScratch;
    }

    private static long readUnsignedIntLE(byte[] bytes, int offset) {
      return (bytes[offset] & 0xFFL)
          | ((bytes[offset + 1] & 0xFFL) << 8)
          | ((bytes[offset + 2] & 0xFFL) << 16)
          | ((bytes[offset + 3] & 0xFFL) << 24);
    }

    private Mac initMac(SecureChannel channel) throws UaException {
      Mac verificationMac = chunkProtection(channel).getVerificationMac(channel, securityKeys);
      if (verificationMac == null) {
        throw new UaException(
            StatusCodes.Bad_InternalError,
            "verification Mac unavailable for " + channel.getSecurityPolicy().getUri());
      }
      return verificationMac;
    }

    @Override
    public Cipher getCipher(SecureChannel channel, ByteBuf chunkBuffer) throws UaException {
      SecureChannelStrategies.ChunkProtectionStrategy chunkProtection = chunkProtection(channel);

      if (chunkProtection.isAead()) {
        long aeadSequenceNumber =
            NonLegacySequenceNumberValidator.aeadNonceSequenceNumber(lastSequenceNumber);
        ByteBuffer aad = chunkBuffer.nioBuffer(0, chunkBuffer.readerIndex());

        return chunkProtection.getDecryptionCipher(
            channel, securityKeys, receivedTokenId, aeadSequenceNumber, aad);
      }

      assert cipher != null;
      return cipher;
    }

    @Override
    public int getCipherTextBlockSize(SecureChannel channel) {
      return channel.isSymmetricEncryptionEnabled()
          ? chunkProtection(channel).cipherTextBlockSize(channel.getSecurityPolicyProfile())
          : 1;
    }

    @Override
    public int getSignatureSize(SecureChannel channel) {
      return chunkProtection(channel).signatureSize(channel.getSecurityPolicyProfile());
    }

    @Override
    public byte[] verifyChunk(
        SecureChannel channel,
        ByteBuf chunkBuffer,
        byte @Nullable [] additionalSignedBytes,
        long lastSequenceNumber)
        throws UaException {
      SecureChannelStrategies.ChunkProtectionStrategy chunkProtection = chunkProtection(channel);

      if (chunkProtection.isAead()) {
        long aeadSequenceNumber =
            NonLegacySequenceNumberValidator.aeadNonceSequenceNumber(lastSequenceNumber);
        chunkProtection.verify(
            channel, securityKeys, receivedTokenId, aeadSequenceNumber, chunkBuffer);
      } else {
        chunkProtection.verify(channel, securityKeys, chunkBuffer);
      }

      return null;
    }

    @Override
    protected int getPaddingOverhead(SecureChannel channel, int cipherTextBlockSize) {
      return chunkProtection(channel).paddingOverhead(cipherTextBlockSize);
    }

    @Override
    protected int getPaddingSize(
        SecureChannel channel, int cipherTextBlockSize, int signatureSize, ByteBuf buffer) {

      return chunkProtection(channel).getPaddingSize(cipherTextBlockSize, signatureSize, buffer);
    }

    @Override
    protected void verifyPadding(
        SecureChannel channel,
        int cipherTextBlockSize,
        int signatureSize,
        int paddingOverhead,
        int paddingSize,
        ByteBuf buffer)
        throws UaException {

      chunkProtection(channel)
          .verifyPadding(cipherTextBlockSize, signatureSize, paddingOverhead, paddingSize, buffer);
    }

    @Override
    protected boolean isAsymmetric() {
      return false;
    }

    @Override
    protected boolean isAead(SecureChannel channel) {
      return chunkProtection(channel).isAead();
    }

    @Override
    public boolean isEncryptionEnabled(SecureChannel channel) {
      return channel.isSymmetricEncryptionEnabled();
    }

    @Override
    public boolean isSigningEnabled(SecureChannel channel) {
      return channel.isSymmetricSigningEnabled();
    }

    private Cipher initCipher(SecureChannel channel) throws UaException {
      return chunkProtection(channel).getDecryptionCipher(channel, securityKeys);
    }

    private SecureChannelStrategies.ChunkProtectionStrategy chunkProtection(SecureChannel channel) {
      return SecureChannelStrategies.chunkProtection(channel.getSecurityPolicyProfile());
    }
  }

  private static boolean validateSequenceNumber(
      SecurityPolicyProfile profile, long lastSequenceNumber, long sequenceNumber) {

    return switch (profile.sequenceNumberMode()) {
      case LEGACY ->
          LegacySequenceNumberValidator.validateSequenceNumber(lastSequenceNumber, sequenceNumber);
      case NON_LEGACY ->
          NonLegacySequenceNumberValidator.validateSequenceNumber(
              lastSequenceNumber, sequenceNumber);
    };
  }

  /**
   * Validate incoming chunk sequence numbers based on the "legacy" rules.
   *
   * <p>These rules apply to all non-ECC security profiles.
   *
   * <p>Sequence numbers monotonically increase and shall not wrap around until greater than
   * UInteger.MAX_VALUE - 1024. The first number after the wrap around shall be less than 1024.
   */
  static class LegacySequenceNumberValidator {

    private LegacySequenceNumberValidator() {}

    static boolean validateSequenceNumber(long lastSequenceNumber, long sequenceNumber) {
      if (lastSequenceNumber == -1) {
        // awaiting first chunk, no expectation on sequence number, it can technically
        // start at any value
        return true;
      } else if (lastSequenceNumber >= UInteger.MAX_VALUE - 1024
          && lastSequenceNumber < UInteger.MAX_VALUE) {
        // sequence number must be either:
        //  - wrapped to less than 1024
        //  - equal to sequence number + 1
        return sequenceNumber < 1024 || sequenceNumber == lastSequenceNumber + 1;
      } else if (lastSequenceNumber == UInteger.MAX_VALUE) {
        // must wrap at this point
        return sequenceNumber >= 0 && sequenceNumber < 1024;
      } else {
        return sequenceNumber == lastSequenceNumber + 1;
      }
    }
  }

  /** Validates the strict non-legacy sequence stream used by SecureChannel Enhancement profiles. */
  static class NonLegacySequenceNumberValidator {

    private NonLegacySequenceNumberValidator() {}

    static boolean validateSequenceNumber(long lastSequenceNumber, long sequenceNumber) {
      return sequenceNumber == expectedSequenceNumber(lastSequenceNumber);
    }

    static long expectedSequenceNumber(long lastSequenceNumber) {
      if (lastSequenceNumber == -1L || lastSequenceNumber == UInteger.MAX_VALUE) {
        return 0L;
      } else {
        return lastSequenceNumber + 1;
      }
    }

    // Before any chunk has been accepted, the AEAD nonce uses LastSequenceNumber=0. After that, the
    // nonce follows the last sequence number that passed validation.
    static long aeadNonceSequenceNumber(long lastSequenceNumber) {
      return lastSequenceNumber == -1L ? 0L : lastSequenceNumber;
    }
  }
}
