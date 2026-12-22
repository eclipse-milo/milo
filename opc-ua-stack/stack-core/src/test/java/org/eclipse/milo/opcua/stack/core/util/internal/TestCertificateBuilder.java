/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util.internal;

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.bitString;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.bool;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.explicit;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.implicit;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.integer;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.nullValue;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.objectIdentifier;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.octetString;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.sequence;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.time;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.EdECKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.util.CertificateKeyUsage;
import org.eclipse.milo.opcua.stack.core.util.internal.X509Encoder.NameAttribute;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Builds X.509 certificates that Milo itself does not make but has to deal with: those of a CA,
 * those that a CA issued, and those with unusual or missing extensions.
 *
 * <p>Every certificate has BasicConstraints and both key identifiers. It has the other extensions
 * only if they are set. It is valid from yesterday on, for about three years.
 *
 * <p>The builder does without Bouncy Castle, so that the tests that use it run without it too.
 */
@NullMarked
public final class TestCertificateBuilder {

  private final KeyPair keyPair;
  private final @Nullable X509Certificate issuer;
  private final PrivateKey issuerKey;

  private final Map<NameAttribute, String> subject = new EnumMap<>(NameAttribute.class);
  private final List<byte[]> subjectAltNames = new ArrayList<>();
  private final List<byte[]> distributionPoints = new ArrayList<>();
  private final List<byte[]> usages = new ArrayList<>();

  private Instant notBefore = Instant.now().minus(1, ChronoUnit.DAYS);
  private Instant notAfter = Instant.now().plus(3 * 365, ChronoUnit.DAYS);

  private boolean ca = false;
  private int pathLength = -1;

  private byte @Nullable [] authorityKeyIdentifier;
  private String signatureAlgorithm;
  private @Nullable Provider provider;

  private TestCertificateBuilder(
      KeyPair keyPair, @Nullable X509Certificate issuer, PrivateKey issuerKey) {

    this.keyPair = keyPair;
    this.issuer = issuer;
    this.issuerKey = issuerKey;

    subject.put(NameAttribute.COMMON_NAME, "Test Certificate");
    signatureAlgorithm = signatureAlgorithm(issuerKey);
  }

  /** Starts a certificate that is signed with its own key. */
  public static TestCertificateBuilder selfSigned(KeyPair keyPair) {
    return new TestCertificateBuilder(keyPair, null, keyPair.getPrivate());
  }

  /** Starts a certificate for {@code keyPair} that {@code issuer} signs with {@code issuerKey}. */
  public static TestCertificateBuilder issued(
      KeyPair keyPair, X509Certificate issuer, PrivateKey issuerKey) {

    return new TestCertificateBuilder(keyPair, issuer, issuerKey);
  }

  public TestCertificateBuilder setCommonName(String commonName) {
    subject.put(NameAttribute.COMMON_NAME, commonName);
    return this;
  }

  public TestCertificateBuilder setOrganization(String organization) {
    subject.put(NameAttribute.ORGANIZATION, organization);
    return this;
  }

  public TestCertificateBuilder setValidity(Date notBefore, Date notAfter) {
    this.notBefore = notBefore.toInstant();
    this.notAfter = notAfter.toInstant();
    return this;
  }

  /** Adds {@code applicationUri} as it is, even if it is empty or no URI. */
  public TestCertificateBuilder setApplicationUri(String applicationUri) {
    subjectAltNames.add(X509Encoder.uri(applicationUri));
    return this;
  }

  public TestCertificateBuilder addDnsName(String dnsName) {
    subjectAltNames.add(X509Encoder.dnsName(dnsName));
    return this;
  }

  public TestCertificateBuilder addIpAddress(String ipAddress) {
    subjectAltNames.add(X509Encoder.ipAddress(ipAddress));
    return this;
  }

  /** Adds a name that is already encoded, even if it is malformed. */
  public TestCertificateBuilder addSubjectAltName(byte[] encoded) {
    subjectAltNames.add(encoded);
    return this;
  }

  /** Makes the subject a CA. {@link #setKeyUsage} has to allow it to sign certificates and CRLs. */
  public TestCertificateBuilder setCa() {
    ca = true;
    return this;
  }

  /**
   * Makes the subject a CA with at most {@code pathLength} CAs between it and an end entity.
   *
   * @see #setCa()
   */
  public TestCertificateBuilder setCa(int pathLength) {
    this.pathLength = pathLength;
    return setCa();
  }

  public TestCertificateBuilder setKeyUsage(CertificateKeyUsage... usages) {
    this.usages.add(X509Encoder.keyUsage(true, Set.of(usages)));
    return this;
  }

  /** Sets the key usage and marks it as not critical, as Milo does in its own certificates. */
  public TestCertificateBuilder setNonCriticalKeyUsage(CertificateKeyUsage... usages) {
    this.usages.add(X509Encoder.keyUsage(false, Set.of(usages)));
    return this;
  }

  /**
   * @param purposes object identifiers, such as {@link X509Encoder#SERVER_AUTH}.
   */
  public TestCertificateBuilder setExtendedKeyUsage(String... purposes) {
    usages.add(X509Encoder.extendedKeyUsage(List.of(purposes)));
    return this;
  }

  /** Adds a URI from which the CRL of the issuer can be downloaded. */
  public TestCertificateBuilder addCrlDistributionPoint(String uri) {
    // The two [0] are the "distributionPoint" of a DistributionPoint and its "fullName".
    distributionPoints.add(sequence(explicit(0, explicit(0, X509Encoder.uri(uri)))));
    return this;
  }

