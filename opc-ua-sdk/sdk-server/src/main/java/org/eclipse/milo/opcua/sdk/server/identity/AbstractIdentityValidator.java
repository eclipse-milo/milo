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

public abstract class AbstractIdentityValidator implements IdentityValidator {

  @Override
  public Identity validateIdentityToken(
      Session session,
      UserIdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature,
      IdentityTokenChannel channel)
      throws UaException {

    return validateIdentityToken(session, token, policy, new TokenSignature(signature, channel));
  }

  @Override
  public Identity validateIdentityToken(
      Session session, UserIdentityToken token, UserTokenPolicy policy, SignatureData signature)
      throws UaException {

    return switch (policy.getTokenType()) {
      case Anonymous -> {
        if (token instanceof AnonymousIdentityToken) {
          yield validateAnonymousToken(session, (AnonymousIdentityToken) token, policy, signature);
        } else {
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
      }
      case UserName -> {
        if (token instanceof UserNameIdentityToken) {
          yield validateUsernameToken(session, (UserNameIdentityToken) token, policy, signature);
        } else {
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
      }
      case Certificate -> {
        if (token instanceof X509IdentityToken) {
          yield validateX509Token(session, (X509IdentityToken) token, policy, signature);
        } else {
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
      }
      case IssuedToken -> {
        if (token instanceof IssuedIdentityToken) {
          yield validateIssuedIdentityToken(
              session,
              (IssuedIdentityToken) token,
              policy,
              signature,
              tokenChannel(session, signature));
        } else {
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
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
   * @return an {@link AnonymousIdentity} that represents the user identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected AnonymousIdentity validateAnonymousToken(
      Session session,
      AnonymousIdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature)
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
   * @return a {@link UsernameIdentity} that represents the user identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected UsernameIdentity validateUsernameToken(
      Session session, UserNameIdentityToken token, UserTokenPolicy policy, SignatureData signature)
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
   * @return an {@link X509UserIdentity} that represents the user identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected X509UserIdentity validateX509Token(
      Session session, X509IdentityToken token, UserTokenPolicy policy, SignatureData signature)
      throws UaException {

    throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
  }

  /**
   * Validate an issued token against the channel carrying it. By default this calls the existing
   * four-argument hook.
   *
   * @param session the Session being activated.
   * @param token the issued token.
   * @param policy the matching token policy.
   * @param signature the user token signature.
   * @param channel the channel carrying the token.
   * @return the authenticated user's identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected IssuedIdentity validateIssuedIdentityToken(
      Session session,
      IssuedIdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature,
      IdentityTokenChannel channel)
      throws UaException {

    return validateIssuedIdentityToken(session, token, policy, signature);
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
   * @return an {@link IssuedIdentity} that represents the user identity.
   * @throws UaException if the token is invalid, rejected, or user access is denied.
   */
  protected IssuedIdentity validateIssuedIdentityToken(
      Session session, IssuedIdentityToken token, UserTokenPolicy policy, SignatureData signature)
      throws UaException {

    throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
  }

  /**
   * Get the carrying channel in a four-argument token hook. A direct call without a channel uses
   * the Session's current endpoint and configuration.
   *
   * @param session the Session being activated.
   * @param signature the signature supplied to the hook, unchanged.
   * @return the channel to use for token validation.
   */
  protected static IdentityTokenChannel tokenChannel(Session session, SignatureData signature) {
    return signature instanceof TokenSignature bound
        ? bound.channel
        : new IdentityTokenChannel(session.getEndpoint(), session.getSecurityConfiguration());
  }

  /**
   * Decrypt the data contained in a {@link UserNameIdentityToken} or {@link IssuedIdentityToken}.
   *
   * <p>Returns only the decrypted plaintext bytes rather than a ciphertext-sized buffer, and
   * rejects ciphertexts whose length is not a positive multiple of the asymmetric cipher block
   * size.
   *
   * @param session the current {@link Session}.
   * @param algorithm the asymmetric encryption algorithm.
   * @param dataBytes the encrypted data.
   * @return the decrypted data.
   * @throws UaException if the ciphertext length is invalid or decryption fails.
   * @see IssuedIdentityToken#getTokenData()
   * @see UserNameIdentityToken#getPassword()
   */
  protected byte[] decryptTokenData(Session session, SecurityAlgorithm algorithm, byte[] dataBytes)
      throws UaException {

    SessionServerCertificate original = session.getOriginalServerCertificate();

    X509Certificate certificate =
        CertificateUtil.decodeCertificate(original.createSessionCertificate().bytesOrEmpty());

    int cipherTextBlockSize =
        SecureChannel.getAsymmetricCipherTextBlockSize(certificate, algorithm);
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

    int blockCount = dataBytes.length / cipherTextBlockSize;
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

  private Cipher getCipher(SecurityAlgorithm algorithm, KeyPair keyPair) throws UaException {
    try {
      return CipherFactory.createForDecryption(algorithm, keyPair.getPrivate());
    } catch (GeneralSecurityException e) {
      throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
    }
  }
}
