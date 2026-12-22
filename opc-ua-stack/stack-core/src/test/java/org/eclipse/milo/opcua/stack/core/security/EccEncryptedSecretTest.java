/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.security;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Provider;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile.AuthAxis;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile.KeyAgreementAxis;
import org.eclipse.milo.opcua.stack.core.security.SecurityProviderResolver.ProviderProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned;
import org.eclipse.milo.opcua.stack.core.types.structured.EphemeralKeyType;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.HkdfUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.SignatureUtil;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@NullMarked
class EccEncryptedSecretTest {

  /** Leaves out the Brainpool policies, for a test run without Bouncy Castle. */
  private static final boolean WITHOUT_BOUNCY_CASTLE =
      Boolean.getBoolean("milo.test.withoutBouncyCastle");

  private static final ByteString NONCE =
      ByteString.of(new byte[] {0x10, 0x11, 0x12, 0x13, 0x14, 0x15});

  private static final ByteString SECRET =
      ByteString.of("correct horse battery staple".getBytes(StandardCharsets.UTF_8));
  private static final byte[] SECRET_LABEL = "opcua-secret".getBytes(StandardCharsets.UTF_8);
  private static final int RSA_2048_SIGNATURE_LENGTH = 256;

  private static final Map<AuthAxis, ApplicationIdentity> PRIMARY_IDENTITIES =
      new ConcurrentHashMap<>();
  private static final Map<AuthAxis, ApplicationIdentity> SECONDARY_IDENTITIES =
      new ConcurrentHashMap<>();

  // Sender certificates may be embedded in the opaque secret when no channel certificate is known.
  @ParameterizedTest
  @MethodSource("supportedEnhancedProfiles")
  void encryptsAndDecryptsEmbeddedSenderCertificate(SecurityPolicyProfile profile)
      throws Exception {

    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());

    ByteString encryptedSecret =
        EccEncryptedSecret.encrypt(
            profile,
            sender.keyPair(),
            new X509Certificate[] {sender.certificate()},
            receiverPublicKey,
            NONCE,
            SECRET,
            false);

    ByteString decryptedSecret =
        EccEncryptedSecret.decrypt(
            profile, receiverEphemeralKeyPair, receiverPublicKey, null, NONCE, encryptedSecret);

