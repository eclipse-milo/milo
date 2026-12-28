/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.identity;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.crypto.Cipher;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.SessionServerCertificate;
import org.eclipse.milo.opcua.sdk.server.identity.Identity.AnonymousIdentity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity.IssuedIdentity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity.UsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity.X509UserIdentity;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.SecureChannel;
import org.eclipse.milo.opcua.stack.core.security.SecurityAlgorithm;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.AnonymousIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.IssuedIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.SignatureData;
import org.eclipse.milo.opcua.stack.core.types.structured.UserIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.UserNameIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.types.structured.X509IdentityToken;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.CipherFactory;
import org.eclipse.milo.opcua.stack.core.util.DigestUtil;

/**
 * Validates identity tokens by dispatching to a protected method for each token type. Override the
 * methods for supported types. The defaults reject the token.
 *
 * <p>Use the supplied {@link IdentityTokenChannel} for channel-dependent checks. During
 * reactivation the Session still describes the previously committed channel.
 */
public abstract class AbstractIdentityValidator implements IdentityValidator {

  private static final int DEFAULT_MAX_TOKEN_PLAINTEXT_LENGTH = 4096;

  private static final ThreadLocal<Integer> SCOPED_MAX_TOKEN_PLAINTEXT_LENGTH = new ThreadLocal<>();

  /**
   * Validate a token using the Session's current endpoint and security configuration.
   *
   * <p>This method is final because the server never calls it: during activation the server calls
   * the five-argument overload directly. Put checks in that overload or in the protected {@code
   * validate*Token} methods.
   */
  @Override
  public final Identity validateIdentityToken(
      Session session, UserIdentityToken token, UserTokenPolicy policy, SignatureData signature)
      throws UaException {

    var channel =
        new IdentityTokenChannel(session.getEndpoint(), session.getSecurityConfiguration());

    return validateIdentityToken(session, token, policy, signature, channel);
  }

