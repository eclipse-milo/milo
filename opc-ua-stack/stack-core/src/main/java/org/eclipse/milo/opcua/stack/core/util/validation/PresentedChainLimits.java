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

import java.math.BigInteger;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.Provider;
import java.security.PublicKey;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.EdECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.interfaces.XECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.NamedParameterSpec;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.jspecify.annotations.Nullable;

/**
 * Limits on the certificates a peer presents, checked before the JDK builds a path from them.
 *
 * <p>The JDK processes the public keys, policies, and names of every path it completes, and the
 * time that takes can grow much faster than the certificates themselves. These limits keep the time
 * per path in the range of a few signature checks. {@link CandidateLimitChecker} bounds the number
 * of paths and verification steps.
 */
final class PresentedChainLimits {

  /**
   * Certificates in a chain. The JDK's path builder allows five intermediate CAs by default, not
   * counting self-issued ones, so a usable chain seldom has more than seven certificates. The rest
   * is room for cross-certificates and CA key rollover certificates.
   */
  static final int MAX_CERTIFICATES = 16;

  /**
   * Maximum RSA public key modulus size in bits. OPC UA RSA security policies use keys up to 4096
   * bits.
   */
  static final int MAX_RSA_KEY_BITS = 4096;

  /**
   * Maximum RSA public exponent size in bits. Standard exponents such as 65537 are 17 bits; capping
   * exponent size bounds modular exponentiation cost during verification.
   */
  static final int MAX_RSA_EXPONENT_BITS = 256;

  /**
   * Policies in one certificate, and also policy mappings. Each of them is looked up in a tree that
   * holds the policies of the whole path.
   */
  static final int MAX_POLICIES = 32;

  /**
   * Names in all NameConstraints extensions of a chain. The time to merge the permitted names of
   * two CAs grows with the cube of their number.
   */
  static final int MAX_NAME_CONSTRAINTS = 64;

  /** Encoded size of all NameConstraints extensions of a chain, which bounds long names. */
  static final int MAX_NAME_CONSTRAINTS_LENGTH = 4096;

  /**
   * Encoded size of all subjects and SubjectAlternativeName extensions of a chain that has
   * NameConstraints. Every alternative name is compared with every constraint, and so is every
   * e-mail address in the subject of a certificate without alternative names. The limit leaves room
   * for a few hundred host names and addresses. Without NameConstraints the names cost next to
   * nothing, so their size is not limited then.
   */
  static final int MAX_NAMES_LENGTH = 8192;

  private static final int OCTET_STRING = 0x04;
  private static final int SEQUENCE = 0x30;

  private static final String SUBJECT_ALTERNATIVE_NAME_OID = "2.5.29.17";
  private static final String NAME_CONSTRAINTS_OID = "2.5.29.30";
  private static final String CERTIFICATE_POLICIES_OID = "2.5.29.32";
  private static final String POLICY_MAPPINGS_OID = "2.5.29.33";

  private static final List<ECParameterSpec> ALLOWED_EC_CURVES = allowedEcCurves();

  private PresentedChainLimits() {}

  /**
   * Checks {@code certificateChain} against the limits.
   *
   * <p>The public key and extensions of a certificate that is also configured locally are not
   * limited. The path builder considers such a certificate whether or not the peer presents it.
   *
   * @param certificateChain the presented chain.
   * @param isConfigured whether a certificate is in the trust list or the issuer list.
   * @throws UaException with {@link StatusCodes#Bad_SecurityChecksFailed} if the chain exceeds a
   *     limit, uses an unsupported or oversized public key, repeats a policy within a certificate,
   *     or has a policy or name constraints extension that cannot be read.
   */
  static void check(List<X509Certificate> certificateChain, Predicate<X509Certificate> isConfigured)
      throws UaException {

    if (certificateChain.size() > MAX_CERTIFICATES) {
      throw refused(
          "certificate chain has %d certificates, the limit is %d",
          certificateChain.size(), MAX_CERTIFICATES);
    }

    int nameConstraints = 0;
    int nameConstraintsLength = 0;
    int namesLength = 0;

    for (int i = 0; i < certificateChain.size(); i++) {
      X509Certificate certificate = certificateChain.get(i);
      if (isConfigured.test(certificate)) {
        continue;
      }

      checkPublicKey(certificate, i == 0);

      try {
        checkPolicies(certificate);

        nameConstraints += countNameConstraints(certificate);
      } catch (CertificateParsingException e) {
        throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
      }

      nameConstraintsLength += extensionLength(certificate, NAME_CONSTRAINTS_OID);
      namesLength += certificate.getSubjectX500Principal().getEncoded().length;
      namesLength += extensionLength(certificate, SUBJECT_ALTERNATIVE_NAME_OID);
    }

    if (nameConstraints > MAX_NAME_CONSTRAINTS) {
      throw refused(
          "certificate chain has %d name constraints, the limit is %d",
          nameConstraints, MAX_NAME_CONSTRAINTS);
    }

    if (nameConstraintsLength > MAX_NAME_CONSTRAINTS_LENGTH) {
      throw refused(
          "certificate chain has %d bytes of NameConstraints, the limit is %d",
          nameConstraintsLength, MAX_NAME_CONSTRAINTS_LENGTH);
    }

    if (nameConstraints > 0 && namesLength > MAX_NAMES_LENGTH) {
      throw refused(
          "certificate chain with NameConstraints has %d bytes of subject and alternative names,"
              + " the limit is %d",
          namesLength, MAX_NAMES_LENGTH);
    }
  }

