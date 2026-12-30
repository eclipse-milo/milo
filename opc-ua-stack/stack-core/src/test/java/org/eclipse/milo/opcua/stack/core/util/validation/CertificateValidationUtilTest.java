/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util.validation;

import static java.util.Collections.emptySet;
import static org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil.buildTrustedCertPath;
import static org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil.checkHostnameOrIpAddress;
import static org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil.validateTrustedCertPath;
import static org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.ALIAS_CA_INTERMEDIATE;
import static org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.ALIAS_CA_ROOT;
import static org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.ALIAS_LEAF_INTERMEDIATE_SIGNED;
import static org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.ALIAS_LEAF_SELF_SIGNED;
import static org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.ALIAS_NO_KEY_USAGE_NO_CA;
import static org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.ALIAS_NO_KEY_USAGE_YES_CA;
import static org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.ALIAS_YES_KEY_USAGE_NO_CA;
import static org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.ALIAS_YES_KEY_USAGE_YES_CA;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertPathBuilderException;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.List;
import java.util.Set;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectKeyIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.DefaultClientCertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultServerCertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.MemoryCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.MemoryTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.util.CrlTestUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.validation.TestCertificateGenerator.TestCertificates;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

public class CertificateValidationUtilTest {

  private static final BouncyCastleProvider BOUNCY_CASTLE_PROVIDER = new BouncyCastleProvider();

  private static final long ONE_DAY_MS = 24L * 60 * 60 * 1000;

  private static TestCertificates testCertificates;
  private static X509Certificate caIntermediate;
  private static X509Certificate caRoot;
  private static X509Certificate leafSelfSigned;
  private static X509Certificate leafIntermediateSigned;

  private static KeyPair rsaKeyPair1;
  private static KeyPair rsaKeyPair2;
  private static KeyPair nistP256KeyPair;
  private static X509Certificate expiredSelfSigned;
  private static X509Certificate sharedNameIssuingCa;
  private static X509Certificate sharedNameEcCa;
  private static X509Certificate sharedNameLeaf;

  @BeforeAll
  public static void generateCertificates() throws Exception {
    testCertificates = TestCertificateGenerator.generateAll();

    caIntermediate = testCertificates.getCertificate(ALIAS_CA_INTERMEDIATE);
    caRoot = testCertificates.getCertificate(ALIAS_CA_ROOT);
    leafSelfSigned = testCertificates.getCertificate(ALIAS_LEAF_SELF_SIGNED);
    leafIntermediateSigned = testCertificates.getCertificate(ALIAS_LEAF_INTERMEDIATE_SIGNED);

    assertNotNull(caIntermediate);
    assertNotNull(caRoot);
    assertNotNull(leafSelfSigned);
    assertNotNull(leafIntermediateSigned);

    rsaKeyPair1 = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    rsaKeyPair2 = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    nistP256KeyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    expiredSelfSigned = createExpiredSelfSignedCertificate(rsaKeyPair1);

    String sharedSubject = "Plant Default CA";
    sharedNameIssuingCa = createSharedNameCa(rsaKeyPair1, sharedSubject);
    sharedNameEcCa = createSharedNameCa(nistP256KeyPair, sharedSubject);
    sharedNameLeaf =
        new CaSignedCertificateBuilder(rsaKeyPair2, sharedNameIssuingCa, rsaKeyPair1.getPrivate())
            .setCommonName("Ignition OPC UA Client")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:eclipse:milo:test:shared-name-ca-client")
            .addDnsName("localhost")
            .setIsCa(false)
            .setKeyUsage(
                KeyUsage.digitalSignature
                    | KeyUsage.nonRepudiation
                    | KeyUsage.keyEncipherment
                    | KeyUsage.dataEncipherment)
            .setExtendedKeyUsage(
                List.of(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth))
            .build();
  }

  @Test
  void selfSignedCertificateOpcUa105() throws Exception {
    SelfSignedCertificateBuilder builder =
        new SelfSignedCertificateBuilder(rsaKeyPair1)
            .setApplicationUri("urn:eclipse:milo:test")
            .addDnsName("localhost")
            .addDnsName("hostname")
            .addIpAddress("127.0.0.1");

    X509Certificate certificate = builder.build();

    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(List.of(certificate), Set.of(certificate), emptySet());

    validateTrustedCertPath(
        result.getCertPath(),
        result.getTrustAnchor(),
        emptySet(),
        ValidationCheck.ALL_OPTIONAL_CHECKS,
        false);

    validateTrustedCertPath(
        result.getCertPath(),
        result.getTrustAnchor(),
        emptySet(),
        ValidationCheck.ALL_OPTIONAL_CHECKS,
        true);
  }

  @Test
  void profileAwareEccValidationAcceptsMinimalSelfSignedCertificate() throws Exception {
    X509Certificate certificate =
        SelfSignedCertificateBuilder.forEccApplicationCertificate(nistP256KeyPair)
            .setApplicationUri("urn:eclipse:milo:test")
            .addDnsName("localhost")
            .build();

    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(List.of(certificate), Set.of(certificate), emptySet());

    validateTrustedCertPath(
        result.getCertPath(),
        result.getTrustAnchor(),
        emptySet(),
        ValidationCheck.ALL_OPTIONAL_CHECKS,
        false,
        SecurityPolicy.ECC_nistP256_AesGcm.getProfile());
  }

  @Test
  void legacyValidationRejectsMinimalEccCertificateWithoutProfile() throws Exception {
    X509Certificate certificate =
        SelfSignedCertificateBuilder.forEccApplicationCertificate(nistP256KeyPair)
            .setApplicationUri("urn:eclipse:milo:test")
            .addDnsName("localhost")
            .build();

    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(List.of(certificate), Set.of(certificate), emptySet());

    assertThrows(
        UaException.class,
        () ->
            validateTrustedCertPath(
                result.getCertPath(),
                result.getTrustAnchor(),
                emptySet(),
                ValidationCheck.ALL_OPTIONAL_CHECKS,
                false));
  }

