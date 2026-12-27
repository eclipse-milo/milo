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

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;

/**
 * Limits on the certificates a peer presents, checked before the JDK builds a path from them.
 *
 * <p>The JDK processes the policies and names of every path it completes, and the time that takes
 * can grow much faster than the extensions themselves. These limits keep the time per path in the
 * range of a few signature checks. {@link CandidateLimitChecker} bounds the number of paths.
 */
final class PresentedChainLimits {

  /**
   * Certificates in a chain. The JDK's path builder allows five intermediate CAs by default, not
   * counting self-issued ones, so a usable chain seldom has more than seven certificates. The rest
   * is room for cross-certificates and CA key rollover certificates.
   */
  static final int MAX_CERTIFICATES = 16;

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

  private PresentedChainLimits() {}

  /**
   * Checks {@code certificateChain} against the limits.
   *
   * <p>The extensions of a certificate that is also configured locally are not limited. The path
   * builder considers such a certificate whether or not the peer presents it.
   *
   * @param certificateChain the presented chain.
   * @param isConfigured whether a certificate is in the trust list or the issuer list.
   * @throws UaException with {@link StatusCodes#Bad_SecurityChecksFailed} if the chain exceeds a
   *     limit, repeats a policy within a certificate, or has a policy or name constraints extension
   *     that cannot be read.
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

    for (X509Certificate certificate : certificateChain) {
      if (isConfigured.test(certificate)) {
        continue;
      }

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

  private static UaException refused(String format, Object... args) {
    return new UaException(StatusCodes.Bad_SecurityChecksFailed, String.format(format, args));
  }
}
