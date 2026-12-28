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

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.cert.CertPath;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertificateFactory;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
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
  // same root from the chain. The limit applies to all of them together, and it has to end the
  // validation. The code around the builds treats their other failures as a reason to try the next
  // one, and the JDK goes on to the next candidate after a CertPathValidatorException.
  @Test
  void allBuildsOfAValidationShareTheCandidateLimit() throws Exception {
    // Every CA has the issuers of the next level to choose from, which gives 162 paths. All of
    // them fail at the last signature to be checked, the one on the leaf.
    var chain = new ArrayList<X509Certificate>();
    chain.add(createLeaf("ca0", otherKeyPair));

    int[] casPerLevel = {3, 3, 3, 3, 2};
    for (int level = 0; level < casPerLevel.length; level++) {
      String issuer = level == casPerLevel.length - 1 ? "root" : "ca" + (level + 1);

      for (int i = 0; i < casPerLevel[level]; i++) {
        chain.add(createCa("ca" + level, issuer));
      }
    }

    UaException oneBuild = assertRefused(() -> buildTrustedCertPath(chain, Set.of(root), Set.of()));
    assertInstanceOf(
        CertPathBuilderException.class, oneBuild.getCause(), "one build stays below the limit");

    chain.add(root);

    UaException twoBuilds =
        assertRefused(() -> buildTrustedCertPath(chain, Set.of(root), Set.of()));
    assertInstanceOf(
        CandidateLimitChecker.LimitExceededException.class,
        twoBuilds.getCause(),
        "two builds exceed the limit");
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
