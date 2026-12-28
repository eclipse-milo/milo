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

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Set;
import org.eclipse.milo.opcua.sdk.server.SecurityConfiguration;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.identity.Identity.UsernameIdentity;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.EccEncryptedSecret;
import org.eclipse.milo.opcua.stack.core.security.SecurityAlgorithm;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.UserTokenSecurityPolicyRules;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.SignatureData;
import org.eclipse.milo.opcua.stack.core.types.structured.UserNameIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Base validator for username/password user identity tokens.
 *
 * <p>This class owns the OPC UA token-level work before application authentication runs: resolving
 * the user-token security policy, decrypting or validating the password secret, checking the
 * session nonce for encrypted tokens, and enforcing configured password length limits. Subclasses
 * only decide whether the resulting username and password identify a valid user.
 */
public abstract class AbstractUsernameIdentityValidator extends AbstractIdentityValidator {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(AbstractUsernameIdentityValidator.class);

  @Override
  public Set<UserTokenType> getSupportedTokenTypes() {
    return Set.of(UserTokenType.UserName);
  }

  @Override
  protected UsernameIdentity validateUsernameToken(
      Session session,
      UserNameIdentityToken token,
      UserTokenPolicy policy,
      SignatureData signature,
      IdentityTokenChannel channel)
      throws UaException {

    String username = token.getUserName();
    ByteString lastNonce = session.getLastNonce();
    int lastNonceLength = lastNonce.length();

    if (username == null || username.isEmpty()) {
      throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
    }

    SecurityConfiguration configuration = channel.securityConfiguration();
    SecurityPolicy securityPolicy = getTokenSecurityPolicy(configuration, policy);

    if (securityPolicy.getProfile().usesEnhancedUserTokenSecret()) {
      return validateEnhancedUsernameToken(session, token, securityPolicy, username, configuration);
    }

    SecurityAlgorithm algorithm;

    String algorithmUri = token.getEncryptionAlgorithm();

    if (algorithmUri == null || algorithmUri.isEmpty()) {
      algorithm = securityPolicy.getAsymmetricEncryptionAlgorithm();
    } else {
      try {
        algorithm = SecurityAlgorithm.fromUri(algorithmUri);
      } catch (UaException e) {
        throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
      }

      // Don't allow the Client to specify a different algorithm than the one defined by the
      // SecurityPolicy in the UserTokenPolicy.
      if (!securityPolicy.getAsymmetricEncryptionAlgorithm().equals(algorithm)) {
        throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
      }
    }

    byte[] tokenBytes = token.getPassword().bytesOrEmpty();

    if (algorithm != SecurityAlgorithm.None) {
      long maxPlainTextLength =
          (long) Integer.BYTES + getMaxPasswordLength(session) + lastNonceLength;
      int clampedMaxPlainTextLength = (int) Math.min(maxPlainTextLength, Integer.MAX_VALUE);

      byte[] plainTextBytes;

      try {
        plainTextBytes =
            decryptTokenDataWithBound(session, algorithm, tokenBytes, clampedMaxPlainTextLength);
      } catch (UaException e) {
        logTokenFailure("Failed to decrypt legacy username token", session, e);
        throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
      }

      if (plainTextBytes.length < Integer.BYTES) {
        throw new UaException(StatusCodes.Bad_IdentityTokenInvalid, "invalid token data");
      }

      // @formatter:off
      long length =
          ((plainTextBytes[3] & 0xFFL) << 24)
              | ((plainTextBytes[2] & 0xFFL) << 16)
              | ((plainTextBytes[1] & 0xFFL) << 8)
              | (plainTextBytes[0] & 0xFFL);
      // @formatter:on

      if (length > plainTextBytes.length - 4) {
        throw new UaException(StatusCodes.Bad_IdentityTokenInvalid, "invalid token data");
      }

      int passwordLength = (int) length - lastNonceLength;

      if (passwordLength < 0) {
        throw new UaException(StatusCodes.Bad_IdentityTokenInvalid, "invalid password length");
      }

      if (passwordLength > getMaxPasswordLength(session)) {
        throw new UaException(
            StatusCodes.Bad_IdentityTokenInvalid, "password length exceeds limits");
      }

      byte[] passwordBytes = new byte[passwordLength];
      byte[] nonceBytes = new byte[lastNonceLength];

      System.arraycopy(plainTextBytes, 4, passwordBytes, 0, passwordBytes.length);
      System.arraycopy(plainTextBytes, 4 + passwordBytes.length, nonceBytes, 0, lastNonceLength);

      boolean nonceValid = MessageDigest.isEqual(lastNonce.bytes(), nonceBytes);

      int paddingDiff = 0;
      for (int i = Integer.BYTES + (int) length; i < plainTextBytes.length; i++) {
        paddingDiff |= plainTextBytes[i] & 0xFF;
      }
      boolean paddingValid = paddingDiff == 0;

      if (nonceValid && paddingValid) {
        String password = new String(passwordBytes, StandardCharsets.UTF_8);
        UsernameIdentity identity = authenticateUsernamePassword(session, username, password);

        if (identity != null) {
          return identity;
        } else {
          LOGGER.debug(
              "Legacy encrypted username token authentication failed for session {}",
              session.getSessionId());
          throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
        }
      } else {
        LOGGER.debug(
            "Legacy encrypted username token validation failed for session {} (nonceValid={},"
                + " paddingValid={})",
            session.getSessionId(),
            nonceValid,
            paddingValid);
        throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
      }
    } else {
      if (tokenBytes.length > getMaxPasswordLength(session)) {
        throw new UaException(
            StatusCodes.Bad_IdentityTokenInvalid, "password length exceeds limits");
      }

      String password = new String(tokenBytes, StandardCharsets.UTF_8);

      return authenticateUsernameOrThrow(session, username, password);
    }
  }