    assertEquals(SECRET, decryptedSecret);
  }

  // SecureChannel already authenticates the sender certificate, so the secret can omit it.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void decryptsWithKnownSenderCertificateWhenCertificateIsOmitted(SecurityPolicyProfile profile)
      throws Exception {

    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());

    ByteString encryptedSecret =
        EccEncryptedSecret.encrypt(
            profile,
            sender.keyPair(),
            new X509Certificate[] {sender.certificate()},
            receiverPublicKey,
            NONCE,
            SECRET,
            true);

    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                EccEncryptedSecret.decrypt(
                    profile,
                    receiverEphemeralKeyPair,
                    receiverPublicKey,
                    null,
                    NONCE,
                    encryptedSecret));

    assertEquals(StatusCodes.Bad_CertificateInvalid, exception.getStatusCode().getValue());
    assertEquals(
        SECRET,
        EccEncryptedSecret.decrypt(
            profile,
            receiverEphemeralKeyPair,
            receiverPublicKey,
            sender.certificate(),
            NONCE,
            encryptedSecret));
  }

  // A known sender certificate must match any embedded certificate before the signature is trusted.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void rejectsMismatchedKnownSenderCertificate(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    ApplicationIdentity otherSender = secondaryApplicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);

    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                EccEncryptedSecret.decrypt(
                    profile,
                    receiverEphemeralKeyPair,
                    receiverPublicKey,
                    otherSender.certificate(),
                    NONCE,
                    encryptedSecret));

    assertEquals(StatusCodes.Bad_CertificateInvalid, exception.getStatusCode().getValue());
  }

  // The token secret is an opaque ByteString, so layout regressions are wire-compatibility bugs.
  @ParameterizedTest
  @MethodSource("supportedEnhancedProfiles")
  void encodesExpectedOpaquePayloadLayout(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());

    ByteString encryptedSecret =
        EccEncryptedSecret.encrypt(
            profile,
            sender.keyPair(),
            new X509Certificate[] {sender.certificate()},
            receiverPublicKey,
            NONCE,
            SECRET,
            false);

    byte[] bytes = encryptedSecret.bytesOrEmpty();
    ByteBuf buffer = Unpooled.wrappedBuffer(bytes);
    OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
    decoder.setBuffer(buffer);

    NodeId typeId = decoder.decodeNodeId();
    UByte encodingMask = decoder.decodeByte(null);
    long length = decoder.decodeUInt32().longValue();
    int bodyStart = buffer.readerIndex();
    String securityPolicyUri = decoder.decodeString();
    ByteString senderCertificate = decoder.decodeByteString();
    DateTime signingTime = decoder.decodeDateTime();
    int keyDataLength = decoder.decodeUInt16().intValue();
    int keyDataStart = buffer.readerIndex();
    ByteString senderPublicKey = decoder.decodeByteString();
    ByteString encodedReceiverPublicKey = decoder.decodeByteString();

    assertEquals(NodeIds.EccEncryptedSecret, typeId);
    assertEquals(Unsigned.ubyte(0x01), encodingMask);
    assertEquals(bytes.length - bodyStart, length);
    assertEquals(profile.securityPolicy().getUri(), securityPolicyUri);
    assertFalse(senderCertificate.isNullOrEmpty());
    assertDoesNotThrow(() -> CertificateUtil.decodeCertificate(senderCertificate.bytesOrEmpty()));
    assertFalse(signingTime.isNull());
    assertEquals(buffer.readerIndex() - keyDataStart, keyDataLength);
    assertEquals(ephemeralPublicKeyLength(profile), senderPublicKey.length());
    assertEquals(receiverPublicKey, encodedReceiverPublicKey);
    assertTrue(buffer.readableBytes() > signatureLength(profile));
  }

  // The client trusts the CreateSession receiver key only after the server certificate signs it.
  @ParameterizedTest
  @MethodSource("distinctAuthAxisProfiles")
  void verifiesSignedEphemeralKey(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    EphemeralKeyType ephemeralKey =
        EccEncryptedSecret.createEphemeralKey(profile, sender.keyPair(), receiverEphemeralKeyPair);

    assertDoesNotThrow(
        () -> EccEncryptedSecret.verifyEphemeralKey(profile, sender.certificate(), ephemeralKey));

    byte[] signature =
        Arrays.copyOf(
            ephemeralKey.getSignature().bytesOrEmpty(), ephemeralKey.getSignature().length());
    signature[signature.length - 1] ^= 0x01;

    assertThrows(
        UaException.class,
        () ->
            EccEncryptedSecret.verifyEphemeralKey(
                profile,
                sender.certificate(),
                new EphemeralKeyType(ephemeralKey.getPublicKey(), ByteString.of(signature))));
  }

  // A valid secret from another session must not authenticate against this session's nonce.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void rejectsWrongNonce(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);

    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                EccEncryptedSecret.decrypt(
                    profile,
                    receiverEphemeralKeyPair,
                    receiverPublicKey,
                    sender.certificate(),
                    ByteString.of(new byte[] {0x01}),
                    encryptedSecret));

    assertEquals(StatusCodes.Bad_NonceInvalid, exception.getStatusCode().getValue());
  }

  // A configured skew window must accept a SigningTime the default 5-minute window would reject,
  // so clock-skewed industrial clients can still activate enhanced username tokens.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void honorsConfiguredSigningTimeSkew(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);

    ByteString staleSigningTimeSecret =
        rewriteEncryptedSecret(
            profile,
            sender,
            receiverEphemeralKeyPair,
            encryptedSecret,
            parts ->
                Unpooled.wrappedBuffer(parts.bytes())
                    .setLongLE(
                        parts.signingTimeIndex(),
                        new DateTime(Instant.now().minus(Duration.ofMinutes(10))).getUtcTime()),
            UnaryOperator.identity());

    long generousSkewMillis = Duration.ofMinutes(30).toMillis();

    assertEquals(
        SECRET,
        EccEncryptedSecret.decrypt(
            profile,
            receiverEphemeralKeyPair,
            receiverPublicKey,
            sender.certificate(),
            NONCE,
            staleSigningTimeSecret,
            generousSkewMillis));

    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                EccEncryptedSecret.decrypt(
                    profile,
                    receiverEphemeralKeyPair,
                    receiverPublicKey,
                    sender.certificate(),
                    NONCE,
                    staleSigningTimeSecret,
                    EccEncryptedSecret.DEFAULT_MAX_SIGNING_TIME_SKEW_MILLIS));

    assertEquals(StatusCodes.Bad_InvalidTimestamp, exception.getStatusCode().getValue());
  }

  // The receiver key advertised in CreateSession is part of the encrypted secret's identity.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void rejectsWrongReceiverPrivateKey(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);
    KeyPair wrongReceiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);

    assertThrows(
        UaException.class,
        () ->
            EccEncryptedSecret.decrypt(
                profile,
                wrongReceiverEphemeralKeyPair,
                receiverPublicKey,
                sender.certificate(),
                NONCE,
                encryptedSecret));
  }

  // The unencrypted key data is still covered by the sender's application signature.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void rejectsTamperedSignature(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);

    byte[] tampered = Arrays.copyOf(encryptedSecret.bytesOrEmpty(), encryptedSecret.length());
    tampered[tampered.length - 1] ^= 0x01;

    assertThrows(
        UaException.class,
        () ->
            EccEncryptedSecret.decrypt(
                profile,
                receiverEphemeralKeyPair,
                receiverPublicKey,
                sender.certificate(),
                NONCE,
                ByteString.of(tampered)));
  }

  // Padding is inside the authenticated ciphertext, so a valid tag with bad padding must still be
  // rejected by payload validation rather than accepted as a password.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void rejectsBadPayloadPadding(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);

    ByteString badPaddingSecret =
        rewriteEncryptedSecret(
            profile,
            sender,
            receiverEphemeralKeyPair,
            encryptedSecret,
            parts -> {},
            EccEncryptedSecretTest::corruptPayloadPadding);

    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                EccEncryptedSecret.decrypt(
                    profile,
                    receiverEphemeralKeyPair,
                    receiverPublicKey,
                    sender.certificate(),
                    NONCE,
                    badPaddingSecret));

    assertEquals(StatusCodes.Bad_DecodingError, exception.getStatusCode().getValue());
  }

  // A valid signature and AEAD tag do not make a malformed decrypted payload acceptable.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void rejectsMalformedPlaintextPayload(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);

    ByteString malformedSecret =
        rewriteEncryptedSecret(
            profile,
            sender,
            receiverEphemeralKeyPair,
            encryptedSecret,
            parts -> {},
            EccEncryptedSecretTest::corruptSecretLength);

    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                EccEncryptedSecret.decrypt(
                    profile,
                    receiverEphemeralKeyPair,
                    receiverPublicKey,
                    sender.certificate(),
                    NONCE,
                    malformedSecret));

    assertEquals(StatusCodes.Bad_DecodingError, exception.getStatusCode().getValue());
  }

  // The outer opaque length bounds the authenticated payload and signature.
  @ParameterizedTest
  @MethodSource("representativeProfiles")
  void rejectsMalformedLength(SecurityPolicyProfile profile) throws Exception {
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);
    byte[] malformed = Arrays.copyOf(encryptedSecret.bytesOrEmpty(), encryptedSecret.length());
    ByteBuf buffer = Unpooled.wrappedBuffer(malformed);
    OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
    decoder.setBuffer(buffer);
    decoder.decodeNodeId();
    decoder.decodeByte(null);
    int lengthIndex = buffer.readerIndex();
    malformed[lengthIndex] ^= 0x01;

    assertThrows(
        UaException.class,
        () ->
            EccEncryptedSecret.decrypt(
                profile,
                receiverEphemeralKeyPair,
                receiverPublicKey,
                sender.certificate(),
                NONCE,
                ByteString.of(malformed)));
  }

  // The JDK's AES-GCM on Java 17 throws an unchecked exception for a payload shorter than its tag.
  // The server must still answer with a status code, as it does for any payload it cannot decrypt.
  @Test
  void rejectsPayloadShorterThanItsTag() throws Exception {
    SecurityPolicyProfile profile = SecurityPolicy.ECC_nistP256_AesGcm.getProfile();
    ApplicationIdentity sender = applicationIdentity(profile);
    KeyPair receiverEphemeralKeyPair = EccEncryptedSecret.generateEphemeralKeyPair(profile);
    ByteString receiverPublicKey =
        EccEncryptedSecret.encodeEphemeralPublicKey(profile, receiverEphemeralKeyPair.getPublic());
    ByteString encryptedSecret = encryptedSecret(profile, sender, receiverPublicKey);

    ParsedSecretParts parts = parseSecretParts(profile, encryptedSecret);
    int signatureStart = parts.encryptedPayloadStart() + 8;
    byte[] bytes = Arrays.copyOf(parts.bytes(), signatureStart + signatureLength(profile));

    ByteBuffer.wrap(bytes)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(parts.lengthIndex(), bytes.length - parts.lengthIndex() - Integer.BYTES);

    byte[] signature =
        sign(profile, sender.keyPair().getPrivate(), ByteBuffer.wrap(bytes, 0, signatureStart));
    System.arraycopy(signature, 0, bytes, signatureStart, signature.length);

    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                EccEncryptedSecret.decrypt(
                    profile,
                    receiverEphemeralKeyPair,
                    receiverPublicKey,
                    sender.certificate(),
                    NONCE,
                    ByteString.of(bytes)));

    assertEquals(StatusCodes.Bad_SecurityChecksFailed, exception.getStatusCode().getValue());
  }

  private static ByteString encryptedSecret(
      SecurityPolicyProfile profile, ApplicationIdentity sender, ByteString receiverPublicKey)
      throws UaException {

    return EccEncryptedSecret.encrypt(
        profile,
        sender.keyPair(),
        new X509Certificate[] {sender.certificate()},
        receiverPublicKey,
        NONCE,
        SECRET,
        false);
  }

  private static ByteString rewriteEncryptedSecret(
      SecurityPolicyProfile profile,
      ApplicationIdentity sender,
      KeyPair receiverEphemeralKeyPair,
      ByteString encryptedSecret,
      Consumer<ParsedSecretParts> headerMutator,
      UnaryOperator<byte[]> plaintextMutator)
      throws Exception {

    ParsedSecretParts parts = parseSecretParts(profile, encryptedSecret);
    byte[] bytes = Arrays.copyOf(parts.bytes(), parts.bytes().length);
    byte[] plainText = decryptPayload(profile, receiverEphemeralKeyPair, parts);

    ParsedSecretParts mutableParts =
        new ParsedSecretParts(
            bytes,
            parts.lengthIndex(),
            parts.signingTimeIndex(),
            parts.encryptedPayloadStart(),
            parts.signatureStart(),
            parts.senderPublicKey(),
            parts.receiverPublicKey());
    headerMutator.accept(mutableParts);

    byte[] newHeaderBytes = Arrays.copyOfRange(bytes, 0, parts.encryptedPayloadStart());
    byte[] newEncryptedPayload =
        encryptPayload(
            profile,
            parts,
            deriveSecretKeyMaterial(profile, receiverEphemeralKeyPair, parts),
            newHeaderBytes,
            plaintextMutator.apply(plainText));

    System.arraycopy(
        newEncryptedPayload, 0, bytes, parts.encryptedPayloadStart(), newEncryptedPayload.length);

    byte[] signature =
        sign(
            profile,
            sender.keyPair().getPrivate(),
            ByteBuffer.wrap(bytes, 0, parts.signatureStart()));

    System.arraycopy(signature, 0, bytes, parts.signatureStart(), signature.length);

    return ByteString.of(bytes);
  }

  private static byte[] corruptPayloadPadding(byte[] plainText) {
    byte[] corrupted = Arrays.copyOf(plainText, plainText.length);
    int paddingSize = corrupted[corrupted.length - 2] & 0xFF;

    if (paddingSize > 0) {
      corrupted[corrupted.length - 2 - paddingSize] ^= 0x01;
    } else {
      corrupted[corrupted.length - 1] = 0x01;
    }

    return corrupted;
  }

  private static byte[] corruptSecretLength(byte[] plainText) {
    byte[] corrupted = Arrays.copyOf(plainText, plainText.length);
    int nonceLength =
        (corrupted[0] & 0xFF)
            | ((corrupted[1] & 0xFF) << 8)
            | ((corrupted[2] & 0xFF) << 16)
            | ((corrupted[3] & 0xFF) << 24);
    int secretLengthIndex = Integer.BYTES + nonceLength;

    corrupted[secretLengthIndex] = (byte) 0xFF;
    corrupted[secretLengthIndex + 1] = 0x7F;
    corrupted[secretLengthIndex + 2] = 0;
    corrupted[secretLengthIndex + 3] = 0;

    return corrupted;
  }

  private static ParsedSecretParts parseSecretParts(
      SecurityPolicyProfile profile, ByteString encryptedSecret) {

    byte[] bytes = encryptedSecret.bytesOrEmpty();
    ByteBuf buffer = Unpooled.wrappedBuffer(bytes);
    OpcUaBinaryDecoder decoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
    decoder.setBuffer(buffer);

    decoder.decodeNodeId();
    decoder.decodeByte(null);
    int lengthIndex = buffer.readerIndex();
    decoder.decodeUInt32();
    decoder.decodeString();
    decoder.decodeByteString();
    int signingTimeIndex = buffer.readerIndex();
    decoder.decodeDateTime();
    decoder.decodeUInt16();
    ByteString senderPublicKey = decoder.decodeByteString();
    ByteString receiverPublicKey = decoder.decodeByteString();
    int encryptedPayloadStart = buffer.readerIndex();
    int signatureStart = bytes.length - signatureLength(profile);

    return new ParsedSecretParts(
        bytes,
        lengthIndex,
        signingTimeIndex,
        encryptedPayloadStart,
        signatureStart,
        senderPublicKey,
        receiverPublicKey);
  }

  private static byte[] decryptPayload(
      SecurityPolicyProfile profile, KeyPair receiverEphemeralKeyPair, ParsedSecretParts parts)
      throws Exception {

    SecretKeyMaterial keyMaterial =
        deriveSecretKeyMaterial(profile, receiverEphemeralKeyPair, parts);
    byte[] headerBytes = Arrays.copyOfRange(parts.bytes(), 0, parts.encryptedPayloadStart());
    byte[] encryptedPayload =
        Arrays.copyOfRange(parts.bytes(), parts.encryptedPayloadStart(), parts.signatureStart());

    Cipher cipher = initAeadCipher(profile, Cipher.DECRYPT_MODE, keyMaterial, headerBytes);

    return cipher.doFinal(encryptedPayload);
  }

  private static byte[] encryptPayload(
      SecurityPolicyProfile profile,
      ParsedSecretParts parts,
      SecretKeyMaterial keyMaterial,
      byte[] headerBytes,
      byte[] plainText)
      throws Exception {

    Cipher cipher = initAeadCipher(profile, Cipher.ENCRYPT_MODE, keyMaterial, headerBytes);
    byte[] encryptedPayload = cipher.doFinal(plainText);
    int expectedLength = parts.signatureStart() - parts.encryptedPayloadStart();

    assertEquals(expectedLength, encryptedPayload.length);

    return encryptedPayload;
  }

  private static Cipher initAeadCipher(
      SecurityPolicyProfile profile, int mode, SecretKeyMaterial keyMaterial, byte[] headerBytes)
      throws UaException {

    ProviderProfile providerProfile = SecurityProviderResolver.create().resolve(profile);
    ByteBuffer aad = ByteBuffer.wrap(headerBytes);

    return switch (profile.chunkProtectionAxis()) {
      case AES_GCM ->
          AeadCipherUtil.initAesGcm(
              providerProfile,
              mode,
              keyMaterial.encryptionKey(),
              keyMaterial.initializationVector(),
              aad);
      case CHACHA20_POLY1305 ->
          AeadCipherUtil.initChaCha20Poly1305(
              providerProfile,
              mode,
              keyMaterial.encryptionKey(),
              keyMaterial.initializationVector(),
              aad);
      default -> throw new IllegalArgumentException("unsupported chunk axis");
    };
  }

  private static SecretKeyMaterial deriveSecretKeyMaterial(
      SecurityPolicyProfile profile, KeyPair receiverEphemeralKeyPair, ParsedSecretParts parts)
      throws Exception {

    ProviderProfile providerProfile = SecurityProviderResolver.create().resolve(profile);
    PublicKey senderEphemeralPublicKey =
        switch (profile.keyAgreementAxis()) {
          case ECDH_NIST_P256 ->
              EccPublicKeyCodec.decodeNistP256(parts.senderPublicKey(), providerProfile);
          case ECDH_NIST_P384 ->
              EccPublicKeyCodec.decodeNistP384(parts.senderPublicKey(), providerProfile);
          case ECDH_BRAINPOOL_P256R1 ->
              EccPublicKeyCodec.decodeBrainpoolP256r1(parts.senderPublicKey(), providerProfile);
          case ECDH_BRAINPOOL_P384R1 ->
              EccPublicKeyCodec.decodeBrainpoolP384r1(parts.senderPublicKey(), providerProfile);
          case X25519 -> EccPublicKeyCodec.decodeX25519(parts.senderPublicKey(), providerProfile);
          case X448 -> EccPublicKeyCodec.decodeX448(parts.senderPublicKey(), providerProfile);
          case FFDH_3072 ->
              FiniteFieldDhKeyAgreementUtil.decodeFfdhe3072(
                  parts.senderPublicKey(), providerProfile);
          default -> throw new IllegalArgumentException("unsupported key agreement axis");
        };
    byte[] sharedSecret =
        switch (profile.keyAgreementAxis()) {
          case ECDH_NIST_P256 ->
              EccKeyAgreementUtil.agreeNistP256(
                  providerProfile, receiverEphemeralKeyPair.getPrivate(), senderEphemeralPublicKey);
          case ECDH_NIST_P384 ->
              EccKeyAgreementUtil.agreeNistP384(
                  providerProfile, receiverEphemeralKeyPair.getPrivate(), senderEphemeralPublicKey);
          case ECDH_BRAINPOOL_P256R1 ->
              EccKeyAgreementUtil.agreeBrainpoolP256r1(
                  providerProfile, receiverEphemeralKeyPair.getPrivate(), senderEphemeralPublicKey);
          case ECDH_BRAINPOOL_P384R1 ->
              EccKeyAgreementUtil.agreeBrainpoolP384r1(
                  providerProfile, receiverEphemeralKeyPair.getPrivate(), senderEphemeralPublicKey);
          case X25519 ->
              EccKeyAgreementUtil.agreeX25519(
                  providerProfile, receiverEphemeralKeyPair.getPrivate(), senderEphemeralPublicKey);
          case X448 ->
              EccKeyAgreementUtil.agreeX448(
                  providerProfile, receiverEphemeralKeyPair.getPrivate(), senderEphemeralPublicKey);
          case FFDH_3072 ->
              FiniteFieldDhKeyAgreementUtil.agreeFfdhe3072(
                  providerProfile, receiverEphemeralKeyPair.getPrivate(), senderEphemeralPublicKey);
          default -> throw new IllegalArgumentException("unsupported key agreement axis");
        };

    int totalLength =
        profile.symmetricEncryptionKeySize()
            + EccKeyAgreementUtil.AEAD_INITIALIZATION_VECTOR_LENGTH;
    byte[] salt = secretSalt(totalLength, parts.senderPublicKey(), parts.receiverPublicKey());
    byte[] keyMaterial =
        switch (profile.keyAgreementAxis()) {
          case ECDH_NIST_P384, ECDH_BRAINPOOL_P384R1, X448 ->
              HkdfUtil.hkdfSha384(
                  sharedSecret, salt, salt, totalLength, hmacProvider(providerProfile, profile));
          case ECDH_NIST_P256, ECDH_BRAINPOOL_P256R1, X25519, FFDH_3072 ->
              HkdfUtil.hkdfSha256(
                  sharedSecret, salt, salt, totalLength, hmacProvider(providerProfile, profile));
          default -> throw new IllegalArgumentException("unsupported key agreement axis");
        };

    return new SecretKeyMaterial(
        Arrays.copyOfRange(keyMaterial, 0, profile.symmetricEncryptionKeySize()),
        Arrays.copyOfRange(keyMaterial, profile.symmetricEncryptionKeySize(), totalLength));
  }

  private static Provider hmacProvider(
      ProviderProfile providerProfile, SecurityPolicyProfile profile) throws Exception {

    String hmacTransformation =
        switch (profile.keyAgreementAxis()) {
          case ECDH_NIST_P384, ECDH_BRAINPOOL_P384R1, X448 -> "HmacSHA384";
          case ECDH_NIST_P256, ECDH_BRAINPOOL_P256R1, X25519, FFDH_3072 -> "HmacSHA256";
          default -> throw new IllegalArgumentException("unsupported key agreement axis");
        };

    return SecurityProviderSupport.withProviderProfile(
        providerProfile,
        hmacTransformation,
        provider -> {
          Mac.getInstance(hmacTransformation, provider);
          return provider;
        });
  }

  private static byte[] secretSalt(
      int totalLength, ByteString senderPublicKey, ByteString receiverPublicKey) {

    byte[] senderBytes = senderPublicKey.bytesOrEmpty();
    byte[] receiverBytes = receiverPublicKey.bytesOrEmpty();
    byte[] salt = new byte[2 + SECRET_LABEL.length + senderBytes.length + receiverBytes.length];

    salt[0] = (byte) (totalLength & 0xFF);
    salt[1] = (byte) ((totalLength >>> 8) & 0xFF);
    System.arraycopy(SECRET_LABEL, 0, salt, 2, SECRET_LABEL.length);
    System.arraycopy(senderBytes, 0, salt, 2 + SECRET_LABEL.length, senderBytes.length);
    System.arraycopy(
        receiverBytes, 0, salt, 2 + SECRET_LABEL.length + senderBytes.length, receiverBytes.length);

    return salt;
  }

  private static byte[] sign(
      SecurityPolicyProfile profile, java.security.PrivateKey privateKey, ByteBuffer data)
      throws UaException {

    ProviderProfile providerProfile = SecurityProviderResolver.create().resolve(profile);

    return switch (profile.authAxis()) {
      case ECDSA_NIST_P256_SHA256, ECDSA_BRAINPOOL_P256R1_SHA256 ->
          EccSignatureUtil.signEcdsaP256Sha256P1363(providerProfile, privateKey, data);
      case ECDSA_NIST_P384_SHA384, ECDSA_BRAINPOOL_P384R1_SHA384 ->
          EccSignatureUtil.signEcdsaP384Sha384P1363(providerProfile, privateKey, data);
      case ED25519 -> EccSignatureUtil.signEd25519(providerProfile, privateKey, data);
      case ED448 -> EccSignatureUtil.signEd448(providerProfile, privateKey, data);
      case RSA_PKCS1_SHA256 -> SignatureUtil.sign(SecurityAlgorithm.RsaSha256, privateKey, data);
      default -> throw new IllegalArgumentException("unsupported auth axis");
    };
  }

  private static Stream<Arguments> supportedEnhancedProfiles() {
    return Stream.of(
            SecurityPolicy.ECC_nistP256_AesGcm,
            SecurityPolicy.ECC_nistP256_ChaChaPoly,
            SecurityPolicy.ECC_nistP384_AesGcm,
            SecurityPolicy.ECC_nistP384_ChaChaPoly,
            SecurityPolicy.ECC_brainpoolP256r1_AesGcm,
            SecurityPolicy.ECC_brainpoolP256r1_ChaChaPoly,
            SecurityPolicy.ECC_curve25519_AesGcm,
            SecurityPolicy.ECC_curve25519_ChaChaPoly,
            SecurityPolicy.ECC_curve448_AesGcm,
            SecurityPolicy.ECC_curve448_ChaChaPoly,
            SecurityPolicy.ECC_brainpoolP384r1_AesGcm,
            SecurityPolicy.ECC_brainpoolP384r1_ChaChaPoly,
            SecurityPolicy.RSA_DH_AesGcm,
            SecurityPolicy.RSA_DH_ChaChaPoly)
        .filter(policy -> !WITHOUT_BOUNCY_CASTLE || !policy.name().contains("brainpool"))
        .map(policy -> Arguments.of(policy.getProfile()));
  }

  private static Stream<Arguments> representativeProfiles() {
    return Stream.of(
        Arguments.of(SecurityPolicy.ECC_nistP256_AesGcm.getProfile()),
        Arguments.of(SecurityPolicy.RSA_DH_ChaChaPoly.getProfile()));
  }

  private static Stream<Arguments> distinctAuthAxisProfiles() {
    return Stream.of(
            SecurityPolicy.ECC_nistP256_AesGcm,
            SecurityPolicy.ECC_nistP384_AesGcm,
            SecurityPolicy.ECC_brainpoolP256r1_AesGcm,
            SecurityPolicy.ECC_brainpoolP384r1_AesGcm,
            SecurityPolicy.ECC_curve25519_ChaChaPoly,
            SecurityPolicy.ECC_curve448_ChaChaPoly,
            SecurityPolicy.RSA_DH_AesGcm)
        .filter(policy -> !WITHOUT_BOUNCY_CASTLE || !policy.name().contains("brainpool"))
        .map(policy -> Arguments.of(policy.getProfile()));
  }

  private static ApplicationIdentity applicationIdentity(SecurityPolicyProfile profile) {
    return PRIMARY_IDENTITIES.computeIfAbsent(
        profile.authAxis(), ignored -> createApplicationIdentity(profile, "primary"));
  }

  private static ApplicationIdentity secondaryApplicationIdentity(SecurityPolicyProfile profile) {
    return SECONDARY_IDENTITIES.computeIfAbsent(
        profile.authAxis(), ignored -> createApplicationIdentity(profile, "secondary"));
  }

  private static ApplicationIdentity createApplicationIdentity(
      SecurityPolicyProfile profile, String role) {
    try {
      KeyPair keyPair =
          switch (profile.authAxis()) {
            case ECDSA_NIST_P256_SHA256 -> SelfSignedCertificateGenerator.generateNistP256KeyPair();
            case ECDSA_NIST_P384_SHA384 -> SelfSignedCertificateGenerator.generateNistP384KeyPair();
            case ECDSA_BRAINPOOL_P256R1_SHA256 ->
                SelfSignedCertificateGenerator.generateBrainpoolP256r1KeyPair();
            case ECDSA_BRAINPOOL_P384R1_SHA384 ->
                SelfSignedCertificateGenerator.generateBrainpoolP384r1KeyPair();
            case ED25519 -> SelfSignedCertificateGenerator.generateEd25519KeyPair();
            case ED448 -> SelfSignedCertificateGenerator.generateEd448KeyPair();
            case RSA_PKCS1_SHA256 -> SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
            default ->
                throw new IllegalArgumentException("unsupported auth axis: " + profile.authAxis());
          };

      X509Certificate certificate =
          certificateBuilder(profile, keyPair)
              .setCommonName("ecc-secret-test-" + role)
              .setApplicationUri("urn:eclipse:milo:ecc-secret-test:" + role)
              .addDnsName("localhost")
              .build();

      return new ApplicationIdentity(keyPair, certificate);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private static SelfSignedCertificateBuilder certificateBuilder(
      SecurityPolicyProfile profile, KeyPair keyPair) {

    return switch (profile.authAxis()) {
      case ECDSA_NIST_P256_SHA256,
          ECDSA_NIST_P384_SHA384,
          ECDSA_BRAINPOOL_P256R1_SHA256,
          ECDSA_BRAINPOOL_P384R1_SHA384,
          ED25519,
          ED448 ->
          SelfSignedCertificateBuilder.forEccApplicationCertificate(keyPair);
      case RSA_PKCS1_SHA256 -> new SelfSignedCertificateBuilder(keyPair);
      default -> throw new IllegalArgumentException("unsupported auth axis: " + profile.authAxis());
    };
  }

  private static int ephemeralPublicKeyLength(SecurityPolicyProfile profile) {
    KeyAgreementAxis keyAgreementAxis = profile.keyAgreementAxis();

    return switch (keyAgreementAxis) {
      case ECDH_NIST_P256 -> EccPublicKeyCodec.NIST_P256_PUBLIC_KEY_LENGTH;
      case ECDH_NIST_P384 -> EccPublicKeyCodec.NIST_P384_PUBLIC_KEY_LENGTH;
      case ECDH_BRAINPOOL_P256R1 -> EccPublicKeyCodec.BRAINPOOL_P256R1_PUBLIC_KEY_LENGTH;
      case ECDH_BRAINPOOL_P384R1 -> EccPublicKeyCodec.BRAINPOOL_P384R1_PUBLIC_KEY_LENGTH;
      case X25519 -> EccPublicKeyCodec.X25519_PUBLIC_KEY_LENGTH;
      case X448 -> EccPublicKeyCodec.X448_PUBLIC_KEY_LENGTH;
      case FFDH_3072 -> FiniteFieldDhKeyAgreementUtil.FFDHE_3072_PUBLIC_KEY_LENGTH;
      default ->
          throw new IllegalArgumentException("unsupported key agreement axis: " + keyAgreementAxis);
    };
  }

  private static int signatureLength(SecurityPolicyProfile profile) {
    AuthAxis authAxis = profile.authAxis();

    return switch (authAxis) {
      case ECDSA_NIST_P256_SHA256, ECDSA_BRAINPOOL_P256R1_SHA256 ->
          EccSignatureUtil.ECDSA_P256_SHA256_P1363_SIGNATURE_LENGTH;
      case ECDSA_NIST_P384_SHA384, ECDSA_BRAINPOOL_P384R1_SHA384 ->
          EccSignatureUtil.ECDSA_P384_SHA384_P1363_SIGNATURE_LENGTH;
      case ED25519 -> EccSignatureUtil.ED25519_SIGNATURE_LENGTH;
      case ED448 -> EccSignatureUtil.ED448_SIGNATURE_LENGTH;
      case RSA_PKCS1_SHA256 -> RSA_2048_SIGNATURE_LENGTH;
      default -> throw new IllegalArgumentException("unsupported auth axis: " + authAxis);
    };
  }

  private record ApplicationIdentity(KeyPair keyPair, X509Certificate certificate) {}

  private record ParsedSecretParts(
      byte[] bytes,
      int lengthIndex,
      int signingTimeIndex,
      int encryptedPayloadStart,
      int signatureStart,
      ByteString senderPublicKey,
      ByteString receiverPublicKey) {}

  private record SecretKeyMaterial(byte[] encryptionKey, byte[] initializationVector) {}
}