  @Test
  void profileAwareEccValidationRejectsMissingDigitalSignature() throws Exception {
    X509Certificate certificate =
        new SelfSignedCertificateBuilder(
                nistP256KeyPair, new KeyUsageCertificateGenerator(KeyUsage.keyCertSign))
            .setApplicationUri("urn:eclipse:milo:test")
            .addDnsName("localhost")
            .build();

    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(List.of(certificate), Set.of(certificate), emptySet());

    UaException exception =
        assertThrows(
            UaException.class,
            () ->
                validateTrustedCertPath(
                    result.getCertPath(),
                    result.getTrustAnchor(),
                    emptySet(),
                    ValidationCheck.ALL_OPTIONAL_CHECKS,
                    false,
                    SecurityPolicy.ECC_nistP256_AesGcm.getProfile()));

    assertEquals(StatusCodes.Bad_CertificateUseNotAllowed, exception.getStatusCode().getValue());
  }

  // Part 4 §6.1.3 allows the validity-period error to be suppressed, and VALIDITY is absent from
  // NO_OPTIONAL_CHECKS, so an expired but trusted self-signed certificate is accepted by default.
  @Test
  void expiredTrustedSelfSignedCertificateIsAcceptedWhenValidityCheckIsSuppressed()
      throws Exception {
    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(List.of(expiredSelfSigned), Set.of(expiredSelfSigned), emptySet());

    validateTrustedCertPath(
        result.getCertPath(),
        result.getTrustAnchor(),
        emptySet(),
        ValidationCheck.NO_OPTIONAL_CHECKS,
        true);
  }

  @Test
  void expiredTrustedSelfSignedCertificateIsRejectedWhenValidityCheckIsEnabled() throws Exception {
    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(List.of(expiredSelfSigned), Set.of(expiredSelfSigned), emptySet());

    UaException e =
        assertThrows(
            UaException.class,
            () ->
                validateTrustedCertPath(
                    result.getCertPath(),
                    result.getTrustAnchor(),
                    emptySet(),
                    Set.of(ValidationCheck.VALIDITY),
                    true));

    assertEquals(StatusCodes.Bad_CertificateTimeInvalid, e.getStatusCode().value());
  }

  // Part 4 §6.1.3, Table 100: the Validity Period step follows the Trust List Check. The JDK path
  // builder drops a certificate outside its validity period while it searches, so a trusted chain
  // with such an end-entity certificate fails path building like an untrusted one. Building again
  // at a time inside the end-entity certificate's validity period shows that the path is trusted,
  // so the validity error is reported (#2332).
  @ParameterizedTest
  @CsvSource({"-2, -1", "1, 2"})
  void trustedCaIssuedCertificateOutsideItsValidityPeriodIsTimeInvalid(
      int notBeforeDays, int notAfterDays) throws Exception {

    X509Certificate leaf = createCaIssuedLeaf(notBeforeDays, notAfterDays);

    UaException e =
        assertThrows(
            UaException.class,
            () -> buildTrustedCertPath(List.of(leaf), Set.of(caIntermediate), Set.of(caRoot)));

    assertEquals(StatusCodes.Bad_CertificateTimeInvalid, e.getStatusCode().value());
    assertInstanceOf(CertPathBuilderException.class, e.getCause());
  }

  // A validity error is reported only for a certificate in a trusted path (Part 4 §6.1.3, CTT 033).
  // The same chain with its CAs only in the issuer list builds at a time inside the end-entity
  // certificate's validity period too, but it is not trusted, so the path-building failure stands.
  @ParameterizedTest
  @CsvSource({"-2, -1", "1, 2"})
  void untrustedCaIssuedCertificateOutsideItsValidityPeriodIsNotTimeInvalid(
      int notBeforeDays, int notAfterDays) throws Exception {

    X509Certificate leaf = createCaIssuedLeaf(notBeforeDays, notAfterDays);

    UaException e =
        assertThrows(
            UaException.class,
            () -> buildTrustedCertPath(List.of(leaf), emptySet(), Set.of(caIntermediate, caRoot)));

    assertEquals(StatusCodes.Bad_SecurityChecksFailed, e.getStatusCode().value());
    assertInstanceOf(CertPathBuilderException.class, e.getCause());
  }

  // The trust anchor sits outside the certification path (RFC 5280 §6.1), and the JDK path builder
  // does not check the dates of a root that issued the leaf directly. A leaf whose validity period
  // starts after its trusted root expires never had a valid path, so the build at the leaf's
  // notBefore must not report it as only time-invalid.
  @Test
  void caIssuedCertificateValidOnlyAfterItsTrustedRootExpiresIsNotTimeInvalid() throws Exception {
    PrivateKey caRootKey = testCertificates.getPrivateKey(ALIAS_CA_ROOT);
    long now = System.currentTimeMillis();
    long rootNotAfter = caRoot.getNotAfter().getTime();

    X509Certificate expiredLeaf =
        createCaIssuedLeaf(
            caRoot, caRootKey, new Date(now - 2 * ONE_DAY_MS), new Date(now - ONE_DAY_MS));
    X509Certificate leafAfterRoot =
        createCaIssuedLeaf(
            caRoot,
            caRootKey,
            new Date(rootNotAfter + ONE_DAY_MS),
            new Date(rootNotAfter + 2 * ONE_DAY_MS));

    UaException expiredError =
        assertThrows(
            UaException.class,
            () -> buildTrustedCertPath(List.of(expiredLeaf), Set.of(caRoot), emptySet()));
    UaException afterRootError =
        assertThrows(
            UaException.class,
            () -> buildTrustedCertPath(List.of(leafAfterRoot), Set.of(caRoot), emptySet()));

    assertEquals(
        StatusCodes.Bad_CertificateTimeInvalid,
        expiredError.getStatusCode().value(),
        "control: a leaf the trusted root issued inside its own validity period");
    assertEquals(StatusCodes.Bad_SecurityChecksFailed, afterRootError.getStatusCode().value());
    assertInstanceOf(CertPathBuilderException.class, afterRootError.getCause());
  }

