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

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.BitSet;
import java.util.Locale;
import org.jspecify.annotations.NullMarked;

/**
 * Writes the few ASN.1 types that certificates and signing requests consist of, in DER (ITU-T
 * X.690).
 *
 * <p>Every method returns one complete element: its tag, its length and its content. Elements nest
 * by passing them to another method, for example to {@link #sequence}.
 */
@NullMarked
final class DerWriter {

  private static final DateTimeFormatter UTC_TIME =
      DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'", Locale.ROOT);

  private static final DateTimeFormatter GENERALIZED_TIME =
      DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'", Locale.ROOT);

  private DerWriter() {}

  static byte[] sequence(byte[]... elements) {
    return element(0x30, elements);
  }

  /** Writes a SET of one element. A larger SET would have to be sorted, and no caller needs one. */
  static byte[] set(byte[] element) {
    return element(0x31, element);
  }

  static byte[] bool(boolean value) {
    return element(0x01, new byte[] {(byte) (value ? 0xFF : 0x00)});
  }

  static byte[] integer(BigInteger value) {
    return element(0x02, value.toByteArray());
  }

  static byte[] bitString(byte[] value) {
    byte[] noUnusedBits = {0};

    return element(0x03, noUnusedBits, value);
  }

  /**
   * Writes a BIT STRING whose bits have names, such as KeyUsage. Bit 0 is the first bit, which is
   * the highest one of the first byte.
   *
   * <p>DER leaves out the zero bits after the last one that is set. Other BIT STRINGs keep them.
   */
  static byte[] namedBits(BitSet bits) {
    byte[] value = new byte[(bits.length() + 7) / 8];
    bits.stream().forEach(bit -> value[bit / 8] |= (byte) (0x80 >>> (bit % 8)));

    byte[] unusedBits = {(byte) (value.length * 8 - bits.length())};

    return element(0x03, unusedBits, value);
  }

  static byte[] octetString(byte[] value) {
    return element(0x04, value);
  }

  static byte[] nullValue() {
    return element(0x05);
  }

  /**
   * Writes an OBJECT IDENTIFIER.
   *
   * @param oid the identifier in dotted form, such as {@code 2.5.4.3}.
   * @throws IllegalArgumentException if {@code oid} is not an object identifier.
   */
  static byte[] objectIdentifier(String oid) {
    // The first two arcs share one number, so below 0 and 1 the second one ends at 39.
    if (!oid.matches("([01]\\.[1-3]?\\d|2\\.(0|[1-9]\\d*))(\\.(0|[1-9]\\d*))*")) {
      throw new IllegalArgumentException("not an object identifier: " + oid);
    }

    String[] arcs = oid.split("\\.");
    BigInteger firstArc = new BigInteger(arcs[0]);
    BigInteger secondArc = new BigInteger(arcs[1]);

    var content = new ByteArrayOutputStream();
    writeArc(content, firstArc.multiply(BigInteger.valueOf(40)).add(secondArc));

    for (int i = 2; i < arcs.length; i++) {
      writeArc(content, new BigInteger(arcs[i]));
    }

    return element(0x06, content.toByteArray());
  }

  static byte[] utf8String(String value) {
    return element(0x0C, encode(value, StandardCharsets.UTF_8));
  }

  static byte[] printableString(String value) {
    return element(0x13, encode(value, StandardCharsets.US_ASCII));
  }

  /**
   * Returns the content of a string type.
   *
   * @throws IllegalArgumentException if {@code charset} lacks one of the characters. {@link
   *     String#getBytes(Charset)} would replace it with a question mark.
   */
  static byte[] encode(String value, Charset charset) {
    if (!charset.newEncoder().canEncode(value)) {
      throw new IllegalArgumentException("not in " + charset + ": " + value);
    }

    return value.getBytes(charset);
  }

  /**
   * Writes a Time of a certificate, to the second. RFC 5280 requires a UTCTime, which has a year of
   * two digits, through 2049 and a GeneralizedTime from 2050 on.
   */
  static byte[] time(Instant instant) {
    ZonedDateTime time = instant.atZone(ZoneOffset.UTC);

    if (time.getYear() >= 1950 && time.getYear() < 2050) {
      return element(0x17, UTC_TIME.format(time).getBytes(StandardCharsets.US_ASCII));
    } else {
      return element(0x18, GENERALIZED_TIME.format(time).getBytes(StandardCharsets.US_ASCII));
    }
  }

  /** Writes {@code element} inside the EXPLICIT context tag {@code [number]}. */
  static byte[] explicit(int number, byte[] element) {
    return element(0xA0 | number, element);
  }

  /**
   * Writes a primitive type under the IMPLICIT context tag {@code [number]}, which replaces the
   * type's own tag.
   */
  static byte[] implicit(int number, byte[] content) {
    return element(0x80 | number, content);
  }

  private static byte[] element(int tag, byte[]... contents) {
    var content = new ByteArrayOutputStream();
    for (byte[] part : contents) {
      content.writeBytes(part);
    }

    var element = new ByteArrayOutputStream(content.size() + 6);
    element.write(tag);
    writeLength(element, content.size());
    element.writeBytes(content.toByteArray());

    return element.toByteArray();
  }

  /** Writes a length up to 127 in one byte. A longer one follows the number of bytes it takes. */
  private static void writeLength(ByteArrayOutputStream out, int length) {
    if (length < 0x80) {
      out.write(length);
      return;
    }

    int byteCount = 4 - Integer.numberOfLeadingZeros(length) / 8;
    out.write(0x80 | byteCount);

    for (int i = byteCount - 1; i >= 0; i--) {
      out.write(length >>> (8 * i));
    }
  }

  /** Writes seven bits per byte, highest first. Every byte but the last has its top bit set. */
  private static void writeArc(ByteArrayOutputStream out, BigInteger arc) {
    int byteCount = Math.max(1, (arc.bitLength() + 6) / 7);

    for (int i = byteCount - 1; i > 0; i--) {
      out.write(0x80 | (arc.shiftRight(7 * i).intValue() & 0x7F));
    }

    out.write(arc.intValue() & 0x7F);
  }
}
