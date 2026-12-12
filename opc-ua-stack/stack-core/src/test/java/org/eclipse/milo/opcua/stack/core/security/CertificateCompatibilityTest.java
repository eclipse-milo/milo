/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.security;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.util.Optional;
import java.util.stream.Stream;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.validation.CaSignedCertificateBuilder;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@NullMarked
class CertificateCompatibilityTest {

  private static final class Certificates {
    private static final KeyPair RSA_KEY_PAIR;
    private static final X509Certificate RSA_SHA256;
    private static final X509Certificate RSA_SHA1;
    private static final KeyPair NIST_P256_KEY_PAIR;
    private static final X509Certificate NIST_P256;
    private static final X509Certificate NIST_P256_NO_DIGITAL_SIGNATURE;
    private static final X509Certificate NIST_P256_NO_KEY_CERT_SIGN;
    private static final X509Certificate NIST_P256_EXTRA_KEY_USAGE;
    private static final X509Certificate NIST_P384;
    private static final X509Certificate BRAINPOOL_P256;
    private static final X509Certificate BRAINPOOL_P384;
    private static final X509Certificate ED25519;
    private static final X509Certificate ED448;
    private static final X509Certificate X25519;
    private static final X509Certificate X448;
    private static final X509Certificate DSA;

    static {
      try {
        RSA_KEY_PAIR = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
        RSA_SHA256 = buildRsaCertificate(RSA_KEY_PAIR, SelfSignedCertificateBuilder.SA_SHA256_RSA);
        RSA_SHA1 = buildRsaCertificate(RSA_KEY_PAIR, SelfSignedCertificateBuilder.SA_SHA1_RSA);

        NIST_P256_KEY_PAIR = SelfSignedCertificateGenerator.generateNistP256KeyPair();
        NIST_P256 = buildEccApplicationCertificate(NIST_P256_KEY_PAIR);
        NIST_P256_NO_DIGITAL_SIGNATURE =
            buildEccApplicationCertificate(
                NIST_P256_KEY_PAIR, new KeyUsageCertificateGenerator(KeyUsage.keyCertSign));
        NIST_P256_NO_KEY_CERT_SIGN =
            buildEccApplicationCertificate(
                NIST_P256_KEY_PAIR, new KeyUsageCertificateGenerator(KeyUsage.digitalSignature));
        NIST_P256_EXTRA_KEY_USAGE =
            new SelfSignedCertificateBuilder(NIST_P256_KEY_PAIR)
                .setApplicationUri("urn:eclipse:milo:test")
                .addDnsName("localhost")
                .build();

        NIST_P384 =
            buildEccApplicationCertificate(
                SelfSignedCertificateGenerator.generateNistP384KeyPair());
        BRAINPOOL_P256 =
            buildEccApplicationCertificate(
                SelfSignedCertificateGenerator.generateBrainpoolP256r1KeyPair());
        BRAINPOOL_P384 =
            buildEccApplicationCertificate(
                SelfSignedCertificateGenerator.generateBrainpoolP384r1KeyPair());

        KeyPair ed25519KeyPair = SelfSignedCertificateGenerator.generateEd25519KeyPair();
        ED25519 = buildEccApplicationCertificate(ed25519KeyPair);
        X25519 = buildX25519Certificate(ed25519KeyPair, ED25519);

        KeyPair ed448KeyPair = SelfSignedCertificateGenerator.generateEd448KeyPair();
        ED448 = buildEccApplicationCertificate(ed448KeyPair);
        X448 = buildX448Certificate(ed448KeyPair, ED448);

        DSA = buildDsaCertificate();
      } catch (Exception e) {
        throw new ExceptionInInitializerError(e);
      }
    }
  }

  @Test
  void acceptsNistP256ApplicationCertificate() {
    assertDoesNotThrow(
        () ->
            CertificateCompatibility.checkCompatible(
                SecurityPolicy.ECC_nistP256_AesGcm.getProfile(),
                NodeIds.EccNistP256ApplicationCertificateType,
                Certificates.NIST_P256));
  }

  @Test
  void acceptsNistP384ApplicationCertificate() {
    assertDoesNotThrow(
        () ->
            CertificateCompatibility.checkCompatible(
                SecurityPolicy.ECC_nistP384_AesGcm.getProfile(),
                NodeIds.EccNistP384ApplicationCertificateType,
                Certificates.NIST_P384));
  }

