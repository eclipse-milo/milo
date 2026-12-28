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

import java.security.SecureRandom;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.bouncycastle.util.Arrays;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

public class NonceUtil {

  /**
   * The minimum required nonce length for validation by {@link
   * NonceUtil#validateNonce(ByteString)}.
   *
   * <p>This is specified by OPC UA Part 4 to be least 32 bytes in the CreateSession and
   * ActivateSession services.
   */
  public static final int MINIMUM_NONCE_LENGTH = 32;

  private static volatile boolean SECURE_RANDOM_ENABLED = true;

  /**
   * Seeded while this class is initialized, so the first nonce waits for the seed instead of coming
   * from a weaker generator.
   */
  private static final SecureRandom SECURE_RANDOM = createSecureRandom();

  private static SecureRandom createSecureRandom() {
    long start = System.nanoTime();

    // A SecureRandom seeds itself the first time it is used, and may wait for entropy.
    var secureRandom = new SecureRandom();
    secureRandom.nextBytes(new byte[32]);

    long deltaMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

    LoggerFactory.getLogger(NonceUtil.class)
        .atLevel(deltaMillis < 1000 ? Level.DEBUG : Level.INFO)
        .log("SecureRandom seeded in {}ms.", deltaMillis);

    return secureRandom;
  }

  /**
   * Block until the {@link SecureRandom} instance has been seeded.
   *
   * <p>Any call to this class waits for the seed, so this method returns immediately. Calling it at
   * startup keeps the first connection from having to wait.
   *
   * @throws ExecutionException never; declared for compatibility.
   * @throws InterruptedException never; declared for compatibility.
   */
  public static void blockUntilSecureRandomSeeded()
      throws ExecutionException, InterruptedException {}

  /**
   * Block until the {@link SecureRandom} instance has been seeded.
   *
   * <p>Any call to this class waits for the seed, so this method returns immediately, and {@code
   * timeout} does not limit that wait. Calling it at startup keeps the first connection from having
   * to wait.
   *
   * @param timeout not used.
   * @param unit not used.
   * @throws ExecutionException never; declared for compatibility.
   * @throws InterruptedException never; declared for compatibility.
   * @throws TimeoutException never; declared for compatibility.
   */
  public static void blockUntilSecureRandomSeeded(long timeout, TimeUnit unit)
      throws ExecutionException, InterruptedException, TimeoutException {}

  /**
   * Get a {@link CompletionStage} that is completed when the {@link SecureRandom} instance has been
   * seeded.
   *
   * @return a completed {@link CompletionStage}, because any call to this class waits for the seed.
   */
  public static CompletionStage<Void> secureRandomSeeded() {
    return CompletableFuture.completedFuture(null);
  }

  /** Enable the use of a {@link SecureRandom} for nonce generation. This is the default. */
  public static void enableSecureRandom() {
    SECURE_RANDOM_ENABLED = true;
  }

  /**
   * Disable the use of a {@link SecureRandom} for nonce generation. Not recommended: the nonces
   * become predictable.
   */
  public static void disableSecureRandom() {
    SECURE_RANDOM_ENABLED = false;
  }

  /**
   * @return {@code true} if nonce generation uses a {@link SecureRandom} instance.
   */
  public static boolean isSecureRandomEnabled() {
    return SECURE_RANDOM_ENABLED;
  }

  /**
   * @return {@code true}, because any call to this class waits for the {@link SecureRandom}
   *     instance to be seeded.
   */
  public static boolean isSecureRandomSeeded() {
    return true;
  }

  /**
   * @param length the length of the nonce to generate.
   * @return a nonce of the given length.
   */
  public static ByteString generateNonce(int length) {
    if (length == 0) return ByteString.NULL_VALUE;

    byte[] bs = new byte[length];

    Random random = SECURE_RANDOM_ENABLED ? SECURE_RANDOM : ThreadLocalRandom.current();
    random.nextBytes(bs);

    return new ByteString(bs);
  }

  /**
   * Generate a nonce for the given {@link SecurityPolicy}.
   *
   * <p>The length is determined by the policy: see {@link #getNonceLength(SecurityPolicy)}.
   *
   * <p><b>Important</b>: this should only be used to generate a nonce exchanged when establishing a
   * secure channel. The nonce used by sessions has different length requirements.
   *
   * @param securityPolicy the {@link SecurityPolicy} to use when determining the nonce length.
   * @return a nonce of the appropriate length for the given security policy.
   */
  public static ByteString generateNonce(SecurityPolicy securityPolicy) {
    return generateNonce(getNonceLength(securityPolicy));
  }

  /**
   * Get the minimum nonce length for use with {@code securityPolicy}.
   *
   * <p>For an RSA-based {@link SecurityPolicy}, the nonce shall be a cryptographic random number
   * with a length equal to the key length specified by policy's SymmetricEncryptionAlgorithm or the
   * length of hash algorithm used by the policy's KeyDerivationAlgorithm, whichever is greater.
   *
   * @param securityPolicy the {@link SecurityPolicy} in use.
   * @return the minimum nonce length for use with {@code securityPolicy}.
   */
  private static int getNonceLength(SecurityPolicy securityPolicy) {
    return securityPolicy.getProfile().secureChannelNonceLength();
  }

  /**
   * Validate that {@code nonce} meets the minimum length requirement for {@code securityPolicy} and
   * is non-zeroes.
   *
   * <p><b>Important</b>: this should only be used to validate the nonce exchanged when establishing
   * a secure channel. The nonce used by sessions has different length requirements.
   *
   * @param nonce the nonce to validate.
   * @param securityPolicy the {@link SecurityPolicy} dictating the minimum nonce length.
   * @throws UaException if nonce validation failed.
   */
  public static void validateNonce(ByteString nonce, SecurityPolicy securityPolicy)
      throws UaException {
    validateNonce(nonce, getNonceLength(securityPolicy));
  }

  /**
   * Validate that {@code nonce} is at least {@link NonceUtil#MINIMUM_NONCE_LENGTH} and is
   * non-zeroes.
   *
   * @param nonce the nonce to validate.
   * @throws UaException if nonce validation failed.
   */
  public static void validateNonce(ByteString nonce) throws UaException {
    validateNonce(nonce, MINIMUM_NONCE_LENGTH);
  }

  /**
   * Validate that {@code nonce} is at least {@code minimumLength} and is non-zeroes.
   *
   * @param nonce the nonce to validate.
   * @param minimumLength the minimum required nonce length.
   * @throws UaException if nonce validation failed.
   */
  public static void validateNonce(ByteString nonce, int minimumLength) throws UaException {
    byte[] bs = nonce.bytesOrEmpty();

    if (bs.length < minimumLength) {
      throw new UaException(
          StatusCodes.Bad_NonceInvalid, "nonce must be at least " + minimumLength + " bytes");
    }

    if (bs.length > 0 && Arrays.areAllZeroes(bs, 0, bs.length)) {
      throw new UaException(StatusCodes.Bad_NonceInvalid, "nonce must be non-zero");
    }
  }
}
