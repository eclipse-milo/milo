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

import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.explicit;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.integer;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.objectIdentifier;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.octetString;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.sequence;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.time;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import org.jspecify.annotations.NullMarked;

/** Builds X.509 CRLs for tests that need real, decodable CRL bytes. */
@NullMarked
public final class CrlTestUtil {

  private CrlTestUtil() {}

  /**
   * Generate a CRL issued by {@code issuer} that revokes {@code revoked}.
   *
   * @param issuer the issuing certificate.
   * @param issuerKey the private key matching {@code issuer}.
   * @param revoked the certificates to list as revoked; may be empty.
   * @return a signed {@link X509CRL}.
   * @throws Exception if building or signing the CRL fails.
   */
  public static X509CRL generateCrl(
      X509Certificate issuer, PrivateKey issuerKey, X509Certificate... revoked) throws Exception {

    return generateCrl(
        issuer, issuerKey, new Date(), new Date(System.currentTimeMillis() + 60_000), revoked);
  }

  /**
   * Generate a CRL issued by {@code issuer} with an explicit validity window.
   *
   * <p>Use this to produce CRLs that are expired or not yet valid. The JDK's PKIX revocation
   * checker allows 15 minutes of clock skew, so offset the window by more than that.
   *
   * @param issuer the issuing certificate.
   * @param issuerKey the private key matching {@code issuer}.
   * @param thisUpdate the CRL's thisUpdate time.
   * @param nextUpdate the CRL's nextUpdate time.
   * @param revoked the certificates to list as revoked; may be empty.
   * @return a signed {@link X509CRL}.
   * @throws Exception if building or signing the CRL fails.
   */
  public static X509CRL generateCrl(
      X509Certificate issuer,
      PrivateKey issuerKey,
      Date thisUpdate,
      Date nextUpdate,
      X509Certificate... revoked)
      throws Exception {

    byte[] version2 = integer(BigInteger.ONE);
    byte[] issuerName = issuer.getSubjectX500Principal().getEncoded();
    String signatureAlgorithm = TestCertificateBuilder.signatureAlgorithm(issuerKey);

    var elements = new ArrayList<byte[]>();
    elements.add(version2);
    elements.add(TestCertificateBuilder.algorithmIdentifier(signatureAlgorithm));
    elements.add(issuerName);
    elements.add(time(thisUpdate.toInstant()));
    elements.add(time(nextUpdate.toInstant()));

    if (revoked.length > 0) {
      elements.add(revokedCertificates(revoked));
    }

    // Real CAs identify their signing key on the CRL, and PKIX uses it to choose a signer when
    // more than one certificate carries the issuer name.
    byte[] crlNumber =
        sequence(objectIdentifier("2.5.29.20"), octetString(integer(BigInteger.ONE)));
    elements.add(
        explicit(0, sequence(TestCertificateBuilder.authorityKeyIdentifier(issuer), crlNumber)));

    byte[] tbsCertList = sequence(elements.toArray(byte[][]::new));
    byte[] crl = TestCertificateBuilder.signed(tbsCertList, issuerKey, signatureAlgorithm, null);

    return (X509CRL)
        CertificateFactory.getInstance("X.509").generateCRL(new ByteArrayInputStream(crl));
  }

  private static byte[] revokedCertificates(X509Certificate... revoked) {
    Instant aMinuteAgo = Instant.now().minusSeconds(60);

    var entries = new ArrayList<byte[]>();
    for (X509Certificate certificate : revoked) {
      entries.add(sequence(integer(certificate.getSerialNumber()), time(aMinuteAgo)));
    }

    return sequence(entries.toArray(byte[][]::new));
  }
}
