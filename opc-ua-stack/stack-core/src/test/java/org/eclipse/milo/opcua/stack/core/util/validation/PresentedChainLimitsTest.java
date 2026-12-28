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

import static org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil.buildTrustedCertPath;
import static org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil.validateTrustedCertPath;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.Provider;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertPath;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.CertificateParsingException;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.CertPolicyId;
import org.bouncycastle.asn1.x509.CertificatePolicies;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.GeneralSubtree;
import org.bouncycastle.asn1.x509.NameConstraints;
import org.bouncycastle.asn1.x509.PolicyConstraints;
import org.bouncycastle.asn1.x509.PolicyInformation;
import org.bouncycastle.asn1.x509.PolicyMappings;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class PresentedChainLimitsTest {

  private static final String POLICY_A = "1.3.6.1.4.1.99999.1";
  private static final String POLICY_B = "1.3.6.1.4.1.99999.2";

  private static KeyPair caKeyPair;
  private static KeyPair otherKeyPair;
  private static X509Certificate root;

  @BeforeAll
  static void createRoot() throws Exception {
    caKeyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    otherKeyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    root = createCa("root", "root");
  }

  // RFC 5280 §4.2.1.4 forbids repeating a policy, but the JDK does not check that, and its policy
  // tree doubles with every repetition. A CA certificate the operator installed keeps working even
  // if it breaks the rule, also when the peer sends it along.
  @Test
  void repeatedPolicyIsRefusedUnlessTheCertificateIsConfigured() throws Exception {
    X509Certificate issuer = createCa("issuer", "root", policies(POLICY_A, POLICY_A));
    X509Certificate leaf = createLeaf("issuer", caKeyPair);
    List<X509Certificate> chain = List.of(leaf, issuer, root);

    assertRefused(() -> buildTrustedCertPath(chain, Set.of(root), Set.of()));

    assertDoesNotThrow(() -> buildTrustedCertPath(chain, Set.of(root), Set.of(issuer)));
    assertDoesNotThrow(() -> buildTrustedCertPath(chain, Set.of(issuer), Set.of(root)));
  }

  // The JDK also reads extensions in the indefinite-length form, which is BER and not DER. An
  // extension the limits cannot read must be refused. Skipping it would let the repetition through.
  @Test
  void policiesInIndefiniteLengthFormAreRefused() throws Exception {
    byte[] der = policies(POLICY_A, POLICY_A).getExtnValue().getOctets();
    byte[] ber = new byte[der.length + 2];
    System.arraycopy(der, 0, ber, 0, der.length);
    ber[1] = (byte) 0x80; // replaces the length, and the two zero octets at the end close the form

    X509Certificate leaf =
        createLeaf("root", caKeyPair, new Extension(Extension.certificatePolicies, false, ber));

    assertRefused(() -> buildTrustedCertPath(List.of(leaf, root), Set.of(root), Set.of()));
  }

  // Following policy mappings can multiply the policy tree with every CA in the path. The step that
  // validates the path needs the same setting as the one that builds it: a peer can add issuers of
  // its own above a trusted certificate, and their mappings get that far. The issuer here requires
  // a valid policy, and the only one its subject has is a mapped one.
  @Test
  void policyMappingsAreNotFollowedInEitherStep() throws Exception {
    X509Certificate issuer =
        createCa(
            "issuer",
            "root",
            policies(POLICY_A),
            Extension.create(
                Extension.policyMappings,
                true,
                new PolicyMappings(policyId(POLICY_A), policyId(POLICY_B))),
            Extension.create(
                Extension.policyConstraints, true, new PolicyConstraints(BigInteger.ZERO, null)));

    X509Certificate leaf = createLeaf("issuer", caKeyPair, policies(POLICY_B));

    assertRefused(() -> buildTrustedCertPath(List.of(leaf, issuer), Set.of(root), Set.of()));

    CertPath path = CertificateFactory.getInstance("X.509").generateCertPath(List.of(leaf, issuer));
    var anchor = new TrustAnchor(root, null);

    assertRefused(() -> validateTrustedCertPath(path, anchor, Set.of(), Set.of(), true));
  }

  // Application certificates can list many host names and addresses. That costs next to nothing
  // until a CA in the chain constrains names, because then every name is compared with every
  // constraint. So the size only matters for a chain with NameConstraints. The JDK then also
  // compares the e-mail addresses in a subject, if the certificate has no alternative names.
  @Test
  void namesAreLimitedOnlyWithNameConstraints() throws Exception {
    GeneralName[] names =
        IntStream.range(0, 1000)
            .mapToObj(i -> new GeneralName(GeneralName.dNSName, "host" + i + ".example"))
            .toArray(GeneralName[]::new);
    Extension alternativeNames =
        Extension.create(Extension.subjectAlternativeName, false, new GeneralNames(names));

    var excluded = new GeneralSubtree(new GeneralName(GeneralName.dNSName, "other.example"));
    Extension nameConstraints =
        Extension.create(
            Extension.nameConstraints,
            true,
            new NameConstraints(null, new GeneralSubtree[] {excluded}));

    X509Certificate issuer = createCa("issuer", "root");
    X509Certificate constrainedIssuer = createCa("issuer", "root", nameConstraints);

    X509Certificate leafWithNames = createLeaf("issuer", caKeyPair, alternativeNames);
    X509Certificate leafWithAddresses =
        createCertificate("leaf" + ",E=user@host.example".repeat(1000), "issuer", caKeyPair, false);

    for (X509Certificate leaf : List.of(leafWithNames, leafWithAddresses)) {
      assertDoesNotThrow(() -> buildTrustedCertPath(List.of(leaf, issuer), Set.of(root), Set.of()));

      assertRefused(
          () -> buildTrustedCertPath(List.of(leaf, constrainedIssuer), Set.of(root), Set.of()));
    }
  }

  // One validation can build several paths, here to the root from the trust list and then to the
  // same root from the chain. The limits apply to all of them together, and exceeding them has to
  // end the validation. Presented chains are linearized before path building, so the branching CAs
  // are supplied through the local issuer list to exercise multi-build limit sharing.
  @Test
  void allBuildsOfAValidationShareTheCandidateLimit() throws Exception {
    // Every CA has the issuers of the next level to choose from, which gives 72 paths (139
    // forward candidates and 360 verified intermediates per build, staying below 500 for one build
    // and exceeding 500 across two builds). All paths fail at the leaf signature.
    var issuers = new ArrayList<X509Certificate>();
    int[] casPerLevel = {3, 3, 2, 2, 2};
    for (int level = 0; level < casPerLevel.length; level++) {
      String issuer = level == casPerLevel.length - 1 ? "root" : "ca" + (level + 1);

      for (int i = 0; i < casPerLevel[level]; i++) {
        issuers.add(createCa("ca" + level, issuer));
      }
    }

    X509Certificate leaf = createLeaf("ca0", otherKeyPair);

    UaException oneBuild =
        assertRefused(() -> buildTrustedCertPath(List.of(leaf), Set.of(root), issuers));
    assertInstanceOf(
        CertPathBuilderException.class, oneBuild.getCause(), "one build stays below the limit");

    UaException twoBuilds =
        assertRefused(() -> buildTrustedCertPath(List.of(leaf, root), Set.of(root), issuers));
    assertInstanceOf(
        CandidateLimitChecker.LimitExceededException.class,
        twoBuilds.getCause(),
        "two builds exceed the limit");
  }

  // Presented certificates with RSA keys larger than 4096 bits or oversized public exponents must
  // be refused before path building so signature verification cost stays bounded. A certificate
  // configured locally keeps working, as with the other presented-chain limits.
  @Test
  void oversizedRsaPublicKeyIsRefusedUnlessConfigured() throws Exception {
    PublicKey rsa4096 = syntheticRsaPublicKey(4096, BigInteger.valueOf(65537));
    PublicKey rsa8192 = syntheticRsaPublicKey(8192, BigInteger.valueOf(65537));
    PublicKey largeExponent = syntheticRsaPublicKey(2048, BigInteger.ONE.shiftLeft(256).setBit(0));

    X509Certificate validLeaf = createCertificateWithKey("leaf-4096", "root", rsa4096, false);
    X509Certificate oversizedLeaf = createCertificateWithKey("leaf-8192", "root", rsa8192, false);
    X509Certificate largeExponentLeaf =
        createCertificateWithKey("leaf-exp", "root", largeExponent, false);

    assertDoesNotThrow(() -> buildTrustedCertPath(List.of(validLeaf), Set.of(root), Set.of()));
    assertRefused(() -> buildTrustedCertPath(List.of(oversizedLeaf), Set.of(root), Set.of()));
    assertDoesNotThrow(
        () -> buildTrustedCertPath(List.of(oversizedLeaf), Set.of(root, oversizedLeaf), Set.of()));
    assertRefused(() -> buildTrustedCertPath(List.of(largeExponentLeaf), Set.of(root), Set.of()));
  }

  // Presented certificates using unsupported curves or public key algorithms must be refused
  // before path building. Standard NIST/Brainpool curves and EdDSA keys remain allowed.
  @Test
  void unsupportedPublicKeyCurveOrAlgorithmIsRefused() throws Exception {
    KeyPairGenerator secp256k1Gen = KeyPairGenerator.getInstance("EC", new BouncyCastleProvider());
    secp256k1Gen.initialize(new ECGenParameterSpec("secp256k1"));
    X509Certificate secp256k1Leaf =
        createCertificateWithKey(
            "leaf-secp256k1", "root", secp256k1Gen.generateKeyPair().getPublic(), false);

    KeyPairGenerator dsaGen = KeyPairGenerator.getInstance("DSA");
    dsaGen.initialize(2048);
    X509Certificate dsaLeaf =
        createCertificateWithKey("leaf-dsa", "root", dsaGen.generateKeyPair().getPublic(), false);

    KeyPair p521KeyPair = SelfSignedCertificateGenerator.generateEcKeyPair("secp521r1");
    X509Certificate p521Leaf =
        createCertificateWithKey("leaf-p521", "root", p521KeyPair.getPublic(), false);

    assertRefused(() -> buildTrustedCertPath(List.of(secp256k1Leaf), Set.of(root), Set.of()));
    assertRefused(() -> buildTrustedCertPath(List.of(dsaLeaf), Set.of(root), Set.of()));
    assertDoesNotThrow(() -> buildTrustedCertPath(List.of(p521Leaf), Set.of(root), Set.of()));
  }

  // Presented intermediate certificates are reduced to a verified linear chain starting from the
  // end entity before PKIX path building so branching presented graphs do not trigger backtracking
  // across combinations of same-named intermediates. Unordered valid chains still succeed.
  @Test
  void presentedBranchingChainDoesNotTriggerPkixBacktracking() throws Exception {
    var verifyCount = new AtomicInteger();
    var chain = new ArrayList<X509Certificate>();
    chain.add(new CountingCertificate(createLeaf("ca0", otherKeyPair), verifyCount));

    int[] casPerLevel = {3, 3, 3, 3, 2};
    for (int level = 0; level < casPerLevel.length; level++) {
      String issuer = level == casPerLevel.length - 1 ? "root" : "ca" + (level + 1);

      for (int i = 0; i < casPerLevel[level]; i++) {
        chain.add(new CountingCertificate(createCa("ca" + level, issuer), verifyCount));
      }
    }

    assertRefused(() -> buildTrustedCertPath(chain, Set.of(root), Set.of()));
    assertTrue(
        verifyCount.get() <= 16,
        "expected linearizer to stop without PKIX backtracking, got "
            + verifyCount.get()
            + " signature checks");

    // Control: an unordered valid chain [leaf, root, intermediate] still builds.
    X509Certificate intermediate = createCa("interm", "root");
    X509Certificate validLeaf = createLeaf("interm", caKeyPair);
    assertDoesNotThrow(
        () -> buildTrustedCertPath(List.of(validLeaf, root, intermediate), Set.of(root), Set.of()));

    // Even when every intermediate link and leaf signature verifies, parallel same-(subject,
    // issuer) certificates stay tightly bounded and fail without 162-path PKIX backtracking.
    var validBranchVerifyCount = new AtomicInteger();
    var validBranchChain = new ArrayList<X509Certificate>();
    validBranchChain.add(
        new CountingCertificate(createLeaf("ca0", caKeyPair), validBranchVerifyCount));
    for (int level = 0; level < casPerLevel.length; level++) {
      String issuer = level == casPerLevel.length - 1 ? "otherRoot" : "ca" + (level + 1);
      for (int i = 0; i < casPerLevel[level]; i++) {
        validBranchChain.add(
            new CountingCertificate(createCa("ca" + level, issuer), validBranchVerifyCount));
      }
    }
    X509Certificate untrustedSignerRoot =
        createCertificateWithKey(
            "otherRoot", "otherRoot", otherKeyPair.getPublic(), otherKeyPair, true);

    assertRefused(
        () -> buildTrustedCertPath(validBranchChain, Set.of(untrustedSignerRoot), Set.of()));
    assertTrue(
        validBranchVerifyCount.get() <= 40,
        "expected bounded verification across parallel-edge chain, got "
            + validBranchVerifyCount.get()
            + " signature checks");
  }

  // Cross-signed presented intermediates sharing subject and public key must build regardless of
  // order, both when signed by distinct root DNs and during same-DN root key rollover.
  @Test
  void crossSignedPresentedIntermediatesSucceedRegardlessOfOrder() throws Exception {
    X509Certificate crossToUnavailableRoot = createCa("crossCa", "unavailableRoot");
    X509Certificate crossToTrustedRoot = createCa("crossCa", "root");
    X509Certificate leaf = createLeaf("crossCa", caKeyPair);

    for (List<X509Certificate> chain :
        List.of(
            List.of(leaf, crossToUnavailableRoot, crossToTrustedRoot),
            List.of(leaf, crossToTrustedRoot, crossToUnavailableRoot))) {
      var result = assertDoesNotThrow(() -> buildTrustedCertPath(chain, Set.of(root), Set.of()));
      assertEquals(2, result.getCertPath().getCertificates().size());
      assertEquals(root, result.getTrustAnchor().getTrustedCert());
    }

    // Same-DN root key rollover: two cross-signed intermediates share both subject and issuer DN,
    // signed by different keys of O=sharedRoot, with only the second root trusted.
    KeyPair oldRootKey = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    KeyPair newRootKey = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    X509Certificate newSharedRoot =
        createCertificateWithKey(
            "sharedRoot", "sharedRoot", newRootKey.getPublic(), newRootKey, true);
    X509Certificate interByOldRoot =
        createCertificate("rolloverCa", "sharedRoot", oldRootKey, true);
    X509Certificate interByNewRoot =
        createCertificate("rolloverCa", "sharedRoot", newRootKey, true);
    X509Certificate rolloverLeaf = createLeaf("rolloverCa", caKeyPair);

    for (List<X509Certificate> chain :
        List.of(
            List.of(rolloverLeaf, interByOldRoot, interByNewRoot),
            List.of(rolloverLeaf, interByNewRoot, interByOldRoot))) {
      var result =
          assertDoesNotThrow(() -> buildTrustedCertPath(chain, Set.of(newSharedRoot), Set.of()));
      assertEquals(2, result.getCertPath().getCertificates().size());
      assertEquals(newSharedRoot, result.getTrustAnchor().getTrustedCert());
    }
  }

  // Forward candidate counting alone does not bound final path verification work: 162 complete
  // paths examine 283 forward candidates (below MAX_CANDIDATES) while verifying 810 intermediate
  // certificates before failing on the leaf signature. A verification step limit stops the build
  // even when the branching CAs come from the local issuer list.
  @Test
  void verificationBudgetStopsExcessiveFinalPathVerification() throws Exception {
    var issuers = new ArrayList<X509Certificate>();
    int[] casPerLevel = {3, 3, 3, 3, 2};
    for (int level = 0; level < casPerLevel.length; level++) {
      String issuer = level == casPerLevel.length - 1 ? "root" : "ca" + (level + 1);

      for (int i = 0; i < casPerLevel[level]; i++) {
        issuers.add(createCa("ca" + level, issuer));
      }
    }

    X509Certificate leaf = createLeaf("ca0", otherKeyPair);
    UaException e = assertRefused(() -> buildTrustedCertPath(List.of(leaf), Set.of(root), issuers));
    assertInstanceOf(
        CandidateLimitChecker.LimitExceededException.class,
        e.getCause(),
        "verification limit must stop final path verification before all 162 paths run");
  }

  // Linearizing peer-supplied intermediates must still follow matching locally configured issuers
  // so valid mixed chains like leaf -> configured A -> peer-supplied B -> root succeed.
  @Test
  void presentedIntermediateAboveConfiguredIssuerIsRetained() throws Exception {
    X509Certificate caB = createCa("caB", "root");
    X509Certificate caA = createCa("caA", "caB");
    X509Certificate leaf = createLeaf("caA", caKeyPair);

    var result =
        assertDoesNotThrow(
            () -> buildTrustedCertPath(List.of(leaf, caB), Set.of(root), Set.of(caA)));

    assertEquals(3, result.getCertPath().getCertificates().size());
    assertEquals(root, result.getTrustAnchor().getTrustedCert());
  }

  private static PublicKey syntheticRsaPublicKey(int bits, BigInteger exponent) throws Exception {
    BigInteger modulus = BigInteger.ONE.shiftLeft(bits - 1).setBit(0);
    return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
  }

  private static X509Certificate createCertificateWithKey(
      String subject, String issuer, PublicKey publicKey, boolean isCa) throws Exception {

    return createCertificateWithKey(subject, issuer, publicKey, caKeyPair, isCa);
  }

  private static X509Certificate createCertificateWithKey(
      String subject, String issuer, PublicKey publicKey, KeyPair signer, boolean isCa)
      throws Exception {

    Instant now = Instant.now();

    var builder =
        new X509v3CertificateBuilder(
            new X500Name("O=" + issuer),
            new BigInteger(64, new SecureRandom()),
            Date.from(now.minus(Duration.ofDays(1))),
            Date.from(now.plus(Duration.ofDays(1))),
            new X500Name("O=" + subject),
            SubjectPublicKeyInfo.getInstance(publicKey.getEncoded()));

    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(isCa));

    byte[] encoded =
        builder
            .build(new JcaContentSignerBuilder("SHA256withECDSA").build(signer.getPrivate()))
            .getEncoded();

    return (X509Certificate)
        CertificateFactory.getInstance("X.509")
            .generateCertificate(new ByteArrayInputStream(encoded));
  }

  private static final class CountingCertificate extends X509Certificate {

    private final X509Certificate delegate;
    private final AtomicInteger verifyCount;

    CountingCertificate(X509Certificate delegate, AtomicInteger verifyCount) {
      this.delegate = delegate;
      this.verifyCount = verifyCount;
    }

    @Override
    public void verify(PublicKey key)
        throws java.security.cert.CertificateException,
            java.security.NoSuchAlgorithmException,
            java.security.InvalidKeyException,
            java.security.NoSuchProviderException,
            java.security.SignatureException {
      verifyCount.incrementAndGet();
      delegate.verify(key);
    }

    @Override
    public void verify(PublicKey key, String sigProvider)
        throws java.security.cert.CertificateException,
            java.security.NoSuchAlgorithmException,
            java.security.InvalidKeyException,
            java.security.NoSuchProviderException,
            java.security.SignatureException {
      verifyCount.incrementAndGet();
      delegate.verify(key, sigProvider);
    }

    @Override
    public void verify(PublicKey key, Provider sigProvider)
        throws java.security.cert.CertificateException,
            java.security.NoSuchAlgorithmException,
            java.security.InvalidKeyException,
            java.security.SignatureException {
      verifyCount.incrementAndGet();
      delegate.verify(key, sigProvider);
    }

    @Override
    public void checkValidity()
        throws CertificateExpiredException, CertificateNotYetValidException {
      delegate.checkValidity();
    }

    @Override
    public void checkValidity(Date date)
        throws CertificateExpiredException, CertificateNotYetValidException {
      delegate.checkValidity(date);
    }

    @Override
    public int getVersion() {
      return delegate.getVersion();
    }

    @Override
    public BigInteger getSerialNumber() {
      return delegate.getSerialNumber();
    }

    @Override
    @SuppressWarnings("deprecation")
    public Principal getIssuerDN() {
      return delegate.getIssuerDN();
    }

    @Override
    public X500Principal getIssuerX500Principal() {
      return delegate.getIssuerX500Principal();
    }

    @Override
    @SuppressWarnings("deprecation")
    public Principal getSubjectDN() {
      return delegate.getSubjectDN();
    }

    @Override
    public X500Principal getSubjectX500Principal() {
      return delegate.getSubjectX500Principal();
    }

    @Override
    public Date getNotBefore() {
      return delegate.getNotBefore();
    }

    @Override
    public Date getNotAfter() {
      return delegate.getNotAfter();
    }

    @Override
    public byte[] getTBSCertificate() throws CertificateEncodingException {
      return delegate.getTBSCertificate();
    }

    @Override
    public byte[] getSignature() {
      return delegate.getSignature();
    }

    @Override
    public String getSigAlgName() {
      return delegate.getSigAlgName();
    }

    @Override
    public String getSigAlgOID() {
      return delegate.getSigAlgOID();
    }

    @Override
    public byte[] getSigAlgParams() {
      return delegate.getSigAlgParams();
    }

    @Override
    public boolean[] getIssuerUniqueID() {
      return delegate.getIssuerUniqueID();
    }

    @Override
    public boolean[] getSubjectUniqueID() {
      return delegate.getSubjectUniqueID();
    }

    @Override
    public boolean[] getKeyUsage() {
      return delegate.getKeyUsage();
    }

    @Override
    public List<String> getExtendedKeyUsage() throws CertificateParsingException {
      return delegate.getExtendedKeyUsage();
    }

    @Override
    public int getBasicConstraints() {
      return delegate.getBasicConstraints();
    }

    @Override
    public Collection<List<?>> getSubjectAlternativeNames() throws CertificateParsingException {
      return delegate.getSubjectAlternativeNames();
    }

    @Override
    public Collection<List<?>> getIssuerAlternativeNames() throws CertificateParsingException {
      return delegate.getIssuerAlternativeNames();
    }

    @Override
    public byte[] getEncoded() throws CertificateEncodingException {
      return delegate.getEncoded();
    }

    @Override
    public String toString() {
      return delegate.toString();
    }

    @Override
    public PublicKey getPublicKey() {
      return delegate.getPublicKey();
    }

    @Override
    public boolean hasUnsupportedCriticalExtension() {
      return delegate.hasUnsupportedCriticalExtension();
    }

    @Override
    public Set<String> getCriticalExtensionOIDs() {
      return delegate.getCriticalExtensionOIDs();
    }

    @Override
    public Set<String> getNonCriticalExtensionOIDs() {
      return delegate.getNonCriticalExtensionOIDs();
    }

    @Override
    public byte[] getExtensionValue(String oid) {
      return delegate.getExtensionValue(oid);
    }

    @Override
    public boolean equals(Object other) {
      return delegate.equals(other);
    }

    @Override
    public int hashCode() {
      return delegate.hashCode();
    }
  }

  private static UaException assertRefused(Executable validation) {
    UaException e = assertThrows(UaException.class, validation);
    assertEquals(StatusCodes.Bad_SecurityChecksFailed, e.getStatusCode().value());

    return e;
  }

  private static Extension policies(String... identifiers) throws Exception {
    PolicyInformation[] policies =
        Stream.of(identifiers)
            .map(ASN1ObjectIdentifier::new)
            .map(PolicyInformation::new)
            .toArray(PolicyInformation[]::new);

    return Extension.create(
        Extension.certificatePolicies, false, new CertificatePolicies(policies));
  }

  private static CertPolicyId policyId(String identifier) {
    return CertPolicyId.getInstance(new ASN1ObjectIdentifier(identifier));
  }

  private static X509Certificate createLeaf(String issuer, KeyPair signer, Extension... extensions)
      throws Exception {

    return createCertificate("leaf", issuer, signer, false, extensions);
  }

  private static X509Certificate createCa(String subject, String issuer, Extension... extensions)
      throws Exception {

    return createCertificate(subject, issuer, caKeyPair, true, extensions);
  }

  /** Creates a certificate for the CA key pair. All CAs in this test share it. */
  private static X509Certificate createCertificate(
      String subject, String issuer, KeyPair signer, boolean isCa, Extension... extensions)
      throws Exception {

    Instant now = Instant.now();

    var builder =
        new X509v3CertificateBuilder(
            new X500Name("O=" + issuer),
            new BigInteger(64, new SecureRandom()),
            Date.from(now.minus(Duration.ofDays(1))),
            Date.from(now.plus(Duration.ofDays(1))),
            new X500Name("O=" + subject),
            SubjectPublicKeyInfo.getInstance(caKeyPair.getPublic().getEncoded()));

    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(isCa));

    for (Extension extension : extensions) {
      builder.addExtension(extension);
    }

    return new JcaX509CertificateConverter()
        .getCertificate(
            builder.build(
                new JcaContentSignerBuilder("SHA256withECDSA").build(signer.getPrivate())));
  }
}
