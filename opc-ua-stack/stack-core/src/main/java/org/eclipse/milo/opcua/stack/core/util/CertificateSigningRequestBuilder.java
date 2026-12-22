/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import javax.security.auth.x500.X500Principal;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.util.internal.X509Encoder;
import org.jspecify.annotations.NullMarked;

/**
 * Builds a PKCS #10 certificate signing request for an OPC UA application instance certificate.
 *
 * <pre>{@code
 * ByteString csr =
 *     new CertificateSigningRequestBuilder(keyPair, new X500Principal("CN=App"), "urn:host:app")
 *         .addDnsName("host")
 *         .build();
 * }</pre>
 *
 * <p>The key determines what the request asks for, unless a setter overrides it:
 *
 * <ul>
 *   <li>An RSA key: the key usages {@code digitalSignature}, {@code nonRepudiation}, {@code
 *       keyEncipherment} and {@code dataEncipherment}, and the extended key usages {@code
 *       clientAuth} and {@code serverAuth}. The request is signed with SHA256withRSA.
 *   <li>An EC, Ed25519 or Ed448 key: only the key usage {@code digitalSignature}. The request is
 *       signed with SHA256withECDSA or SHA384withECDSA, depending on the curve, or with the
 *       algorithm of the Edwards curve.
 * </ul>
 *
 * <p>Builder instances are mutable and not thread-safe.
 */
@NullMarked
public final class CertificateSigningRequestBuilder {

  private final KeyPair keyPair;
  private final X500Principal subject;
  private final List<byte[]> subjectAltNames;

  private Set<CertificateKeyUsage> keyUsage;
  private List<String> extendedKeyUsage;
  private String signatureAlgorithm;

  /**
   * Create a builder for a request that is signed with the private key of {@code keyPair}.
   *
   * <p>An {@link X500Principal} made from text has the attributes in reverse, as RFC 2253 requires:
   * {@code CN=App,O=Org} starts with the organization. To choose the order, or to keep the exact
   * bytes of a name, make it from the encoded name.
   *
   * @param keyPair the key pair to request a certificate for.
   * @param subject the subject to request.
   * @param applicationUri the application URI to request in the SubjectAltName extension.
   * @throws IllegalArgumentException if {@code applicationUri} is blank or is not ASCII, to which
   *     RFC 5280 limits it.
   */
  public CertificateSigningRequestBuilder(
      KeyPair keyPair, X500Principal subject, String applicationUri) {

    this(keyPair, subject, List.of(X509Encoder.uri(requireAscii(applicationUri))));

    if (applicationUri.isBlank()) {
      throw new IllegalArgumentException("application URI is blank");
    }
  }

  /**
   * Create a builder with the encoded names from the SubjectAltName extension of a certificate.
   *
   * @see CertificateUtil#generateCsr(KeyPair, X509Certificate)
   */
  CertificateSigningRequestBuilder(
      KeyPair keyPair, X500Principal subject, List<byte[]> subjectAltNames) {

    this.keyPair = keyPair;
    this.subject = subject;
    this.subjectAltNames = new ArrayList<>(subjectAltNames);

    signatureAlgorithm =
        SelfSignedCertificateBuilder.defaultSignatureAlgorithm(keyPair.getPublic());

    if (signatureAlgorithm.equals(SelfSignedCertificateBuilder.SA_SHA256_RSA)) {
      keyUsage =
          EnumSet.of(
              CertificateKeyUsage.DIGITAL_SIGNATURE,
              CertificateKeyUsage.NON_REPUDIATION,
              CertificateKeyUsage.KEY_ENCIPHERMENT,
              CertificateKeyUsage.DATA_ENCIPHERMENT);
      extendedKeyUsage = List.of(X509Encoder.CLIENT_AUTH, X509Encoder.SERVER_AUTH);
    } else {
      keyUsage = EnumSet.of(CertificateKeyUsage.DIGITAL_SIGNATURE);
      extendedKeyUsage = List.of();
    }
  }

