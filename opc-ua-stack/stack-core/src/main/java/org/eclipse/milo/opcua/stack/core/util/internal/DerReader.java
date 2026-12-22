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

import java.math.BigInteger;
import java.nio.ByteBuffer;
import org.jspecify.annotations.NullMarked;

/**
 * Splits DER (ITU-T X.690) into its elements, in order and one level at a time. To read what is
 * inside an element, create another reader for its content.
 *
 * <p>The input can come from a peer, so every length is checked against the bytes that are left
 * before anything is allocated. Input that cannot be split ends in an {@link
 * IllegalArgumentException} and in no other exception.
 *
 * <p>A tag number above 30, an indefinite length and a length of more than four bytes are refused.
 * Everything else about DER is up to the caller: the reader looks neither at the content of an
 * element nor at whether its length could be written in fewer bytes.
 */
@NullMarked
final class DerReader {

  static final int BIT_STRING = 0x03;
  static final int OCTET_STRING = 0x04;
  static final int SEQUENCE = 0x30;

  /** Reading a number of an object identifier takes time that grows with the square of its size. */
  private static final int MAX_OBJECT_IDENTIFIER_LENGTH = 4096;

  private final ByteBuffer input;

  DerReader(byte[] der) {
    input = ByteBuffer.wrap(der);
  }

  /** Returns the content of {@code der}, which has to be exactly one element with this tag. */
  static byte[] content(byte[] der, int tag) {
    var reader = new DerReader(der);
    byte[] content = reader.next(tag);

    if (reader.hasNext()) {
      throw malformed("more than one element");
    }

    return content;
  }

  boolean hasNext() {
    return input.hasRemaining();
  }

  /** Reads the next element. */
  Element next() {
    int tag = readByte();
    if ((tag & 0x1F) == 0x1F) {
      throw malformed("tag number above 30");
    }

    int length = readLength();
    if (length < 0 || length > input.remaining()) {
      throw malformed("length exceeds the input");
    }

    var content = new byte[length];
    input.get(content);

    return new Element(tag, content);
  }

  /** Reads the next element, which has to have this tag, and returns its content. */
  byte[] next(int tag) {
    Element element = next();
    if (element.tag() != tag) {
      throw malformed("expected tag 0x%02X, found 0x%02X".formatted(tag, element.tag()));
    }

    return element.content();
  }

  /** Reads a length. One that takes four bytes and has the top bit set comes out negative. */
  private int readLength() {
    int first = readByte();
    if (first < 0x80) {
      return first;
    }

    int byteCount = first & 0x7F;
    if (byteCount == 0 || byteCount > 4) {
      throw malformed("length is indefinite or has more than 4 bytes");
    }

    int length = 0;
    for (int i = 0; i < byteCount; i++) {
      length = length << 8 | readByte();
    }

    return length;
  }

  private int readByte() {
    if (!input.hasRemaining()) {
      throw malformed("unexpected end");
    }

    return input.get() & 0xFF;
  }

  /**
   * Converts the content of an OBJECT IDENTIFIER to its dotted form, such as {@code 2.5.4.3}.
   *
   * <p>Each number takes seven bits per byte, highest first. Every byte but its last has the top
   * bit set.
   */
  static String objectIdentifier(byte[] content) {
    if (content.length == 0
        || content.length > MAX_OBJECT_IDENTIFIER_LENGTH
        || content[content.length - 1] < 0) {

      throw malformed("object identifier is empty, too long or incomplete");
    }

    var oid = new StringBuilder();
    BigInteger number = BigInteger.ZERO;

    for (byte b : content) {
      if (b == (byte) 0x80 && number.signum() == 0) {
        throw malformed("number in object identifier starts with zeros");
      }

      number = number.shiftLeft(7).or(BigInteger.valueOf(b & 0x7F));

      if (b >= 0) {
        if (oid.isEmpty()) {
          // The first two arcs share a number, 40 * first + second, and the first is 0, 1 or 2.
          int firstArc = number.min(BigInteger.valueOf(80)).intValue() / 40;
          oid.append(firstArc);
          number = number.subtract(BigInteger.valueOf(firstArc * 40));
        }

        oid.append('.').append(number);
        number = BigInteger.ZERO;
      }
    }

    return oid.toString();
  }

  private static IllegalArgumentException malformed(String message) {
    return new IllegalArgumentException("malformed DER: " + message);
  }

  /**
   * One element.
   *
   * @param tag the first byte, which holds the tag's class and number and whether the content
   *     consists of elements.
   * @param content the bytes after the length.
   */
  record Element(int tag, byte[] content) {}
}