  /** Makes the authority key identifier name {@code key} instead of the key that signs. */
  public TestCertificateBuilder setAuthorityKey(PublicKey key) throws GeneralSecurityException {
    authorityKeyIdentifier = X509Encoder.authorityKeyIdentifier(key);
    return this;
  }

  /** Sets the signature algorithm. The default uses SHA-256 or is that of the Edwards curve. */
  public TestCertificateBuilder setSignatureAlgorithm(String signatureAlgorithm) {
    this.signatureAlgorithm = signatureAlgorithm;
    return this;
  }

  /** Sets the provider to sign with. A Brainpool key needs Bouncy Castle. */
  public TestCertificateBuilder setProvider(Provider provider) {
    this.provider = provider;
    return this;
  }

  public X509Certificate build() throws GeneralSecurityException {
    byte[] subjectName = X509Encoder.name(subject);
    byte[] issuerName =
        issuer != null ? issuer.getSubjectX500Principal().getEncoded() : subjectName;

    byte[] version3 = integer(BigInteger.TWO);

    byte[] tbsCertificate =
        sequence(
            explicit(0, version3),
            integer(new BigInteger(64, new SecureRandom())),
            algorithmIdentifier(signatureAlgorithm),
            issuerName,
            sequence(time(notBefore), time(notAfter)),
            subjectName,
            keyPair.getPublic().getEncoded(),
            explicit(3, sequence(extensions().toArray(byte[][]::new))));

    byte[] certificate = signed(tbsCertificate, issuerKey, signatureAlgorithm, provider);

    return (X509Certificate)
        CertificateFactory.getInstance("X.509")
            .generateCertificate(new ByteArrayInputStream(certificate));
  }

  private List<byte[]> extensions() throws GeneralSecurityException {
    var extensions = new ArrayList<byte[]>();

    extensions.add(ca ? basicConstraintsCa() : X509Encoder.basicConstraintsNotCa(true));
    extensions.addAll(usages);

    if (!subjectAltNames.isEmpty()) {
      extensions.add(X509Encoder.subjectAltName(subjectAltNames));
    }

    if (!distributionPoints.isEmpty()) {
      byte[] value = sequence(distributionPoints.toArray(byte[][]::new));
      extensions.add(sequence(objectIdentifier("2.5.29.31"), octetString(value)));
    }

    extensions.add(X509Encoder.subjectKeyIdentifier(keyPair.getPublic()));

    if (authorityKeyIdentifier != null) {
      extensions.add(authorityKeyIdentifier);
    } else if (issuer != null) {
      extensions.add(authorityKeyIdentifier(issuer));
    } else {
      extensions.add(X509Encoder.authorityKeyIdentifier(keyPair.getPublic()));
    }

    return extensions;
  }

  private byte[] basicConstraintsCa() {
    byte[] value =
        pathLength >= 0
            ? sequence(bool(true), integer(BigInteger.valueOf(pathLength)))
            : sequence(bool(true));

    return sequence(objectIdentifier("2.5.29.19"), bool(true), octetString(value));
  }

  /**
   * Returns an AuthorityKeyIdentifier extension that names the key of {@code issuer} in both ways
   * there are: by its identifier, and by the name and serial number of the certificate it is in.
   */
  static byte[] authorityKeyIdentifier(X509Certificate issuer) {
    byte[] keyIdentifier = requireNonNull(X509ExtensionReader.subjectKeyIdentifier(issuer));
    byte[] directoryName = explicit(4, issuer.getIssuerX500Principal().getEncoded());

    byte[] value =
        sequence(
            implicit(0, keyIdentifier),
            explicit(1, directoryName),
            implicit(2, issuer.getSerialNumber().toByteArray()));

    return sequence(objectIdentifier("2.5.29.35"), octetString(value));
  }

  /** Returns the signature algorithm to use with {@code key} by default. */
  static String signatureAlgorithm(PrivateKey key) {
    if (key instanceof EdECKey edwardsKey) {
      return edwardsKey.getParams().getName();
    }

    return switch (key.getAlgorithm()) {
      case "RSA" -> "SHA256withRSA";
      case "EC" -> "SHA256withECDSA";
      case "DSA" -> "SHA256withDSA";
      default -> throw new IllegalArgumentException(key.getAlgorithm());
    };
  }

  static byte[] algorithmIdentifier(String signatureAlgorithm) {
    return switch (signatureAlgorithm) {
      case "SHA256withRSA" -> sequence(objectIdentifier("1.2.840.113549.1.1.11"), nullValue());
      case "SHA256withECDSA" -> sequence(objectIdentifier("1.2.840.10045.4.3.2"));
      case "SHA384withECDSA" -> sequence(objectIdentifier("1.2.840.10045.4.3.3"));
      case "SHA256withDSA" -> sequence(objectIdentifier("2.16.840.1.101.3.4.3.2"));
      case "Ed25519" -> sequence(objectIdentifier("1.3.101.112"));
      case "Ed448" -> sequence(objectIdentifier("1.3.101.113"));
      default -> throw new IllegalArgumentException(signatureAlgorithm);
    };
  }

  /** Signs {@code content} and returns it together with the algorithm and the signature. */
  static byte[] signed(
      byte[] content, PrivateKey key, String signatureAlgorithm, @Nullable Provider provider)
      throws GeneralSecurityException {

    Signature signature =
        provider != null
            ? Signature.getInstance(signatureAlgorithm, provider)
            : Signature.getInstance(signatureAlgorithm);

    signature.initSign(key);
    signature.update(content);

    return sequence(content, algorithmIdentifier(signatureAlgorithm), bitString(signature.sign()));
  }
}
