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

import static java.util.Objects.requireNonNullElse;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.util.internal.BouncyCastle;
import org.eclipse.milo.opcua.stack.core.util.internal.X509Encoder;
import org.eclipse.milo.opcua.stack.core.util.internal.X509Encoder.NameAttribute;
import org.jspecify.annotations.Nullable;

/**
 * Generates key pairs, and self-signed certificates with the extensions that OPC UA asks for.
 *
 * <p>The extensions are fixed. To change them, extend {@code BouncyCastleCertificateGenerator} from
 * the module {@code milo-bouncycastle}.
 */
public final class SelfSignedCertificateGenerator implements CertificateGenerator {

  private final Set<CertificateKeyUsage> keyUsage;
  private final List<String> extendedKeyUsage;

  /** Create a generator for RSA application instance certificates. */
  public SelfSignedCertificateGenerator() {
    this(
        EnumSet.of(
            CertificateKeyUsage.DIGITAL_SIGNATURE,
            CertificateKeyUsage.NON_REPUDIATION,
            CertificateKeyUsage.KEY_ENCIPHERMENT,
            CertificateKeyUsage.DATA_ENCIPHERMENT,
            CertificateKeyUsage.KEY_CERT_SIGN),
        List.of(X509Encoder.CLIENT_AUTH, X509Encoder.SERVER_AUTH));
  }

  /** An empty {@code keyUsage} or {@code extendedKeyUsage} leaves out that extension. */
  private SelfSignedCertificateGenerator(
      Set<CertificateKeyUsage> keyUsage, List<String> extendedKeyUsage) {
    this.keyUsage = keyUsage;
    this.extendedKeyUsage = extendedKeyUsage;
  }

  /**
   * Generate an RSA {@link KeyPair} of bit length {@code length}.
   *
   * @param length the length, in bits, of the key to generate.
   * @return a {@link KeyPair} of bit length {@code length}.
   * @throws NoSuchAlgorithmException if no {@link Provider} supports RSA KeyPair generation.
   */
  public static KeyPair generateRsaKeyPair(int length) throws NoSuchAlgorithmException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(length, new SecureRandom());

