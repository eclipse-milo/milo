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

import static org.eclipse.milo.opcua.stack.core.security.SecurityProviderResolver.ProviderProfile.BOUNCY_CASTLE;
import static org.eclipse.milo.opcua.stack.core.security.SecurityProviderResolver.ProviderProfile.JDK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.Provider;
import java.security.Security;
import java.util.List;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@NullMarked
public class SecurityProviderResolverTest {

  // A policy that silently falls back to Bouncy Castle still works, so only this test shows that
  // the
  // JDK lacks something the policy needs.
  @ParameterizedTest
  @MethodSource("jdkPortableEnhancedPolicies")
  public void testDefaultResolverPrefersJdk(SecurityPolicy securityPolicy) throws UaException {
    SecurityProviderResolver resolver = SecurityProviderResolver.create();

    assertEquals(JDK, resolver.resolve(securityPolicy.getProfile()));
  }

  // The switch must hold for every policy. One that Bouncy Castle cannot run would silently stay on
  // the JDK, as happened with versions that have no HKDF-SHA256.
  @Tag("bouncy-castle")
  @ParameterizedTest
  @MethodSource("jdkPortableEnhancedPolicies")
  public void testSwitchPrefersBouncyCastle(SecurityPolicy securityPolicy) throws UaException {
    boolean preferBouncyCastle = Stack.SecurityProviders.PREFER_BOUNCY_CASTLE;
    Stack.SecurityProviders.PREFER_BOUNCY_CASTLE = true;
    try {
      SecurityProviderResolver resolver = SecurityProviderResolver.create();

      assertEquals(BOUNCY_CASTLE, resolver.resolve(securityPolicy.getProfile()));
    } finally {
      Stack.SecurityProviders.PREFER_BOUNCY_CASTLE = preferBouncyCastle;
    }
  }

  // The JDK has no Brainpool curves, so these must not follow the default order.
  @Tag("bouncy-castle")
  @ParameterizedTest
  @MethodSource("brainpoolPolicies")
  public void testDefaultResolverUsesBouncyCastleForBrainpool(BrainpoolPolicy expectation)
      throws UaException {
    SecurityProviderResolver resolver = SecurityProviderResolver.create();

    assertEquals(BOUNCY_CASTLE, resolver.resolve(expectation.policy().getProfile()));
  }

  // Brainpool curves are not a "try JDK if BC is absent" policy family; callers should get a clear
  // configuration failure instead of a later curve or signature transformation error.
  @ParameterizedTest
  @MethodSource("brainpoolPolicies")
  public void testBrainpoolPoliciesRequireBouncyCastleProviderProfile(BrainpoolPolicy expectation) {
    SecurityProviderResolver resolver = SecurityProviderResolver.withProviderProfiles(List.of(JDK));

    UaException exception =
        assertThrows(UaException.class, () -> resolver.resolve(expectation.policy().getProfile()));

    assertEquals(StatusCodes.Bad_ConfigurationError, exception.getStatusCode().getValue());
    assertTrue(exception.getMessage().contains(expectation.expectedMessage()));
    assertTrue(exception.getMessage().contains(JDK.name()));
  }

  @Tag("bouncy-castle")
  @Test
  public void testResolverDoesNotInstallBouncyCastleGlobally() throws UaException {
    Provider installedBefore = Security.getProvider("BC");

    // This policy needs Bouncy Castle, whatever the order of the providers is.
    SecurityProviderResolver.create()
        .resolve(SecurityPolicy.ECC_brainpoolP256r1_AesGcm.getProfile());

    assertSame(installedBefore, Security.getProvider("BC"));
  }

  @Test
  public void testUnsupportedProviderConfigurationFailsClearly() {
    SecurityProviderResolver resolver = SecurityProviderResolver.withProviderProfiles(List.of());

    UaException exception =
        assertThrows(
            UaException.class,
            () -> resolver.resolve(SecurityPolicy.ECC_nistP256_AesGcm.getProfile()));

    assertEquals(StatusCodes.Bad_ConfigurationError, exception.getStatusCode().getValue());
    assertTrue(exception.getMessage().contains(SecurityPolicy.ECC_nistP256_AesGcm.getUri()));
    assertTrue(exception.getMessage().contains("configured provider profiles: <none>"));
  }

  @Test
  public void testExistingRsaPoliciesKeepCurrentJcaBehavior() throws UaException {
    SecurityProviderResolver resolver = SecurityProviderResolver.withProviderProfiles(List.of());

    assertEquals(JDK, resolver.resolve(SecurityPolicy.Basic256Sha256.getProfile()));
  }

  private static Stream<SecurityPolicy> jdkPortableEnhancedPolicies() {
    return Stream.of(
        SecurityPolicy.ECC_nistP256_AesGcm,
        SecurityPolicy.ECC_nistP256_ChaChaPoly,
        SecurityPolicy.ECC_nistP384_AesGcm,
        SecurityPolicy.ECC_nistP384_ChaChaPoly,
        SecurityPolicy.ECC_curve25519_AesGcm,
        SecurityPolicy.ECC_curve25519_ChaChaPoly,
        SecurityPolicy.ECC_curve448_AesGcm,
        SecurityPolicy.ECC_curve448_ChaChaPoly,
        SecurityPolicy.RSA_DH_AesGcm,
        SecurityPolicy.RSA_DH_ChaChaPoly);
  }

  private static Stream<BrainpoolPolicy> brainpoolPolicies() {
    return Stream.of(
        new BrainpoolPolicy(SecurityPolicy.ECC_brainpoolP256r1_AesGcm, "Brainpool P-256"),
        new BrainpoolPolicy(SecurityPolicy.ECC_brainpoolP256r1_ChaChaPoly, "Brainpool P-256"),
        new BrainpoolPolicy(SecurityPolicy.ECC_brainpoolP384r1_AesGcm, "Brainpool P-384"),
        new BrainpoolPolicy(SecurityPolicy.ECC_brainpoolP384r1_ChaChaPoly, "Brainpool P-384"));
  }

  private record BrainpoolPolicy(SecurityPolicy policy, String expectedMessage) {}
}
