/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.channel;

import static org.eclipse.milo.opcua.stack.core.channel.headers.SecureMessageHeader.SECURE_MESSAGE_HEADER_SIZE;
import static org.eclipse.milo.opcua.stack.core.channel.headers.SequenceHeader.SEQUENCE_HEADER_SIZE;

import io.netty.buffer.ByteBuf;
import io.netty.util.ReferenceCountUtil;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.headers.AsymmetricSecurityHeader;
import org.eclipse.milo.opcua.stack.core.channel.headers.SecureMessageHeader;
import org.eclipse.milo.opcua.stack.core.channel.headers.SequenceHeader;
import org.eclipse.milo.opcua.stack.core.channel.headers.SymmetricSecurityHeader;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile.SequenceNumberMode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.util.BufferUtil;
import org.eclipse.milo.opcua.stack.core.util.LongSequence;
import org.jspecify.annotations.Nullable;

/**
 * Encodes service payload bytes into OPC UA Secure Conversation chunks ready for transport.
 *
 * <p>The encoder has two entry points because OpenSecureChannel chunks and normal service chunks
 * carry different security headers and use different protection material. {@link
 * #encodeAsymmetric(SecureChannel, long, ByteBuf, MessageType)} is used while opening or renewing a
 * channel, when the message is protected with endpoint certificates. {@link
 * #encodeSymmetric(SecureChannel, long, ByteBuf, MessageType)} is used after a channel token has
 * installed symmetric keys.
 *
 * <p>Both paths follow the same UASC chunk shape: secure message header, security header, sequence
 * header, body bytes, optional padding, optional signature or authentication data, and optional
 * encryption of the protected portion. Profile-specific signing, padding, and cipher setup are
 * resolved from the channel's security profile so the framing code stays independent of individual
 * security-policy families.
 *
 * <p>For profiles using SecureChannel Enhancements, the sequence-number stream starts at 0 and does
 * not use the legacy wrap window. AEAD profiles also feed the previous sequence number, called
 * {@code LastSequenceNumber} by the specification, into per-chunk nonce construction. In {@code
 * SignAndEncrypt} that nonce protects the encrypted SequenceHeader and body; in {@code Sign} it
 * protects the tag-only signature footer over the plaintext chunk bytes.
 *
 * <p>An encoder instance owns the outbound sequence-number stream for the connection using it.
 * Reuse one instance for ordered messages on the same channel; use a separate instance for a
 * separate channel or connection.
 */
public final class ChunkEncoder {

  /**
   * Combined byte length of the symmetric UASC headers that precede the message body: {@link
   * SecureMessageHeader} (12) + {@link SymmetricSecurityHeader} (4) + {@link SequenceHeader} (8).
   */
  public static final int SYMMETRIC_HEADER_SIZE =
      SECURE_MESSAGE_HEADER_SIZE
          + SymmetricSecurityHeader.SYMMETRIC_SECURITY_HEADER_SIZE
          + SEQUENCE_HEADER_SIZE;

  private final AsymmetricEncoder asymmetricEncoder = new AsymmetricEncoder();
  private final SymmetricEncoder symmetricEncoder = new SymmetricEncoder();

  void setSymmetricCipherForTest(Cipher cipher, long tokenId) {
    symmetricEncoder.cipher = cipher;
    symmetricEncoder.cipherId = tokenId;
  }

  // The SequenceNumber shall monotonically increase for all Messages and shall not wrap around
  // until it is greater than 4_294_966_271 (UInt32.MaxValue – 1024). The first number after the
  // wrap around shall be less than 1024.
  private final LongSequence legacySequenceNumber =
      new LongSequence(1L, UInteger.MAX_VALUE - 1024 + 1);

  // The non-legacy sequence stream and its AEAD-token tracking are one logically shared piece of
  // state spanning the asymmetric and symmetric encode paths plus the renewal signal. Every read
  // and mutation is confined to the outer ChunkEncoder monitor (this) so allocation, last-number
  // tracking, token-install tracking, and the renewal predicate never observe a torn stream. In
  // normal operation a single transport's event loop confines all calls to one thread; the monitor
  // additionally guarantees correctness for any caller that touches one encoder from more than one
  // thread.
  private long nonLegacyNextSequenceNumber = 0L;
  private long nonLegacyLastSequenceNumber = -1L;

  // The next sequence number at the moment the current AEAD token was installed. The renewal signal
  // is measured relative to this position so that, once a renewal installs a fresh token, the
  // signal clears instead of latching true and triggering an OPN Renew for every subsequent chunk.
  private long nonLegacyTokenInstallSequenceNumber = 0L;
  private long currentNonLegacyTokenId = -1L;

  private final ChannelParameters parameters;
  private final long chunkCountExceededStatus;

  /**
   * Create an encoder that refuses a message over the peer's MaxChunkCount with {@link
   * StatusCodes#Bad_EncodingLimitsExceeded}.
   *
   * @param parameters the parameters negotiated for the connection.
   */
  public ChunkEncoder(ChannelParameters parameters) {
    this(parameters, StatusCodes.Bad_EncodingLimitsExceeded);
  }

  /**
   * Create an encoder that refuses a message over the peer's MaxChunkCount with the given status.
   *
   * <p>Part 6 names that status by the side that sends the message: {@link
   * StatusCodes#Bad_ResponseTooLarge} for a server's response (§7.1.2.3) and {@link
   * StatusCodes#Bad_RequestTooLarge} for a client's request (§7.1.2.4). The encoder can't tell
   * which it is encoding, so its owner says.
   *
   * @param parameters the parameters negotiated for the connection.
   * @param chunkCountExceededStatus the status of a message refused because it needs more chunks
   *     than the peer's MaxChunkCount allows.
   */
  public ChunkEncoder(ChannelParameters parameters, long chunkCountExceededStatus) {
    this.parameters = parameters;
    this.chunkCountExceededStatus = chunkCountExceededStatus;
  }

  /**
   * Encodes an OpenSecureChannel message using the channel's asymmetric security header and
   * certificate-based protection settings.
   */
  public EncodedMessage encodeAsymmetric(
      SecureChannel channel, long requestId, ByteBuf messageBuffer, MessageType messageType)
      throws MessageEncodeException {

    return encodeAsymmetric(channel, requestId, messageBuffer, messageType, null);
  }

