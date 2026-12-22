/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util.validation;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Security;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.List;
import java.util.Set;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.CRLReason;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.X509v2CRLBuilder;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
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
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.util.CertificateKeyUsage;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.internal.TestCertificateBuilder;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Brainpool certificates cannot be signature-verified by the JDK's default JCA providers (SunEC
 * throws "Curve not supported"). These tests pin that certificate trust-path validation is
 * provider-aware: self-signed Brainpool trust anchors and CA-signed Brainpool chains must validate
 * whether or not Bouncy Castle is registered as a JCA provider, so Brainpool policies work with the
 * default certificate validators without requiring operators to insert BC at JCA position 1.
 */
@NullMarked
@Isolated
class BrainpoolCertificateValidationTest {

  private static final BouncyCastleProvider BOUNCY_CASTLE_PROVIDER = new BouncyCastleProvider();

  private static final SecurityPolicyProfile BRAINPOOL_P384_PROFILE =
      SecurityPolicy.ECC_brainpoolP384r1_AesGcm.getProfile();

  // Validation must not depend on the global provider list, so snapshot whether BC was registered
  // before each test and restore that exact state afterward. configureSignatureProvider() registers
  // BC append-only for CA-signed chains, which would otherwise leak into sibling test classes.
  private boolean bcWasRegistered;

  @AfterEach
  void restoreBcRegistration() {
    boolean registeredNow = Security.getProvider("BC") != null;
    if (registeredNow && !bcWasRegistered) {
      Security.removeProvider("BC");
    } else if (!registeredNow && bcWasRegistered) {
      Security.addProvider(BOUNCY_CASTLE_PROVIDER);
    }
  }

  // Without this fix the self-signed Brainpool cert never becomes a trust anchor: the provider-less
  // cert.verify(key) throws SignatureException("Curve not supported"), certificateIsSelfSigned()
  // returns false, and PKIXBuilderParameters then rejects the empty trust-anchor set.
  @Test
  void selfSignedBrainpoolIsTrustAnchorWithoutBouncyCastleRegistered() throws Exception {
    startWithBouncyCastleRemoved();

    X509Certificate selfSigned = sunDecode(generateSelfSignedBrainpoolP384());

    assertTrue(CertificateValidationUtil.certificateIsSelfSigned(selfSigned));
    assertDoesNotThrow(() ->
        serverValidator(selfSigned, Set.of())
            .validateCertificateChain(List.of(selfSigned), null, null, BRAINPOOL_P384_PROFILE));
  }

  // The same path must also work when BC is registered as the lowest-precedence provider; SunEC
  // still wins provider selection for EC keys, so the BC-aware fallback is exercised either way.
  @Test
  void selfSignedBrainpoolIsTrustAnchorWithBouncyCastleAppended() throws Exception {
    startWithBouncyCastleAppended();

    X509Certificate selfSigned = sunDecode(generateSelfSignedBrainpoolP384());

    assertTrue(CertificateValidationUtil.certificateIsSelfSigned(selfSigned));
    assertDoesNotThrow(() ->
        serverValidator(selfSigned, Set.of())
            .validateCertificateChain(List.of(selfSigned), null, null, BRAINPOOL_P384_PROFILE));
  }

  // CA-signed Brainpool chains fail the same way inside the SUN PKIX validator, which verifies each
  // link's signature through the default providers; signature verification must be routed to BC for
  // both path building and path validation.
  @Test
  void caSignedBrainpoolChainValidatesWithoutBouncyCastleRegistered() throws Exception {
    startWithBouncyCastleRemoved();

    BrainpoolChain chain = generateCaSignedBrainpoolP384Chain();

    assertTrue(CertificateValidationUtil.certificateIsSelfSigned(chain.root()));
    assertDoesNotThrow(() ->
        serverValidator(chain.root(), Set.of(chain.root()))
            .validateCertificateChain(List.of(chain.leaf()), null, null, BRAINPOOL_P384_PROFILE));
  }

  @Test
  void caSignedBrainpoolChainValidatesWithBouncyCastleAppended() throws Exception {
    startWithBouncyCastleAppended();

    BrainpoolChain chain = generateCaSignedBrainpoolP384Chain();

    assertDoesNotThrow(() ->
        serverValidator(chain.root(), Set.of(chain.root()))
            .validateCertificateChain(List.of(chain.leaf()), null, null, BRAINPOOL_P384_PROFILE));
  }