    return generator.generateKeyPair();
  }

  /**
   * Generate an EC {@link KeyPair} of bit length {@code length}.
   *
   * @param length the length, in bits, of the key to generate.
   * @return a {@link KeyPair} of bit length {@code length}.
   * @throws NoSuchAlgorithmException if no {@link Provider} supports EC KeyPair generation.
   */
  public static KeyPair generateEcKeyPair(int length) throws NoSuchAlgorithmException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(length, new SecureRandom());

    return generator.generateKeyPair();
  }

  /**
   * Generate an EC {@link KeyPair} for the named curve {@code curveName}.
   *
   * @param curveName the standard curve name, e.g. {@code secp256r1}.
   * @return a {@link KeyPair} for {@code curveName}.
   * @throws GeneralSecurityException if no provider supports EC generation for {@code curveName}.
   */
  public static KeyPair generateEcKeyPair(String curveName) throws GeneralSecurityException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec(curveName), new SecureRandom());

    return generator.generateKeyPair();
  }

  /**
   * Generate a NIST P-256 EC {@link KeyPair}.
   *
   * @return a NIST P-256 {@link KeyPair}.
   * @throws GeneralSecurityException if no provider supports NIST P-256 generation.
   */
  public static KeyPair generateNistP256KeyPair() throws GeneralSecurityException {
    return generateEcKeyPair("secp256r1");
  }

  /**
   * Generate a NIST P-384 EC {@link KeyPair}.
   *
   * @return a NIST P-384 {@link KeyPair}.
   * @throws GeneralSecurityException if no provider supports NIST P-384 generation.
   */
  public static KeyPair generateNistP384KeyPair() throws GeneralSecurityException {
    return generateEcKeyPair("secp384r1");
  }

  /**
   * Generate a Brainpool P-256r1 EC {@link KeyPair}, which needs {@code milo-bouncycastle}.
   *
   * @return a Brainpool P-256r1 {@link KeyPair}.
   * @throws GeneralSecurityException if Bouncy Castle is not on the class path.
   */
  public static KeyPair generateBrainpoolP256r1KeyPair() throws GeneralSecurityException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", BouncyCastle.requireProvider());
    generator.initialize(new ECGenParameterSpec("brainpoolP256r1"), new SecureRandom());

    return generator.generateKeyPair();
  }

  /**
   * Generate a Brainpool P-384r1 EC {@link KeyPair}, which needs {@code milo-bouncycastle}.
   *
   * @return a Brainpool P-384r1 {@link KeyPair}.
   * @throws GeneralSecurityException if Bouncy Castle is not on the class path.
   */
  public static KeyPair generateBrainpoolP384r1KeyPair() throws GeneralSecurityException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", BouncyCastle.requireProvider());
    generator.initialize(new ECGenParameterSpec("brainpoolP384r1"), new SecureRandom());

    return generator.generateKeyPair();
  }

  /**
   * Generate an Ed25519 {@link KeyPair}.
   *
   * @return an Ed25519 {@link KeyPair}.
   * @throws NoSuchAlgorithmException if no provider supports Ed25519 generation.
   */
  public static KeyPair generateEd25519KeyPair() throws NoSuchAlgorithmException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");

    return generator.generateKeyPair();
  }

  /**
   * Generate an Ed448 {@link KeyPair}.
   *
   * @return an Ed448 {@link KeyPair}.
   * @throws NoSuchAlgorithmException if no provider supports Ed448 generation.
   */
  public static KeyPair generateEd448KeyPair() throws NoSuchAlgorithmException {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed448");

    return generator.generateKeyPair();
  }

  /**
   * Create a generator for ECC and Edwards-curve application instance certificates.
   *
   * <p>The generated certificates include only the ECC/Edwards application-certificate KeyUsage
   * bits required by OPC UA Part 6 for self-signed certificates: {@code digitalSignature} and
   * {@code keyCertSign}. ExtendedKeyUsage is omitted.
   *
   * @return a generator for ECC and Edwards-curve application instance certificates.
   */
  public static SelfSignedCertificateGenerator eccApplicationCertificateGenerator() {
    // OPC 10000-6, 6.2.2 makes serverAuth/clientAuth ExtendedKeyUsage optional for ECC
    // profiles, so omit the RSA/default EKU extension:
    // https://reference.opcfoundation.org/specs/OPC-10000-6/6.2.2/
    return new SelfSignedCertificateGenerator(
        EnumSet.of(CertificateKeyUsage.DIGITAL_SIGNATURE, CertificateKeyUsage.KEY_CERT_SIGN),
        List.of());
  }

  /** Create a generator for HTTPS certificates, which omit KeyUsage and ExtendedKeyUsage. */
  static SelfSignedCertificateGenerator httpsCertificateGenerator() {
    return new SelfSignedCertificateGenerator(Set.of(), List.of());
  }

  /**
   * {@inheritDoc}
   *
   * @throws NoSuchAlgorithmException if {@code signatureAlgorithm} is not one that Milo can name in
   *     a certificate: RSA (PKCS #1) with SHA-1 or SHA-2, ECDSA with SHA-2, Ed25519 and Ed448.
   */
  @Override
  public X509Certificate generateSelfSigned(
      KeyPair keyPair,
      Date notBefore,
      Date notAfter,
      String commonName,
      String organization,
      @Nullable String organizationalUnit,
      @Nullable String localityName,
      @Nullable String stateName,
      @Nullable String countryCode,
      @Nullable String applicationUri,
      List<String> dnsNames,
      List<String> ipAddresses,
      String signatureAlgorithm)
      throws Exception {

    if (!X509Encoder.supportsSignatureAlgorithm(signatureAlgorithm)) {
      throw new NoSuchAlgorithmException(
          "unsupported signature algorithm: "
              + signatureAlgorithm
              + "; BouncyCastleCertificateGenerator from org.eclipse.milo:milo-bouncycastle"
              + " supports more");
    }

    // Common Name and Organization are required attributes.
    Map<NameAttribute, String> name = new LinkedHashMap<>();
    name.put(NameAttribute.COMMON_NAME, requireNonNullElse(commonName, "not configured"));
    name.put(NameAttribute.ORGANIZATION, requireNonNullElse(organization, "not configured"));

    putIfNotEmpty(name, NameAttribute.ORGANIZATIONAL_UNIT, organizationalUnit);
    putIfNotEmpty(name, NameAttribute.LOCALITY, localityName);
    putIfNotEmpty(name, NameAttribute.STATE, stateName);
    putIfNotEmpty(name, NameAttribute.COUNTRY, countryCode);

    List<byte[]> subjectAltNames = new ArrayList<>();
    if (applicationUri != null && !applicationUri.isBlank()) {
      subjectAltNames.add(X509Encoder.uri(applicationUri));
    }
    dnsNames.stream().distinct().map(X509Encoder::dnsName).forEach(subjectAltNames::add);
    ipAddresses.stream().distinct().map(X509Encoder::ipAddress).forEach(subjectAltNames::add);

    List<byte[]> extensions = new ArrayList<>();
    extensions.add(X509Encoder.authorityKeyIdentifier(keyPair.getPublic()));
    extensions.add(X509Encoder.basicConstraintsNotCa(false));
    if (!keyUsage.isEmpty()) {
      extensions.add(X509Encoder.keyUsage(false, keyUsage));
    }
    if (!extendedKeyUsage.isEmpty()) {
      extensions.add(X509Encoder.extendedKeyUsage(extendedKeyUsage));
    }
    if (!subjectAltNames.isEmpty()) {
      extensions.add(X509Encoder.subjectAltName(subjectAltNames));
    }
    extensions.add(X509Encoder.subjectKeyIdentifier(keyPair.getPublic()));

    // Using the current timestamp as the certificate serial number
    BigInteger serialNumber = BigInteger.valueOf(System.currentTimeMillis());

    // Not Date.toInstant(), which a java.sql.Date does not support.
    byte[] certificate =
        X509Encoder.selfSignedCertificate(
            X509Encoder.name(name),
            serialNumber,
            Instant.ofEpochMilli(notBefore.getTime()),
            Instant.ofEpochMilli(notAfter.getTime()),
            extensions,
            keyPair,
            signatureAlgorithm);

    return CertificateUtil.decodeCertificate(certificate);
  }

  private static void putIfNotEmpty(
      Map<NameAttribute, String> name, NameAttribute attribute, @Nullable String value) {

    if (value != null && !value.isEmpty()) {
      name.put(attribute, value);
    }
  }
}