  /**
   * Encodes an OpenSecureChannel message and, when supplied, appends extra bytes to the
   * application-signature input.
   *
   * <p>The extra bytes are not written into the chunk. They are only included in the signature
   * calculation used by SecureChannel-enhancement profiles, where the first OpenSecureChannel
   * response signs both the response chunk bytes and the first request signature.
   *
   * @param channel the SecureChannel state used for certificates, policy, and nonces.
   * @param requestId the UASC request id written into the SequenceHeader.
   * @param messageBuffer the encoded OpenSecureChannel service payload.
   * @param messageType the Secure Conversation message type.
   * @param additionalSignedBytes extra bytes to include after the chunk bytes in the signature
   *     input.
   * @return the encoded chunks and the last asymmetric signature, when one was produced.
   * @throws MessageEncodeException if chunk framing or protection fails.
   */
  public EncodedMessage encodeAsymmetric(
      SecureChannel channel,
      long requestId,
      ByteBuf messageBuffer,
      MessageType messageType,
      byte @Nullable [] additionalSignedBytes)
      throws MessageEncodeException {

    return encode(
        asymmetricEncoder, channel, requestId, messageBuffer, messageType, additionalSignedBytes);
  }

  /**
   * Encodes a service message using the channel's current symmetric security token.
   *
   * <p>The returned chunks carry the current token id from {@link ChannelSecurity} when channel
   * security has been installed.
   */
  public EncodedMessage encodeSymmetric(
      SecureChannel channel, long requestId, ByteBuf messageBuffer, MessageType messageType)
      throws MessageEncodeException {

    return encode(symmetricEncoder, channel, requestId, messageBuffer, messageType, null);
  }

  /**
   * Returns whether {@link #encodeSymmetric} can send a message body of {@code bodySize} bytes on
   * {@code channel} in no more chunks than the peer's MaxChunkCount allows.
   *
   * <p>{@link #encodeSymmetric} refuses a body that needs more chunks with a {@link
   * MessageEncodeException}, the exception it also throws when it fails partway through a message
   * and the channel's sequence stream can no longer be trusted. A caller that checks first can
   * refuse just that message and keep using the channel.
   *
   * @param channel the channel the message would be sent on.
   * @param bodySize the size of the encoded message body, in bytes.
   * @return {@code true} if the body fits, or if the peer sets no MaxChunkCount.
   * @throws MessageEncodeException if the chunk layout for {@code channel} can't be determined.
   */
  public boolean fitsRemoteMaxChunkCount(SecureChannel channel, long bodySize)
      throws MessageEncodeException {

    try {
      return fitsRemoteMaxChunkCount(bodySize, symmetricEncoder.getMaxBodySize(channel));
    } catch (UaException e) {
      throw new MessageEncodeException(e);
    }
  }

  private boolean fitsRemoteMaxChunkCount(long bodySize, int maxBodySize) {
    int remoteMaxChunkCount = parameters.getRemoteMaxChunkCount();

    return remoteMaxChunkCount <= 0 || bodySize <= (long) maxBodySize * remoteMaxChunkCount;
  }

  /**
   * Returns the maximum body size that can be framed in-place as a single symmetric chunk via
   * {@link #finishSymmetricSingleChunk}, or {@code -1} if in-place single-chunk framing is not
   * supported for {@code channel} (for example, AEAD security profiles).
   */
  public int getMaxSymmetricSingleChunkBodySize(SecureChannel channel) {
    return symmetricEncoder.getMaxSingleChunkBodySize(channel);
  }

  /**
   * Frames a message body already encoded into {@code chunkBuffer} starting at {@link
   * #SYMMETRIC_HEADER_SIZE} into a complete single symmetric chunk in-place.
   *
   * <p>The caller must ensure {@code chunkBuffer.readerIndex() == 0}, {@code bodySize =
   * chunkBuffer.writerIndex() - SYMMETRIC_HEADER_SIZE > 0}, and {@code bodySize <=
   * getMaxSymmetricSingleChunkBodySize(channel)}.
   */
  public void finishSymmetricSingleChunk(
      SecureChannel channel, long requestId, ByteBuf chunkBuffer, MessageType messageType)
      throws MessageEncodeException {

    try {
      symmetricEncoder.finishSingleChunk(channel, requestId, chunkBuffer, messageType);
    } catch (UaException e) {
      throw new MessageEncodeException(e);
    }
  }

  private EncodedMessage encode(
      AbstractEncoder encoder,
      SecureChannel channel,
      long requestId,
      ByteBuf messageBuffer,
      MessageType messageType,
      byte @Nullable [] additionalSignedBytes)
      throws MessageEncodeException {

    List<ByteBuf> chunks = new ArrayList<>();

    try {
      return encoder.encode(
          chunks, channel, requestId, messageBuffer, messageType, additionalSignedBytes);
    } catch (UaException e) {
      chunks.forEach(ReferenceCountUtil::safeRelease);

      throw new MessageEncodeException(e);
    }
  }

  /**
   * Returns whether the next AEAD chunk should be preceded by SecureChannel renewal.
   *
   * <p>Client transports use this before writing a symmetric request. It is only true for AEAD
   * SecureChannel profiles, where nonce construction cannot safely continue once the non-legacy
   * sequence stream approaches {@code UInt32.MaxValue}.
   *
   * <p>The signal is measured relative to the current token: it trips once the stream has advanced
   * to within the renewal margin of a full UInt32 cycle since the token was installed, and clears
   * as soon as a renewal installs a fresh token. Measuring distance-since-install rather than
   * absolute stream position keeps the signal from latching true after a renewal (which would
   * trigger an OPN Renew for every remaining chunk) and re-arms it for tokens installed inside the
   * renewal window, whose nonce stream runs out one full cycle after their own install position.
   *
   * @param channel the channel whose selected security profile determines whether AEAD renewal
   *     tracking applies.
   * @return true when the client should start token renewal before sending more chunks.
   */
  public boolean isSecureChannelRenewalRequired(SecureChannel channel) {
    return channel.getSecurityPolicyProfile().secureChannelEnhancements()
        && SecureChannelStrategies.chunkProtection(channel.getSecurityPolicyProfile()).isAead()
        && isNonLegacyRenewalWindowReachedForCurrentToken();
  }

