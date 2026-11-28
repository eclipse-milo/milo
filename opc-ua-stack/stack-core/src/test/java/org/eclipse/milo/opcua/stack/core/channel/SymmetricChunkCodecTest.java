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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.security.AlgorithmParameters;
import java.security.Key;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.AlgorithmParameterSpec;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Cipher;
import javax.crypto.CipherSpi;
import javax.crypto.ShortBufferException;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SymmetricChunkCodecTest {

  private static final ChannelParameters PARAMETERS =
      new ChannelParameters(0, 65536, 65536, 0, 0, 65536, 65536, 0);

  private static final X509Certificate TEST_CERT;
  private static final byte[] TEST_CERT_BYTES;

  static {
    try {
      KeyPair kp = SelfSignedCertificateGenerator.generateNistP256KeyPair();
      TEST_CERT = new SelfSignedCertificateBuilder(kp).setCommonName("test").build();
      TEST_CERT_BYTES = TEST_CERT.getEncoded();
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "None, None",
    "Basic256Sha256, Sign",
    "Basic256Sha256, SignAndEncrypt",
  })
  void singleChunkInPlaceAndMultiChunkRoundTrip(SecurityPolicy policy, MessageSecurityMode mode)
      throws Exception {

    ChannelPair pair = createChannelPair(policy, mode, 1L);
    assertEquals(mode != MessageSecurityMode.None, pair.client.isSymmetricSigningEnabled());
    assertEquals(
        mode == MessageSecurityMode.SignAndEncrypt, pair.client.isSymmetricEncryptionEnabled());
    assertEquals(mode != MessageSecurityMode.None, pair.server.isSymmetricSigningEnabled());
    assertEquals(
        mode == MessageSecurityMode.SignAndEncrypt, pair.server.isSymmetricEncryptionEnabled());

    var encoder = new ChunkEncoder(PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);

    int maxBody = encoder.getMaxSymmetricSingleChunkBodySize(pair.client);
    assertTrue(maxBody > 1000);

    // 1. Single-chunk in-place encode + in-place decode across varied sizes including boundary.
    int[] singleSizes = {1, 16, 127, 4096, 8192, maxBody};
    long reqId = 100;
    for (int size : singleSizes) {
      byte[] payload = patternBytes(size, (int) reqId);
      ByteBuf buf = Unpooled.buffer(ChunkEncoder.SYMMETRIC_HEADER_SIZE + size + 128);
      try {
        buf.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
        buf.writeBytes(payload);

        encoder.finishSymmetricSingleChunk(pair.client, reqId, buf, MessageType.SecureMessage);

        long decodedReqId = decoder.decodeSymmetricSingleChunkInPlace(pair.server, buf);
        assertEquals(reqId, decodedReqId);
        byte[] actual = new byte[buf.readableBytes()];
        buf.readBytes(actual);
        assertArrayEquals(payload, actual);
      } finally {
        buf.release();
      }
      reqId++;
    }

    // 2. Multi-chunk encodeSymmetric + decodeSymmetric (forces >2 chunks and 4 KB CBC strides).
    byte[] largePayload = patternBytes(150_000, 77);
    ByteBuf msg = Unpooled.wrappedBuffer(largePayload);
    try {
      ChunkEncoder.EncodedMessage encoded =
          encoder.encodeSymmetric(pair.client, reqId, msg, MessageType.SecureMessage);
      List<ByteBuf> chunks = encoded.getMessageChunks();
      assertTrue(chunks.size() >= 3);

      ChunkDecoder.DecodedMessage decoded = decoder.decodeSymmetric(pair.server, chunks);
      try {
        assertEquals(reqId, decoded.getRequestId());
        byte[] actual = new byte[decoded.getMessage().readableBytes()];
        decoded.getMessage().readBytes(actual);
        assertArrayEquals(largePayload, actual);
      } finally {
        decoded.getMessage().release();
      }
    } finally {
      msg.release();
    }
  }

  @Test
  void aeadChannelRejectsInPlaceEncodeAndDecodesInPlaceViaDelegate() throws Exception {
    ChannelPair pair =
        createAeadChannelPair(
            SecurityPolicy.ECC_nistP256_AesGcm, MessageSecurityMode.SignAndEncrypt);
    var encoder = new ChunkEncoder(PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);

    assertEquals(-1, encoder.getMaxSymmetricSingleChunkBodySize(pair.client));

    ByteBuf invalidInPlace = Unpooled.buffer(64);
    try {
      invalidInPlace.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
      invalidInPlace.writeIntLE(1234);
      assertThrows(
          MessageEncodeException.class,
          () ->
              encoder.finishSymmetricSingleChunk(
                  pair.client, 1L, invalidInPlace, MessageType.SecureMessage));
    } finally {
      invalidInPlace.release();
    }

    byte[] payload = patternBytes(1024, 9);
    ByteBuf msg = Unpooled.wrappedBuffer(payload);
    try {
      List<ByteBuf> chunks =
          encoder
              .encodeSymmetric(pair.client, 55L, msg, MessageType.SecureMessage)
              .getMessageChunks();
      assertEquals(1, chunks.size());

      ByteBuf chunk = chunks.get(0);
      try {
        long decodedReqId = decoder.decodeSymmetricSingleChunkInPlace(pair.server, chunk);
        assertEquals(55L, decodedReqId);
        byte[] actual = new byte[chunk.readableBytes()];
        chunk.readBytes(actual);
        assertArrayEquals(payload, actual);
      } finally {
        chunk.release();
      }
    } finally {
      msg.release();
    }
  }

  @Test
  void malformedChunksDoNotCorruptSequenceOrCipherState() throws Exception {
    ChannelPair pair =
        createChannelPair(SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt, 1L);
    var encoder = new ChunkEncoder(PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);

    // Establish initial sequence state with one valid chunk.
    assertSingleRoundTrip(encoder, decoder, pair, 10L, patternBytes(64, 1));

    // Too-short (<24 byte) chunk must fail cleanly without advancing sequence state.
    ByteBuf tooShort = Unpooled.buffer(16).writeZero(16);
    try {
      assertThrows(
          MessageDecodeException.class,
          () -> decoder.decodeSymmetricSingleChunkInPlace(pair.server, tooShort));
    } finally {
      tooShort.release();
    }

    // Non-block-aligned ciphertext must fail cleanly.
    ByteBuf misaligned = Unpooled.buffer(61);
    try {
      misaligned.writeZero(61);
      misaligned.setIntLE(12, 1); // valid tokenId
      assertThrows(
          MessageDecodeException.class,
          () -> decoder.decodeSymmetricSingleChunkInPlace(pair.server, misaligned));
    } finally {
      misaligned.release();
    }

    // Tampered valid chunk (bad HMAC / ciphertext) must fail cleanly and NOT poison next chunk.
    ByteBuf tampered = Unpooled.buffer(256);
    try {
      tampered.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
      tampered.writeBytes(patternBytes(48, 2));
      // Encode with a separate encoder so we don't advance our main encoder's sequence number.
      var throwawayEncoder = new ChunkEncoder(PARAMETERS);
      throwawayEncoder.finishSymmetricSingleChunk(
          pair.client, 999L, tampered, MessageType.SecureMessage);
      // Flip a ciphertext byte near the end.
      int idx = tampered.writerIndex() - 5;
      tampered.setByte(idx, tampered.getByte(idx) ^ 0xFF);

      assertThrows(
          MessageDecodeException.class,
          () -> decoder.decodeSymmetricSingleChunkInPlace(pair.server, tampered));
    } finally {
      tampered.release();
    }

    // The very next valid chunk from the real encoder must still decrypt and verify cleanly.
    assertSingleRoundTrip(encoder, decoder, pair, 11L, patternBytes(128, 3));
  }

  @Test
  void cipherFailureAfterUpdateEvictsCachedCipherForBothEncodeAndDecode() throws Exception {
    // Payloads > 4 KB force SymmetricCryptoScratch.cipherDoFinalBlocked to invoke cipher.update()
    // before cipher.doFinal(), exercising the GeneralSecurityException cache-invalidation path.
    byte[] body = patternBytes(6_000, 17);

    // 1. Encode recovery: inject a failing Cipher after warming up token 1.
    ChannelPair encodePair =
        createChannelPair(SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt, 1L);
    var encoder = new ChunkEncoder(PARAMETERS);
    var warmupDecoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    assertSingleRoundTrip(encoder, warmupDecoder, encodePair, 1L, body);

    var encodeUpdateCalls = new AtomicInteger();
    encoder.setSymmetricCipherForTest(newFailAfterUpdateCipher(encodeUpdateCalls), 1L);

    ByteBuf failedEncodeBuf = Unpooled.buffer(8192);
    try {
      failedEncodeBuf.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
      failedEncodeBuf.writeBytes(body);
      assertThrows(
          MessageEncodeException.class,
          () ->
              encoder.finishSymmetricSingleChunk(
                  encodePair.client, 2L, failedEncodeBuf, MessageType.SecureMessage));
      assertTrue(encodeUpdateCalls.get() > 0, "cipher.update() must run before doFinal() throws");
    } finally {
      failedEncodeBuf.release();
    }

    int updateCallsAfterEncodeFailure = encodeUpdateCalls.get();
    // Next encode on the same encoder must re-initialize a fresh cipher and decode cleanly.
    byte[] recoveryBody = patternBytes(6_000, 29);
    var freshDecoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    assertSingleRoundTrip(encoder, freshDecoder, encodePair, 3L, recoveryBody);
    assertEquals(
        updateCallsAfterEncodeFailure,
        encodeUpdateCalls.get(),
        "evicted cipher must not be reused after GeneralSecurityException");

    // 2. Decode recovery: warm up decoder on token 1, inject failing Cipher, then verify recovery.
    ChannelPair decodePair =
        createChannelPair(SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt, 1L);
    var decodeEncoder = new ChunkEncoder(PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);
    assertSingleRoundTrip(decodeEncoder, decoder, decodePair, 10L, body);

    ByteBuf nextValidChunk = Unpooled.buffer(8192);
    try {
      nextValidChunk.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
      nextValidChunk.writeBytes(recoveryBody);
      decodeEncoder.finishSymmetricSingleChunk(
          decodePair.client, 11L, nextValidChunk, MessageType.SecureMessage);

      var decodeUpdateCalls = new AtomicInteger();
      decoder.setSymmetricCipherForTest(newFailAfterUpdateCipher(decodeUpdateCalls), 1L);

      ByteBuf failingCopy = nextValidChunk.copy();
      try {
        assertThrows(
            MessageDecodeException.class,
            () -> decoder.decodeSymmetricSingleChunkInPlace(decodePair.server, failingCopy));
        assertTrue(decodeUpdateCalls.get() > 0, "cipher.update() must run before doFinal() throws");
      } finally {
        failingCopy.release();
      }

      int updateCallsAfterDecodeFailure = decodeUpdateCalls.get();
      // The next valid decode on the same decoder must obtain a fresh cipher and succeed.
      ByteBuf recoveryCopy = nextValidChunk.copy();
      try {
        long decodedReqId =
            decoder.decodeSymmetricSingleChunkInPlace(decodePair.server, recoveryCopy);
        assertEquals(11L, decodedReqId);
        byte[] actual = new byte[recoveryCopy.readableBytes()];
        recoveryCopy.readBytes(actual);
        assertArrayEquals(recoveryBody, actual);
      } finally {
        recoveryCopy.release();
      }
      assertEquals(
          updateCallsAfterDecodeFailure,
          decodeUpdateCalls.get(),
          "evicted cipher must not be reused after GeneralSecurityException");
    } finally {
      nextValidChunk.release();
    }
  }

  private static Cipher newFailAfterUpdateCipher(AtomicInteger updateCalls) throws Exception {
    CipherSpi spi =
        new CipherSpi() {
          @Override
          protected void engineSetMode(String mode) {}

          @Override
          protected void engineSetPadding(String padding) {}

          @Override
          protected int engineGetBlockSize() {
            return 16;
          }

          @Override
          protected int engineGetOutputSize(int inputLen) {
            return inputLen;
          }

          @Override
          protected byte[] engineGetIV() {
            return new byte[16];
          }

          @Override
          protected AlgorithmParameters engineGetParameters() {
            return null;
          }

          @Override
          protected void engineInit(int opmode, Key key, SecureRandom random) {}

          @Override
          protected void engineInit(
              int opmode, Key key, AlgorithmParameterSpec params, SecureRandom random) {}

          @Override
          protected void engineInit(
              int opmode, Key key, AlgorithmParameters params, SecureRandom random) {}

          @Override
          protected byte[] engineUpdate(byte[] input, int inputOffset, int inputLen) {
            updateCalls.incrementAndGet();
            return new byte[inputLen];
          }

          @Override
          protected int engineUpdate(
              byte[] input, int inputOffset, int inputLen, byte[] output, int outputOffset) {
            updateCalls.incrementAndGet();
            System.arraycopy(input, inputOffset, output, outputOffset, inputLen);
            return inputLen;
          }

          @Override
          protected byte[] engineDoFinal(byte[] input, int inputOffset, int inputLen) {
            throw new AssertionError("unexpected single-array doFinal");
          }

          @Override
          protected int engineDoFinal(
              byte[] input, int inputOffset, int inputLen, byte[] output, int outputOffset)
              throws ShortBufferException {
            throw new ShortBufferException("simulated cipher failure after update");
          }
        };

    Cipher failing =
        new Cipher(
            spi, Cipher.getInstance("AES/CBC/NoPadding").getProvider(), "AES/CBC/NoPadding") {};
    failing.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(new byte[16], "AES"));
    return failing;
  }

  @Test
  void finishSingleChunkEnforcesLimitsAtRuntime() throws Exception {
    var smallParams = new ChannelParameters(0, 1024, 1024, 0, 0, 1024, 1024, 0);
    ChannelPair pair =
        createChannelPair(SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt, 1L);
    var encoder = new ChunkEncoder(smallParams);

    int maxBody = encoder.getMaxSymmetricSingleChunkBodySize(pair.client);

    // Empty body rejected.
    ByteBuf empty = Unpooled.buffer(64);
    try {
      empty.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
      assertThrows(
          MessageEncodeException.class,
          () ->
              encoder.finishSymmetricSingleChunk(
                  pair.client, 1L, empty, MessageType.SecureMessage));
    } finally {
      empty.release();
    }

    // Oversized body (+1 byte over max) rejected even without -ea.
    ByteBuf oversized = Unpooled.buffer(2048);
    try {
      oversized.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
      oversized.writeZero(maxBody + 1);
      MessageEncodeException ex =
          assertThrows(
              MessageEncodeException.class,
              () ->
                  encoder.finishSymmetricSingleChunk(
                      pair.client, 2L, oversized, MessageType.SecureMessage));
      assertEquals(
          StatusCodes.Bad_EncodingLimitsExceeded,
          ((UaException) ex.getCause()).getStatusCode().value());
    } finally {
      oversized.release();
    }
  }

  @Test
  void tokenRolloverAcceptsPreviousAndCurrentAndRejectsUnknown() throws Exception {
    ChannelPair pair =
        createChannelPair(SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt, 1L);
    var encoder = new ChunkEncoder(PARAMETERS);
    var decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);

    // Encode a chunk under token 1 before rotating the server to token 2.
    ByteBuf token1Chunk = Unpooled.buffer(256);
    try {
      token1Chunk.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
      token1Chunk.writeBytes(patternBytes(32, 1));
      encoder.finishSymmetricSingleChunk(pair.client, 1L, token1Chunk, MessageType.SecureMessage);

      // Rotate server & client to token 2 (keeping token 1 as previous).
      ChannelSecurity.SecurityKeys keys2 = deriveLegacyKeys(SecurityPolicy.Basic256Sha256, 0x20);
      ChannelSecurityToken token2 =
          new ChannelSecurityToken(uint(1), uint(2), DateTime.now(), uint(60_000));
      ChannelSecurity rotated =
          new ChannelSecurity(
              keys2,
              token2,
              pair.server.getChannelSecurity().getCurrentKeys(),
              pair.server.getChannelSecurity().getCurrentToken());
      pair.server.setChannelSecurity(rotated);
      pair.client.setChannelSecurity(rotated);

      // Token 1 chunk still decodes via previousTokenId.
      long reqId = decoder.decodeSymmetricSingleChunkInPlace(pair.server, token1Chunk);
      assertEquals(1L, reqId);
    } finally {
      token1Chunk.release();
    }

    // Token 2 chunk decodes under currentTokenId.
    assertSingleRoundTrip(encoder, decoder, pair, 2L, patternBytes(40, 2));

    // Unknown token 99 rejected with Bad_SecureChannelTokenUnknown.
    ByteBuf unknown = Unpooled.buffer(64).writeZero(64);
    try {
      unknown.setIntLE(12, 99);
      MessageDecodeException ex =
          assertThrows(
              MessageDecodeException.class,
              () -> decoder.decodeSymmetricSingleChunkInPlace(pair.server, unknown));
      assertEquals(
          StatusCodes.Bad_SecureChannelTokenUnknown,
          ((UaException) ex.getCause()).getStatusCode().value());
    } finally {
      unknown.release();
    }
  }

  private static void assertSingleRoundTrip(
      ChunkEncoder encoder, ChunkDecoder decoder, ChannelPair pair, long reqId, byte[] payload)
      throws Exception {
    ByteBuf buf = Unpooled.buffer(ChunkEncoder.SYMMETRIC_HEADER_SIZE + payload.length + 128);
    try {
      buf.writerIndex(ChunkEncoder.SYMMETRIC_HEADER_SIZE);
      buf.writeBytes(payload);
      encoder.finishSymmetricSingleChunk(pair.client, reqId, buf, MessageType.SecureMessage);

      long decodedReqId = decoder.decodeSymmetricSingleChunkInPlace(pair.server, buf);
      assertEquals(reqId, decodedReqId);
      byte[] actual = new byte[buf.readableBytes()];
      buf.readBytes(actual);
      assertArrayEquals(payload, actual);
    } finally {
      buf.release();
    }
  }

  private record ChannelPair(TestClientSecureChannel client, ServerSecureChannel server) {}

  private static final class TestClientSecureChannel extends ServerSecureChannel {
    @Override
    public ChannelSecurity.SecretKeys getEncryptionKeys(ChannelSecurity.SecurityKeys securityKeys) {
      return securityKeys.getClientKeys();
    }

    @Override
    public ChannelSecurity.SecretKeys getDecryptionKeys(ChannelSecurity.SecurityKeys securityKeys) {
      return securityKeys.getServerKeys();
    }
  }

  private static ChannelPair createChannelPair(
      SecurityPolicy policy, MessageSecurityMode mode, long tokenId) throws Exception {
    var client = new TestClientSecureChannel();
    client.setChannelId(1L);
    client.setSecurityPolicy(policy);
    client.setMessageSecurityMode(mode);

    var server = new ServerSecureChannel();
    server.setChannelId(1L);
    server.setSecurityPolicy(policy);
    server.setMessageSecurityMode(mode);

    if (policy != SecurityPolicy.None) {
      client.setLocalCertificate(TEST_CERT);
      client.setRemoteCertificate(TEST_CERT_BYTES);
      server.setLocalCertificate(TEST_CERT);
      server.setRemoteCertificate(TEST_CERT_BYTES);

      ChannelSecurity.SecurityKeys keys = deriveLegacyKeys(policy, 0x10);
      ChannelSecurityToken token =
          new ChannelSecurityToken(uint(1), uint(tokenId), DateTime.now(), uint(60_000));
      var security = new ChannelSecurity(keys, token);
      client.setChannelSecurity(security);
      server.setChannelSecurity(security);
    }

    return new ChannelPair(client, server);
  }

  private static ChannelPair createAeadChannelPair(SecurityPolicy policy, MessageSecurityMode mode)
      throws Exception {
    SecurityPolicyProfile profile = policy.getProfile();
    byte[] clientKey = patternBytes(profile.symmetricEncryptionKeySize(), 1);
    byte[] clientIv = patternBytes(12, 2);
    byte[] serverKey = patternBytes(profile.symmetricEncryptionKeySize(), 3);
    byte[] serverIv = patternBytes(12, 4);

    var keys =
        new ChannelSecurity.SecurityKeys(
            new ChannelSecurity.SecretKeys(new byte[0], clientKey, clientIv),
            new ChannelSecurity.SecretKeys(new byte[0], serverKey, serverIv));
    ChannelSecurityToken token =
        new ChannelSecurityToken(uint(1), uint(1), DateTime.now(), uint(60_000));
    var security = new ChannelSecurity(keys, token);

    var client = new TestClientSecureChannel();
    client.setChannelId(1L);
    client.setSecurityPolicy(policy);
    client.setMessageSecurityMode(mode);
    client.setLocalCertificate(TEST_CERT);
    client.setRemoteCertificate(TEST_CERT_BYTES);
    client.setChannelSecurity(security);

    var server = new ServerSecureChannel();
    server.setChannelId(1L);
    server.setSecurityPolicy(policy);
    server.setMessageSecurityMode(mode);
    server.setLocalCertificate(TEST_CERT);
    server.setRemoteCertificate(TEST_CERT_BYTES);
    server.setChannelSecurity(security);

    return new ChannelPair(client, server);
  }

  private static ChannelSecurity.SecurityKeys deriveLegacyKeys(SecurityPolicy policy, int seed) {
    SecurityPolicyProfile profile = policy.getProfile();
    ByteString clientNonce = ByteString.of(patternBytes(profile.secureChannelNonceLength(), seed));
    ByteString serverNonce =
        ByteString.of(patternBytes(profile.secureChannelNonceLength(), seed + 100));
    return SecureChannelStrategies.keyAgreement(profile)
        .deriveKeys(profile, clientNonce, serverNonce, profile.symmetricBlockSize());
  }

  private static byte[] patternBytes(int length, int seed) {
    byte[] out = new byte[length];
    for (int i = 0; i < length; i++) {
      out[i] = (byte) ((i * 31 + seed) & 0xFF);
    }
    return out;
  }
}
