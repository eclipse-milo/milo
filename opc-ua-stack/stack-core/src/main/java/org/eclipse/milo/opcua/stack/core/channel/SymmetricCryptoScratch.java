/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.channel;

import io.netty.util.concurrent.FastThreadLocal;
import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Thread-local scratch arrays shared by symmetric {@link ChunkEncoder} and {@link ChunkDecoder}
 * operations.
 *
 * <p>Caching per-thread scratch buffers avoids retaining large arrays on every idle {@link
 * SecureChannel} while still letting hot Netty EventLoop threads reuse distinct input/output arrays
 * so SunJCE skips per-call overlap copies. Cached buffers are capped at {@value
 * #MAX_CACHED_SCRATCH_BYTES} bytes; larger chunks allocate one-shot arrays that are not retained.
 */
@NullMarked
final class SymmetricCryptoScratch {

  static final int MAX_CACHED_SCRATCH_BYTES = 64 * 1024;
  private static final int CIPHER_BLOCK_STRIDE = 4096;

  private static final FastThreadLocal<SymmetricCryptoScratch> THREAD_LOCAL =
      new FastThreadLocal<>() {
        @Override
        protected SymmetricCryptoScratch initialValue() {
          return new SymmetricCryptoScratch();
        }
      };

  private byte @Nullable [] input;
  private byte @Nullable [] output;
  private byte @Nullable [] computedSignature;
  private byte @Nullable [] expectedSignature;

  private SymmetricCryptoScratch() {}

  static SymmetricCryptoScratch current() {
    return THREAD_LOCAL.get();
  }

  byte[] input(int required) {
    byte[] scratch = input;
    if (scratch == null || scratch.length < required) {
      scratch = new byte[required];
      if (required <= MAX_CACHED_SCRATCH_BYTES) {
        input = scratch;
      }
    }
    return scratch;
  }

  byte[] output(int required) {
    byte[] scratch = output;
    if (scratch == null || scratch.length < required) {
      scratch = new byte[required];
      if (required <= MAX_CACHED_SCRATCH_BYTES) {
        output = scratch;
      }
    }
    return scratch;
  }

  byte[] computedSignature(int signatureSize) {
    byte[] scratch = computedSignature;
    if (scratch == null || scratch.length != signatureSize) {
      scratch = new byte[signatureSize];
      computedSignature = scratch;
    }
    return scratch;
  }

  byte[] expectedSignature(int signatureSize) {
    byte[] scratch = expectedSignature;
    if (scratch == null || scratch.length != signatureSize) {
      scratch = new byte[signatureSize];
      expectedSignature = scratch;
    }
    return scratch;
  }

  /**
   * Run {@code cipher} over {@code [inOffset, inOffset + length)} into {@code output} using 4 KB
   * L1-resident strides so AES-NI intrinsics stay hot on large chunks.
   */
  static int cipherDoFinalBlocked(
      Cipher cipher,
      byte[] input,
      int inOffset,
      int length,
      byte[] output,
      int outOffset,
      int cipherBlockSize)
      throws GeneralSecurityException {

    int stride =
        cipherBlockSize <= CIPHER_BLOCK_STRIDE
            ? (CIPHER_BLOCK_STRIDE / cipherBlockSize) * cipherBlockSize
            : cipherBlockSize;

    if (length <= stride) {
      return cipher.doFinal(input, inOffset, length, output, outOffset);
    }

    int totalWritten = 0;
    int remaining = length;
    while (remaining > stride) {
      int written = cipher.update(input, inOffset, stride, output, outOffset);
      totalWritten += written;
      outOffset += written;
      inOffset += stride;
      remaining -= stride;
    }
    totalWritten += cipher.doFinal(input, inOffset, remaining, output, outOffset);
    return totalWritten;
  }
}