  @Test
  public void testBuildTrustedCertPath_LeafSelfSigned() throws Exception {
    List<X509Certificate> certificateChain = List.of(leafSelfSigned);

    buildTrustedCertPath(certificateChain, Set.of(leafSelfSigned), emptySet());
  }

  @Test
  public void testBuildTrustedCertPath_LeafIntermediateSigned() throws Exception {
    // chain: leaf
    // trusted: ca-intermedate
    // issuers: ca-root
    {
      List<X509Certificate> certificateChain = List.of(leafIntermediateSigned);

      buildTrustedCertPath(certificateChain, Set.of(caIntermediate), Set.of(caRoot));
    }

    // chain: leaf, ca-intermediate
    // trusted: ca-intermediate
    // issuers: ca-root
    {
      List<X509Certificate> certificateChain = List.of(leafIntermediateSigned, caIntermediate);

      buildTrustedCertPath(certificateChain, Set.of(caIntermediate), Set.of(caRoot));
    }

    // chain: leaf, ca-intermediate
    // trusted: ca-root
    {
      List<X509Certificate> certificateChain = List.of(leafIntermediateSigned, caIntermediate);

      buildTrustedCertPath(certificateChain, Set.of(caRoot), emptySet());
    }

    // chain: leaf, ca-intermediate, ca-root
    // trusted: ca-intermediate
    // issuers: ca-root
    {
      List<X509Certificate> certificateChain =
          List.of(leafIntermediateSigned, caIntermediate, caRoot);

      buildTrustedCertPath(certificateChain, Set.of(caIntermediate), Set.of(caRoot));
    }

    // chain: leaf, ca-intermediate, ca-root
    // trusted: ca-root
    {
      List<X509Certificate> certificateChain =
          List.of(leafIntermediateSigned, caIntermediate, caRoot);

      buildTrustedCertPath(certificateChain, Set.of(caRoot), emptySet());
    }

    // chain: leaf, ca-intermediate, ca-root
    // trusted: ca-intermediate, ca-root
    {
      List<X509Certificate> certificateChain =
          List.of(leafIntermediateSigned, caIntermediate, caRoot);

      buildTrustedCertPath(certificateChain, Set.of(caIntermediate, caRoot), emptySet());
    }
  }

  // A revocation established by an available CRL is enforced even under the default policy, which
  // tolerates missing CRLs but never ignores one that is present (Part 4 §6.1.3).
  @Test
  public void testBuildAndValidate_LeafIntermediateSigned_Revoked() throws Exception {
    // chain: leaf
    // trusted: ca-intermediate
    // issuers: ca-root
    // crls: ca-intermediate revokes leaf
    {
      List<X509Certificate> certificateChain = List.of(leafIntermediateSigned);
      Set<X509CRL> x509CRLS =
          Set.of(
              CrlTestUtil.generateCrl(caRoot, testCertificates.getPrivateKey(ALIAS_CA_ROOT)),
              CrlTestUtil.generateCrl(
                  caIntermediate,
                  testCertificates.getPrivateKey(ALIAS_CA_INTERMEDIATE),
                  leafIntermediateSigned));
      PKIXCertPathBuilderResult pathBuilderResult =
          buildTrustedCertPath(certificateChain, Set.of(caIntermediate), Set.of(caRoot));

      UaException clientError =
          assertThrows(
              UaException.class,
              () ->
                  validateTrustedCertPath(
                      pathBuilderResult.getCertPath(),
                      pathBuilderResult.getTrustAnchor(),
                      x509CRLS,
                      ValidationCheck.NO_OPTIONAL_CHECKS,
                      true));
      assertEquals(new StatusCode(StatusCodes.Bad_CertificateRevoked), clientError.getStatusCode());

      UaException serverError =
          assertThrows(
              UaException.class,
              () ->
                  validateTrustedCertPath(
                      pathBuilderResult.getCertPath(),
                      pathBuilderResult.getTrustAnchor(),
                      x509CRLS,
                      ValidationCheck.NO_OPTIONAL_CHECKS,
                      false));
      assertEquals(new StatusCode(StatusCodes.Bad_CertificateRevoked), serverError.getStatusCode());
    }

    // chain: leaf
    // trusted: ca-intermediate
    // issuers: ca-root
    // crls: ca-root revokes ca-intermediate
    {
      List<X509Certificate> certificateChain = List.of(leafIntermediateSigned);
      Set<X509CRL> x509CRLS =
          Set.of(
              CrlTestUtil.generateCrl(
                  caRoot, testCertificates.getPrivateKey(ALIAS_CA_ROOT), caIntermediate),
              CrlTestUtil.generateCrl(
                  caIntermediate, testCertificates.getPrivateKey(ALIAS_CA_INTERMEDIATE)));
      PKIXCertPathBuilderResult pathBuilderResult =
          buildTrustedCertPath(certificateChain, Set.of(caIntermediate), Set.of(caRoot));

      UaException clientError =
          assertThrows(
              UaException.class,
              () ->
                  validateTrustedCertPath(
                      pathBuilderResult.getCertPath(),
                      pathBuilderResult.getTrustAnchor(),
                      x509CRLS,
                      ValidationCheck.NO_OPTIONAL_CHECKS,
                      true));
      assertEquals(
          new StatusCode(StatusCodes.Bad_CertificateIssuerRevoked), clientError.getStatusCode());

      UaException serverError =
          assertThrows(
              UaException.class,
              () ->
                  validateTrustedCertPath(
                      pathBuilderResult.getCertPath(),
                      pathBuilderResult.getTrustAnchor(),
                      x509CRLS,
                      ValidationCheck.NO_OPTIONAL_CHECKS,
                      false));
      assertEquals(
          new StatusCode(StatusCodes.Bad_CertificateIssuerRevoked), serverError.getStatusCode());
    }
  }