  // An untrusted certificate is kept for the administrator to approve, and a client reports it as
  // untrusted, only once its signature is verified. That verification needs Bouncy Castle too. The
  // server keeps it as well, but tells its peer only that a security check failed.
  @Test
  void untrustedBrainpoolCertificatesAreReportedAsUntrusted() throws Exception {
    startWithBouncyCastleRemoved();

    X509Certificate selfSigned = sunDecode(generateSelfSignedBrainpoolP384());
    BrainpoolChain chain = generateCaSignedBrainpoolP384Chain();

    assertReportedAsUntrusted(List.of(selfSigned), Set.of());
    assertReportedAsUntrusted(List.of(chain.leaf(), chain.root()), Set.of(chain.root()));
  }

  private static void assertReportedAsUntrusted(
      List<X509Certificate> chain, Set<X509Certificate> approvedUriIssuers) {

    var clientQuarantine = new MemoryCertificateQuarantine();
    var clientValidator =
        new DefaultClientCertificateValidator(
            new MemoryTrustListManager(),
            ValidationCheck.NO_OPTIONAL_CHECKS,
            clientQuarantine,
            approvedUriIssuers);

    UaException clientError =
        assertThrows(
            UaException.class, () -> clientValidator.validateCertificateChain(chain, null, null));

    assertEquals(StatusCodes.Bad_CertificateUntrusted, clientError.getStatusCode().value());
    assertTrue(clientQuarantine.getRejectedCertificates().containsAll(chain));

    var serverQuarantine = new MemoryCertificateQuarantine();
    var serverValidator =
        new DefaultServerCertificateValidator(
            new MemoryTrustListManager(),
            ValidationCheck.NO_OPTIONAL_CHECKS,
            serverQuarantine,
            approvedUriIssuers);

    UaException serverError =
        assertThrows(
            UaException.class, () -> serverValidator.validateCertificateChain(chain, null, null));

    assertEquals(StatusCodes.Bad_SecurityChecksFailed, serverError.getStatusCode().value());
    assertTrue(serverQuarantine.getRejectedCertificates().containsAll(chain));
  }

  // A valid CRL must reach the revocation checker even when missing CRLs are allowed. Otherwise
  // provider failures during CRL selection silently turn a revoked certificate into an accepted
  // one.
  @ParameterizedTest
  @CsvSource({"256, false", "256, true", "384, false", "384, true"})
  void revokedBrainpoolLeafIsRejected(int keySize, boolean requireCrl) throws Exception {
    startWithBouncyCastleRemoved();

    BrainpoolChain chain = generateCaSignedBrainpoolChain(keySize);
    X509CRL crl = generateCrl(chain, chain.leaf());
    Set<ValidationCheck> checks =
        requireCrl ? Set.of(ValidationCheck.REVOCATION_LISTS) : ValidationCheck.NO_OPTIONAL_CHECKS;

    UaException e = assertThrows(UaException.class, () -> validateChain(chain, crl, checks));

    assertEquals(StatusCodes.Bad_CertificateRevoked, e.getStatusCode().value());
  }

  // Requiring a CRL also protects legitimate connections: an unsupported default provider must not
  // make a valid, empty Brainpool CRL appear to be missing.
  @ParameterizedTest
  @ValueSource(ints = {256, 384})
  void unrevokedBrainpoolLeafIsAcceptedWithRequiredCrl(int keySize) throws Exception {
    startWithBouncyCastleRemoved();

    BrainpoolChain chain = generateCaSignedBrainpoolChain(keySize);
    X509CRL crl = generateCrl(chain);

    assertDoesNotThrow(() -> validateChain(chain, crl, Set.of(ValidationCheck.REVOCATION_LISTS)));
  }

  private static void validateChain(BrainpoolChain chain, X509CRL crl, Set<ValidationCheck> checks)
      throws UaException {
    // This root has a URI and permits digitalSignature. Approving its use as a CA must still
    // leave signature verification and revocation checking in force.
    PKIXCertPathBuilderResult path =
        CertificateValidationUtil.buildTrustedCertPath(
            List.of(chain.leaf()), Set.of(chain.root()), Set.of(), Set.of(chain.root()));

    CertificateValidationUtil.validateTrustedCertPath(
        path.getCertPath(), path.getTrustAnchor(), List.of(crl), checks, true, chain.profile());
  }

  private static X509CRL generateCrl(BrainpoolChain chain, X509Certificate... revoked)
      throws Exception {
    var builder =
        new X509v2CRLBuilder(
            X500Name.getInstance(chain.root().getSubjectX500Principal().getEncoded()),
            new Date(System.currentTimeMillis() - 60_000));
    builder.setNextUpdate(new Date(System.currentTimeMillis() + 600_000));
    builder.addExtension(
        Extension.authorityKeyIdentifier,
        false,
        new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(chain.root()));
    for (X509Certificate certificate : revoked) {
      builder.addCRLEntry(
          certificate.getSerialNumber(),
          new Date(System.currentTimeMillis() - 60_000),
          CRLReason.privilegeWithdrawn);
    }

    ContentSigner signer =
        new JcaContentSignerBuilder("SHA384withECDSA")
            .setProvider(BOUNCY_CASTLE_PROVIDER)
            .build(chain.rootKey());

    // Use the same decoder as trust-list ingestion, rather than a BC CRL object.
    return CertificateUtil.decodeCrl(builder.build(signer).getEncoded());
  }

