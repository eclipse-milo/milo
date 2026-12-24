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

import static org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil.buildTrustedCertPath;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.ByteArrayInputStream;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.util.CrlTestUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.validation.CaSignedCertificateBuilder;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Verifies the status codes reported by {@link DefaultClientCertificateValidator} and {@link
 * DefaultServerCertificateValidator} for untrusted versus unbuildable certificate chains.
 *
 * <p>Per OPC 10000-4 §6.1.3 Table 100, a client reports {@code Bad_CertificateUntrusted} for a
 * complete, validly signed chain that contains no trusted certificate, and {@code
 * Bad_CertificateChainIncomplete} for a chain whose issuer is in neither the presented chain nor
 * the trust or issuer list. A server masks every path-building failure to {@code
 * Bad_SecurityChecksFailed}. Chains whose certificates are all available but cannot be built
 * (invalid signatures, expired intermediates, or non-CA roots) preserve {@code
 * Bad_SecurityChecksFailed} and the underlying cause on both sides. A chain completed by a root
 * that only the peer supplies is accepted on both sides when a trusted certificate is on its path.
 */
@NullMarked
class UntrustedServerCertificateStatusTest {

  private static final BouncyCastleProvider BOUNCY_CASTLE_PROVIDER = new BouncyCastleProvider();

  private static X509Certificate selfSigned;
  private static X509Certificate otherSelfSigned;
  private static X509Certificate tamperedSelfSigned;

  private static X509Certificate caRoot;
  private static PrivateKey caRootPrivateKey;
  private static X509Certificate caIntermediate;
  private static X509Certificate caSignedLeaf;
  private static X509Certificate tamperedCaSignedLeaf;
  private static X509Certificate tamperedCaRoot;
  private static X509Certificate expiredIntermediate;
  private static X509Certificate leafUnderExpiredIntermediate;
  private static X509Certificate leafUnderNonCaRoot;
  private static X509Certificate rekeyedIntermediate;
  private static X509Certificate leafUnderRekeyedIntermediate;
  private static X509Certificate otherCaRoot;
  private static X509Certificate caIntermediateUnderOtherRoot;
  private static X509Certificate crossSignedRoot;
  private static X509Certificate futureLeaf;

  private static X509Certificate loopCaA;
  private static X509Certificate loopCaB;
  private static X509Certificate leafUnderLoop;

  private static X509Certificate previousRolloverCa;
  private static X509Certificate intermediateUnderZeroLimit;
  private static X509Certificate rolloverCa;
  private static X509Certificate leafUnderRolloverCa;
  private static X509Certificate rootNamingAnotherKey;
  private static X509Certificate tamperedLeafUnderRootNamingAnotherKey;

  private static X509Certificate brainpoolSelfSigned;
  private static X509Certificate brainpoolRoot;
  private static X509Certificate brainpoolLeaf;

  @BeforeAll
  static void generateCertificates() throws Exception {
    KeyPair rootKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    KeyPair intermediateKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    KeyPair leafKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);

    selfSigned =
        new SelfSignedCertificateBuilder(leafKeyPair)
            .setCommonName("Self-Signed Server")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:self-signed")
            .build();
    tamperedSelfSigned = corruptSignature(selfSigned);

    otherSelfSigned =
        new SelfSignedCertificateBuilder(intermediateKeyPair)
            .setCommonName("Other Self-Signed")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:other")
            .build();

    caRoot = buildCaRoot(rootKeyPair, "Test Root CA", new BasicConstraints(true));
    caRootPrivateKey = rootKeyPair.getPrivate();
    tamperedCaRoot = corruptSignature(caRoot);

