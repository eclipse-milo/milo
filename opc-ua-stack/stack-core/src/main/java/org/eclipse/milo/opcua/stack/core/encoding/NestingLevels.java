/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding;

import static java.util.Objects.requireNonNull;

import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.jspecify.annotations.NullMarked;

/**
 * A count of nesting levels on the current thread, shared by every encoder or decoder that runs on
 * it, which refuses a level past the context's MaxRecursionDepth with {@code
 * Bad_EncodingLimitsExceeded}.
 *
 * <p>The count belongs to the thread rather than to an encoder or decoder because an
 * ExtensionObject body is encoded and decoded by a new encoder or decoder. A count kept in each
 * instance starts over at every body, so a value nested through ExtensionObjects would recurse
 * until the stack ran out.
 *
 * <p>Encoder and decoder implementations enter a level before they encode or decode the nested
 * value, and exit it in a {@code finally} block with the count that {@link #enter} returned:
 *
 * <pre>{@code
 * int previous = NestingLevels.DECODED_STRUCTURES.enter(context);
 * try {
 *   return codec.decode(context, this);
 * } finally {
 *   NestingLevels.DECODED_STRUCTURES.exit(previous);
 * }
 * }</pre>
 *
 * <p>Codecs don't use this class. They nest a structure through {@link UaDecoder#decodeStruct} and
 * {@link UaEncoder#encodeStruct}, which count it. A codec that calls another codec's {@code decode}
 * or {@code encode} directly bypasses the count.
 */
@NullMarked
public final class NestingLevels {

  /** Structures being decoded on the current thread, by any decoder. */
  public static final NestingLevels DECODED_STRUCTURES =
      new NestingLevels("max structure nesting depth exceeded: ");

  /** Structures being encoded on the current thread, by any encoder. */
  public static final NestingLevels ENCODED_STRUCTURES =
      new NestingLevels("max structure nesting depth exceeded: ");

  /**
   * Variants and DiagnosticInfos being encoded on the current thread, by any encoder.
   *
   * <p>An encoder writes a structure held in a Variant as an ExtensionObject while the Variant is
   * still being written, so this count spans ExtensionObject bodies. Decoders count Variants and
   * DiagnosticInfos in each decoder instead: they leave an ExtensionObject in a Variant undecoded,
   * so their count never needs to span bodies. An encoder therefore refuses Variant nesting that
   * spans ExtensionObject bodies past MaxRecursionDepth in total, which a decoder reads.
   */
  public static final NestingLevels ENCODED_VALUES =
      new NestingLevels("max recursion depth exceeded: ");

  private final ThreadLocal<int[]> levels = ThreadLocal.withInitial(() -> new int[1]);

  private final String refusal;

  private NestingLevels(String refusal) {
    this.refusal = refusal;
  }

  /**
   * Enter one more nesting level on the current thread.
   *
   * @param context the {@link EncodingContext} whose MaxRecursionDepth limits the count.
   * @return the count before this level, to pass to {@link #exit(int)}.
   * @throws UaSerializationException with {@code Bad_EncodingLimitsExceeded}, leaving the count
   *     unchanged, if the current thread is already MaxRecursionDepth levels deep.
   */
  public int enter(EncodingContext context) throws UaSerializationException {
    requireNonNull(context, "context");

    int maxDepth = context.getEncodingLimits().getMaxRecursionDepth();
    int[] count = levels.get();
    int previous = count[0];

    if (previous >= maxDepth) {
      throw new UaSerializationException(
          StatusCodes.Bad_EncodingLimitsExceeded, refusal + maxDepth);
    }

    count[0] = previous + 1;

    return previous;
  }

  /**
   * Leave the level that {@link #enter(EncodingContext)} entered, restoring the count it returned.
   *
   * <p>Restoring the count, rather than decrementing it, puts it right even if a nested level
   * failed to exit, so a thread that is reused never keeps a stale count.
   *
   * @param previous the count {@link #enter(EncodingContext)} returned.
   * @throws IllegalArgumentException if {@code previous} is negative.
   */
  public void exit(int previous) {
    if (previous < 0) {
      throw new IllegalArgumentException("previous must not be negative: " + previous);
    }

    levels.get()[0] = previous;
  }
}