  private void startWithBouncyCastleRemoved() {
    bcWasRegistered = Security.getProvider("BC") != null;
    Security.removeProvider("BC");
  }

  private void startWithBouncyCastleAppended() {
    bcWasRegistered = Security.getProvider("BC") != null;
    if (!bcWasRegistered) {
      Security.addProvider(BOUNCY_CASTLE_PROVIDER);
    }
  }

  private static DefaultServerCertificateValidator serverValidator(
      X509Certificate trusted, Set<X509Certificate> approvedUriIssuers) {
    MemoryTrustListManager trustListManager = new MemoryTrustListManager();
    trustListManager.addTrustedCertificate(trusted);

    // NO_OPTIONAL_CHECKS mirrors the default server validator: it isolates the signature/trust-path
    // verification under test rather than failing on absent CRLs for the CA-signed chain.
    return new DefaultServerCertificateValidator(
        trustListManager,
        ValidationCheck.NO_OPTIONAL_CHECKS,
        new MemoryCertificateQuarantine(),
        approvedUriIssuers);
  }

  private static X509Certificate generateSelfSignedBrainpoolP384() throws Exception {
    KeyPair keyPair = SelfSignedCertificateGenerator.generateBrainpoolP384r1KeyPair();

    return SelfSignedCertificateBuilder.forEccApplicationCertificate(keyPair)
        .setApplicationUri("urn:eclipse:milo:test:brainpool")
        .addDnsName("localhost")
        .build();
  }

  private static BrainpoolChain generateCaSignedBrainpoolP384Chain() throws Exception {
    return generateCaSignedBrainpoolChain(384);
  }

  private static BrainpoolChain generateCaSignedBrainpoolChain(int keySize) throws Exception {
    KeyPair rootKeyPair = generateBrainpoolKeyPair(keySize);
    X509Certificate root =
        TestCertificateBuilder.selfSigned(rootKeyPair)
            .setProvider(BOUNCY_CASTLE_PROVIDER)
            .setCa()
            .setNonCriticalKeyUsage(
                CertificateKeyUsage.KEY_CERT_SIGN,
                CertificateKeyUsage.CRL_SIGN,
                CertificateKeyUsage.DIGITAL_SIGNATURE)
            .setCommonName("Brainpool Root CA")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:eclipse:milo:test:brainpool-root")
            .setSignatureAlgorithm(SelfSignedCertificateBuilder.SA_SHA384_ECDSA)
            .build();

    KeyPair leafKeyPair = generateBrainpoolKeyPair(keySize);
    X509Certificate leaf =
        TestCertificateBuilder.issued(leafKeyPair, root, rootKeyPair.getPrivate())
            .setProvider(BOUNCY_CASTLE_PROVIDER)
            .setCommonName("Brainpool Leaf")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:eclipse:milo:test:brainpool-leaf")
            .addDnsName("localhost")
            .setKeyUsage(CertificateKeyUsage.DIGITAL_SIGNATURE)
            .setSignatureAlgorithm(SelfSignedCertificateBuilder.SA_SHA384_ECDSA)
            .build();

    // Trust-list and wire certificates are decoded by the default (Sun) CertificateFactory in
    // production, so both ends of the chain are Sun objects here.
    SecurityPolicyProfile profile =
        keySize == 256
            ? SecurityPolicy.ECC_brainpoolP256r1_AesGcm.getProfile()
            : BRAINPOOL_P384_PROFILE;
    return new BrainpoolChain(sunDecode(root), sunDecode(leaf), rootKeyPair.getPrivate(), profile);
  }

  private static KeyPair generateBrainpoolKeyPair(int keySize) throws Exception {
    return keySize == 256
        ? SelfSignedCertificateGenerator.generateBrainpoolP256r1KeyPair()
        : SelfSignedCertificateGenerator.generateBrainpoolP384r1KeyPair();
  }

  /** Re-decode a certificate via the default (Sun) {@link CertificateFactory}, as on the wire. */
  private static X509Certificate sunDecode(X509Certificate certificate) throws Exception {
    CertificateFactory certificateFactory = CertificateFactory.getInstance("X.509");

    return (X509Certificate)
        certificateFactory.generateCertificate(new ByteArrayInputStream(certificate.getEncoded()));
  }

  private record BrainpoolChain(
      X509Certificate root,
      X509Certificate leaf,
      PrivateKey rootKey,
      SecurityPolicyProfile profile) {}
}