  private static void checkPolicies(X509Certificate certificate)
      throws CertificateParsingException, UaException {

    List<ByteBuffer> policies = readExtension(certificate, CERTIFICATE_POLICIES_OID);
    List<ByteBuffer> mappings = readExtension(certificate, POLICY_MAPPINGS_OID);

    if (policies.size() > MAX_POLICIES || mappings.size() > MAX_POLICIES) {
      throw refused(
          "certificate '%s' has %d policies and %d policy mappings, the limit for each is %d",
          certificate.getSubjectX500Principal().getName(),
          policies.size(),
          mappings.size(),
          MAX_POLICIES);
    }

    Set<ByteBuffer> identifiers = new HashSet<>();

    for (ByteBuffer policy : policies) {
      // PolicyInformation starts with the policy identifier, which must not occur twice in an
      // extension (RFC 5280 §4.2.1.4). The JDK doubles its policy tree for each repetition.
      List<ByteBuffer> policyInformation = readElements(policy);

      if (policyInformation.isEmpty() || !identifiers.add(policyInformation.get(0))) {
        throw refused(
            "certificate '%s' repeats or omits a policy identifier in CertificatePolicies",
            certificate.getSubjectX500Principal().getName());
      }
    }
  }

  private static int countNameConstraints(X509Certificate certificate)
      throws CertificateParsingException {

    int count = 0;

    // The extension holds the permitted subtrees, the excluded subtrees, or both.
    for (ByteBuffer subtrees : readExtension(certificate, NAME_CONSTRAINTS_OID)) {
      count += readElements(subtrees).size();
    }

    return count;
  }

  private static int extensionLength(X509Certificate certificate, String oid) {
    byte[] value = certificate.getExtensionValue(oid);

    return value == null ? 0 : value.length;
  }

  /**
   * Returns the contents of each element of the SEQUENCE in an extension, or an empty list if
   * {@code certificate} does not have the extension.
   */
  private static List<ByteBuffer> readExtension(X509Certificate certificate, String oid)
      throws CertificateParsingException {

    byte[] value = certificate.getExtensionValue(oid);

    if (value == null) {
      return List.of();
    }

    ByteBuffer octetString = readSingleElement(ByteBuffer.wrap(value), OCTET_STRING);
    ByteBuffer sequence = readSingleElement(octetString, SEQUENCE);

    return readElements(sequence);
  }

  private static ByteBuffer readSingleElement(ByteBuffer der, int tag)
      throws CertificateParsingException {

    int start = der.position();
    List<ByteBuffer> elements = readElements(der);

    if (elements.size() != 1 || der.get(start) != tag) {
      throw new CertificateParsingException("expected one DER element with tag " + tag);
    }

    return elements.get(0);
  }

  /** Returns the contents of each DER element in {@code der}, without their tags. */
  private static List<ByteBuffer> readElements(ByteBuffer der) throws CertificateParsingException {
    var elements = new ArrayList<ByteBuffer>();

    try {
      while (der.hasRemaining()) {
        der.get(); // tag

        int length = readLength(der);
        elements.add(der.slice(der.position(), length));
        der.position(der.position() + length);
      }
    } catch (BufferUnderflowException | IndexOutOfBoundsException e) {
      throw new CertificateParsingException("DER element is longer than its container", e);
    }

    return elements;
  }

  private static int readLength(ByteBuffer der) throws CertificateParsingException {
    int first = Byte.toUnsignedInt(der.get());

    if (first < 0x80) {
      return first;
    }

    // The low bits give the number of length octets. Zero is the indefinite form, which DER does
    // not allow. Three octets are enough for any certificate a message can carry.
    int octets = first & 0x7F;

    if (octets == 0 || octets > 3) {
      throw new CertificateParsingException("unsupported DER length");
    }

    int length = 0;

    for (int i = 0; i < octets; i++) {
      length = (length << 8) | Byte.toUnsignedInt(der.get());
    }

    return length;
  }

