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

import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.Provider;
import java.security.Security;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.milo.opcua.stack.core.security.SecurityProviderResolver.ProviderProfile;
import org.eclipse.milo.opcua.stack.core.util.internal.BouncyCastle;
import org.jspecify.annotations.NullMarked;

/**
 * Applies a resolved provider profile to JCA operation creation.
 *
 * <p>The public resolver decides which provider family can satisfy a security policy. This helper
 * is the package-local bridge used by primitive code when it needs an actual {@link Provider}
 * instance for a signature, key agreement, key factory, or MAC operation.
 */
@NullMarked
final class SecurityProviderSupport {

  private static final String BC_PROVIDER_NAME = "BC";

  private SecurityProviderSupport() {}

  /**
   * Runs {@code operation} with a provider of {@code providerProfile}.
   *
   * <p>The JDK profile tries each registered provider except Bouncy Castle, in order, until one
   * succeeds. The operation should therefore include the setup that depends on the caller's key or
   * parameters. A provider that has the algorithm can still refuse them, for example a hardware
   * module that accepts only its own keys, or the JDK for a key that never leaves such a module.
   *
   * @throws GeneralSecurityException the first refusal if every provider that has the algorithm
   *     refused, with the later ones suppressed, or {@link NoSuchAlgorithmException} if no provider
   *     has it.
   */
  static <T> T withProviderProfile(
      ProviderProfile providerProfile, String operationName, ProviderOperation<T> operation)
      throws GeneralSecurityException {

    return switch (providerProfile) {
      case BOUNCY_CASTLE -> operation.apply(bouncyCastleProvider());
      case JDK -> withJdkProvider(operationName, operation);
    };
  }

  /**
   * Returns the provider of {@code providerProfile} to use for {@code macAlgorithm} with a key that
   * the stack derived.
   */
  static Provider macProvider(ProviderProfile providerProfile, String macAlgorithm)
      throws GeneralSecurityException {

    return withProviderProfile(
        providerProfile,
        macAlgorithm,
        p -> {
          Mac mac = Mac.getInstance(macAlgorithm, p);
          mac.init(new SecretKeySpec(new byte[mac.getMacLength()], macAlgorithm));
          return p;
        });
  }

  static Provider bouncyCastleProvider() throws NoSuchProviderException {
    return BouncyCastle.requireProvider();
  }

  private static <T> T withJdkProvider(String operationName, ProviderOperation<T> operation)
      throws GeneralSecurityException {

    Exception refusal = null;

    for (Provider provider : Security.getProviders()) {
      if (BC_PROVIDER_NAME.equals(provider.getName())) {
        continue;
      }

      try {
        return operation.apply(provider);
      } catch (NoSuchAlgorithmException e) {
        // Most providers have only some of the algorithms.
      } catch (GeneralSecurityException | RuntimeException e) {
        if (refusal == null) {
          refusal = e;
        } else {
          refusal.addSuppressed(e);
        }
      }
    }

    if (refusal instanceof GeneralSecurityException e) {
      throw e;
    } else if (refusal != null) {
      throw new GeneralSecurityException(operationName + " failed", refusal);
    } else {
      throw new NoSuchAlgorithmException("no JDK/JCA provider for " + operationName);
    }
  }

  @FunctionalInterface
  interface ProviderOperation<T> {
    T apply(Provider provider) throws GeneralSecurityException;
  }
}