  @Test
  public void testBuildTrustedCertPath_NoTrusted_NoIssuers() {
    UaException selfSignedError =
        assertThrows(
            UaException.class,
            () -> buildTrustedCertPath(List.of(leafSelfSigned), emptySet(), emptySet()));
    assertEquals(StatusCodes.Bad_CertificateUntrusted, selfSignedError.getStatusCode().value());

    UaException missingIssuersError =
        assertThrows(
            UaException.class,
            () -> buildTrustedCertPath(List.of(leafIntermediateSigned), emptySet(), emptySet()));
    assertEquals(
        StatusCodes.Bad_CertificateChainIncomplete, missingIssuersError.getStatusCode().value());

    UaException missingRootError =
        assertThrows(
            UaException.class,
            () ->
                buildTrustedCertPath(
                    List.of(leafIntermediateSigned, caIntermediate), emptySet(), emptySet()));
    assertEquals(
        StatusCodes.Bad_CertificateChainIncomplete, missingRootError.getStatusCode().value());

    UaException completeCaChainError =
        assertThrows(
            UaException.class,
            () ->
                buildTrustedCertPath(
                    List.of(leafIntermediateSigned, caIntermediate, caRoot),
                    emptySet(),
                    emptySet()));
    assertEquals(
        StatusCodes.Bad_CertificateUntrusted, completeCaChainError.getStatusCode().value());
  }

  @Test
  public void testBuildTrustedCertPath_IntermediateIssuer() throws Exception {
    // chain: leaf
    // trusted: ca-root
    // issuers: ca-intermediate
    {
      List<X509Certificate> certificateChain = List.of(leafIntermediateSigned);

      buildTrustedCertPath(certificateChain, Set.of(caRoot), Set.of(caIntermediate));
    }

    // chain: leaf, ca-intermediate
    // trusted: ca-root
    // issuers: ca-intermediate
    {
      List<X509Certificate> certificateChain = List.of(leafIntermediateSigned, caIntermediate);

      buildTrustedCertPath(certificateChain, Set.of(caRoot), Set.of(caIntermediate));
    }

    // chain: leaf, ca-intermediate, ca-root
    // trusted: ca-root
    // issuers: ca-intermediate
    {
      List<X509Certificate> certificateChain =
          List.of(leafIntermediateSigned, caIntermediate, caRoot);

      buildTrustedCertPath(certificateChain, Set.of(caRoot), Set.of(caIntermediate));
    }
  }

  // RFC 5280 §4.2.1.9: a key may verify certificate signatures only when BasicConstraints asserts
  // cA. Milo's self-signed application certificates set keyCertSign without cA, so trusting one,
  // or listing one as an issuer, must not let its key vouch for other certificates.
  @Test
  void trustedSelfSignedApplicationCertificateDoesNotIssueCertificates() throws Exception {
    X509Certificate signedByApplicationCertificate =
        new CaSignedCertificateBuilder(
                rsaKeyPair2, leafSelfSigned, testCertificates.getPrivateKey(ALIAS_LEAF_SELF_SIGNED))
            .setCommonName("Test Leaf Signed By Application Certificate")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:eclipse:milo:test:signed-by-application-certificate")
            .setIsCa(false)
            .setKeyUsage(
                KeyUsage.digitalSignature
                    | KeyUsage.nonRepudiation
                    | KeyUsage.keyEncipherment
                    | KeyUsage.dataEncipherment)
            .setExtendedKeyUsage(
                List.of(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth))
            .build();

    UaException leafOnly =
        assertThrows(
            UaException.class,
            () ->
                buildTrustedCertPath(
                    List.of(signedByApplicationCertificate), Set.of(leafSelfSigned), emptySet()));
    assertEquals(StatusCodes.Bad_SecurityChecksFailed, leafOnly.getStatusCode().value());

    UaException fromIssuerList =
        assertThrows(
            UaException.class,
            () ->
                buildTrustedCertPath(
                    List.of(signedByApplicationCertificate),
                    Set.of(signedByApplicationCertificate),
                    Set.of(leafSelfSigned)));
    assertEquals(StatusCodes.Bad_SecurityChecksFailed, fromIssuerList.getStatusCode().value());
  }

  @Nested
  class LegacyApplicationCertificates {
    // Older Milo application certificates used cA=true and pathLength=0. That permits direct
    // issuance of a leaf, even though the operator trusted only the application itself.
    private final SelfSignedCertificateBuilder builder =
        new SelfSignedCertificateBuilder(
                rsaKeyPair2,
                new SelfSignedCertificateGenerator() {
                  @Override
                  protected void addBasicConstraints(
                      X509v3CertificateBuilder certificate, BasicConstraints ignored)
                      throws CertIOException {
                    super.addBasicConstraints(certificate, new BasicConstraints(0));
                  }
                })
            .setApplicationUri("urn:eclipse:milo:test:legacy");

    private final X509Certificate application;
    private final X509Certificate leaf;

