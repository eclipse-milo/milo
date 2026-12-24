/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.identity;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.UserTokenSecurityPolicyRules;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

class UserTokenSecurityPolicyRulesTest {

  private static KeyPair eccKeys;
  private static X509Certificate eccCertificate;

  @BeforeAll
  static void createCertificates() throws Exception {
    eccKeys = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    eccCertificate =
        SelfSignedCertificateBuilder.forEccApplicationCertificate(eccKeys)
            .setCommonName("user")
            .setApplicationUri("urn:test:user")
            .build();
  }

  // ---- requireSamePublicKeyAlgorithmAsChannel: Part 4 (7.41) public-key-family rule, shared by
  // username and certificate identity tokens ----

  @ParameterizedTest(name = "{0} token on {1} channel")
  @MethodSource("crossFamilyChannelAndTokenPolicies")
  void rejectsCrossFamilyExplicitUserTokenPolicy(
      SecurityPolicy tokenPolicy, SecurityPolicy channelPolicy) {
    EndpointDescription endpoint = endpoint(channelPolicy, MessageSecurityMode.SignAndEncrypt);

    UaException ex =
        assertThrows(
            UaException.class,
            () ->
                UserTokenSecurityPolicyRules.requireSamePublicKeyAlgorithmAsChannel(
                    endpoint, tokenPolicy, true));

    assertEquals(StatusCodes.Bad_SecurityPolicyRejected, ex.getStatusCode().getValue());
    assertTrue(ex.getMessage().contains("public-key algorithm"));
  }

  static Stream<Arguments> crossFamilyChannelAndTokenPolicies() {
    return Stream.of(
        Arguments.of(SecurityPolicy.Basic256Sha256, SecurityPolicy.ECC_nistP256_AesGcm),
        Arguments.of(SecurityPolicy.ECC_nistP256_AesGcm, SecurityPolicy.Basic256Sha256));
  }

  // Same-family explicit policies (including RSA-DH on a legacy RSA channel), inherited policies,
  // explicit None plaintext policies, and None channels must all pass the public-key-family rule.
  @ParameterizedTest(name = "{0}")
  @MethodSource("allowedFamilyRuleCombinations")
  void allowsValidChannelAndUserTokenPolicyCombinations(
      String description,
      SecurityPolicy channelPolicy,
      MessageSecurityMode securityMode,
      SecurityPolicy tokenPolicy,
      boolean explicit) {
    EndpointDescription endpoint = endpoint(channelPolicy, securityMode);

    assertDoesNotThrow(
        () ->
            UserTokenSecurityPolicyRules.requireSamePublicKeyAlgorithmAsChannel(
                endpoint, tokenPolicy, explicit));
  }

  static Stream<Arguments> allowedFamilyRuleCombinations() {
    return Stream.of(
        Arguments.of(
            "explicit RSA-DH on RSA channel",
            SecurityPolicy.Basic256Sha256,
            MessageSecurityMode.SignAndEncrypt,
            SecurityPolicy.RSA_DH_AesGcm,
            true),
        Arguments.of(
            "inherited user-token policy",
            SecurityPolicy.ECC_nistP256_AesGcm,
            MessageSecurityMode.SignAndEncrypt,
            SecurityPolicy.Basic256Sha256,
            false),
        Arguments.of(
            "explicit None user-token policy on secured channel",
            SecurityPolicy.Basic256Sha256,
            MessageSecurityMode.SignAndEncrypt,
            SecurityPolicy.None,
            true),
        Arguments.of(
            "None channel bypasses family rule",
            SecurityPolicy.None,
            MessageSecurityMode.None,
            SecurityPolicy.Basic256Sha256,
            true));
  }

  // ---- requireSecuredChannelForEnhancedSecret: Part 4 (7.41) enhanced-secret rule, for
  // encrypted-secret token types only ----