  private UsernameIdentity validateEnhancedUsernameToken(
      Session session,
      UserNameIdentityToken token,
      SecurityPolicy securityPolicy,
      String username,
      SecurityConfiguration channel)
      throws UaException {

    // UA Part 4, Table 188: for SecureChannelEnhancement policies the client sets
    // encryptionAlgorithm to null/empty and servers ignore any value. Routing to this path is
    // already driven by the resolved token-policy profile (usesEnhancedUserTokenSecret), so this
    // field is not consulted for routing. For back-compat with older Milo clients that incorrectly
    // sent the policy URI, a non-empty value is tolerated only when it matches the policy URI.
    String algorithmUri = token.getEncryptionAlgorithm();
    if (algorithmUri != null
        && !algorithmUri.isEmpty()
        && !securityPolicy.getUri().equals(algorithmUri)) {
      throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
    }

    KeyPair receiverEphemeralKeyPair =
        session
            .getUserTokenEphemeralKeyPair()
            .orElseThrow(() ->
                new UaException(
                    StatusCodes.Bad_IdentityTokenInvalid,
                    "missing enhanced user-token key material"));

    ByteString receiverPublicKey =
        session
            .getUserTokenEphemeralPublicKey()
            .orElseThrow(() ->
                new UaException(
                    StatusCodes.Bad_IdentityTokenInvalid,
                    "missing enhanced user-token public key"));

    ByteString encodedSecret = token.getPassword();
    if (encodedSecret == null || encodedSecret.isNullOrEmpty()) {
      throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
    }

    long maxPasswordLength = getMaxPasswordLength(session);
    X509Certificate clientCertificate = channel.getClientCertificate();

    ByteString passwordBytes;
    try {
      passwordBytes =
          EccEncryptedSecret.decrypt(
              securityPolicy.getProfile(),
              receiverEphemeralKeyPair,
              receiverPublicKey,
              clientCertificate,
              session.getLastNonce(),
              encodedSecret,
              session.getServer().getConfig().getLimits().getMaxEccEncryptedSecretSigningTimeSkew(),
              maxPasswordLength);
    } catch (UaException e) {
      logTokenFailure("Failed to validate enhanced username token", session, e);
      throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
    }

    if (passwordBytes.length() > maxPasswordLength) {
      LOGGER.debug(
          "Enhanced username token password length {} exceeds limit {} for session {}",
          passwordBytes.length(),
          maxPasswordLength,
          session.getSessionId());
      throw new UaException(StatusCodes.Bad_IdentityTokenInvalid, "password length exceeds limits");
    }

    String password = new String(passwordBytes.bytesOrEmpty(), StandardCharsets.UTF_8);
    UsernameIdentity identity = authenticateUsernamePassword(session, username, password);

    if (identity != null) {
      return identity;
    } else {
      LOGGER.debug(
          "Enhanced username token authentication failed for session {}", session.getSessionId());
      throw new UaException(StatusCodes.Bad_IdentityTokenInvalid);
    }
  }