  private synchronized boolean isNonLegacyRenewalWindowReachedForCurrentToken() {
    // The current token first used LastSequenceNumber = install position - 1, and its nonce inputs
    // repeat once the stream completes a full UInt32 cycle back to that value. Distance consumed
    // since install must therefore be measured modulo the wrap: an absolute-position comparison
    // would never re-trip for a token installed at or past the renewal window, leaving a long-lived
    // token to run into AEAD nonce-reuse rejection instead of renewing.
    long consumedByCurrentToken =
        (lastNonLegacySequenceNumberForRenewal() - nonLegacyTokenInstallSequenceNumber + 1L)
            & UInteger.MAX_VALUE;

    return consumedByCurrentToken >= ChannelSecurity.AEAD_RENEWAL_SEQUENCE_NUMBER;
  }

  private synchronized long lastNonLegacySequenceNumberForRenewal() {
    return nonLegacyLastSequenceNumber == -1L ? 0L : nonLegacyLastSequenceNumber;
  }

  /**
   * Records the AEAD token id carried by the chunk being encoded so the renewal signal can be
   * measured relative to the stream position where the current token was installed.
   *
   * <p>Called from the symmetric encoder while writing each chunk's security header. The first
   * observation of a new token id captures the next sequence number as the token's install
   * position.
   */
  private synchronized void noteNonLegacyToken(long tokenId) {
    if (tokenId != currentNonLegacyTokenId) {
      currentNonLegacyTokenId = tokenId;
      nonLegacyTokenInstallSequenceNumber = nonLegacyNextSequenceNumber;
    }
  }

  /**
   * Allocates the next non-legacy {@link SequenceNumbers} pair, advancing the shared stream.
   *
   * <p>{@code current} is the value written into the plaintext SequenceHeader; {@code last} is the
   * protocol {@code LastSequenceNumber} fed into AEAD nonce construction. The stream wraps from
   * {@code UInt32.MaxValue} back to 0 per Part 6 6.7.2.4, with no legacy wrap window.
   */
  private synchronized SequenceNumbers nextNonLegacySequenceNumbers() {
    long current = nonLegacyNextSequenceNumber;
    long last = nonLegacyLastSequenceNumber == -1L ? 0L : nonLegacyLastSequenceNumber;

    nonLegacyLastSequenceNumber = current;
    nonLegacyNextSequenceNumber = current == UInteger.MAX_VALUE ? 0L : current + 1L;

    return new SequenceNumbers(current, last);
  }

  /*
   * current is written into the plaintext SequenceHeader. last is the protocol
   * LastSequenceNumber value used while building an AEAD nonce before encryption.
   */
  private record SequenceNumbers(long current, long last) {}

  private abstract class AbstractEncoder {