  // Both ECC and RSA-DH negotiate ephemeral secrets and must be refused on a None channel.
  @ParameterizedTest
  @EnumSource(
      value = SecurityPolicy.class,
      names = {"ECC_nistP256_AesGcm", "RSA_DH_AesGcm"})
  void rejectsEnhancedSecretOnNoneChannel(SecurityPolicy tokenPolicy) {
    EndpointDescription endpoint = endpoint(SecurityPolicy.None, MessageSecurityMode.None);

    UaException ex =
        assertThrows(
            UaException.class,
            () ->
                UserTokenSecurityPolicyRules.requireSecuredChannelForEnhancedSecret(
                    endpoint, tokenPolicy));

    assertEquals(StatusCodes.Bad_SecurityPolicyRejected, ex.getStatusCode().getValue());
    assertTrue(ex.getMessage().contains("None SecureChannel"));
  }

  // Legacy RSA secrets on None channels and enhanced secrets on secured channels are both allowed.
  @ParameterizedTest(name = "{0}")
  @MethodSource("allowedEnhancedSecretCombinations")
  void allowsValidChannelForSecretPolicy(
      String description,
      SecurityPolicy channelPolicy,
      MessageSecurityMode securityMode,
      SecurityPolicy tokenPolicy) {
    EndpointDescription endpoint = endpoint(channelPolicy, securityMode);

    assertDoesNotThrow(
        () ->
            UserTokenSecurityPolicyRules.requireSecuredChannelForEnhancedSecret(
                endpoint, tokenPolicy));
  }

  static Stream<Arguments> allowedEnhancedSecretCombinations() {
    return Stream.of(
        Arguments.of(
            "legacy RSA secret on None channel",
            SecurityPolicy.None,
            MessageSecurityMode.None,
            SecurityPolicy.Basic256Sha256),
        Arguments.of(
            "enhanced secret on secured channel",
            SecurityPolicy.ECC_nistP256_AesGcm,
            MessageSecurityMode.SignAndEncrypt,
            SecurityPolicy.ECC_nistP256_AesGcm));
  }

  // The enhanced-secret rule must NOT be applied to certificate tokens: an enhanced X509 signature
  // is supported on a None channel (reduced layout), so the policy resolves rather than being
  // rejected the way an enhanced username secret would be.
  @Test
  void x509ProviderAllowsEnhancedCertificateTokenPolicyOnNoneChannel() throws Exception {
    X509IdentityProvider provider = new X509IdentityProvider(eccCertificate, eccKeys.getPrivate());
    EndpointDescription endpoint =
        endpointWithCertificateToken(
            SecurityPolicy.None,
            MessageSecurityMode.None,
            SecurityPolicy.ECC_nistP256_AesGcm.getUri());

    assertEquals(
        SecurityPolicy.ECC_nistP256_AesGcm,
        provider.getUserTokenSecurityPolicy(endpoint).orElseThrow());
  }

  private static EndpointDescription endpoint(
      SecurityPolicy channelPolicy, MessageSecurityMode securityMode) {

    return endpoint(channelPolicy, securityMode, new UserTokenPolicy[0]);
  }

  private static EndpointDescription endpointWithCertificateToken(
      SecurityPolicy channelPolicy, MessageSecurityMode securityMode, String tokenPolicyUri) {

    return endpoint(
        channelPolicy,
        securityMode,
        new UserTokenPolicy[] {
          new UserTokenPolicy("x509", UserTokenType.Certificate, null, null, tokenPolicyUri)
        });
  }

  private static EndpointDescription endpoint(
      SecurityPolicy channelPolicy,
      MessageSecurityMode securityMode,
      UserTokenPolicy[] userTokenPolicies) {

    ApplicationDescription server =
        new ApplicationDescription(
            "urn:eclipse:milo:test:server",
            "urn:eclipse:milo:test",
            null,
            ApplicationType.Server,
            null,
            null,
            null);

    return new EndpointDescription(
        "opc.tcp://localhost:12686/milo",
        server,
        ByteString.NULL_VALUE,
        securityMode,
        channelPolicy.getUri(),
        userTokenPolicies,
        Stack.TCP_UASC_UABINARY_TRANSPORT_URI,
        ubyte(0));
  }
}