  private static long getMaxPasswordLength(Session session) {
    return session.getServer().getConfig().getLimits().getMaxPasswordLength().longValue();
  }

  private SecurityPolicy getTokenSecurityPolicy(
      SecurityConfiguration channel, UserTokenPolicy policy) throws UaException {

    String securityPolicyUri = policy.getSecurityPolicyUri();
    boolean explicitlySpecified = securityPolicyUri != null && !securityPolicyUri.isEmpty();

    SecurityPolicy securityPolicy;

    if (securityPolicyUri == null || securityPolicyUri.isEmpty()) {
      securityPolicy = channel.getSecurityPolicy();
    } else {
      securityPolicy = SecurityPolicy.fromUri(securityPolicyUri);
    }

    UserTokenSecurityPolicyRules.requireSecuredChannelForEnhancedSecret(
        channel.getSecurityMode(), securityPolicy);
    UserTokenSecurityPolicyRules.requireSamePublicKeyAlgorithmAsChannel(
        channel.getSecurityMode(),
        channel.getSecurityPolicy(),
        securityPolicy,
        explicitlySpecified);

    return securityPolicy;
  }

  private UsernameIdentity authenticateUsernameOrThrow(
      Session session, String username, String password) throws UaException {
    UsernameIdentity identity = authenticateUsernamePassword(session, username, password);

    if (identity != null) {
      return identity;
    } else {
      throw new UaException(StatusCodes.Bad_UserAccessDenied);
    }
  }

  private static void logTokenFailure(String context, Session session, UaException e) {
    if (!LOGGER.isDebugEnabled()) {
      return;
    }

    Throwable cause = e.getCause();
    String detail =
        e.getStatusCode().getValue() == StatusCodes.Bad_SecurityPolicyRejected
            ? "unexpected security policy URI"
            : sanitizeForLog(e.getMessage());
    String causeSummary =
        cause == null
            ? "none"
            : cause.getClass().getSimpleName() + ": " + sanitizeForLog(cause.getMessage());

    LOGGER.debug(
        "{} for session {}: statusCode={}, detail={}, cause={}",
        context,
        session.getSessionId(),
        e.getStatusCode(),
        detail,
        causeSummary);
  }

  private static String sanitizeForLog(@Nullable String value) {
    if (value == null) {
      return "";
    }

    var sanitized = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\r' || c == '\n' || Character.isISOControl(c)) {
        sanitized.append(' ');
      } else {
        sanitized.append(c);
      }
    }
    return sanitized.toString();
  }

  /**
   * Authenticate {@code username} with {@code password}, returning a {@link UsernameIdentity} if
   * authentication succeeded, or {@code null} if the authentication failed.
   *
   * @param session the {@link Session} being activated.
   * @param username the username to authenticate.
   * @param password the password to authenticate the user with.
   * @return a {@link UsernameIdentity} if the authentication succeeded, or {@code null} if it
   *     failed.
   */
  protected abstract @Nullable UsernameIdentity authenticateUsernamePassword(
      Session session, String username, String password);
}