    EncodedMessage encode(
        List<ByteBuf> chunks,
        SecureChannel channel,
        long requestId,
        ByteBuf messageBuffer,
        MessageType messageType,
        byte @Nullable [] additionalSignedBytes)
        throws UaException {

      boolean encrypted = isEncryptionEnabled(channel);
      boolean signed = isSigningEnabled(channel);

      int securityHeaderSize = getSecurityHeaderSize(channel);
      int cipherTextBlockSize = getCipherTextBlockSize(channel);
      int plainTextBlockSize = getPlainTextBlockSize(channel);
      int signatureSize = signed || encrypted ? getSignatureSize(channel) : 0;
      boolean aead = isAead(channel);
      boolean aeadEncryption = encrypted && aead;

      int maxChunkSize = parameters.getLocalSendBufferSize();
      int paddingOverhead = encrypted ? getPaddingOverhead(channel, cipherTextBlockSize) : 0;
      int maxBodySize = getMaxBodySize(channel);

      if (messageBuffer.isReadable() && maxBodySize <= 0) {
        throw new UaException(
            StatusCodes.Bad_EncodingLimitsExceeded, "send buffer cannot fit a message body");
      }

      // No chunk has been emitted yet. Reject the complete message before reserving sequence
      // numbers or AEAD nonces so a following ServiceFault uses the peer's expected stream state.
      if (!fitsRemoteMaxChunkCount(messageBuffer.readableBytes(), maxBodySize)) {
        throw new UaException(
            chunkCountExceededStatus,
            "remote chunk count exceeded: " + parameters.getRemoteMaxChunkCount());
      }

      byte[] lastSignature = null;

      while (messageBuffer.readableBytes() > 0) {
        int bodySize = Math.min(messageBuffer.readableBytes(), maxBodySize);

        int paddingSize;
        if (encrypted) {
          int plainTextSize = SEQUENCE_HEADER_SIZE + bodySize + paddingOverhead + signatureSize;
          int remaining = plainTextSize % plainTextBlockSize;
          paddingSize = remaining > 0 ? plainTextBlockSize - remaining : 0;
        } else {
          paddingSize = 0;
        }

        int plainTextContentSize =
            SEQUENCE_HEADER_SIZE + bodySize + signatureSize + paddingSize + paddingOverhead;

        assert (plainTextContentSize % plainTextBlockSize == 0);

        int chunkSize =
            SecureMessageHeader.SECURE_MESSAGE_HEADER_SIZE
                + securityHeaderSize
                + (plainTextContentSize / plainTextBlockSize) * cipherTextBlockSize;

        assert (chunkSize <= maxChunkSize);

        ByteBuf chunkBuffer = BufferUtil.pooledBuffer(chunkSize);

        chunks.add(chunkBuffer);

        if (!isAsymmetric() && !aead && (signed || encrypted)) {
          /* Message Header + Security Header + Sequence Header */
          chunkBuffer.writeMediumLE(MessageType.toMediumInt(messageType));
          chunkBuffer.writeByte(messageBuffer.readableBytes() > bodySize ? 'C' : 'F');
          chunkBuffer.writeIntLE(chunkSize);
          chunkBuffer.writeIntLE((int) channel.getChannelId());

          encodeSecurityHeader(channel, chunkBuffer);

          SequenceNumbers sequenceNumbers = nextSequenceNumbers(channel);
          chunkBuffer.writeIntLE((int) sequenceNumbers.current());
          chunkBuffer.writeIntLE((int) requestId);

          lastSignature =
              protectSymmetricCbcFromBody(
                  channel,
                  chunkBuffer,
                  messageBuffer,
                  bodySize,
                  signed,
                  encrypted,
                  cipherTextBlockSize,
                  paddingSize,
                  signatureSize,
                  chunkSize,
                  true);
        } else {
          /* Message Header */
          SecureMessageHeader messageHeader =
              new SecureMessageHeader(
                  messageType,
                  messageBuffer.readableBytes() > bodySize ? 'C' : 'F',
                  chunkSize,
                  channel.getChannelId());

          SecureMessageHeader.encode(messageHeader, chunkBuffer);

          /* Security Header */
          encodeSecurityHeader(channel, chunkBuffer);

          /* Sequence Header */
          SequenceNumbers sequenceNumbers = nextSequenceNumbers(channel);
          SequenceHeader sequenceHeader = new SequenceHeader(sequenceNumbers.current(), requestId);

          SequenceHeader.encode(sequenceHeader, chunkBuffer);

          /* Message Body */
          chunkBuffer.writeBytes(messageBuffer, bodySize);

          /* Padding, Signature, and Encryption */
          if (encrypted) {
            writePadding(channel, cipherTextBlockSize, paddingSize, chunkBuffer);
          }

          if (signed && !aeadEncryption) {
            ByteBuffer chunkNioBuffer = chunkBuffer.nioBuffer(0, chunkBuffer.writerIndex());

            byte[] signature =
                signChunk(channel, sequenceNumbers, chunkNioBuffer, additionalSignedBytes);

            lastSignature = signature;

            chunkBuffer.writeBytes(signature);
          }

          if (encrypted) {
            chunkBuffer.readerIndex(SECURE_MESSAGE_HEADER_SIZE + securityHeaderSize);

            assert (chunkBuffer.readableBytes() % plainTextBlockSize == 0);

            if (aeadEncryption) {
              encryptAeadChunk(channel, sequenceNumbers, chunkBuffer, signatureSize);
            } else {
              try {
                int blockCount = chunkBuffer.readableBytes() / plainTextBlockSize;

                ByteBuffer chunkNioBuffer =
                    chunkBuffer.nioBuffer(
                        chunkBuffer.readerIndex(), blockCount * cipherTextBlockSize);

                ByteBuf copyBuffer = chunkBuffer.copy();

                try {
                  ByteBuffer plainTextNioBuffer = copyBuffer.nioBuffer();

                  Cipher cipher = getCipher(channel, sequenceNumbers, chunkBuffer);

                  if (isAsymmetric()) {
                    for (int blockNumber = 0; blockNumber < blockCount; blockNumber++) {
                      int position = blockNumber * plainTextBlockSize;
                      int limit = (blockNumber + 1) * plainTextBlockSize;
                      ((Buffer) plainTextNioBuffer).position(position);
                      ((Buffer) plainTextNioBuffer).limit(limit);

                      int bytesWritten = cipher.doFinal(plainTextNioBuffer, chunkNioBuffer);

                      assert (bytesWritten == cipherTextBlockSize);
                    }
                  } else {
                    cipher.doFinal(plainTextNioBuffer, chunkNioBuffer);
                  }
                } finally {
                  copyBuffer.release();
                }
              } catch (GeneralSecurityException e) {
                throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
              }
            }
          }

          chunkBuffer.readerIndex(0).writerIndex(chunkSize);
        }
      }

      return new EncodedMessage(chunks, requestId, lastSignature);
    }

    /** Returns the largest message body one chunk can carry within the local send buffer. */
    int getMaxBodySize(SecureChannel channel) throws UaException {
      boolean encrypted = isEncryptionEnabled(channel);
      boolean signed = isSigningEnabled(channel);

      int securityHeaderSize = getSecurityHeaderSize(channel);
      int cipherTextBlockSize = getCipherTextBlockSize(channel);
      int plainTextBlockSize = getPlainTextBlockSize(channel);
      int signatureSize = signed || encrypted ? getSignatureSize(channel) : 0;
      int paddingOverhead = encrypted ? getPaddingOverhead(channel, cipherTextBlockSize) : 0;

      int maxChunkSize = parameters.getLocalSendBufferSize();
      int maxCipherTextSize = maxChunkSize - SECURE_MESSAGE_HEADER_SIZE - securityHeaderSize;
      int maxCipherTextBlocks = maxCipherTextSize / cipherTextBlockSize;
      int maxPlainTextSize = maxCipherTextBlocks * plainTextBlockSize;

      assert (maxPlainTextSize + securityHeaderSize + SECURE_MESSAGE_HEADER_SIZE <= maxChunkSize);

      return maxPlainTextSize - SEQUENCE_HEADER_SIZE - paddingOverhead - signatureSize;
    }

    private void encryptAeadChunk(
        SecureChannel channel, SequenceNumbers sequenceNumbers, ByteBuf chunkBuffer, int tagSize)
        throws UaException {

      int plainTextStart = chunkBuffer.readerIndex();
      int plainTextSize = chunkBuffer.readableBytes();
      ByteBuf plainTextBuffer = chunkBuffer.copy(plainTextStart, plainTextSize);

      try {
        ByteBuffer plainTextNioBuffer = plainTextBuffer.nioBuffer();
        ByteBuffer chunkNioBuffer = chunkBuffer.nioBuffer(plainTextStart, plainTextSize + tagSize);

        Cipher cipher = getCipher(channel, sequenceNumbers, chunkBuffer);

        int bytesWritten = cipher.doFinal(plainTextNioBuffer, chunkNioBuffer);

        assert (bytesWritten == plainTextSize + tagSize);

        chunkBuffer.writerIndex(plainTextStart + bytesWritten);
      } catch (GeneralSecurityException e) {
        throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
      } finally {
        plainTextBuffer.release();
      }
    }