    caIntermediate =
        new CaSignedCertificateBuilder(intermediateKeyPair, caRoot, rootKeyPair.getPrivate())
            .setCommonName("Test Intermediate CA")
            .setOrganization("Eclipse Milo")
            .setIsCa(true)
            .setKeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign)
            .build();

    caSignedLeaf =
        new CaSignedCertificateBuilder(
                leafKeyPair, caIntermediate, intermediateKeyPair.getPrivate())
            .setCommonName("CA-Signed Server")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:ca-signed")
            .setIsCa(false)
            .setKeyUsage(
                KeyUsage.digitalSignature
                    | KeyUsage.nonRepudiation
                    | KeyUsage.keyEncipherment
                    | KeyUsage.dataEncipherment)
            .build();
    tamperedCaSignedLeaf = corruptSignature(caSignedLeaf);

    Instant now = Instant.now();
    expiredIntermediate =
        new CaSignedCertificateBuilder(intermediateKeyPair, caRoot, rootKeyPair.getPrivate())
            .setCommonName("Expired Intermediate CA")
            .setOrganization("Eclipse Milo")
            .setIsCa(true)
            .setKeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign)
            .setValidity(
                Date.from(now.minus(30, ChronoUnit.DAYS)), Date.from(now.minus(1, ChronoUnit.DAYS)))
            .build();

    leafUnderExpiredIntermediate =
        new CaSignedCertificateBuilder(
                leafKeyPair, expiredIntermediate, intermediateKeyPair.getPrivate())
            .setCommonName("Leaf Under Expired Intermediate")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:expired-intermediate-leaf")
            .setIsCa(false)
            .setKeyUsage(KeyUsage.digitalSignature)
            .build();

    leafUnderNonCaRoot =
        new CaSignedCertificateBuilder(intermediateKeyPair, selfSigned, leafKeyPair.getPrivate())
            .setCommonName("Leaf Under Non-CA Root")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:non-ca-root-leaf")
            .setIsCa(false)
            .setKeyUsage(KeyUsage.digitalSignature)
            .build();

    // The intermediate CA re-issued with a new key under the same name.
    KeyPair rekeyedIntermediateKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    rekeyedIntermediate =
        buildCa(rekeyedIntermediateKeyPair, caRoot, rootKeyPair, "Test Intermediate CA");
    leafUnderRekeyedIntermediate =
        new CaSignedCertificateBuilder(
                leafKeyPair, rekeyedIntermediate, rekeyedIntermediateKeyPair.getPrivate())
            .setCommonName("Leaf Under Re-keyed Intermediate")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:rekeyed-intermediate-leaf")
            .setIsCa(false)
            .setKeyUsage(KeyUsage.digitalSignature)
            .build();

    // The intermediate CA's name and key, certified by another root.
    KeyPair otherRootKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    otherCaRoot = buildCaRoot(otherRootKeyPair, "Other Root CA", new BasicConstraints(1));
    caIntermediateUnderOtherRoot =
        buildCa(intermediateKeyPair, otherCaRoot, otherRootKeyPair, "Test Intermediate CA");

    // The other root also certifies the first root. This gives the leaf a second path to
    // the other root, with two intermediates where only one is allowed.
    crossSignedRoot = buildCa(rootKeyPair, otherCaRoot, otherRootKeyPair, "Test Root CA");
    futureLeaf =
        new CaSignedCertificateBuilder(
                leafKeyPair, caIntermediate, intermediateKeyPair.getPrivate())
            .setCommonName("Future Leaf")
            .setValidity(
                Date.from(now.plus(1, ChronoUnit.DAYS)), Date.from(now.plus(2, ChronoUnit.DAYS)))
            .build();

    // Two CAs that issue each other, with no root. The first "Loop CA A" only exists to issue
    // "Loop CA B"; the "Loop CA A" that B issues has the same name and key.
    KeyPair loopKeyPairA = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    KeyPair loopKeyPairB = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    X509Certificate loopCaAUnderRoot = buildCa(loopKeyPairA, caRoot, rootKeyPair, "Loop CA A");
    loopCaB = buildCa(loopKeyPairB, loopCaAUnderRoot, loopKeyPairA, "Loop CA B");
    loopCaA = buildCa(loopKeyPairA, loopCaB, loopKeyPairB, "Loop CA A");
    leafUnderLoop =
        new CaSignedCertificateBuilder(leafKeyPair, loopCaA, loopKeyPairA.getPrivate())
            .setCommonName("Leaf Under Loop")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:loop-leaf")
            .setIsCa(false)
            .setKeyUsage(KeyUsage.digitalSignature)
            .build();

    // A CA key rollover certificate (RFC 5280 §6.1): the CA's new key, issued in the CA's own name
    // and signed by its previous key.
    KeyPair previousRolloverKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    KeyPair rolloverKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    previousRolloverCa =
        buildCaRoot(previousRolloverKeyPair, "Rollover CA", new BasicConstraints(0));
    intermediateUnderZeroLimit =
        buildCa(
            intermediateKeyPair,
            previousRolloverCa,
            previousRolloverKeyPair,
            "Test Intermediate CA");
    rolloverCa =
        buildCa(rolloverKeyPair, previousRolloverCa, previousRolloverKeyPair, "Rollover CA");
    leafUnderRolloverCa =
        new CaSignedCertificateBuilder(leafKeyPair, rolloverCa, rolloverKeyPair.getPrivate())
            .setCommonName("Leaf Under Rollover CA")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:rollover-leaf")
            .setIsCa(false)
            .setKeyUsage(KeyUsage.digitalSignature)
            .build();

    // A self-signed CA root whose authority key identifier names another key. RFC 5280 does not
    // allow it, but path building never checks a trust anchor's authority key identifier.
    KeyPair rootNamingAnotherKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    rootNamingAnotherKey =
        new SelfSignedCertificateBuilder(
                rootNamingAnotherKeyPair, new CaRootGenerator(intermediateKeyPair.getPublic()))
            .setCommonName("Root CA Naming Another Key")
            .setOrganization("Eclipse Milo")
            .build();
    tamperedLeafUnderRootNamingAnotherKey =
        corruptSignature(
            new CaSignedCertificateBuilder(
                    leafKeyPair, rootNamingAnotherKey, rootNamingAnotherKeyPair.getPrivate())
                .setCommonName("Leaf Under Root CA Naming Another Key")
                .setOrganization("Eclipse Milo")
                .setApplicationUri("urn:milo:test:root-naming-another-key-leaf")
                .setIsCa(false)
                .setKeyUsage(KeyUsage.digitalSignature)
                .build());

    // Brainpool P-256r1 certificates exercise the Bouncy Castle fallback in certificateIsSelfSigned
    // and buildCertPath when evaluating untrusted chains.
    KeyPair bpRootKeyPair = generateBrainpoolKeyPair("brainpoolP256r1");
    KeyPair bpLeafKeyPair = generateBrainpoolKeyPair("brainpoolP256r1");
    brainpoolSelfSigned =
        new SelfSignedCertificateBuilder(bpLeafKeyPair)
            .setCommonName("Brainpool Self-Signed")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:bp-self-signed")
            .setSignatureAlgorithm("SHA256withECDSA")
            .build();

    brainpoolRoot = buildEcCaRoot(bpRootKeyPair, "Brainpool Root CA");
    brainpoolLeaf =
        new CaSignedCertificateBuilder(bpLeafKeyPair, brainpoolRoot, bpRootKeyPair.getPrivate())
            .setCommonName("Brainpool CA-Signed Leaf")
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:milo:test:bp-leaf")
            .setIsCa(false)
            .setKeyUsage(KeyUsage.digitalSignature)
            .setSignatureAlgorithm(CaSignedCertificateBuilder.SA_SHA256_ECDSA)
            .build();
  }

  static Stream<Arguments> untrustedCompleteChains() {
    return Stream.of(
        arguments("self-signed with empty trust list", List.of(selfSigned), trustList()),
        arguments(
            "self-signed with unrelated cert trusted",
            List.of(selfSigned),
            trustList(otherSelfSigned)),
        arguments(
            "complete CA-issued chain with empty trust list",
            List.of(caSignedLeaf, caIntermediate, caRoot),
            trustList()),
        arguments(
            "complete CA-issued chain with unrelated cert trusted",
            List.of(caSignedLeaf, caIntermediate, caRoot),
            trustList(otherSelfSigned)),
        arguments(
            "CA-issued chain with root in issuer list only",
            List.of(caSignedLeaf, caIntermediate),
            issuerList(caRoot)),
        arguments(
            "Brainpool self-signed with empty trust list",
            List.of(brainpoolSelfSigned),
            trustList()),
        arguments(
            "Brainpool complete CA-issued chain with empty trust list",
            List.of(brainpoolLeaf, brainpoolRoot),
            trustList()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("untrustedCompleteChains")
  void clientReportsBadCertificateUntrustedAndQuarantines(
      String label, List<X509Certificate> chain, TrustListManager trustListManager) {

    var quarantine = new MemoryCertificateQuarantine();
    var validator = new DefaultClientCertificateValidator(trustListManager, quarantine);

    UaException error =
        assertThrows(
            UaException.class, () -> validator.validateCertificateChain(chain, null, null));

    assertEquals(StatusCodes.Bad_CertificateUntrusted, error.getStatusCode().value());
    assertTrue(quarantine.getRejectedCertificates().containsAll(chain));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("untrustedCompleteChains")
  void serverMasksUntrustedChainToBadSecurityChecksFailed(
      String label, List<X509Certificate> chain, TrustListManager trustListManager) {

    var quarantine = new MemoryCertificateQuarantine();
    var validator = new DefaultServerCertificateValidator(trustListManager, quarantine);

    UaException error =
        assertThrows(
            UaException.class, () -> validator.validateCertificateChain(chain, null, null));

    assertEquals(StatusCodes.Bad_SecurityChecksFailed, error.getStatusCode().value());
    assertTrue(quarantine.getRejectedCertificates().containsAll(chain));
  }

  @Test
  void trustedChainsSucceedWithoutQuarantine() {
    var selfSignedQuarantine = new MemoryCertificateQuarantine();
    var selfSignedValidator =
        new DefaultClientCertificateValidator(trustList(selfSigned), selfSignedQuarantine);
    assertDoesNotThrow(
        () -> selfSignedValidator.validateCertificateChain(List.of(selfSigned), null, null));
    assertTrue(selfSignedQuarantine.getRejectedCertificates().isEmpty());

    var caQuarantine = new MemoryCertificateQuarantine();
    var caValidator = new DefaultClientCertificateValidator(trustList(caRoot), caQuarantine);
    assertDoesNotThrow(
        () ->
            caValidator.validateCertificateChain(
                List.of(caSignedLeaf, caIntermediate, caRoot), null, null));
    assertTrue(caQuarantine.getRejectedCertificates().isEmpty());
  }

  static Stream<Arguments> trustedChainsCompletedByPeer() {
    return Stream.of(
        arguments(
            "trusted leaf, peer-supplied intermediate and root",
            List.of(caSignedLeaf, caIntermediate, caRoot),
            trustList(caSignedLeaf)),
        arguments(
            "trusted intermediate, peer-supplied root",
            List.of(caSignedLeaf, caIntermediate, caRoot),
            trustList(caIntermediate)),
        arguments(
            "trusted intermediate not sent by the peer, peer-supplied root",
            List.of(caSignedLeaf, caRoot),
            trustList(caIntermediate)),
        // The path builder prefers the untrusted certificate with the intermediate's name and key,
        // because it leads to a root in the issuer list. A path to a configured root with nothing
        // trusted on it must not stop the retry with the peer's root.
        arguments(
            "trusted intermediate, peer-supplied root, same-key CA under issuer-list root",
            List.of(caSignedLeaf, caIntermediate, caRoot),
            trustAndIssuerLists(
                List.of(caIntermediate), List.of(caIntermediateUnderOtherRoot, otherCaRoot))));
  }

  // Part 4 §6.1.3: the certificates needed to determine trust "may be stored locally or they may
  // be provided with the application Certificate". A root the peer supplies completes the path to
  // a trusted certificate; it is never trusted itself.
  @ParameterizedTest(name = "{0}")
  @MethodSource("trustedChainsCompletedByPeer")
  void trustedChainCompletedByPeerIsAcceptedOnBothSides(
      String label, List<X509Certificate> chain, TrustListManager trustListManager) {

    var clientQuarantine = new MemoryCertificateQuarantine();
    var clientValidator = new DefaultClientCertificateValidator(trustListManager, clientQuarantine);
    assertDoesNotThrow(() -> clientValidator.validateCertificateChain(chain, null, null));
    assertTrue(clientQuarantine.getRejectedCertificates().isEmpty());

    var serverQuarantine = new MemoryCertificateQuarantine();
    var serverValidator = new DefaultServerCertificateValidator(trustListManager, serverQuarantine);
    assertDoesNotThrow(() -> serverValidator.validateCertificateChain(chain, null, null));
    assertTrue(serverQuarantine.getRejectedCertificates().isEmpty());
  }

  // RFC 5280 §4.2.1.9 excludes self-issued CAs from the limit. The rollover certificate
  // changes keys without changing names, so a root with pathLenConstraint=0 still permits it.
  @Test
  void selfIssuedRolloverDoesNotCountAgainstRootPathLength() throws Exception {
    List<X509Certificate> chain = List.of(leafUnderRolloverCa, rolloverCa);
    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(chain, List.of(previousRolloverCa), List.of());

    assertEquals(chain, result.getCertPath().getCertificates());
  }

  // The JDK can finish the longer path first. Discarding its root would also lose the
  // conforming path through the same intermediate key certified directly by that root.
  @Test
  void shorterPathToTheSameRootRemainsUsable() throws Exception {
    List<X509Certificate> chain = List.of(caSignedLeaf, caIntermediateUnderOtherRoot);
    PKIXCertPathBuilderResult result =
        buildTrustedCertPath(chain, List.of(otherCaRoot), List.of(caIntermediate, crossSignedRoot));

    assertEquals(chain, result.getCertPath().getCertificates());
  }

  // Trusting an intermediate does not make it a trust anchor. The path still runs to the root the
  // peer supplied and is validated like any other, so that root's CRL, found in the issuer list,
  // revokes the trusted intermediate.
  @Test
  void trustedIntermediateRevokedUnderPeerSuppliedRootIsRejected() throws Exception {
    X509CRL crl = CrlTestUtil.generateCrl(caRoot, caRootPrivateKey, caIntermediate);

    var trustListManager = new MemoryTrustListManager();
    trustListManager.setTrustedCertificates(List.of(caIntermediate));
    trustListManager.setIssuerCrls(List.of(crl));

    List<X509Certificate> chain = List.of(caSignedLeaf, caIntermediate, caRoot);

    var clientValidator =
        new DefaultClientCertificateValidator(trustListManager, new MemoryCertificateQuarantine());
    UaException clientError =
        assertThrows(
            UaException.class, () -> clientValidator.validateCertificateChain(chain, null, null));
    assertEquals(StatusCodes.Bad_CertificateIssuerRevoked, clientError.getStatusCode().value());

    var serverValidator =
        new DefaultServerCertificateValidator(trustListManager, new MemoryCertificateQuarantine());
    UaException serverError =
        assertThrows(
            UaException.class, () -> serverValidator.validateCertificateChain(chain, null, null));
    assertEquals(StatusCodes.Bad_SecurityChecksFailed, serverError.getStatusCode().value());
  }

  static Stream<Arguments> missingIssuerChains() {
    return Stream.of(
        arguments(
            "CA-issued leaf with missing issuers",
            List.of(caSignedLeaf),
            trustList(),
            caIntermediate.getSubjectX500Principal()),
        arguments(
            "CA-issued leaf and intermediate with missing root",
            List.of(caSignedLeaf, caIntermediate),
            trustList(),
            caRoot.getSubjectX500Principal()),
        arguments(
            "CA-issued leaf whose intermediate is in the issuer list but whose root is missing",
            List.of(caSignedLeaf),
            issuerList(caIntermediate),
            caRoot.getSubjectX500Principal()),
        arguments(
            "CA-issued leaf whose intermediate was re-keyed, with only the old key configured",
            List.of(leafUnderRekeyedIntermediate),
            trustAndIssuerLists(List.of(caRoot), List.of(caIntermediate)),
            rekeyedIntermediate.getSubjectX500Principal()),
        // The rollover certificate's subject and issuer names are equal, but it is no root: its
        // issuer is the CA's previous key.
        arguments(
            "CA-issued leaf under a CA key rollover certificate, with the previous key missing",
            List.of(leafUnderRolloverCa, rolloverCa),
            trustList(),
            rolloverCa.getIssuerX500Principal()));
  }

  // Part 4 §6.1.3 Table 100: the Build Certificate Chain step fails with
  // Bad_CertificateChainIncomplete, and a Server reports Bad_SecurityChecksFailed back to the
  // Client. An issuer counts as found in the presented chain or either list, matched by name and,
  // when both certificates carry them, by key identifier; the message names the one not found.
  @ParameterizedTest(name = "{0}")
  @MethodSource("missingIssuerChains")
  void clientReportsChainIncompleteAndServerMasksIt(
      String label,
      List<X509Certificate> chain,
      TrustListManager trustListManager,
      X500Principal missingIssuer) {

    var clientQuarantine = new MemoryCertificateQuarantine();
    var clientValidator = new DefaultClientCertificateValidator(trustListManager, clientQuarantine);

    UaException clientError =
        assertThrows(
            UaException.class, () -> clientValidator.validateCertificateChain(chain, null, null));
    assertEquals(StatusCodes.Bad_CertificateChainIncomplete, clientError.getStatusCode().value());
    assertTrue(
        clientError.getMessage().contains(missingIssuer.getName()),
        "message must name the missing issuer: " + clientError.getMessage());
    assertNotNull(clientError.getCause());
    assertTrue(clientQuarantine.getRejectedCertificates().containsAll(chain));

    var serverValidator =
        new DefaultServerCertificateValidator(trustListManager, new MemoryCertificateQuarantine());

    UaException serverError =
        assertThrows(
            UaException.class, () -> serverValidator.validateCertificateChain(chain, null, null));
    assertEquals(StatusCodes.Bad_SecurityChecksFailed, serverError.getStatusCode().value());
  }

  static Stream<Arguments> unbuildableChains() {
    return Stream.of(
        arguments(
            "self-signed leaf with corrupted signature", List.of(tamperedSelfSigned), trustList()),
        arguments(
            "CA-issued chain with corrupted leaf signature",
            List.of(tamperedCaSignedLeaf, caIntermediate, caRoot),
            trustList()),
        arguments(
            "CA-issued chain with corrupted root signature",
            List.of(caSignedLeaf, caIntermediate, tamperedCaRoot),
            trustList()),
        // The root is self-signed, so its own key issued it, whatever key its authority key
        // identifier names.
        arguments(
            "CA-issued chain with corrupted leaf signature, under a root naming another key",
            List.of(tamperedLeafUnderRootNamingAnotherKey, rootNamingAnotherKey),
            trustList()),
        arguments(
            "CA-issued chain with expired intermediate CA",
            List.of(leafUnderExpiredIntermediate, expiredIntermediate, caRoot),
            trustList()),
        arguments(
            "multi-cert chain anchored by non-CA self-signed cert",
            List.of(leafUnderNonCaRoot, selfSigned),
            trustList()),
        // A trusted certificate does not excuse the rest of the path from any check.
        arguments(
            "trusted leaf under a peer-supplied non-CA root",
            List.of(leafUnderNonCaRoot, selfSigned),
            trustList(leafUnderNonCaRoot)),
        arguments(
            "trusted leaf under a peer-supplied expired intermediate CA",
            List.of(leafUnderExpiredIntermediate, expiredIntermediate, caRoot),
            trustList(leafUnderExpiredIntermediate)),
        // Part 6 §6.2.4 limits the number of intermediate CAs even when the root is a
        // PKIX trust anchor. Only the path built at the future leaf's notBefore reaches
        // that root, so it must enforce the same limit before diagnosing a date error.
        arguments(
            "trusted root permits no intermediate CAs",
            List.of(caSignedLeaf, intermediateUnderZeroLimit),
            trustList(previousRolloverCa)),
        arguments(
            "trusted intermediate, peer-supplied root permits only one intermediate",
            List.of(caSignedLeaf, caIntermediate, crossSignedRoot, otherCaRoot),
            trustList(caIntermediate)),
        arguments(
            "future leaf, issuer-list root permits only one intermediate",
            List.of(futureLeaf, caIntermediate, crossSignedRoot),
            trustAndIssuerLists(List.of(caIntermediate), List.of(otherCaRoot))),
        // The peer chooses the presented chain. Looking for issuers must end on CAs that issue
        // each other: no issuer is missing, and no root can be reached.
        arguments(
            "CA certificates that issue each other with no root",
            List.of(leafUnderLoop, loopCaA, loopCaB),
            trustList()));
  }

  // Each chain fails for a reason other than a missing issuer. A separate thread lets the timeout
  // stop a search for issuers that never ends.
  @ParameterizedTest(name = "{0}")
  @MethodSource("unbuildableChains")
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void unbuildableChainsKeepBadSecurityChecksFailedAndCause(
      String label, List<X509Certificate> chain, TrustListManager trustListManager) {

    var clientQuarantine = new MemoryCertificateQuarantine();
    var clientValidator = new DefaultClientCertificateValidator(trustListManager, clientQuarantine);

    UaException clientError =
        assertThrows(
            UaException.class, () -> clientValidator.validateCertificateChain(chain, null, null));
    assertEquals(StatusCodes.Bad_SecurityChecksFailed, clientError.getStatusCode().value());
    assertNotNull(clientError.getCause());
    assertTrue(clientQuarantine.getRejectedCertificates().containsAll(chain));

    var serverQuarantine = new MemoryCertificateQuarantine();
    var serverValidator = new DefaultServerCertificateValidator(trustListManager, serverQuarantine);

    UaException serverError =
        assertThrows(
            UaException.class, () -> serverValidator.validateCertificateChain(chain, null, null));
    assertEquals(StatusCodes.Bad_SecurityChecksFailed, serverError.getStatusCode().value());
  }

  private static X509Certificate buildCaRoot(
      KeyPair keyPair, String commonName, BasicConstraints constraints) throws Exception {
    return new SelfSignedCertificateBuilder(
            keyPair, new CaRootGenerator(keyPair.getPublic(), constraints))
        .setCommonName(commonName)
        .setOrganization("Eclipse Milo")
        .build();
  }

  private static X509Certificate buildCa(
      KeyPair keyPair, X509Certificate issuer, KeyPair issuerKeyPair, String commonName)
      throws Exception {

    return new CaSignedCertificateBuilder(keyPair, issuer, issuerKeyPair.getPrivate())
        .setCommonName(commonName)
        .setOrganization("Eclipse Milo")
        .setIsCa(true)
        .setKeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign)
        .build();
  }

  private static X509Certificate buildEcCaRoot(KeyPair keyPair, String commonName)
      throws Exception {
    return new SelfSignedCertificateBuilder(keyPair, new CaRootGenerator(keyPair.getPublic()))
        .setCommonName(commonName)
        .setOrganization("Eclipse Milo")
        .setSignatureAlgorithm("SHA256withECDSA")
        .build();
  }

  private static KeyPair generateBrainpoolKeyPair(String curveName) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", BOUNCY_CASTLE_PROVIDER);
    generator.initialize(new ECGenParameterSpec(curveName));
    return generator.generateKeyPair();
  }

  private static X509Certificate corruptSignature(X509Certificate certificate) throws Exception {
    byte[] encoded = certificate.getEncoded();
    encoded[encoded.length - 1] ^= 0xFF;
    return (X509Certificate)
        CertificateFactory.getInstance("X.509")
            .generateCertificate(new ByteArrayInputStream(encoded));
  }

  private static TrustListManager trustList(X509Certificate... trusted) {
    var manager = new MemoryTrustListManager();
    manager.setTrustedCertificates(List.of(trusted));
    return manager;
  }

  private static TrustListManager issuerList(X509Certificate... issuers) {
    var manager = new MemoryTrustListManager();
    manager.setIssuerCertificates(List.of(issuers));
    return manager;
  }

  private static TrustListManager trustAndIssuerLists(
      List<X509Certificate> trusted, List<X509Certificate> issuers) {

    var manager = new MemoryTrustListManager();
    manager.setTrustedCertificates(trusted);
    manager.setIssuerCertificates(issuers);
    return manager;
  }

  private static final class CaRootGenerator extends SelfSignedCertificateGenerator {

    private final PublicKey authorityKey;
    private final BasicConstraints constraints;

    /**
     * @param authorityKey the key the root's authority key identifier names, normally the root's
     *     own.
     */
    CaRootGenerator(PublicKey authorityKey) {
      this(authorityKey, new BasicConstraints(true));
    }

    CaRootGenerator(PublicKey authorityKey, BasicConstraints constraints) {
      this.authorityKey = authorityKey;
      this.constraints = constraints;
    }

    @Override
    protected void addAuthorityKeyIdentifier(
        X509v3CertificateBuilder certificateBuilder, KeyPair keyPair)
        throws CertIOException, NoSuchAlgorithmException {

      certificateBuilder.addExtension(
          Extension.authorityKeyIdentifier,
          false,
          new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(authorityKey));
    }

    @Override
    protected void addBasicConstraints(
        X509v3CertificateBuilder certificateBuilder, BasicConstraints basicConstraints)
        throws CertIOException {
      certificateBuilder.addExtension(Extension.basicConstraints, true, constraints);
    }

    @Override
    protected void addKeyUsage(X509v3CertificateBuilder certificateBuilder) throws CertIOException {
      certificateBuilder.addExtension(
          Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
    }
  }
}