  // Brainpool P-256 has the same coordinate size and signature size as NIST P-256, so accepting the
  // profile means checking the certificate curve rather than only its EC key shape.
  @Test
  void acceptsBrainpoolP256ApplicationCertificate() {
    assertDoesNotThrow(
        () ->
            CertificateCompatibility.checkCompatible(
                SecurityPolicy.ECC_brainpoolP256r1_AesGcm.getProfile(),
                NodeIds.EccBrainpoolP256r1ApplicationCertificateType,
                Certificates.BRAINPOOL_P256));
  }

  // Brainpool policies must advertise and select certificates with the matching Brainpool
  // application certificate type and curve.
  @Test
  void acceptsBrainpoolP384ApplicationCertificate() {
    assertDoesNotThrow(
        () ->
            CertificateCompatibility.checkCompatible(
                SecurityPolicy.ECC_brainpoolP384r1_AesGcm.getProfile(),
                NodeIds.EccBrainpoolP384r1ApplicationCertificateType,
                Certificates.BRAINPOOL_P384));
  }

  // Curve25519 profiles use Ed25519 application certificates. X25519 belongs only in the ephemeral
  // OpenSecureChannel key-agreement path, so accepting the application certificate proves that
  // split.
  @Test
  void acceptsEd25519ApplicationCertificateForCurve25519Policy() {
    assertDoesNotThrow(
        () ->
            CertificateCompatibility.checkCompatible(
                SecurityPolicy.ECC_curve25519_ChaChaPoly.getProfile(),
                NodeIds.EccCurve25519ApplicationCertificateType,
                Certificates.ED25519));
  }

  // Curve448 follows the same split as Curve25519: Ed448 signs application-certificate material
  // while
  // X448 is reserved for nonce-field key agreement.
  @Test
  void acceptsEd448ApplicationCertificateForCurve448Policy() {
    assertDoesNotThrow(
        () ->
            CertificateCompatibility.checkCompatible(
                SecurityPolicy.ECC_curve448_ChaChaPoly.getProfile(),
                NodeIds.EccCurve448ApplicationCertificateType,
                Certificates.ED448));
  }