    LegacyApplicationCertificates() throws Exception {
      application = builder.build();
      leaf =
          new CaSignedCertificateBuilder(rsaKeyPair1, application, rsaKeyPair2.getPrivate())
              .setCommonName("Test Leaf")
              .build();
    }

    // Part 6 §6.2.2 preserves direct trust for legacy applications. It does not authorize them
    // to issue certificates, even when the peer sends a copy of the trusted certificate.
    @Test
    void trustInAnApplicationDoesNotExtendToCertificatesItSigned() throws Exception {
      Set<X509Certificate> trusted = Set.of(application);
      assertEquals(
          application,
          buildTrustedCertPath(List.of(application), trusted, emptySet())
              .getTrustAnchor()
              .getTrustedCert());

      assertRejected(List.of(leaf), trusted, emptySet());
      assertRejected(List.of(leaf, application), trusted, emptySet());
      assertRejected(List.of(leaf), Set.of(leaf), Set.of(application));
      assertRejected(List.of(leaf, application), Set.of(leaf), emptySet());
    }

    // A dated retry is allowed to report a time error only for an otherwise trusted path.
    @Test
    void datedBuildCannotUseAnApplicationAsTheRoot() throws Exception {
      long now = System.currentTimeMillis();
      X509Certificate futureLeaf =
          createCaIssuedLeaf(
              application,
              rsaKeyPair2.getPrivate(),
              new Date(now + ONE_DAY_MS),
              new Date(now + 2 * ONE_DAY_MS));

      List<X509Certificate> chain = List.of(futureLeaf, application);
      assertRejected(chain, Set.of(futureLeaf), emptySet());

      UaException approved =
          assertThrows(
              UaException.class,
              () ->
                  buildTrustedCertPath(chain, Set.of(futureLeaf), emptySet(), Set.of(application)));
      assertEquals(StatusCodes.Bad_CertificateTimeInvalid, approved.getStatusCode().value());
    }

    // Without KeyUsage there is no indication that the URI belongs to a dedicated issuer.
    @Test
    void uriRootWithoutKeyUsageRequiresApproval() throws Exception {
      X509Certificate root = testCertificates.getCertificate(ALIAS_NO_KEY_USAGE_YES_CA);
      X509Certificate issued =
          new CaSignedCertificateBuilder(
                  rsaKeyPair1, root, testCertificates.getPrivateKey(ALIAS_NO_KEY_USAGE_YES_CA))
              .setCommonName("Test Leaf")
              .build();

      assertRejected(List.of(issued), Set.of(root), emptySet());
      assertEquals(
          root,
          buildTrustedCertPath(List.of(issued), Set.of(root), emptySet(), Set.of(root))
              .getTrustAnchor()
              .getTrustedCert());
    }

    // An approval must not follow a certificate renewal, even if the public key, subject and
    // URI are reused. Only a certificate on the trust list can establish trust (Part 4 §6.1.3).
    @Test
    void approvalIsSpecificToOneCertificateAndDoesNotGrantTrust() throws Exception {
      X509Certificate renewal = builder.addDnsName("renewal.example").build();
      Set<X509Certificate> approved = Set.of(application);
      UaException other =
          assertThrows(
              UaException.class,
              () ->
                  buildTrustedCertPath(
                      List.of(leaf), Set.of(application), emptySet(), Set.of(renewal)));
      assertEquals(StatusCodes.Bad_SecurityChecksFailed, other.getStatusCode().value());

      List<X509Certificate> chain = List.of(leaf, application);
      UaException untrusted =
          assertThrows(
              UaException.class,
              () -> buildTrustedCertPath(chain, emptySet(), emptySet(), approved));
      assertEquals(StatusCodes.Bad_CertificateUntrusted, untrusted.getStatusCode().value());
      assertEquals(
          application,
          buildTrustedCertPath(chain, Set.of(leaf), emptySet(), approved)
              .getTrustAnchor()
              .getTrustedCert());
    }

    // Presenting a self-signed root with the same subject and public key as a trusted legacy
    // application certificate must not allow the application certificate to enter the path as a
    // trusted intermediate CA. Direct presentation of the trusted application certificate remains
    // accepted.
    @Test
    void peerSuppliedRootCannotTurnTrustedApplicationIntoIntermediateCa() throws Exception {
      X509Certificate peerLeaf =
          new CaSignedCertificateBuilder(rsaKeyPair1, application, rsaKeyPair2.getPrivate())
              .setCommonName("Issued Leaf")
              .setApplicationUri("urn:eclipse:milo:test:issued-leaf")
              .setIsCa(false)
              .setKeyUsage(
                  KeyUsage.digitalSignature
                      | KeyUsage.nonRepudiation
                      | KeyUsage.keyEncipherment
                      | KeyUsage.dataEncipherment)
              .setExtendedKeyUsage(
                  List.of(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth))
              .build();

      X509Certificate substituteRoot = createSubstituteRoot(application, rsaKeyPair2);
      List<X509Certificate> chain = List.of(peerLeaf, application, substituteRoot);

      assertRejected(chain, Set.of(application), emptySet());

      var trustList = new MemoryTrustListManager();
      trustList.addTrustedCertificate(application);

      var serverValidator =
          new DefaultServerCertificateValidator(trustList, new MemoryCertificateQuarantine());
      var clientValidator =
          new DefaultClientCertificateValidator(trustList, new MemoryCertificateQuarantine());

      // Control: direct trust in the self-signed application certificate still works.
      serverValidator.validateCertificateChain(List.of(application), null, null);
      clientValidator.validateCertificateChain(List.of(application), null, null);

      UaException serverError =
          assertThrows(
              UaException.class, () -> serverValidator.validateCertificateChain(chain, null, null));
      assertEquals(StatusCodes.Bad_SecurityChecksFailed, serverError.getStatusCode().value());

      UaException clientError =
          assertThrows(
              UaException.class, () -> clientValidator.validateCertificateChain(chain, null, null));
      assertEquals(StatusCodes.Bad_SecurityChecksFailed, clientError.getStatusCode().value());
    }

