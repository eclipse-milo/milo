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

import java.security.Provider;
import java.security.Security;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.jspecify.annotations.NullMarked;

/** Finds the Bouncy Castle provider for all of stack-core. */
@NullMarked
public final class BouncyCastle {

  private static final String PROVIDER_NAME = "BC";

  private BouncyCastle() {}

  /**
   * Returns the provider registered with {@link Security}, or else one shared instance. This method
   * does not register that instance.
   *
   * @return the Bouncy Castle provider.
   */
  public static Provider provider() {
    Provider registered = Security.getProvider(PROVIDER_NAME);

    return registered != null ? registered : Unregistered.PROVIDER;
  }

  /**
   * Holds the shared instance, which is created on first use because the constructor is expensive.
   */
  private static final class Unregistered {

    private static final Provider PROVIDER = new BouncyCastleProvider();
  }
}