    private SequenceNumbers nextSequenceNumbers(SecureChannel channel) {
      if (channel.getSecurityPolicyProfile().sequenceNumberMode() == SequenceNumberMode.LEGACY) {
        long sequenceNumber = legacySequenceNumber.getAndIncrement();

        return new SequenceNumbers(sequenceNumber, sequenceNumber);
      }

      return nextNonLegacySequenceNumbers();
    }

    protected byte @Nullable [] protectSymmetricCbcFromBody(
        SecureChannel channel,
        ByteBuf chunkBuffer,
        ByteBuf messageBuffer,
        int bodySize,
        boolean signed,
        boolean encrypted,
        int cipherTextBlockSize,
        int paddingSize,
        int signatureSize,
        int chunkSize,
        boolean returnSignature)
        throws UaException {
      throw new UnsupportedOperationException();
    }

    protected abstract byte[] signChunk(
        SecureChannel channel,
        SequenceNumbers sequenceNumbers,
        ByteBuffer chunkNioBuffer,
        byte @Nullable [] additionalSignedBytes)
        throws UaException;

    protected abstract void encodeSecurityHeader(SecureChannel channel, ByteBuf buffer)
        throws UaException;

    protected abstract Cipher getCipher(
        SecureChannel channel, SequenceNumbers sequenceNumbers, ByteBuf chunkBuffer)
        throws UaException;

    protected abstract int getSecurityHeaderSize(SecureChannel channel) throws UaException;

    protected abstract int getCipherTextBlockSize(SecureChannel channel);

    protected abstract int getPlainTextBlockSize(SecureChannel channel);

    protected abstract int getSignatureSize(SecureChannel channel);

    protected abstract int getPaddingOverhead(SecureChannel channel, int cipherTextBlockSize);

    protected abstract void writePadding(
        SecureChannel channel, int cipherTextBlockSize, int paddingSize, ByteBuf buffer)
        throws UaException;

    protected abstract boolean isAsymmetric();

    protected abstract boolean isAead(SecureChannel channel);

    protected abstract boolean isEncryptionEnabled(SecureChannel channel);

    protected abstract boolean isSigningEnabled(SecureChannel channel);
  }

  /** A fully encoded message, in one or more chunks ready to send. */
  public static class EncodedMessage {

    private final List<ByteBuf> messageChunks;
    private final long requestId;
    private final byte @Nullable [] signature;

    public EncodedMessage(
        List<ByteBuf> messageChunks, long requestId, byte @Nullable [] signature) {
      this.messageChunks = messageChunks;
      this.requestId = requestId;
      this.signature = signature;
    }

    public List<ByteBuf> getMessageChunks() {
      return messageChunks;
    }

    public long getRequestId() {
      return requestId;
    }

    /**
     * Returns the last signature-like footer produced for this message.
     *
     * <p>OpenSecureChannel issue/response callers use this value as the SecureChannel-enhancement
     * binding input when an asymmetric application signature was produced. Symmetric signed chunks
     * may also produce footer bytes, including legacy HMAC signatures or AEAD Sign tags, but those
     * bytes are already written into the encoded chunks and are not channel-binding input.
     *
     * @return the last signature-like footer, or {@code null}.
     */
    public byte @Nullable [] getSignature() {
      return signature;
    }
  }

  private final class AsymmetricEncoder extends AbstractEncoder {

    @Override
    public byte[] signChunk(
        SecureChannel channel,
        SequenceNumbers sequenceNumbers,
        ByteBuffer chunkNioBuffer,
        byte @Nullable [] additionalSignedBytes)
        throws UaException {

      if (additionalSignedBytes != null && additionalSignedBytes.length > 0) {
        return SecureChannelStrategies.authentication(channel.getSecurityPolicyProfile())
            .sign(
                channel.getSecurityPolicyProfile(),
                channel.getKeyPair().getPrivate(),
                chunkNioBuffer,
                ByteBuffer.wrap(additionalSignedBytes));
      }

      return SecureChannelStrategies.authentication(channel.getSecurityPolicyProfile())
          .sign(
              channel.getSecurityPolicyProfile(),
              channel.getKeyPair().getPrivate(),
              chunkNioBuffer);
    }

    @Override
    public Cipher getCipher(
        SecureChannel channel, SequenceNumbers sequenceNumbers, ByteBuf chunkBuffer)
        throws UaException {
      Certificate remoteCertificate = channel.getRemoteCertificate();

      assert (remoteCertificate != null);

      return SecureChannelStrategies.asymmetricEncryption(channel.getSecurityPolicyProfile())
          .getEncryptionCipher(channel.getSecurityPolicyProfile(), remoteCertificate);
    }

    @Override
    public void encodeSecurityHeader(SecureChannel channel, ByteBuf buffer) throws UaException {
      AsymmetricSecurityHeader header =
          new AsymmetricSecurityHeader(
              channel.getSecurityPolicy().getUri(),
              channel.getLocalCertificateChainBytes(),
              channel.getRemoteCertificateThumbprint());

      AsymmetricSecurityHeader.encode(header, buffer);
    }

    @Override
    public int getSecurityHeaderSize(SecureChannel channel) throws UaException {
      String securityPolicyUri = channel.getSecurityPolicy().getUri();
      byte[] localCertificateChainBytes = channel.getLocalCertificateChainBytes().bytes();
      byte[] remoteCertificateThumbprint = channel.getRemoteCertificateThumbprint().bytes();

      return 12
          + securityPolicyUri.length()
          + (localCertificateChainBytes != null ? localCertificateChainBytes.length : 0)
          + (remoteCertificateThumbprint != null ? remoteCertificateThumbprint.length : 0);
    }

    @Override
    public int getCipherTextBlockSize(SecureChannel channel) {
      return channel.getRemoteAsymmetricCipherTextBlockSize();
    }

    @Override
    public int getPlainTextBlockSize(SecureChannel channel) {
      return channel.getRemoteAsymmetricPlainTextBlockSize();
    }

    @Override
    public int getSignatureSize(SecureChannel channel) {
      return channel.getLocalAsymmetricSignatureSize();
    }

