/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.security.Provider;
import java.security.SecureRandomSpi;
import java.security.Security;
import java.util.Arrays;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

// One test replaces the JVM's default SecureRandom, which no other test may see.
@Isolated
public class NonceUtilTest {

  @Test
  public void testSecureChannelNonceGeneration() {
    for (SecurityPolicy securityPolicy : SecurityPolicy.values()) {
      ByteString nonce = NonceUtil.generateNonce(securityPolicy);

      assertEquals(securityPolicy.getProfile().secureChannelNonceLength(), nonce.length());
    }
  }

  @Test
  public void testNonceGeneration() throws UaException {
    for (int length : new int[] {32, 64, 256}) {
      ByteString nonce = NonceUtil.generateNonce(length);
      assertEquals(length, nonce.length());
      NonceUtil.validateNonce(nonce);
    }
  }

  @Test
  public void testShortNonceThrows() {
    ByteString nonce = NonceUtil.generateNonce(NonceUtil.MINIMUM_NONCE_LENGTH - 1);

    assertThrows(UaException.class, () -> NonceUtil.validateNonce(nonce));
  }

  @Test
  public void testZeroLengthNonceValidation() throws UaException {
    // an empty nonce is valid in the secure channel layer when no security is used.
    NonceUtil.validateNonce(ByteString.of(new byte[0]), 0);
  }

  @Test
  public void blockUntilSecureRandomSeeded() throws Exception {
    NonceUtil.blockUntilSecureRandomSeeded();

    assertTrue(NonceUtil.isSecureRandomSeeded());
  }

  // A server or client can need its first nonce as soon as the JVM has started, and that nonce has
  // to be as unpredictable as any other. SecureRandom used to be seeded on another thread, and the
  // nonces generated before it was ready came from ThreadLocalRandom. The fresh copy of NonceUtil
  // stands in for a new JVM, and the pattern shows which generator the first nonce came from.
  @Test
  public void firstNonceComesFromSecureRandom() throws Exception {
    var expected = new byte[32];
    Arrays.fill(expected, PatternRandomProvider.PATTERN);

    var provider = new PatternRandomProvider();
    Security.insertProviderAt(provider, 1);

    try {
      Class<?> freshNonceUtil = new FreshNonceUtilLoader().loadClass(NonceUtil.class.getName());
      Object nonce = freshNonceUtil.getMethod("generateNonce", int.class).invoke(null, 32);

      assertEquals(ByteString.of(expected), nonce);
    } finally {
      Security.removeProvider(provider.getName());
    }
  }

  /** Loads its own copy of {@link NonceUtil}, and every other class from the test's loader. */
  private static final class FreshNonceUtilLoader extends ClassLoader {

    FreshNonceUtilLoader() {
      super(NonceUtil.class.getClassLoader());
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!name.equals(NonceUtil.class.getName())) {
        return super.loadClass(name, resolve);
      }

      synchronized (getClassLoadingLock(name)) {
        Class<?> loaded = findLoadedClass(name);
        return loaded != null ? loaded : defineNonceUtil(name);
      }
    }

    private Class<?> defineNonceUtil(String name) throws ClassNotFoundException {
      try (InputStream in = getResourceAsStream(name.replace('.', '/') + ".class")) {
        byte[] bytes = in.readAllBytes();
        return defineClass(name, bytes, 0, bytes.length);
      } catch (IOException e) {
        throw new ClassNotFoundException(name, e);
      }
    }
  }

  /** Supplies a SecureRandom that fills every array with {@link #PATTERN}. */
  private static final class PatternRandomProvider extends Provider {

    static final byte PATTERN = 0x5A;

    PatternRandomProvider() {
      super("PatternRandom", "1.0", "SecureRandom with a fixed output");

      putService(
          new Service(this, "SecureRandom", "Pattern", "PatternRandomSpi", null, null) {
            @Override
            public Object newInstance(Object constructorParameter) {
              return new PatternRandomSpi();
            }
          });
    }
  }

  /** Takes a while to be ready, like a SecureRandom that waits for the system's entropy. */
  private static final class PatternRandomSpi extends SecureRandomSpi {

    PatternRandomSpi() {
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    protected void engineSetSeed(byte[] seed) {}

    @Override
    protected void engineNextBytes(byte[] bytes) {
      Arrays.fill(bytes, PatternRandomProvider.PATTERN);
    }

    @Override
    protected byte[] engineGenerateSeed(int numBytes) {
      return new byte[numBytes];
    }
  }
}