  private static void checkPublicKey(X509Certificate certificate, boolean isEndEntity)
      throws UaException {

    PublicKey publicKey = certificate.getPublicKey();

    if (publicKey instanceof RSAPublicKey rsaKey) {
      BigInteger modulus = rsaKey.getModulus();
      BigInteger exponent = rsaKey.getPublicExponent();

      if (modulus == null || modulus.signum() <= 0 || modulus.bitLength() > MAX_RSA_KEY_BITS) {
        throw refused(
            "certificate '%s' has an RSA public key of %d bits, the limit is %d",
            certificate.getSubjectX500Principal().getName(),
            modulus == null ? 0 : modulus.bitLength(),
            MAX_RSA_KEY_BITS);
      }

      if (exponent == null
          || exponent.signum() <= 0
          || exponent.bitLength() > MAX_RSA_EXPONENT_BITS) {
        throw refused(
            "certificate '%s' has an RSA public exponent of %d bits, the limit is %d",
            certificate.getSubjectX500Principal().getName(),
            exponent == null ? 0 : exponent.bitLength(),
            MAX_RSA_EXPONENT_BITS);
      }

      return;
    }

    if (publicKey instanceof ECPublicKey ecKey) {
      ECParameterSpec params = ecKey.getParams();

      if (params == null || !isAllowedEcCurve(params)) {
        throw refused(
            "certificate '%s' uses an unsupported EC curve",
            certificate.getSubjectX500Principal().getName());
      }

      return;
    }

    if (isAllowedEdDsaKey(publicKey)) {
      return;
    }

    // X25519 and X448 keys have fixed small sizes and cannot verify signatures, but a peer may
    // present one as an end-entity certificate where the validator's profile compatibility check
    // is expected to report Bad_CertificatePolicyCheckFailed.
    if (isEndEntity && isAllowedXdhKey(publicKey)) {
      return;
    }

    throw refused(
        "certificate '%s' uses an unsupported public key algorithm '%s'",
        certificate.getSubjectX500Principal().getName(),
        publicKey == null ? "null" : publicKey.getAlgorithm());
  }

  private static boolean isAllowedEcCurve(ECParameterSpec params) {
    for (ECParameterSpec allowed : ALLOWED_EC_CURVES) {
      if (CertificateValidationUtil.isSameCurve(allowed, params)) {
        return true;
      }
    }

    return false;
  }

  private static boolean isAllowedEdDsaKey(@Nullable PublicKey publicKey) {
    if (publicKey instanceof EdECPublicKey edKey) {
      NamedParameterSpec params = edKey.getParams();
      if (params == null) {
        return false;
      }

      String name = params.getName();
      return NamedParameterSpec.ED25519.getName().equalsIgnoreCase(name)
          || NamedParameterSpec.ED448.getName().equalsIgnoreCase(name);
    }

    if (publicKey == null) {
      return false;
    }

    String algorithm = publicKey.getAlgorithm();
    return "Ed25519".equalsIgnoreCase(algorithm) || "Ed448".equalsIgnoreCase(algorithm);
  }

  private static boolean isAllowedXdhKey(@Nullable PublicKey publicKey) {
    if (publicKey instanceof XECPublicKey xecKey) {
      if (xecKey.getParams() instanceof NamedParameterSpec named) {
        String name = named.getName();
        return NamedParameterSpec.X25519.getName().equalsIgnoreCase(name)
            || NamedParameterSpec.X448.getName().equalsIgnoreCase(name);
      }

      return false;
    }

    if (publicKey == null) {
      return false;
    }

    String algorithm = publicKey.getAlgorithm();
    return "X25519".equalsIgnoreCase(algorithm) || "X448".equalsIgnoreCase(algorithm);
  }

  private static List<ECParameterSpec> allowedEcCurves() {
    var curves = new ArrayList<ECParameterSpec>(6);

    addEcCurve(curves, "secp256r1", null);
    addEcCurve(curves, "secp384r1", null);
    addEcCurve(curves, "secp521r1", null);

    Provider bc = CertificateValidationUtil.bouncyCastleProvider();
    addEcCurve(curves, "brainpoolP256r1", bc);
    addEcCurve(curves, "brainpoolP384r1", bc);
    addEcCurve(curves, "brainpoolP512r1", bc);

    return List.copyOf(curves);
  }

  private static void addEcCurve(
      List<ECParameterSpec> curves, String curveName, @Nullable Provider provider) {

    try {
      AlgorithmParameters parameters =
          provider != null
              ? AlgorithmParameters.getInstance("EC", provider)
              : AlgorithmParameters.getInstance("EC");
      parameters.init(new ECGenParameterSpec(curveName));
      curves.add(parameters.getParameterSpec(ECParameterSpec.class));
    } catch (GeneralSecurityException ignored) {
      // Omit curves that the available providers cannot represent.
    }
  }

  private static UaException refused(String format, Object... args) {
    return new UaException(StatusCodes.Bad_SecurityChecksFailed, String.format(format, args));
  }
}