    @Override
    protected int getPaddingOverhead(SecureChannel channel, int cipherTextBlockSize) {
      return SecureChannelStrategies.asymmetricEncryption(channel.getSecurityPolicyProfile())
          .paddingOverhead(cipherTextBlockSize);
    }

    @Override
    protected void writePadding(
        SecureChannel channel, int cipherTextBlockSize, int paddingSize, ByteBuf buffer) {

      SecureChannelStrategies.asymmetricEncryption(channel.getSecurityPolicyProfile())
          .writePadding(cipherTextBlockSize, paddingSize, buffer);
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

  private final class SymmetricEncoder extends AbstractEncoder {

    private volatile ChannelSecurity.SecurityKeys securityKeys;
    private volatile Cipher cipher = null;
    private volatile long cipherId = -1;
    private volatile Mac mac = null;
    private volatile long macId = -1;
    private volatile long currentTokenId = 0L;

    int getMaxSingleChunkBodySize(SecureChannel channel) {
      boolean encrypted = channel.isSymmetricEncryptionEnabled();
      boolean signed = channel.isSymmetricSigningEnabled();
      if (!encrypted && !signed) {
        return parameters.getLocalSendBufferSize() - SYMMETRIC_HEADER_SIZE;
      }

      SecureChannelStrategies.ChunkProtectionStrategy protection = chunkProtection(channel);
      if (protection.isAead()) {
        return -1;
      }

      int securityHeaderSize = SymmetricSecurityHeader.SYMMETRIC_SECURITY_HEADER_SIZE;
      int cipherTextBlockSize =
          encrypted ? protection.cipherTextBlockSize(channel.getSecurityPolicyProfile()) : 1;
      int plainTextBlockSize =
          encrypted ? protection.plainTextBlockSize(channel.getSecurityPolicyProfile()) : 1;
      int signatureSize =
          signed || encrypted ? protection.signatureSize(channel.getSecurityPolicyProfile()) : 0;
      int paddingOverhead = encrypted ? protection.paddingOverhead(cipherTextBlockSize) : 0;

      int maxChunkSize = parameters.getLocalSendBufferSize();
      int maxCipherTextSize = maxChunkSize - SECURE_MESSAGE_HEADER_SIZE - securityHeaderSize;
      int maxCipherTextBlocks = maxCipherTextSize / cipherTextBlockSize;
      int maxPlainTextSize = maxCipherTextBlocks * plainTextBlockSize;

      return maxPlainTextSize - SEQUENCE_HEADER_SIZE - paddingOverhead - signatureSize;
    }

    void finishSingleChunk(
        SecureChannel channel, long requestId, ByteBuf chunkBuffer, MessageType messageType)
        throws UaException {

      int bodySize = chunkBuffer.writerIndex() - SYMMETRIC_HEADER_SIZE;
      if (bodySize <= 0) {
        throw new UaException(
            StatusCodes.Bad_EncodingLimitsExceeded, "invalid single-chunk body size: " + bodySize);
      }

      boolean encrypted = channel.isSymmetricEncryptionEnabled();
      boolean signed = channel.isSymmetricSigningEnabled();

      if (!signed && !encrypted) {
        int chunkSize = chunkBuffer.writerIndex();
        if (chunkSize > parameters.getLocalSendBufferSize()) {
          throw new UaException(
              StatusCodes.Bad_EncodingLimitsExceeded,
              "single chunk exceeds localSendBufferSize: "
                  + chunkSize
                  + " > "
                  + parameters.getLocalSendBufferSize());
        }

        ChannelSecurity channelSecurity = channel.getChannelSecurity();
        long tokenId =
            channelSecurity != null
                ? channelSecurity.getCurrentToken().getTokenId().longValue()
                : 0L;
        currentTokenId = tokenId;
        securityKeys = channelSecurity != null ? channelSecurity.getCurrentKeys() : null;

        long sequenceNumber =
            channel.getSecurityPolicy() == SecurityPolicy.None
                ? legacySequenceNumber.getAndIncrement()
                : nextLegacyOrNonLegacySequenceNumber(channel);

        /* Message Header (12 bytes) */
        chunkBuffer.setMediumLE(0, MessageType.toMediumInt(messageType));
        chunkBuffer.setByte(3, 'F');
        chunkBuffer.setIntLE(4, chunkSize);
        chunkBuffer.setIntLE(8, (int) channel.getChannelId());

        /* Security Header (4 bytes) */
        chunkBuffer.setIntLE(12, (int) tokenId);

        /* Sequence Header (8 bytes) */
        chunkBuffer.setIntLE(16, (int) sequenceNumber);
        chunkBuffer.setIntLE(20, (int) requestId);

        chunkBuffer.readerIndex(0).writerIndex(chunkSize);
        return;
      }

      SecureChannelStrategies.ChunkProtectionStrategy protection = chunkProtection(channel);
      if (protection.isAead()) {
        throw new UaException(
            StatusCodes.Bad_InternalError,
            "in-place single-chunk framing is not supported for AEAD profiles");
      }

      int securityHeaderSize = SymmetricSecurityHeader.SYMMETRIC_SECURITY_HEADER_SIZE;
      int cipherTextBlockSize =
          encrypted ? protection.cipherTextBlockSize(channel.getSecurityPolicyProfile()) : 1;
      int plainTextBlockSize =
          encrypted ? protection.plainTextBlockSize(channel.getSecurityPolicyProfile()) : 1;
      int signatureSize =
          signed || encrypted ? protection.signatureSize(channel.getSecurityPolicyProfile()) : 0;
      int paddingOverhead = encrypted ? protection.paddingOverhead(cipherTextBlockSize) : 0;

      int paddingSize;
      if (encrypted) {
        int plainTextSize = SEQUENCE_HEADER_SIZE + bodySize + paddingOverhead + signatureSize;
        int remaining = plainTextSize % plainTextBlockSize;
        paddingSize = remaining > 0 ? plainTextBlockSize - remaining : 0;
      } else {
        paddingSize = 0;
      }

      int plainTextContentSize =
          SEQUENCE_HEADER_SIZE + bodySize + signatureSize + paddingSize + paddingOverhead;
      int chunkSize =
          SECURE_MESSAGE_HEADER_SIZE
              + securityHeaderSize
              + (plainTextContentSize / plainTextBlockSize) * cipherTextBlockSize;

      if (chunkSize > parameters.getLocalSendBufferSize()) {
        throw new UaException(
            StatusCodes.Bad_EncodingLimitsExceeded,
            "single chunk exceeds localSendBufferSize: "
                + chunkSize
                + " > "
                + parameters.getLocalSendBufferSize());
      }

      int trailerSize = chunkSize - chunkBuffer.writerIndex();
      if (trailerSize > 0) {
        chunkBuffer.ensureWritable(trailerSize);
      }

      ChannelSecurity channelSecurity = channel.getChannelSecurity();
      currentTokenId =
          channelSecurity != null ? channelSecurity.getCurrentToken().getTokenId().longValue() : 0L;
      securityKeys = channelSecurity != null ? channelSecurity.getCurrentKeys() : null;

      if ((cipher == null || cipherId != currentTokenId) && encrypted) {
        cipher = initCipher(channel);
        cipherId = currentTokenId;
      }
      if ((mac == null || macId != currentTokenId) && signed) {
        mac = initMac(channel);
        macId = currentTokenId;
      }

      long sequenceNumber = nextLegacyOrNonLegacySequenceNumber(channel);

      /* Message Header (12 bytes) */
      chunkBuffer.setMediumLE(0, MessageType.toMediumInt(messageType));
      chunkBuffer.setByte(3, 'F');
      chunkBuffer.setIntLE(4, chunkSize);
      chunkBuffer.setIntLE(8, (int) channel.getChannelId());

      /* Security Header (4 bytes) */
      chunkBuffer.setIntLE(12, (int) currentTokenId);

      /* Sequence Header (8 bytes) */
      chunkBuffer.setIntLE(16, (int) sequenceNumber);
      chunkBuffer.setIntLE(20, (int) requestId);

      int headerAndBodyLen = chunkBuffer.writerIndex();
      int paddingLen =
          encrypted ? paddingSize + getPaddingOverhead(channel, cipherTextBlockSize) : 0;
      int plainLen = headerAndBodyLen + paddingLen;
      int totalLen = signed ? plainLen + signatureSize : plainLen;

      SymmetricCryptoScratch scratch = SymmetricCryptoScratch.current();
      byte[] inScratch = scratch.input(totalLen);
      chunkBuffer.getBytes(0, inScratch, 0, headerAndBodyLen);

      if (encrypted) {
        writeLegacyPaddingToArray(inScratch, headerAndBodyLen, cipherTextBlockSize, paddingSize);
      }

      signAndEncryptInScratch(
          channel,
          scratch,
          chunkBuffer,
          inScratch,
          headerAndBodyLen,
          plainLen,
          totalLen,
          signed,
          encrypted,
          cipherTextBlockSize,
          signatureSize,
          false,
          false);

      chunkBuffer.readerIndex(0).writerIndex(chunkSize);
    }

    private long nextLegacyOrNonLegacySequenceNumber(SecureChannel channel) {
      if (channel.getSecurityPolicyProfile().sequenceNumberMode() == SequenceNumberMode.LEGACY) {
        return legacySequenceNumber.getAndIncrement();
      }
      return nextNonLegacySequenceNumbers().current();
    }

    @Override
    protected byte @Nullable [] protectSymmetricCbcFromBody(
        SecureChannel channel,
        ByteBuf chunkBuffer,
        ByteBuf messageBuffer,
        int bodySize,
        boolean signed,
        boolean encrypted,
        int cipherTextBlockSize,
        int paddingSize,
        int signatureSize,
        int chunkSize,
        boolean returnSignature)
        throws UaException {

      int headerLen = chunkBuffer.writerIndex();
      int paddingLen =
          encrypted ? paddingSize + getPaddingOverhead(channel, cipherTextBlockSize) : 0;
      int plainLen = headerLen + bodySize + paddingLen;
      int totalLen = signed ? plainLen + signatureSize : plainLen;

      SymmetricCryptoScratch scratch = SymmetricCryptoScratch.current();
      byte[] inScratch = scratch.input(totalLen);
      chunkBuffer.getBytes(0, inScratch, 0, headerLen);
      messageBuffer.readBytes(inScratch, headerLen, bodySize);

      if (encrypted) {
        writeLegacyPaddingToArray(
            inScratch, headerLen + bodySize, cipherTextBlockSize, paddingSize);
      }

      if (chunkSize > chunkBuffer.writerIndex()) {
        chunkBuffer.ensureWritable(chunkSize - chunkBuffer.writerIndex());
      }

      byte[] signatureCopy =
          signAndEncryptInScratch(
              channel,
              scratch,
              chunkBuffer,
              inScratch,
              headerLen,
              plainLen,
              totalLen,
              signed,
              encrypted,
              cipherTextBlockSize,
              signatureSize,
              true,
              returnSignature);

      chunkBuffer.readerIndex(0).writerIndex(chunkSize);
      return signatureCopy;
    }

    private static void writeLegacyPaddingToArray(
        byte[] target, int offset, int cipherTextBlockSize, int paddingSize) {

      byte padByte = (byte) (paddingSize & 0xFF);
      Arrays.fill(target, offset, offset + paddingSize + 1, padByte);

      if (cipherTextBlockSize > 256) {
        target[offset + paddingSize + 1] = (byte) ((paddingSize >> 8) & 0xFF);
      }
    }

    private byte @Nullable [] signAndEncryptInScratch(
        SecureChannel channel,
        SymmetricCryptoScratch scratch,
        ByteBuf chunkBuffer,
        byte[] inScratch,
        int unwrittenStart,
        int plainLen,
        int totalLen,
        boolean signed,
        boolean encrypted,
        int cipherTextBlockSize,
        int signatureSize,
        boolean bodyNeedsWriteWhenUnencrypted,
        boolean returnSignature)
        throws UaException {

      byte[] signatureCopy = null;
      if (signed) {
        Mac signingMac = mac;
        if (signingMac == null || macId != currentTokenId) {
          signingMac = initMac(channel);
          mac = signingMac;
          macId = currentTokenId;
        }
        try {
          signingMac.update(inScratch, 0, plainLen);
          signingMac.doFinal(inScratch, plainLen);
          if (returnSignature) {
            signatureCopy = Arrays.copyOfRange(inScratch, plainLen, plainLen + signatureSize);
          }
        } catch (GeneralSecurityException e) {
          signingMac.reset();
          throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
        }
      }

      if (encrypted) {
        int encStart =
            SECURE_MESSAGE_HEADER_SIZE + SymmetricSecurityHeader.SYMMETRIC_SECURITY_HEADER_SIZE;
        int encLen = totalLen - encStart;
        byte[] outScratch = scratch.output(encLen);
        Cipher encryptionCipher = cipher;
        if (encryptionCipher == null || cipherId != currentTokenId) {
          encryptionCipher = initCipher(channel);
          cipher = encryptionCipher;
          cipherId = currentTokenId;
        }

        try {
          // Use distinct input and output arrays so SunJCE CipherCore.prepareInputBuffer skips its
          // per-call overlap copy allocation, and process large chunks in 4 KB L1-resident blocks.
          SymmetricCryptoScratch.cipherDoFinalBlocked(
              encryptionCipher, inScratch, encStart, encLen, outScratch, 0, cipherTextBlockSize);
        } catch (GeneralSecurityException e) {
          cipher = null;
          cipherId = -1;
          throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
        }

        chunkBuffer.setBytes(encStart, outScratch, 0, encLen);
      } else if (bodyNeedsWriteWhenUnencrypted) {
        chunkBuffer.setBytes(unwrittenStart, inScratch, unwrittenStart, totalLen - unwrittenStart);
      } else if (signed) {
        chunkBuffer.setBytes(plainLen, inScratch, plainLen, signatureSize);
      }

      return signatureCopy;
    }

    @Override
    public void encodeSecurityHeader(SecureChannel channel, ByteBuf buffer) throws UaException {
      ChannelSecurity channelSecurity = channel.getChannelSecurity();
      currentTokenId =
          channelSecurity != null ? channelSecurity.getCurrentToken().getTokenId().longValue() : 0L;

      buffer.writeIntLE((int) currentTokenId);

      securityKeys = channelSecurity != null ? channelSecurity.getCurrentKeys() : null;

      if (chunkProtection(channel).isAead()) {
        // Track where each AEAD token was installed in the non-legacy stream so the renewal signal
        // un-latches after a renewal instead of firing for every remaining chunk.
        noteNonLegacyToken(currentTokenId);
      } else {
        if ((cipher == null || cipherId != currentTokenId)
            && channel.isSymmetricEncryptionEnabled()) {
          cipher = initCipher(channel);
          cipherId = currentTokenId;
        }
        if ((mac == null || macId != currentTokenId) && channel.isSymmetricSigningEnabled()) {
          mac = initMac(channel);
          macId = currentTokenId;
        }
      }
    }

    private Mac initMac(SecureChannel channel) throws UaException {
      Mac signingMac = chunkProtection(channel).getSigningMac(channel, securityKeys);
      if (signingMac == null) {
        throw new UaException(
            StatusCodes.Bad_InternalError,
            "signing Mac unavailable for " + channel.getSecurityPolicy().getUri());
      }
      return signingMac;
    }

    @Override
    public byte[] signChunk(
        SecureChannel channel,
        SequenceNumbers sequenceNumbers,
        ByteBuffer chunkNioBuffer,
        byte @Nullable [] additionalSignedBytes)
        throws UaException {

      SecureChannelStrategies.ChunkProtectionStrategy chunkProtection = chunkProtection(channel);

      if (chunkProtection.isAead()) {
        return chunkProtection.sign(
            channel, securityKeys, currentTokenId, sequenceNumbers.last(), chunkNioBuffer);
      }

      return chunkProtection.sign(channel, securityKeys, chunkNioBuffer);
    }

    @Override
    public Cipher getCipher(
        SecureChannel channel, SequenceNumbers sequenceNumbers, ByteBuf chunkBuffer)
        throws UaException {

      SecureChannelStrategies.ChunkProtectionStrategy chunkProtection = chunkProtection(channel);

      if (chunkProtection.isAead()) {
        ByteBuffer aad =
            chunkBuffer.nioBuffer(
                0,
                SECURE_MESSAGE_HEADER_SIZE
                    + SymmetricSecurityHeader.SYMMETRIC_SECURITY_HEADER_SIZE);

        return chunkProtection.getEncryptionCipher(
            channel, securityKeys, currentTokenId, sequenceNumbers.last(), aad);
      }

      assert cipher != null;
      return cipher;
    }

    @Override
    public int getSecurityHeaderSize(SecureChannel channel) {
      return SymmetricSecurityHeader.SYMMETRIC_SECURITY_HEADER_SIZE;
    }

    @Override
    public int getCipherTextBlockSize(SecureChannel channel) {
      return channel.isSymmetricEncryptionEnabled()
          ? chunkProtection(channel).cipherTextBlockSize(channel.getSecurityPolicyProfile())
          : 1;
    }

    @Override
    public int getPlainTextBlockSize(SecureChannel channel) {
      return channel.isSymmetricEncryptionEnabled()
          ? chunkProtection(channel).plainTextBlockSize(channel.getSecurityPolicyProfile())
          : 1;
    }

    @Override
    public int getSignatureSize(SecureChannel channel) {
      return chunkProtection(channel).signatureSize(channel.getSecurityPolicyProfile());
    }

    @Override
    protected int getPaddingOverhead(SecureChannel channel, int cipherTextBlockSize) {
      return chunkProtection(channel).paddingOverhead(cipherTextBlockSize);
    }

    @Override
    protected void writePadding(
        SecureChannel channel, int cipherTextBlockSize, int paddingSize, ByteBuf buffer) {

      chunkProtection(channel).writePadding(cipherTextBlockSize, paddingSize, buffer);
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
      return chunkProtection(channel).getEncryptionCipher(channel, securityKeys);
    }

    private SecureChannelStrategies.ChunkProtectionStrategy chunkProtection(SecureChannel channel) {
      return SecureChannelStrategies.chunkProtection(channel.getSecurityPolicyProfile());
    }
  }
}