  @Override
  public Identity validateIdentityToken(
      Session session,
      UserIdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature,
      IdentityTokenChannel channel)
      throws UaException {

    return switch (policy.getTokenType()) {
      case Anonymous -> {
        if (!(token instanceof AnonymousIdentityToken anonymous)) {
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
        yield validateAnonymousToken(session, anonymous, policy, signature, channel);
      }
      case UserName -> {
        if (!(token instanceof UserNameIdentityToken username)) {
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
        yield validateUsernameToken(session, username, policy, signature, channel);
      }
      case Certificate -> {
        if (!(token instanceof X509IdentityToken x509)) {
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
        yield validateX509Token(session, x509, policy, signature, channel);
      }
      case IssuedToken -> {
        if (!(token instanceof IssuedIdentityToken issued)) {
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
        yield validateIssuedIdentityToken(session, issued, policy, signature, channel);
      }
    };
  }

  /**
   * Validate an {@link AnonymousIdentityToken} and return an {@link AnonymousIdentity} that
   * represents the user.
   *
   * <p>This Identity should implement equality in such a way that different instances representing
   * the same user are comparable.
   *
   * @param session the {@link Session} making the request.
   * @param token the {@link AnonymousIdentityToken}.
   * @param policy the {@link UserTokenPolicy} specified by the policyId in {@code token}.
   * @param signature the {@link SignatureData} sent in the {@link ActivateSessionRequest}.
   * @param channel the endpoint and SecureChannel carrying the token.
   * @return an {@link AnonymousIdentity} that represents the user identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected AnonymousIdentity validateAnonymousToken(
      Session session,
      AnonymousIdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature,
      IdentityTokenChannel channel)
      throws UaException {

    throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
  }

  /**
   * Validate an {@link UserNameIdentityToken} and return a {@link UsernameIdentity} that represents
   * the user.
   *
   * <p>This Identity should implement equality in such a way that different instances representing
   * the same user are comparable.
   *
   * @param session the {@link Session} making the request.
   * @param token the {@link UserNameIdentityToken}.
   * @param policy the {@link UserTokenPolicy} specified by the policyId in {@code token}.
   * @param signature the {@link SignatureData} sent in the {@link ActivateSessionRequest}.
   * @param channel the endpoint and SecureChannel carrying the token.
   * @return a {@link UsernameIdentity} that represents the user identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected UsernameIdentity validateUsernameToken(
      Session session,
      UserNameIdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature,
      IdentityTokenChannel channel)
      throws UaException {

    throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
  }

  /**
   * Validate an {@link X509IdentityToken} and return an {@link X509UserIdentity} that represents
   * the user.
   *
   * <p>This Identity should implement equality in such a way that different instances representing
   * the same user are comparable.
   *
   * @param session the {@link Session} making the request.
   * @param token the {@link X509IdentityToken}.
   * @param policy the {@link UserTokenPolicy} specified by the policyId in {@code token}.
   * @param signature the {@link SignatureData} sent in the {@link ActivateSessionRequest}.
   * @param channel the endpoint and SecureChannel carrying the token.
   * @return an {@link X509UserIdentity} that represents the user identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected X509UserIdentity validateX509Token(
      Session session,
      X509IdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature,
      IdentityTokenChannel channel)
      throws UaException {

    throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
  }

  /**
   * Validate an {@link IssuedIdentityToken} and return an {@link IssuedIdentity} that represents
   * the user.
   *
   * <p>This Identity should implement equality in such a way that different instances representing
   * the same user are comparable.
   *
   * @param session the {@link Session} making the request.
   * @param token the {@link IssuedIdentityToken}.
   * @param policy the {@link UserTokenPolicy} specified by the policyId in {@code token}.
   * @param signature the {@link SignatureData} sent in the {@link ActivateSessionRequest}.
   * @param channel the endpoint and SecureChannel carrying the token.
   * @return an {@link IssuedIdentity} that represents the user identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected IssuedIdentity validateIssuedIdentityToken(
      Session session,
      IssuedIdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature,
      IdentityTokenChannel channel)
      throws UaException {

    throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
  }

  /**
   * Decrypt the data contained in a {@link UserNameIdentityToken} or {@link IssuedIdentityToken}.
   *
   * <p>Returns only the decrypted plaintext bytes rather than a ciphertext-sized buffer, rejects
   * ciphertexts whose length is not a positive multiple of the asymmetric cipher block size, and
   * bounds the ciphertext block count using a default plaintext limit of 4096 bytes.
   *
   * @param session the current {@link Session}.
   * @param algorithm the asymmetric encryption algorithm.
   * @param dataBytes the encrypted data.
   * @return the decrypted data.
   * @throws UaException if the ciphertext length is invalid, exceeds the allowed block count, or
   *     decryption fails.
   * @see IssuedIdentityToken#getTokenData()
   * @see UserNameIdentityToken#getPassword()
   */
  protected byte[] decryptTokenData(Session session, SecurityAlgorithm algorithm, byte[] dataBytes)
      throws UaException {

    Integer scopedMaxPlainTextLength = SCOPED_MAX_TOKEN_PLAINTEXT_LENGTH.get();
    int maxPlainTextLength =
        scopedMaxPlainTextLength != null
            ? scopedMaxPlainTextLength
            : DEFAULT_MAX_TOKEN_PLAINTEXT_LENGTH;

    return decryptTokenData(session, algorithm, dataBytes, maxPlainTextLength);
  }

  /**
   * Checks that {@code dataBytes} does not exceed the ciphertext length allowed for {@code
   * maxPlainTextLength} when a session certificate is present, then invokes {@link
   * #decryptTokenData(Session, SecurityAlgorithm, byte[])} with {@code maxPlainTextLength} scoped
   * for the default implementation. This preserves subclasses overriding the three-argument
   * overload while still rejecting oversized ciphertexts before decryption.
   */
  final byte[] decryptTokenDataWithBound(
      Session session, SecurityAlgorithm algorithm, byte[] dataBytes, int maxPlainTextLength)
      throws UaException {

    if (maxPlainTextLength < 0) {
      throw new IllegalArgumentException("maxPlainTextLength must be >= 0: " + maxPlainTextLength);
    }

    SessionServerCertificate original = session.getOriginalServerCertificate();
    if (original != null
        && original.createSessionCertificate() != null
        && original.createSessionCertificate().isNotNull()) {
      X509Certificate certificate =
          CertificateUtil.decodeCertificate(original.createSessionCertificate().bytesOrEmpty());
      validateEncryptedTokenMaxLength(certificate, algorithm, dataBytes, maxPlainTextLength);
    }

    Integer previous = SCOPED_MAX_TOKEN_PLAINTEXT_LENGTH.get();
    SCOPED_MAX_TOKEN_PLAINTEXT_LENGTH.set(maxPlainTextLength);
    try {
      return decryptTokenData(session, algorithm, dataBytes);
    } finally {
      if (previous == null) {
        SCOPED_MAX_TOKEN_PLAINTEXT_LENGTH.remove();
      } else {
        SCOPED_MAX_TOKEN_PLAINTEXT_LENGTH.set(previous);
      }
    }
  }

  /**
   * Decrypt the data contained in a {@link UserNameIdentityToken} or {@link IssuedIdentityToken},
   * rejecting ciphertexts whose block count exceeds what is required to hold {@code
   * maxPlainTextLength} bytes before performing any asymmetric decryption.
   *
   * <p>Returns only the decrypted plaintext bytes rather than a ciphertext-sized buffer. Allows one
   * additional block beyond the minimum block count for {@code maxPlainTextLength} to accommodate
   * Part 4 zero padding.
   *
   * @param session the current {@link Session}.
   * @param algorithm the asymmetric encryption algorithm.
   * @param dataBytes the encrypted data.
   * @param maxPlainTextLength the maximum expected plaintext length, in bytes.
   * @return the decrypted data.
   * @throws UaException if the ciphertext length is invalid, exceeds the allowed block count, or
   *     decryption fails.
   * @throws IllegalArgumentException if {@code maxPlainTextLength} is negative.
   * @see IssuedIdentityToken#getTokenData()
   * @see UserNameIdentityToken#getPassword()
   */
  protected byte[] decryptTokenData(
      Session session, SecurityAlgorithm algorithm, byte[] dataBytes, int maxPlainTextLength)
      throws UaException {

    if (maxPlainTextLength < 0) {
      throw new IllegalArgumentException("maxPlainTextLength must be >= 0: " + maxPlainTextLength);
    }

    SessionServerCertificate original = session.getOriginalServerCertificate();

    X509Certificate certificate =
        CertificateUtil.decodeCertificate(original.createSessionCertificate().bytesOrEmpty());

    int cipherTextBlockSize =
        SecureChannel.getAsymmetricCipherTextBlockSize(certificate, algorithm);
    int blockCount =
        validateEncryptedTokenBlockCount(certificate, algorithm, dataBytes, maxPlainTextLength);

    int plainTextBufferSize = cipherTextBlockSize * blockCount;

    byte[] plainTextBytes = new byte[plainTextBufferSize];
    ByteBuffer plainTextNioBuffer = ByteBuffer.wrap(plainTextBytes);
    ByteBuffer passwordNioBuffer = ByteBuffer.wrap(dataBytes);

    try {
      // A retained Session still encrypts credentials to its original application certificate.
      KeyPair keyPair = original.keyPair();
      if (keyPair == null || !certificate.equals(original.certificate())) {
        keyPair =
            session
                .getServer()
                .getConfig()
                .getCertificateManager()
                .getKeyPair(ByteString.of(DigestUtil.sha1(certificate.getEncoded())))
                .orElseThrow(() -> new UaException(StatusCodes.Bad_SecurityChecksFailed));
      }

      Cipher cipher = getCipher(algorithm, keyPair);

      for (int blockNumber = 0; blockNumber < blockCount; blockNumber++) {
        ((Buffer) passwordNioBuffer).limit(passwordNioBuffer.position() + cipherTextBlockSize);

        cipher.doFinal(passwordNioBuffer, plainTextNioBuffer);
      }

      return Arrays.copyOf(plainTextBytes, plainTextNioBuffer.position());
    } catch (GeneralSecurityException e) {
      throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
    } finally {
      Arrays.fill(plainTextBytes, (byte) 0);
    }
  }

  private static void validateEncryptedTokenMaxLength(
      X509Certificate certificate,
      SecurityAlgorithm algorithm,
      byte[] dataBytes,
      int maxPlainTextLength)
      throws UaException {

    int cipherTextBlockSize =
        SecureChannel.getAsymmetricCipherTextBlockSize(certificate, algorithm);
    int plainTextBlockSize = SecureChannel.getAsymmetricPlainTextBlockSize(certificate, algorithm);
    if (cipherTextBlockSize <= 0 || plainTextBlockSize <= 0) {
      return;
    }

    long blockCount = ((long) dataBytes.length + cipherTextBlockSize - 1L) / cipherTextBlockSize;
    long maxBlocks = maxEncryptedTokenBlocks(maxPlainTextLength, plainTextBlockSize);
    if (blockCount > maxBlocks) {
      throw new UaException(
          StatusCodes.Bad_IdentityTokenInvalid,
          "ciphertext block count " + blockCount + " exceeds maximum " + maxBlocks);
    }
  }

  private static int validateEncryptedTokenBlockCount(
      X509Certificate certificate,
      SecurityAlgorithm algorithm,
      byte[] dataBytes,
      int maxPlainTextLength)
      throws UaException {

    int cipherTextBlockSize =
        SecureChannel.getAsymmetricCipherTextBlockSize(certificate, algorithm);
    int plainTextBlockSize = SecureChannel.getAsymmetricPlainTextBlockSize(certificate, algorithm);
    if (cipherTextBlockSize <= 0
        || dataBytes.length == 0
        || dataBytes.length % cipherTextBlockSize != 0) {
      throw new UaException(
          StatusCodes.Bad_SecurityChecksFailed,
          "ciphertext length "
              + dataBytes.length
              + " is not a positive multiple of block size "
              + cipherTextBlockSize);
    }
    if (plainTextBlockSize <= 0) {
      throw new UaException(
          StatusCodes.Bad_SecurityChecksFailed,
          "invalid plaintext block size " + plainTextBlockSize);
    }

    int blockCount = dataBytes.length / cipherTextBlockSize;
    long maxBlocks = maxEncryptedTokenBlocks(maxPlainTextLength, plainTextBlockSize);
    if (blockCount > maxBlocks) {
      throw new UaException(
          StatusCodes.Bad_IdentityTokenInvalid,
          "ciphertext block count " + blockCount + " exceeds maximum " + maxBlocks);
    }

    return blockCount;
  }

  private static long maxEncryptedTokenBlocks(int maxPlainTextLength, int plainTextBlockSize) {
    return ((long) maxPlainTextLength + plainTextBlockSize - 1L) / plainTextBlockSize + 1L;
  }

  private Cipher getCipher(SecurityAlgorithm algorithm, KeyPair keyPair) throws UaException {
    try {
      return CipherFactory.createForDecryption(algorithm, keyPair.getPrivate());
    } catch (GeneralSecurityException e) {
      throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
    }
  }
}
