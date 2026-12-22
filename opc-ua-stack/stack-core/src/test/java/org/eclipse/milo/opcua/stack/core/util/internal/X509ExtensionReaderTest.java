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

import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.bitString;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.explicit;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.implicit;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.integer;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.objectIdentifier;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.octetString;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.sequence;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.set;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.time;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.utf8String;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.internal.X509ExtensionReader.GeneralName;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@NullMarked
class X509ExtensionReaderTest {

  private static final byte[] SUBJECT_ALT_NAMES =
      sequence(
          explicit(0, utf8String("otherName")),
          implicit(1, "ops@example.com".getBytes()),
          // A length of four bytes, which is negative as an int if the first byte is damaged.
          HexFormat.of().parseHex("82" + "8400000003" + "706c63"),
          explicit(4, sequence(set(sequence(objectIdentifier("2.5.4.3"), utf8String("plc"))))),
          implicit(6, "urn:plc".getBytes()),
          implicit(7, new byte[] {10, 0, 0, 5}),
          implicit(8, new byte[] {0x2A, (byte) 0x86, 0x48}));

  private static final byte[] AUTHORITY_KEY_IDENTIFIER =
      sequence(explicit(1, explicit(4, sequence())), implicit(0, new byte[20]));

  private static final byte[] SUBJECT_KEY_IDENTIFIER = octetString(new byte[20]);

  private static KeyPair keyPair;

  @BeforeAll
  static void generateKeyPair() throws Exception {
    keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
  }

  // The extensions come from a peer's certificate, and the callers expect no exception from reading
  // them. Every length in here can point past the end of the input or be negative once a byte is
  // damaged.
  @Test
  void damagedExtensionsAreReadWithoutAnException() throws Exception {
    damageEveryByte(
        "2.5.29.17",
        SUBJECT_ALT_NAMES,
        certificate -> {
          X509ExtensionReader.subjectAltNames(certificate).forEach(GeneralName::value);
          X509ExtensionReader.mayHaveUri(certificate);
        });

    damageEveryByte(
        "2.5.29.35", AUTHORITY_KEY_IDENTIFIER, X509ExtensionReader::authorityKeyIdentifier);

    damageEveryByte("2.5.29.14", SUBJECT_KEY_IDENTIFIER, X509ExtensionReader::subjectKeyIdentifier);
  }

  // Reading the whole extension at once, as the JDK and Bouncy Castle do, loses the application URI
  // and the host names of a certificate because of a name that OPC UA does not use.
  @Test
  void damagedNameDoesNotHideTheOthers() throws Exception {
    byte[] damagedOtherName = HexFormat.of().parseHex("a002ffff");

    X509Certificate certificate =
        certificate(
            "2.5.29.17",
            sequence(
                damagedOtherName,
                implicit(6, "urn:plc".getBytes()),
                implicit(2, "plc".getBytes()),
                implicit(7, new byte[] {10, 0, 0, 5})));

    assertEquals(Optional.of("urn:plc"), CertificateUtil.getSanUri(certificate));
    assertEquals(List.of("plc"), CertificateUtil.getSanDnsNames(certificate));
    assertEquals(List.of("10.0.0.5"), CertificateUtil.getSanIpAddresses(certificate));
  }

  private static void damageEveryByte(String oid, byte[] value, Consumer<X509Certificate> read)
      throws Exception {

    for (int i = 0; i < value.length; i++) {
      X509Certificate shortened = certificate(oid, Arrays.copyOf(value, i));
      assertDoesNotThrow(() -> read.accept(shortened), "shortened to " + i);

      for (int b = 0; b < 256; b++) {
        byte[] damagedValue = value.clone();
        damagedValue[i] = (byte) b;

        X509Certificate damaged = certificate(oid, damagedValue);
        assertDoesNotThrow(() -> read.accept(damaged), "byte " + i + " set to " + b);
      }
    }
  }

  /** Returns a certificate with this extension. Its signature is not valid. */
  private static X509Certificate certificate(String oid, byte[] value) throws Exception {
    byte[] algorithm = sequence(objectIdentifier("1.3.101.112"));
    byte[] name = sequence(set(sequence(objectIdentifier("2.5.4.3"), utf8String("plc"))));
    byte[] validity = sequence(time(Instant.EPOCH), time(Instant.EPOCH));
    byte[] extensions = sequence(sequence(objectIdentifier(oid), octetString(value)));

    byte[] tbsCertificate =
        sequence(
            explicit(0, integer(BigInteger.TWO)),
            integer(BigInteger.ONE),
            algorithm,
            name,
            validity,
            name,
            keyPair.getPublic().getEncoded(),
            explicit(3, extensions));

    byte[] certificate = sequence(tbsCertificate, algorithm, bitString(new byte[64]));

    return CertificateUtil.decodeCertificate(certificate);
  }
}