    // Issuer eligibility applies to every CA certificate on a built path, not only roots. A
    // CA-signed application certificate with cA=true, digitalSignature, and a URI SAN cannot act
    // as an intermediate CA unless explicitly approved.
    @Test
    void caSignedUriBearingApplicationCertificateCannotActAsIntermediateCa() throws Exception {
      X509Certificate caSignedApp =
          new CaSignedCertificateBuilder(
                  rsaKeyPair2, caRoot, testCertificates.getPrivateKey(ALIAS_CA_ROOT))
              .setCommonName("CA-Signed Legacy App")
              .setOrganization("Eclipse Milo")
              .setApplicationUri("urn:eclipse:milo:test:ca-signed-legacy-app")
              .setIsCa(true)
              .setPathLengthConstraint(0)
              .setKeyUsage(KeyUsage.digitalSignature | KeyUsage.keyCertSign)
              .build();

      X509Certificate childLeaf =
          new CaSignedCertificateBuilder(rsaKeyPair1, caSignedApp, rsaKeyPair2.getPrivate())
              .setCommonName("Child Leaf")
              .setApplicationUri("urn:eclipse:milo:test:child-leaf")
              .setIsCa(false)
              .setKeyUsage(KeyUsage.digitalSignature)
              .build();

      List<X509Certificate> chain = List.of(childLeaf, caSignedApp, caRoot);

      // Control: the CA-signed application certificate itself validates as an end entity.
      assertEquals(
          caRoot,
          buildTrustedCertPath(List.of(caSignedApp, caRoot), Set.of(caSignedApp), emptySet())
              .getTrustAnchor()
              .getTrustedCert());

      assertRejected(chain, Set.of(caSignedApp), emptySet());
      assertRejected(chain, Set.of(caRoot), emptySet());

      // Explicitly approving the intermediate restores issuance when a trusted cert is on the path.
      assertEquals(
          caRoot,
          buildTrustedCertPath(chain, Set.of(caRoot), emptySet(), Set.of(caSignedApp))
              .getTrustAnchor()
              .getTrustedCert());
    }

    private X509Certificate createSubstituteRoot(X509Certificate target, KeyPair keyPair)
        throws Exception {
      long now = System.currentTimeMillis();
      X500Name name = X500Name.getInstance(target.getSubjectX500Principal().getEncoded());
      var certBuilder =
          new X509v3CertificateBuilder(
              name,
              target.getSerialNumber().add(BigInteger.ONE),
              new Date(now - ONE_DAY_MS),
              new Date(now + 365 * ONE_DAY_MS),
              name,
              SubjectPublicKeyInfo.getInstance(keyPair.getPublic().getEncoded()));

      certBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
      certBuilder.addExtension(
          Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
      certBuilder.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          new SubjectKeyIdentifier(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}));

      ContentSigner signer =
          new JcaContentSignerBuilder("SHA256withRSA")
              .setProvider(BOUNCY_CASTLE_PROVIDER)
              .build(keyPair.getPrivate());

      return new JcaX509CertificateConverter()
          .setProvider(BOUNCY_CASTLE_PROVIDER)
          .getCertificate(certBuilder.build(signer));
    }

