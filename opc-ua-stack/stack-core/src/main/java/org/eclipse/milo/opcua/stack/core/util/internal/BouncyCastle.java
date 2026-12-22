/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util.internal;

import java.security.NoSuchProviderException;
import java.security.Provider;
import java.security.Security;
import java.util.Optional;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Finds the Bouncy Castle provider for all of stack-core, if there is one. */
@NullMarked
public final class BouncyCastle {

  private static final String PROVIDER_NAME = "BC";

  private BouncyCastle() {}

  /**
   * Returns the provider registered with {@link Security}, or else one shared instance. This method
   * does not register that instance.
   *
   * @return the Bouncy Castle provider, or empty if Bouncy Castle is not on the class path.
   */
  public static Optional<Provider> findProvider() {
    Provider registered = Security.getProvider(PROVIDER_NAME);

    return Optional.ofNullable(registered != null ? registered : Unregistered.PROVIDER);
  }

  /**
   * Returns the same provider as {@link #findProvider()}.
   *
   * @return the Bouncy Castle provider.
   * @throws NoSuchProviderException if Bouncy Castle is not on the class path.
   */
  public static Provider requireProvider() throws NoSuchProviderException {
    return findProvider()
        .orElseThrow(() ->
            new NoSuchProviderException(
                "Bouncy Castle is not on the class path; add org.eclipse.milo:milo-bouncycastle"));
  }

  /**
   * Holds the shared instance, which is created on first use because the constructor is expensive.
   */
  private static final class Unregistered {

    private static final @Nullable Provider PROVIDER = create();

    private static @Nullable Provider create() {
      try {
        return Linked.create();
      } catch (NoClassDefFoundError e) {
        return null;
      }
    }
  }

  /**
   * The only class in stack-core that refers to Bouncy Castle. The JVM links it when it is first
   * used, so all others load without Bouncy Castle.
   */
  private static final class Linked {

    private static Provider create() {
      return new BouncyCastleProvider();
    }
  }
}