  // An X25519 public key can be tempting because the policy name says Curve25519, but it cannot
  // sign
  // certificates or OpenSecureChannel chunks.
  @Test
  void rejectsX25519ApplicationCertificateForCurve25519Policy() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_curve25519_ChaChaPoly.getProfile(),
                    NodeIds.EccCurve25519ApplicationCertificateType,
                    Certificates.X25519));

    assertEquals(StatusCodes.Bad_CertificatePolicyCheckFailed, exception.getStatusCode().value());
  }

  // Likewise, Curve448 application identity is Ed448. X448 certificates must be rejected even if
  // they
  // are otherwise well-formed and signed by a trusted issuer.
  @Test
  void rejectsX448ApplicationCertificateForCurve448Policy() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_curve448_ChaChaPoly.getProfile(),
                    NodeIds.EccCurve448ApplicationCertificateType,
                    Certificates.X448));

    assertEquals(StatusCodes.Bad_CertificatePolicyCheckFailed, exception.getStatusCode().value());
  }

  @Test
  void rejectsRsaCertificateForEccPolicy() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_nistP256_AesGcm.getProfile(),
                    NodeIds.EccNistP256ApplicationCertificateType,
                    Certificates.RSA_SHA256));

    assertEquals(StatusCodes.Bad_CertificatePolicyCheckFailed, exception.getStatusCode().value());
  }

  @Test
  void rejectsEccCertificateForRsaPolicy() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.Basic256Sha256.getProfile(),
                    NodeIds.RsaSha256ApplicationCertificateType,
                    Certificates.NIST_P256));

    assertEquals(StatusCodes.Bad_CertificatePolicyCheckFailed, exception.getStatusCode().value());
  }

  @Test
  void rejectsCertificateTypeMismatch() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_nistP256_AesGcm.getProfile(),
                    NodeIds.EccNistP384ApplicationCertificateType,
                    Certificates.NIST_P256));

    assertEquals(StatusCodes.Bad_CertificateUseNotAllowed, exception.getStatusCode().getValue());
  }

  // NIST P-384 and Brainpool P-384 have the same coordinate size but different curve parameters;
  // accepting one for the other would advertise an endpoint that cannot complete ECC handshakes.
  @Test
  void rejectsNistP384CertificateForBrainpoolPolicy() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_brainpoolP384r1_AesGcm.getProfile(),
                    NodeIds.EccBrainpoolP384r1ApplicationCertificateType,
                    Certificates.NIST_P384));

    assertEquals(StatusCodes.Bad_CertificatePolicyCheckFailed, exception.getStatusCode().value());
  }

  // NIST P-256 and Brainpool P-256 share the same coordinate size but different curve parameters;
  // accepting one for the other would advertise an endpoint that cannot complete ECC handshakes.
  @Test
  void rejectsNistP256CertificateForBrainpoolP256Policy() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_brainpoolP256r1_AesGcm.getProfile(),
                    NodeIds.EccBrainpoolP256r1ApplicationCertificateType,
                    Certificates.NIST_P256));

    assertEquals(StatusCodes.Bad_CertificatePolicyCheckFailed, exception.getStatusCode().value());
  }

  @Test
  void rejectsBrainpoolP256CertificateForNistP256Policy() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_nistP256_AesGcm.getProfile(),
                    NodeIds.EccNistP256ApplicationCertificateType,
                    Certificates.BRAINPOOL_P256));

    assertEquals(StatusCodes.Bad_CertificatePolicyCheckFailed, exception.getStatusCode().value());
  }

  // Certificate selection must reject the reverse mismatch too, otherwise a Brainpool identity
  // could be chosen for a NIST P-256 endpoint based only on being an EC certificate.
  @Test
  void rejectsBrainpoolP384CertificateForNistPolicy() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_nistP256_AesGcm.getProfile(),
                    NodeIds.EccNistP256ApplicationCertificateType,
                    Certificates.BRAINPOOL_P384));

    assertEquals(StatusCodes.Bad_CertificatePolicyCheckFailed, exception.getStatusCode().value());
  }

  @Test
  void rejectsEccCertificateMissingDigitalSignature() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_nistP256_AesGcm.getProfile(),
                    NodeIds.EccNistP256ApplicationCertificateType,
                    Certificates.NIST_P256_NO_DIGITAL_SIGNATURE));

    assertEquals(StatusCodes.Bad_CertificateUseNotAllowed, exception.getStatusCode().getValue());
  }

  @Test
  void rejectsSelfSignedEccCertificateMissingKeyCertSign() {
    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                CertificateCompatibility.checkCompatible(
                    SecurityPolicy.ECC_nistP256_AesGcm.getProfile(),
                    NodeIds.EccNistP256ApplicationCertificateType,
                    Certificates.NIST_P256_NO_KEY_CERT_SIGN));

    assertEquals(StatusCodes.Bad_CertificateUseNotAllowed, exception.getStatusCode().getValue());
  }

  @Test
  void acceptsExtraEccKeyUsageBits() {
    assertDoesNotThrow(
        () ->
            CertificateCompatibility.checkCompatible(
                SecurityPolicy.ECC_nistP256_AesGcm.getProfile(),
                NodeIds.EccNistP256ApplicationCertificateType,
                Certificates.NIST_P256_EXTRA_KEY_USAGE));
  }

  // Clients and DefaultCertificateGroup.forIdentity derive the certificate type from externally
  // issued material, so every key family must map to the CertificateType that endpoint selection
  // and Part 12 ServerConfiguration expect, and RSA must split on the SHA-1 signature boundary.
  @ParameterizedTest(name = "{0}")
  @MethodSource("inferableCertificates")
  void inferCertificateTypeIdMapsKeyFamilyAndSignatureToCertificateType(
      String name, X509Certificate certificate, NodeId expectedCertificateTypeId) {

    assertEquals(
        Optional.of(expectedCertificateTypeId),
        CertificateCompatibility.inferCertificateTypeId(certificate));
  }

  // A key no OPC UA security policy can use must not be forced into a nearby type; callers rely on
  // empty to reject the configuration up front instead of failing during the handshake.
  @ParameterizedTest(name = "{0}")
  @MethodSource("uninferableCertificates")
  void inferCertificateTypeIdIsEmptyForUnsupportedKey(String name, X509Certificate certificate) {
    assertEquals(Optional.empty(), CertificateCompatibility.inferCertificateTypeId(certificate));
  }

  static Stream<Arguments> inferableCertificates() {
    return Stream.of(
        Arguments.of(
            "RSA SHA-256", Certificates.RSA_SHA256, NodeIds.RsaSha256ApplicationCertificateType),
        Arguments.of("RSA SHA-1", Certificates.RSA_SHA1, NodeIds.RsaMinApplicationCertificateType),
        Arguments.of(
            "NIST P-256", Certificates.NIST_P256, NodeIds.EccNistP256ApplicationCertificateType),
        Arguments.of(
            "NIST P-384", Certificates.NIST_P384, NodeIds.EccNistP384ApplicationCertificateType),
        Arguments.of(
            "Brainpool P-256r1",
            Certificates.BRAINPOOL_P256,
            NodeIds.EccBrainpoolP256r1ApplicationCertificateType),
        Arguments.of(
            "Brainpool P-384r1",
            Certificates.BRAINPOOL_P384,
            NodeIds.EccBrainpoolP384r1ApplicationCertificateType),
        Arguments.of(
            "Ed25519", Certificates.ED25519, NodeIds.EccCurve25519ApplicationCertificateType),
        Arguments.of("Ed448", Certificates.ED448, NodeIds.EccCurve448ApplicationCertificateType));
  }

  static Stream<Arguments> uninferableCertificates() {
    return Stream.of(
        Arguments.of("DSA", Certificates.DSA), Arguments.of("X25519", Certificates.X25519));
  }

  private static X509Certificate buildRsaCertificate(KeyPair keyPair, String signatureAlgorithm)
      throws Exception {
    return new SelfSignedCertificateBuilder(keyPair)
        .setSignatureAlgorithm(signatureAlgorithm)
        .setApplicationUri("urn:eclipse:milo:test")
        .addDnsName("localhost")
        .build();
  }

  private static X509Certificate buildDsaCertificate() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("DSA");
    generator.initialize(2048);
    KeyPair keyPair = generator.generateKeyPair();

    return new SelfSignedCertificateBuilder(keyPair)
        .setSignatureAlgorithm("SHA256withDSA")
        .setApplicationUri("urn:eclipse:milo:test")
        .addDnsName("localhost")
        .build();
  }

  private static X509Certificate buildEccApplicationCertificate(KeyPair keyPair) throws Exception {
    return buildEccApplicationCertificate(
        keyPair, SelfSignedCertificateGenerator.eccApplicationCertificateGenerator());
  }

  private static X509Certificate buildEccApplicationCertificate(
      KeyPair keyPair, SelfSignedCertificateGenerator generator) throws Exception {

    return new SelfSignedCertificateBuilder(keyPair, generator)
        .setApplicationUri("urn:eclipse:milo:test")
        .addDnsName("localhost")
        .build();
  }

  private static X509Certificate buildX25519Certificate(
      KeyPair issuerKeyPair, X509Certificate issuerCertificate) throws Exception {
    KeyPair x25519KeyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair();

    return new CaSignedCertificateBuilder(
            x25519KeyPair, issuerCertificate, issuerKeyPair.getPrivate())
        .setCommonName("X25519 Application Certificate")
        .setOrganization("Eclipse Milo")
        .setApplicationUri("urn:eclipse:milo:test:x25519")
        .setKeyUsage(KeyUsage.digitalSignature)
        .setSignatureAlgorithm(SelfSignedCertificateBuilder.SA_ED25519)
        .build();
  }

  private static X509Certificate buildX448Certificate(
      KeyPair issuerKeyPair, X509Certificate issuerCertificate) throws Exception {
    KeyPair x448KeyPair = KeyPairGenerator.getInstance("X448").generateKeyPair();

    return new CaSignedCertificateBuilder(
            x448KeyPair, issuerCertificate, issuerKeyPair.getPrivate())
        .setCommonName("X448 Application Certificate")
        .setOrganization("Eclipse Milo")
        .setApplicationUri("urn:eclipse:milo:test:x448")
        .setKeyUsage(KeyUsage.digitalSignature)
        .setSignatureAlgorithm(SelfSignedCertificateBuilder.SA_ED448)
        .build();
  }

  private static final class KeyUsageCertificateGenerator extends SelfSignedCertificateGenerator {
    private final int keyUsage;

    KeyUsageCertificateGenerator(int keyUsage) {
      this.keyUsage = keyUsage;
    }

    @Override
    protected void addExtendedKeyUsage(X509v3CertificateBuilder certificateBuilder) {}

    @Override
    protected void addKeyUsage(X509v3CertificateBuilder certificateBuilder) throws CertIOException {

      certificateBuilder.addExtension(Extension.keyUsage, false, new KeyUsage(keyUsage));
    }
  }
}