    private void assertRejected(
        List<X509Certificate> chain, Set<X509Certificate> trusted, Set<X509Certificate> issuers) {
      UaException e =
          assertThrows(UaException.class, () -> buildTrustedCertPath(chain, trusted, issuers));
      assertEquals(StatusCodes.Bad_SecurityChecksFailed, e.getStatusCode().value());
    }
  }

  // A trusted self-signed application certificate is not a CA, so it anchors only its own path as
  // the end entity. That must hold even when the peer sends other certificates after it.
  @Test
  void trustedSelfSignedCertificateIsAcceptedWhenPresentedWithOtherCertificates() throws Exception {
    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(
            List.of(leafSelfSigned, caIntermediate), Set.of(leafSelfSigned), emptySet());

    assertTrue(result.getCertPath().getCertificates().isEmpty());
    assertEquals(leafSelfSigned, result.getTrustAnchor().getTrustedCert());
  }

  // Only BasicConstraints cA makes a certificate a CA (RFC 5280 §4.2.1.9). The KeyUsage
  // keyCertSign bit alone does not: OPC UA self-signed application certificates set it without cA.
  @Test
  public void testCertificateIsCa() {
    assertTrue(
        CertificateValidationUtil.certificateIsCa(
            testCertificates.getCertificate(ALIAS_YES_KEY_USAGE_YES_CA)));
    assertTrue(
        CertificateValidationUtil.certificateIsCa(
            testCertificates.getCertificate(ALIAS_NO_KEY_USAGE_YES_CA)));
    assertFalse(
        CertificateValidationUtil.certificateIsCa(
            testCertificates.getCertificate(ALIAS_YES_KEY_USAGE_NO_CA)),
        "keyCertSign without BasicConstraints cA is not a CA");
    assertFalse(
        CertificateValidationUtil.certificateIsCa(
            testCertificates.getCertificate(ALIAS_NO_KEY_USAGE_NO_CA)));
  }

  @Test
  public void testCertificateIsSelfSigned() throws Exception {
    assertTrue(CertificateValidationUtil.certificateIsSelfSigned(leafSelfSigned));
    assertTrue(CertificateValidationUtil.certificateIsSelfSigned(caRoot));
    assertFalse(CertificateValidationUtil.certificateIsSelfSigned(leafIntermediateSigned));
    assertFalse(CertificateValidationUtil.certificateIsSelfSigned(caIntermediate));
  }

  @Test
  public void testCertificateIsSelfSigned_MatchingPrincipalsWrongKey() throws Exception {
    // Intentionally use the wrong private key, so the signature will be invalid.
    X509Certificate certificate =
        createCertificateWithKeys(rsaKeyPair1.getPublic(), rsaKeyPair2.getPrivate());

    assertFalse(CertificateValidationUtil.certificateIsSelfSigned(certificate));
  }

  @Test
  public void testHostnameWithCaseInsensitive() throws Exception {
    String hostname = "digitalpetri.com";
    checkHostnameOrIpAddress(createSelfSignedCertificate("digitalpetri.com"), hostname);
    checkHostnameOrIpAddress(createSelfSignedCertificate("DIGITALPETRI.COM"), hostname);
    checkHostnameOrIpAddress(createSelfSignedCertificate("DIGITALPETRI.com"), hostname);
    checkHostnameOrIpAddress(createSelfSignedCertificate("DigitalPetri.com"), hostname);
  }

  @Test
  public void testIpv4Address() throws Exception {
    X509Certificate certificate = createSelfSignedCertificateWithIpAddress("192.168.0.1");

    checkHostnameOrIpAddress(certificate, "192.168.0.1");
  }

  // EndpointUtil.getHost() returns IPv6 hosts in the bracketed form they have in the endpoint URL,
  // and that value is what the client passes here (SessionFsmFactory, UsernameProvider). The
  // certificate stores the address unbracketed.
  @Test
  public void testIpv6AddressInBracketedUriForm() throws Exception {
    X509Certificate certificate = createSelfSignedCertificateWithIpAddress("2001:db8::1");

    checkHostnameOrIpAddress(certificate, "[2001:db8::1]");
  }

  // The JDK renders a SubjectAltName IPAddress entry from its raw bytes, so the text in the
  // certificate need not use the same notation the caller does.
  @Test
  public void testIpv6AddressNotationDiffers() throws Exception {
    X509Certificate certificate = createSelfSignedCertificateWithIpAddress("2001:db8::1");

    checkHostnameOrIpAddress(certificate, "2001:db8::1");
    checkHostnameOrIpAddress(certificate, "2001:0db8:0000:0000:0000:0000:0000:0001");
    checkHostnameOrIpAddress(certificate, "2001:DB8::1");
  }

  @Test
  public void testNonMatchingIpAddressIsRejected() throws Exception {
    X509Certificate certificate = createSelfSignedCertificateWithIpAddress("2001:db8::1");

    assertThrows(UaException.class, () -> checkHostnameOrIpAddress(certificate, "[2001:db8::2]"));
    assertThrows(UaException.class, () -> checkHostnameOrIpAddress(certificate, "192.168.0.1"));
  }

  // A host name is matched against DNSName entries only; it must never be resolved to an address
  // and compared against IPAddress entries. Names containing ':' are included because
  // InetAddress.getByName() would hand those to the system resolver.
  @Test
  public void testHostNameIsNotResolvedToIpAddress() throws Exception {
    X509Certificate certificate = createSelfSignedCertificateWithIpAddress("127.0.0.1");

    assertThrows(UaException.class, () -> checkHostnameOrIpAddress(certificate, "localhost"));
    assertThrows(UaException.class, () -> checkHostnameOrIpAddress(certificate, "[not:an:ip]"));
    assertThrows(UaException.class, () -> checkHostnameOrIpAddress(certificate, "not:an:ip"));
  }

  /**
   * A Global Discovery Server certificate group that offers more than one certificate type issues
   * one CA per type, all under the group's single configured subject name, and publishes a CRL for
   * each. The trust list a client pulls then holds several same-named CAs, and PKIX chooses
   * candidate CRLs by issuer name.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void revocationResolvesWhenSeveralCasShareASubjectName(boolean requireCrls) throws Exception {
    Set<X509CRL> crls =
        Set.of(
            CrlTestUtil.generateCrl(sharedNameIssuingCa, rsaKeyPair1.getPrivate()),
            CrlTestUtil.generateCrl(sharedNameEcCa, nistP256KeyPair.getPrivate()));

    PKIXCertPathBuilderResult pathBuilderResult =
        buildTrustedCertPath(
            List.of(sharedNameLeaf), Set.of(sharedNameIssuingCa, sharedNameEcCa), emptySet());

    // Both CRLs are candidates by issuer name and only one of them verifies. Passing both to PKIX
    // unfiltered yields Bad_CertificateRevocationUnknown instead of a successful validation.
    validateTrustedCertPath(
        pathBuilderResult.getCertPath(),
        pathBuilderResult.getTrustAnchor(),
        crls,
        revocationPolicy(requireCrls),
        true);
  }

  /**
   * The revoking CRL must still be honored when a same-named CA's CRL is alongside it. This matters
   * most when unknown status is tolerated: handed both CRLs unfiltered, PKIX reports the status as
   * unknown, and the tolerated unknown status would hide the revocation.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void revocationIsDetectedWhenSeveralCasShareASubjectName(boolean requireCrls) throws Exception {
    Set<X509CRL> crls =
        Set.of(
            CrlTestUtil.generateCrl(sharedNameIssuingCa, rsaKeyPair1.getPrivate(), sharedNameLeaf),
            CrlTestUtil.generateCrl(sharedNameEcCa, nistP256KeyPair.getPrivate()));

    PKIXCertPathBuilderResult pathBuilderResult =
        buildTrustedCertPath(
            List.of(sharedNameLeaf), Set.of(sharedNameIssuingCa, sharedNameEcCa), emptySet());

    UaException e =
        assertThrows(
            UaException.class,
            () ->
                validateTrustedCertPath(
                    pathBuilderResult.getCertPath(),
                    pathBuilderResult.getTrustAnchor(),
                    crls,
                    revocationPolicy(requireCrls),
                    true));

    assertEquals(new StatusCode(StatusCodes.Bad_CertificateRevoked), e.getStatusCode());
  }

  private static Set<ValidationCheck> revocationPolicy(boolean requireCrls) {
    return requireCrls
        ? Set.of(ValidationCheck.REVOCATION_LISTS)
        : ValidationCheck.NO_OPTIONAL_CHECKS;
  }

  /** Creates an end-entity certificate issued by ca-intermediate with the given validity period. */
  private static X509Certificate createCaIssuedLeaf(int notBeforeDays, int notAfterDays)
      throws Exception {

    long now = System.currentTimeMillis();

    return createCaIssuedLeaf(
        caIntermediate,
        testCertificates.getPrivateKey(ALIAS_CA_INTERMEDIATE),
        new Date(now + notBeforeDays * ONE_DAY_MS),
        new Date(now + notAfterDays * ONE_DAY_MS));
  }

  /** Creates an end-entity certificate issued by {@code issuer} with the given validity period. */
  private static X509Certificate createCaIssuedLeaf(
      X509Certificate issuer, PrivateKey issuerKey, Date notBefore, Date notAfter)
      throws Exception {

    return new CaSignedCertificateBuilder(rsaKeyPair1, issuer, issuerKey)
        .setCommonName("Test Leaf Outside Validity Period")
        .setOrganization("Eclipse Milo")
        .setApplicationUri("urn:eclipse:milo:test:leaf-outside-validity-period")
        .setValidity(notBefore, notAfter)
        .setIsCa(false)
        .setKeyUsage(
            KeyUsage.digitalSignature
                | KeyUsage.nonRepudiation
                | KeyUsage.keyEncipherment
                | KeyUsage.dataEncipherment)
        .setExtendedKeyUsage(List.of(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth))
        .build();
  }

  private static X509Certificate createSharedNameCa(KeyPair keyPair, String commonName)
      throws Exception {

    return new SelfSignedCertificateBuilder(keyPair, new CaCertificateGenerator())
        .setCommonName(commonName)
        .setOrganization("Ignition QA")
        .setApplicationUri("urn:eclipse:milo:test:" + commonName.toLowerCase().replace(" ", "-"))
        .build();
  }

  private static X509Certificate createSelfSignedCertificate(String dnsName) throws Exception {
    SelfSignedCertificateBuilder builder =
        new SelfSignedCertificateBuilder(rsaKeyPair1)
            .setApplicationUri("urn:eclipse:milo:test")
            .addDnsName(dnsName);

    return builder.build();
  }

  private static X509Certificate createSelfSignedCertificateWithIpAddress(String ipAddress)
      throws Exception {

    SelfSignedCertificateBuilder builder =
        new SelfSignedCertificateBuilder(rsaKeyPair1)
            .setApplicationUri("urn:eclipse:milo:test")
            .addIpAddress(ipAddress);

    return builder.build();
  }

  private static X509Certificate createExpiredSelfSignedCertificate(KeyPair keyPair)
      throws Exception {
    long now = System.currentTimeMillis();

    return createCertificateWithKeys(
        keyPair.getPublic(),
        keyPair.getPrivate(),
        new Date(now - 2 * ONE_DAY_MS),
        new Date(now - ONE_DAY_MS));
  }

  private static X509Certificate createCertificateWithKeys(
      PublicKey publicKey, PrivateKey privateKey) throws Exception {

    return createCertificateWithKeys(
        publicKey,
        privateKey,
        new Date(System.currentTimeMillis() - ONE_DAY_MS),
        new Date(System.currentTimeMillis() + 365 * ONE_DAY_MS));
  }

  private static X509Certificate createCertificateWithKeys(
      PublicKey publicKey, PrivateKey privateKey, Date notBefore, Date notAfter) throws Exception {

    X500Name subject = new X500Name("CN=Test Certificate");
    BigInteger serialNumber = BigInteger.valueOf(System.currentTimeMillis());

    SubjectPublicKeyInfo publicKeyInfo = SubjectPublicKeyInfo.getInstance(publicKey.getEncoded());

    X509v3CertificateBuilder certBuilder =
        new X509v3CertificateBuilder(
            subject, serialNumber, notBefore, notAfter, subject, publicKeyInfo);

    JcaContentSignerBuilder signerBuilder = new JcaContentSignerBuilder("SHA256WithRSA");
    signerBuilder.setProvider(BOUNCY_CASTLE_PROVIDER);
    ContentSigner signer = signerBuilder.build(privateKey);

    JcaX509CertificateConverter converter = new JcaX509CertificateConverter();
    converter.setProvider(BOUNCY_CASTLE_PROVIDER);
    return converter.getCertificate(certBuilder.build(signer));
  }

  /** Generates a self-signed CA certificate that can sign certificates and CRLs. */
  private static final class CaCertificateGenerator extends SelfSignedCertificateGenerator {

    @Override
    protected void addExtendedKeyUsage(X509v3CertificateBuilder certificateBuilder) {}

    @Override
    protected void addKeyUsage(X509v3CertificateBuilder certificateBuilder) throws CertIOException {
      certificateBuilder.addExtension(
          Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
    }

    @Override
    protected void addBasicConstraints(
        X509v3CertificateBuilder certificateBuilder, BasicConstraints basicConstraints)
        throws CertIOException {

      certificateBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
    }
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