  /**
   * Add a DNS name to request in the SubjectAltName extension.
   *
   * @param dnsName the DNS name to add. An internationalized name has to be in its ASCII form, see
   *     {@link java.net.IDN#toASCII(String)}.
   * @return this builder.
   * @throws IllegalArgumentException if {@code dnsName} is not ASCII, to which RFC 5280 limits it.
   */
  public CertificateSigningRequestBuilder addDnsName(String dnsName) {
    subjectAltNames.add(X509Encoder.dnsName(requireAscii(dnsName)));
    return this;
  }

  /**
   * Add an IP address to request in the SubjectAltName extension.
   *
   * @param ipAddress the textual IPv4 or IPv6 address to add.
   * @return this builder.
   * @throws IllegalArgumentException if {@code ipAddress} is not an IP address.
   */
  public CertificateSigningRequestBuilder addIpAddress(String ipAddress) {
    subjectAltNames.add(X509Encoder.ipAddress(ipAddress));
    return this;
  }

  /**
   * Override the key usages to request. The builder does not check whether they fit the key or go
   * together.
   *
   * @param keyUsage the key usages, or an empty set to leave out the KeyUsage extension.
   * @return this builder.
   */
  public CertificateSigningRequestBuilder setKeyUsage(Set<CertificateKeyUsage> keyUsage) {
    this.keyUsage = Set.copyOf(keyUsage);
    return this;
  }

  /**
   * Override the extended key usages to request.
   *
   * @param extendedKeyUsage the object identifiers of the purposes, such as {@code
   *     1.3.6.1.5.5.7.3.1} for serverAuth and {@code 1.3.6.1.5.5.7.3.2} for clientAuth, or an empty
   *     list to leave out the ExtendedKeyUsage extension.
   * @return this builder.
   * @see X509Certificate#getExtendedKeyUsage()
   */
  public CertificateSigningRequestBuilder setExtendedKeyUsage(List<String> extendedKeyUsage) {
    this.extendedKeyUsage = List.copyOf(extendedKeyUsage);
    return this;
  }

  /**
   * Override the algorithm that signs the request. The CA uses its own algorithm to sign the
   * certificate.
   *
   * @param signatureAlgorithm the JCA name of the algorithm, for example {@code SHA384withRSA}. RSA
   *     works with SHA-1, SHA-256, SHA-384 and SHA-512, and ECDSA with all of these but SHA-1.
   *     {@code Ed25519} and {@code Ed448} fit only their own keys.
   * @return this builder.
   */
  public CertificateSigningRequestBuilder setSignatureAlgorithm(String signatureAlgorithm) {
    this.signatureAlgorithm = signatureAlgorithm;
    return this;
  }

  /**
   * Build and sign the request.
   *
   * @return the DER-encoded request.
   * @throws GeneralSecurityException if the signature algorithm is not supported or does not fit
   *     the key.
   * @throws IllegalArgumentException if an extended key usage is not an object identifier.
   */
  public ByteString build() throws GeneralSecurityException {
    List<byte[]> extensions = new ArrayList<>();
    if (!subjectAltNames.isEmpty()) {
      extensions.add(X509Encoder.subjectAltName(subjectAltNames));
    }
    if (!keyUsage.isEmpty()) {
      extensions.add(X509Encoder.keyUsage(true, keyUsage));
    }
    if (!extendedKeyUsage.isEmpty()) {
      extensions.add(X509Encoder.extendedKeyUsage(extendedKeyUsage));
    }
    extensions.add(X509Encoder.basicConstraintsNotCa(true));

    byte[] request =
        X509Encoder.certificationRequest(
            subject.getEncoded(), extensions, keyPair, signatureAlgorithm);

    return ByteString.of(request);
  }

  private static String requireAscii(String name) {
    if (!StandardCharsets.US_ASCII.newEncoder().canEncode(name)) {
      throw new IllegalArgumentException("not ASCII: " + name);
    }

    return name;
  }
}
