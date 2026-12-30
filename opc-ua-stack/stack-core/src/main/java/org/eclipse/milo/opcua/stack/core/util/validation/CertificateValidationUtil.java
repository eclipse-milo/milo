/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util.validation;

import com.google.common.base.Preconditions;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.PublicKey;
import java.security.Security;
import java.security.SignatureException;
import java.security.cert.CertPath;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidator;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertPathValidatorException.BasicReason;
import java.security.cert.CertStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.CertificateParsingException;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.PKIXParameters;
import java.security.cert.PKIXRevocationChecker;
import java.security.cert.PKIXRevocationChecker.Option;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CRL;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.x509.AuthorityKeyIdentifier;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.SubjectKeyIdentifier;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile.AuthAxis;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CertificateValidationUtil {

  private static final Logger LOGGER = LoggerFactory.getLogger(CertificateValidationUtil.class);

  /**
   * Placeholder OCSP responder that keeps the JDK revocation checker from reading the {@code
   * ocsp.responderURL} security property. Never contacted: the checker is configured for CRLs only.
   */
  private static final URI UNUSED_OCSP_RESPONDER = URI.create("urn:eclipse:milo:ocsp:unused");

  /** The clock skew the JDK revocation checker allows when it checks a CRL's validity period. */
  private static final Duration CRL_CLOCK_SKEW = Duration.ofMinutes(15);

  /** Index of the cRLSign bit in {@link X509Certificate#getKeyUsage()}. */
  private static final int KEY_USAGE_CRL_SIGN = 6;

  private static final String KEY_USAGE_OID = "2.5.29.15";
  private static final String EXTENDED_KEY_USAGE_OID = "2.5.29.37";
  private static final String SERVER_AUTH_OID = "1.3.6.1.5.5.7.3.1";
  private static final String CLIENT_AUTH_OID = "1.3.6.1.5.5.7.3.2";

  private static final int SUBJECT_ALT_NAME_URI = CertificateUtil.SUBJECT_ALT_NAME_URI;
  private static final int SUBJECT_ALT_NAME_DNS_NAME = CertificateUtil.SUBJECT_ALT_NAME_DNS_NAME;
  private static final int SUBJECT_ALT_NAME_IP_ADDRESS =
      CertificateUtil.SUBJECT_ALT_NAME_IP_ADDRESS;

  /** Matches a dotted-quad IPv4 literal, rejecting any octet outside 0-255. */
  private static final Pattern IPV4_LITERAL =
      Pattern.compile(
          "(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");

  private static final String BC_PROVIDER_NAME = "BC";

  /**
   * Shared fallback Bouncy Castle provider used when BC is not registered with {@link Security}.
   *
   * <p>A {@link BouncyCastleProvider} is fully populated at construction, which is expensive, and
   * signature checks can fall back to it once per certificate in a chain the peer sends. A single
   * instance is safe to share for verification and for registration with {@link Security}.
   */
  private static final BouncyCastleProvider BC_FALLBACK = new BouncyCastleProvider();

  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  // Brainpool curves are not verifiable by the JDK's default JCA providers (SunEC parses the SPKI
  // but throws "Curve not supported" at signature time). When a certificate in the picture uses one
  // of these curves, signature verification is routed to Bouncy Castle.
  private static final ECParameterSpec BRAINPOOL_P256R1 = brainpoolParameterSpec("brainpoolP256r1");
  private static final ECParameterSpec BRAINPOOL_P384R1 = brainpoolParameterSpec("brainpoolP384r1");
  private static final ECParameterSpec BRAINPOOL_P512R1 = brainpoolParameterSpec("brainpoolP512r1");

  /**
   * Given a possibly partial certificate chain with at least one certificate in it, builds a path
   * to a trust anchor using a collection of trusted and issuer certificates as possible
   * intermediate and root CAs, and then ensures that at least one certificate in the resulting path
   * is in the trusted collection.
   *
   * <p>Each certificate has its signature and subject/issuer chaining checked. Revocation and other
   * more detailed checks are not done at this stage.
   *
   * <p>Issuers must assert cA in BasicConstraints. Any CA certificate on the path (root or
   * intermediate) with a URI subject alternative name must also have a KeyUsage that includes
   * keyCertSign and excludes digitalSignature. This keeps older application certificates with cA
   * set from acting as CAs. For a known CA that also permits digitalSignature or omits KeyUsage,
   * use {@link #buildTrustedCertPath(List, Collection, Collection, Set)}. A directly trusted
   * self-signed certificate always anchors its own path when presented as the end entity.
   *
   * <p>The root CA's {@code pathLenConstraint} limits the number of non-self-issued intermediate
   * CAs in the path. This applies to roots from either collection and to roots supplied by the
   * peer, including when building a path to diagnose a validity error.
   *
   * <p>When no path to a root in the trust or issuer list can be built, or the path built contains
   * no trusted certificate, path building is retried with the presented chain's own self-signed
   * root (the certificate itself when self-signed, or the last CA certificate in a
   * multi-certificate chain) as the trust anchor, after verifying its self-signature. Certificates
   * from both collections remain path candidates. A root the peer supplies completes the path but
   * is never trusted itself, and a path to it replaces an untrusted path to a root from either
   * collection only when it contains a trusted certificate. Whichever root anchors it, the path is
   * accepted only when it contains a trusted certificate, such as a trusted end-entity or
   * intermediate CA certificate. Otherwise the chain is complete and validly signed but untrusted,
   * and {@link StatusCodes#Bad_CertificateUntrusted} is thrown.
   *
   * <p>Otherwise, if the issuer of a certificate in the chain is in neither the presented chain nor
   * either collection, {@link StatusCodes#Bad_CertificateChainIncomplete} is thrown, naming that
   * issuer in its message. An issuer is matched by subject name and, when both certificates carry
   * key identifiers, by key identifier; its validity does not matter.
   *
   * <p>Otherwise, if the end-entity certificate is outside its validity period, the path is built
   * again, with the same roots, the presented chain's own included, at a time inside that period:
   * its notAfter if it has expired, or its notBefore if it is not yet valid. If that path contains
   * a trusted certificate and its trust anchor is valid at that time too, {@link
   * StatusCodes#Bad_CertificateTimeInvalid} is thrown. The certificate is rejected either way; the
   * second build only identifies why. Any other failure throws {@link
   * StatusCodes#Bad_SecurityChecksFailed}. All but {@link StatusCodes#Bad_CertificateUntrusted}
   * keep the path builder's exception as their cause.
   *
   * <p>The work done for a chain is limited. {@link StatusCodes#Bad_SecurityChecksFailed} is thrown
   * before any path is built if {@code certificateChain} has more than 16 certificates, or if a
   * certificate in it that is in neither collection uses an unsupported or oversized public key,
   * repeats a certificate policy, has a policy or name constraints extension that cannot be read,
   * or has unusually many policies or names. Presented intermediate certificates are reduced to a
   * single verified issuer chain starting from the end-entity certificate before path building.
   * {@link StatusCodes#Bad_SecurityChecksFailed} is also thrown, without looking for a more
   * specific reason, when too many candidate certificates, verification steps, or chain-ordering
   * signature checks have been performed without finding a path. Policy mappings are not followed:
   * a policy an issuer maps to another one is no longer valid below that issuer.
   *
   * <p>The {@link CertPath} and {@link TrustAnchor} from the result is meant to be further
   * validated by {@link #validateTrustedCertPath(CertPath, TrustAnchor, Collection, Set, boolean)},
   * which can return more detailed failure {@link StatusCodes} in its exceptions after the trusted
   * path is known.
   *
   * @param certificateChain a possibly partial certificate chain to build a trusted path from.
   * @param trustedCertificates a collection of known trusted certificates.
   * @param issuerCertificates a collection of known CAs that can be used in path building but are
   *     not considered "trusted" when it comes to determining if the resulting path is "trusted".
   * @return a {@link PKIXCertPathBuilderResult} with a {@link TrustAnchor} and {@link CertPath},
   *     which combined make up the full trusted path. At least one certificate on that path is in
   *     {@code trustedCertificates}; the trust anchor itself may come from {@code
   *     issuerCertificates} or from {@code certificateChain}.
   * @throws UaException with {@link StatusCodes#Bad_CertificateUntrusted} if a complete, validly
   *     signed chain contains no trusted certificate, {@link
   *     StatusCodes#Bad_CertificateChainIncomplete} if an issuer needed to build the path is in
   *     neither the chain nor either collection, {@link StatusCodes#Bad_CertificateTimeInvalid} if
   *     the end-entity certificate is outside its validity period but the path built at a time
   *     inside it is trusted, or {@link StatusCodes#Bad_SecurityChecksFailed} if the chain exceeds
   *     a limit or no valid path can be built for another reason.
   */
  public static PKIXCertPathBuilderResult buildTrustedCertPath(
      List<X509Certificate> certificateChain,
      Collection<X509Certificate> trustedCertificates,
      Collection<X509Certificate> issuerCertificates)
      throws UaException {

    return buildTrustedCertPath(
        certificateChain, trustedCertificates, issuerCertificates, Set.of());
  }

  /**
   * Builds a path as in {@link #buildTrustedCertPath(List, Collection, Collection)}, with explicit
   * approval for CAs that have a URI subject alternative name and either permit digitalSignature or
   * omit KeyUsage.
   *
   * <p>Approval matches the full encoded certificate. It neither supplies the certificate for path
   * building nor establishes trust. The issuer must still assert cA and, if KeyUsage is present,
   * keyCertSign. Approve only certificates whose owners are authorized to issue other certificates.
   *
   * @param certificateChain the presented chain, starting with the end entity.
   * @param trustedCertificates the certificates that establish trust in the path.
   * @param issuerCertificates additional CAs available for path building.
   * @param approvedUriIssuers the exact CA certificates approved for use as URI-bearing issuers.
   * @return the trusted path and its anchor.
   * @throws UaException if the path cannot be built or is untrusted, with the same status codes as
   *     {@link #buildTrustedCertPath(List, Collection, Collection)}.
   */
  public static PKIXCertPathBuilderResult buildTrustedCertPath(
      List<X509Certificate> certificateChain,
      Collection<X509Certificate> trustedCertificates,
      Collection<X509Certificate> issuerCertificates,
      Set<X509Certificate> approvedUriIssuers)
      throws UaException {

    Preconditions.checkArgument(!certificateChain.isEmpty(), "certificateChain must not be empty");

    PresentedChainLimits.check(
        certificateChain, c -> trustedCertificates.contains(c) || issuerCertificates.contains(c));

    // A caller's set may compare only subjects. Match by certificate equality on every build.
    Set<X509Certificate> approvals = Set.copyOf(approvedUriIssuers);

    try {
      return buildTrustedCertPath(
          certificateChain,
          trustedCertificates,
          issuerCertificates,
          approvals,
          new CandidateLimitChecker());
    } catch (CandidateLimitChecker.LimitExceededException e) {
      throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e.getMessage(), e);
    }
  }

  private static PKIXCertPathBuilderResult buildTrustedCertPath(
      List<X509Certificate> certificateChain,
      Collection<X509Certificate> trustedCertificates,
      Collection<X509Certificate> issuerCertificates,
      Set<X509Certificate> approvals,
      CandidateLimitChecker candidateLimit)
      throws UaException {

    if (LOGGER.isTraceEnabled()) {
      LOGGER.trace("certificateChain: {}", certificateChain);
      LOGGER.trace("trustedCertificates: {}", trustedCertificates);
      LOGGER.trace("issuerCertificates: {}", issuerCertificates);
    }

    Set<TrustAnchor> trustAnchors = new HashSet<>();
    Set<X509Certificate> configuredIntermediates = new LinkedHashSet<>();

    for (X509Certificate c : trustedCertificates) {
      if (certificateIsSelfSigned(c)) {
        if (certificateChain.get(0).equals(c)) {
          // The end-entity certificate is self-signed and trusted. It anchors its own path whether
          // or not it is a CA, even when other certificates follow it in the chain.
          // OPC UA self-signed certificates should indicate that they are not CA
          // certificates, though ones that do are accepted for backwards compatibility.
          trustAnchors.add(new TrustAnchor(c, null));

          if (c.getBasicConstraints() != -1) {
            LOGGER.warn(
                "self-signed certificate '{}' has BasicConstraint cA bit set",
                c.getSubjectX500Principal().getName());
          }
        } else if (canIssue(c, approvals)) {
          trustAnchors.add(new TrustAnchor(c, null));
        }
      } else if (canIssue(c, approvals)) {
        configuredIntermediates.add(c);
      }
    }
    for (X509Certificate c : issuerCertificates) {
      if (canIssue(c, approvals)) {
        if (certificateIsSelfSigned(c)) {
          trustAnchors.add(new TrustAnchor(c, null));
        } else {
          configuredIntermediates.add(c);
        }
      }
    }

    PKIXCertPathBuilderResult certPathResult;
    try {
      certPathResult =
          buildPathToConfiguredOrPresentedRoot(
              certificateChain,
              trustedCertificates,
              configuredIntermediates,
              trustAnchors,
              approvals,
              candidateLimit,
              null);
    } catch (UaException e) {
      // Only a failure of the path builder itself can be explained by a missing issuer or by the
      // end-entity certificate's validity period.
      if (e.getStatusCode().value() == StatusCodes.Bad_SecurityChecksFailed) {
        X509Certificate withMissingIssuer =
            findCertificateWithMissingIssuer(
                certificateChain, trustedCertificates, issuerCertificates);

        if (withMissingIssuer != null) {
          throw new UaException(
              StatusCodes.Bad_CertificateChainIncomplete,
              missingIssuerMessage(withMissingIssuer),
              e.getCause());
        }

        if (isTrustedOutsideValidityPeriod(
            certificateChain,
            trustedCertificates,
            configuredIntermediates,
            trustAnchors,
            approvals,
            candidateLimit)) {

          throw new UaException(
              StatusCodes.Bad_CertificateTimeInvalid,
              validityPeriodMessage(certificateChain.get(0)),
              e.getCause());
        }
      }

      throw e;
    }

    return requireTrustedCertificate(certPathResult, trustedCertificates, approvals);
  }

  /**
   * Returns whether {@code certificate} may issue other certificates on a built path.
   *
   * <p>A URI can identify either an application or a CA. Application certificates require
   * digitalSignature (OPC 10000-6 §6.2.2), so a CA that permits certificate signing and excludes
   * digitalSignature can still issue certificates without explicit approval.
   */
  private static boolean canIssue(
      X509Certificate certificate, Set<X509Certificate> approvedUriIssuers) {
    if (!certificateIsCa(certificate)) {
      return false;
    }

    boolean[] keyUsage = certificate.getKeyUsage();
    boolean keyCertSign = keyUsage != null && hasKeyUsage(keyUsage, 5);
    boolean digitalSignature = keyUsage != null && hasKeyUsage(keyUsage, 0);
    if (keyCertSign && !digitalSignature) {
      return true;
    }

    // Count URI tags even if the value is malformed or there is more than one.
    if (CertificateUtil.getSubjectAltNameEntryCount(certificate, SUBJECT_ALT_NAME_URI) == 0) {
      return true;
    }

    return approvedUriIssuers.contains(certificate) && (keyUsage == null || keyCertSign);
  }

  /**
   * Returns whether every CA certificate on {@code result}'s path (every intermediate CA and the
   * trust anchor) satisfies {@link #canIssue}. A directly trusted self-signed end-entity
   * certificate has an empty cert path and no issuer CAs.
   */
  private static boolean hasEligibleIssuers(
      PKIXCertPathBuilderResult result, Set<X509Certificate> approvals) {

    List<? extends Certificate> certPath = result.getCertPath().getCertificates();
    if (certPath.isEmpty()) {
      return true;
    }

    if (!canIssue(result.getTrustAnchor().getTrustedCert(), approvals)) {
      return false;
    }

    for (int i = 1; i < certPath.size(); i++) {
      X509Certificate intermediate = (X509Certificate) certPath.get(i);
      if (!canIssue(intermediate, approvals)) {
        return false;
      }
    }

    return true;
  }

  /**
   * Returns {@code certPathResult} if every CA certificate on its path is eligible to issue and at
   * least one certificate on the path (trust anchor included) is in {@code trustedCertificates}.
   *
   * @throws UaException with {@link StatusCodes#Bad_SecurityChecksFailed} if any CA on the path is
   *     ineligible, or {@link StatusCodes#Bad_CertificateUntrusted} if no trusted certificate is
   *     present.
   */
  private static PKIXCertPathBuilderResult requireTrustedCertificate(
      PKIXCertPathBuilderResult certPathResult,
      Collection<X509Certificate> trustedCertificates,
      Set<X509Certificate> approvals)
      throws UaException {

    if (LOGGER.isTraceEnabled()) {
      List<String> path =
          pathCertificates(certPathResult).stream()
              .map(c -> c.getSubjectX500Principal().getName())
              .collect(Collectors.toList());
      LOGGER.trace("certificate path: {}", path);
    }

    if (!hasEligibleIssuers(certPathResult, approvals)) {
      throw new UaException(
          StatusCodes.Bad_SecurityChecksFailed,
          "certificate path contains a certificate that is not eligible to issue certificates");
    }

    if (!containsTrustedCertificate(certPathResult, trustedCertificates, approvals)) {
      throw new UaException(
          StatusCodes.Bad_CertificateUntrusted,
          "certificate chain did not contain a trusted certificate");
    }

    return certPathResult;
  }

  /**
   * Builds a path from the end-entity certificate to a root from the trust or issuer list, or to
   * the presented chain's own self-signed root when none of them anchors the chain or the path to
   * one contains no trusted certificate.
   *
   * <p>The path builder returns the first path it completes. A certificate from the issuer list
   * with the same subject and key as a trusted intermediate CA, but a different issuer, can lead it
   * to a root from the issuer list on a path with nothing trusted, while the presented chain
   * reaches its own root through the trusted intermediate. A path to the presented root replaces
   * such a path only when it contains a trusted certificate.
   *
   * @param date the time at which the certificates in the path must be valid, or {@code null} for
   *     the current time.
   * @return a path that contains a trusted certificate if either root yields one; otherwise the
   *     path to a root from the trust or issuer list if one was built, or else the path to the
   *     presented chain's root.
   * @throws UaException the failure to build a path to a root from the trust or issuer list, when
   *     no path to the presented chain's root can be built either.
   */
  private static PKIXCertPathBuilderResult buildPathToConfiguredOrPresentedRoot(
      List<X509Certificate> certificateChain,
      Collection<X509Certificate> trustedCertificates,
      Set<X509Certificate> configuredIntermediates,
      Set<TrustAnchor> trustAnchors,
      Set<X509Certificate> approvedUriIssuers,
      CandidateLimitChecker candidateLimit,
      @Nullable Date date)
      throws UaException {

    List<X509Certificate> presentedIntermediates =
        linearizePresentedIntermediates(
            certificateChain, configuredIntermediates, approvedUriIssuers, date, candidateLimit);

    PKIXCertPathBuilderResult configuredRootResult;
    try {
      configuredRootResult =
          buildCertPath(
              certificateChain.get(0),
              presentedIntermediates,
              trustedCertificates,
              configuredIntermediates,
              trustAnchors,
              approvedUriIssuers,
              candidateLimit,
              date);
    } catch (UaException e) {
      PKIXCertPathBuilderResult presentedRootResult =
          buildPathToPresentedRoot(
              certificateChain,
              presentedIntermediates,
              trustedCertificates,
              configuredIntermediates,
              approvedUriIssuers,
              candidateLimit,
              date);

      if (presentedRootResult != null) {
        return presentedRootResult;
      }

      throw e;
    }

    if (containsTrustedCertificate(configuredRootResult, trustedCertificates, approvedUriIssuers)) {
      return configuredRootResult;
    }

    PKIXCertPathBuilderResult presentedRootResult =
        buildPathToPresentedRoot(
            certificateChain,
            presentedIntermediates,
            trustedCertificates,
            configuredIntermediates,
            approvedUriIssuers,
            candidateLimit,
            date);

    if (presentedRootResult != null
        && containsTrustedCertificate(
            presentedRootResult, trustedCertificates, approvedUriIssuers)) {
      return presentedRootResult;
    }

    return configuredRootResult;
  }

  /**
   * Builds a path from the end-entity certificate to the presented chain's own self-signed root,
   * with the same path candidates as any other path.
   *
   * <p>The root is the last certificate in the chain. Path building does not check a trust anchor's
   * extensions, so in a chain of more than one certificate the root must meet the same issuer
   * requirements as a configured root, assert keyCertSign when it has a KeyUsage extension, and not
   * match the subject and public key of a different certificate in {@code trustedCertificates}. Its
   * self-signature must verify.
   *
   * <p>The root anchors the path only because the peer sent it. The caller decides whether the path
   * is trusted.
   *
   * @return the path, or {@code null} if the chain does not end in a usable root or no path to it
   *     can be built.
   */
  private static @Nullable PKIXCertPathBuilderResult buildPathToPresentedRoot(
      List<X509Certificate> certificateChain,
      List<X509Certificate> presentedIntermediates,
      Collection<X509Certificate> trustedCertificates,
      Set<X509Certificate> configuredIntermediates,
      Set<X509Certificate> approvedUriIssuers,
      CandidateLimitChecker candidateLimit,
      @Nullable Date date) {

    X509Certificate candidateRoot = certificateChain.get(certificateChain.size() - 1);

    if (certificateChain.size() > 1) {
      if (!canIssue(candidateRoot, approvedUriIssuers)) {
        return null;
      }

      boolean[] keyUsage = candidateRoot.getKeyUsage();
      if (keyUsage != null && !hasKeyUsage(keyUsage, 5)) {
        return null;
      }

      if (matchesDifferentTrustedCertificate(candidateRoot, trustedCertificates)) {
        return null;
      }
    }

    try {
      if (!certificateIsSelfSigned(candidateRoot)) {
        return null;
      }

      return buildCertPath(
          certificateChain.get(0),
          presentedIntermediates,
          trustedCertificates,
          configuredIntermediates,
          Set.of(new TrustAnchor(candidateRoot, null)),
          approvedUriIssuers,
          candidateLimit,
          date);
    } catch (UaException ignored) {
      return null;
    }
  }

  /**
   * Returns whether {@code candidateRoot} shares both its subject name and public key with a
   * different certificate in {@code trustedCertificates}.
   */
  private static boolean matchesDifferentTrustedCertificate(
      X509Certificate candidateRoot, Collection<X509Certificate> trustedCertificates) {

    X500Principal candidateSubject = candidateRoot.getSubjectX500Principal();
    byte[] candidateKeyEncoded = candidateRoot.getPublicKey().getEncoded();

    for (X509Certificate trusted : trustedCertificates) {
      if (!trusted.equals(candidateRoot)
          && candidateSubject.equals(trusted.getSubjectX500Principal())
          && candidateKeyEncoded != null
          && Arrays.equals(candidateKeyEncoded, trusted.getPublicKey().getEncoded())) {

        return true;
      }
    }

    return false;
  }

  /**
   * Returns whether the end-entity certificate of {@code certificateChain} is outside its validity
   * period while its chain has a trusted path at a time inside that period.
   *
   * <p>The JDK path builder drops a certificate outside its validity period while it searches, so a
   * trusted chain with such an end-entity certificate fails the same way as an untrusted one.
   * Building the path again at the end-entity certificate's notAfter, or at its notBefore when it
   * is not yet valid, tells the two apart. That build tries the same roots as the first one, the
   * presented chain's own included. The CAs in that path, its trust anchor included, must be valid
   * at that time too.
   */
  private static boolean isTrustedOutsideValidityPeriod(
      List<X509Certificate> certificateChain,
      Collection<X509Certificate> trustedCertificates,
      Set<X509Certificate> configuredIntermediates,
      Set<TrustAnchor> trustAnchors,
      Set<X509Certificate> approvedUriIssuers,
      CandidateLimitChecker candidateLimit) {

    X509Certificate endEntity = certificateChain.get(0);
    Date now = new Date();

    Date insideValidityPeriod;
    if (now.after(endEntity.getNotAfter())) {
      insideValidityPeriod = endEntity.getNotAfter();
    } else if (now.before(endEntity.getNotBefore())) {
      insideValidityPeriod = endEntity.getNotBefore();
    } else {
      // The end-entity certificate is valid, so its dates do not explain the failure.
      return false;
    }

    try {
      PKIXCertPathBuilderResult result =
          buildPathToConfiguredOrPresentedRoot(
              certificateChain,
              trustedCertificates,
              configuredIntermediates,
              trustAnchors,
              approvedUriIssuers,
              candidateLimit,
              insideValidityPeriod);

      // The trust anchor sits outside the path (RFC 5280 §6.1). The builder checks its dates only
      // when a CA sits between it and the end-entity certificate.
      result.getTrustAnchor().getTrustedCert().checkValidity(insideValidityPeriod);

      return hasEligibleIssuers(result, approvedUriIssuers)
          && containsTrustedCertificate(result, trustedCertificates, approvedUriIssuers);
    } catch (UaException | CertificateExpiredException | CertificateNotYetValidException e) {
      return false;
    }
  }

  private static String validityPeriodMessage(X509Certificate certificate) {
    return String.format(
        "certificate '%s' is outside its validity period: %s - %s",
        certificate.getSubjectX500Principal().getName(),
        certificate.getNotBefore(),
        certificate.getNotAfter());
  }

  /**
   * Returns whether {@code result}'s path contains a trusted certificate that is eligible for its
   * role on the path: the end-entity certificate (or a directly trusted self-signed anchor) always
   * qualifies, while any intermediate CA or issuing trust anchor must also pass {@link #canIssue}.
   */
  private static boolean containsTrustedCertificate(
      PKIXCertPathBuilderResult result,
      Collection<X509Certificate> trustedCertificates,
      Set<X509Certificate> approvals) {

    List<? extends Certificate> certPath = result.getCertPath().getCertificates();
    if (certPath.isEmpty()) {
      return trustedCertificates.contains(result.getTrustAnchor().getTrustedCert());
    }

    if (trustedCertificates.contains((X509Certificate) certPath.get(0))) {
      return true;
    }

    for (int i = 1; i < certPath.size(); i++) {
      X509Certificate intermediate = (X509Certificate) certPath.get(i);
      if (trustedCertificates.contains(intermediate) && canIssue(intermediate, approvals)) {
        return true;
      }
    }

    X509Certificate anchor = result.getTrustAnchor().getTrustedCert();
    return trustedCertificates.contains(anchor) && canIssue(anchor, approvals);
  }

  /** Returns the certificates of {@code result}'s path followed by its trust anchor. */
  private static List<X509Certificate> pathCertificates(PKIXCertPathBuilderResult result) {
    List<X509Certificate> certificates = new ArrayList<>();
    result.getCertPath().getCertificates().stream()
        .map(X509Certificate.class::cast)
        .forEach(certificates::add);
    certificates.add(result.getTrustAnchor().getTrustedCert());

    return certificates;
  }

  /**
   * Finds a certificate whose issuer is in neither the presented chain nor either list.
   *
   * <p>Starting at the end-entity certificate, follows every certificate that may have issued the
   * one before it, among the presented chain, the trusted certificates, and the issuer
   * certificates. Reaching a root ends the search. Validity and CA flags are not considered, and a
   * signature is checked only to tell a root from a CA key rollover certificate: this answers only
   * whether an issuer is available, not whether it is usable.
   *
   * @param certificateChain the presented chain, beginning with the end-entity certificate.
   * @param trustedCertificates the trusted certificates.
   * @param issuerCertificates the issuer certificates.
   * @return the certificate nearest the end entity whose issuer was not found, or {@code null} if a
   *     root can be reached or every certificate's issuer was found.
   */
  private static @Nullable X509Certificate findCertificateWithMissingIssuer(
      List<X509Certificate> certificateChain,
      Collection<X509Certificate> trustedCertificates,
      Collection<X509Certificate> issuerCertificates) {

    var available = new LinkedHashSet<X509Certificate>(certificateChain);
    available.addAll(trustedCertificates);
    available.addAll(issuerCertificates);

    var candidates = new IssuerCandidates(available);

    // The presented chain comes from the peer. Each certificate is queued at most once and each
    // group of candidates is expanded at most once, so the search ends, and its cost grows
    // linearly with the number of available certificates.
    Set<X509Certificate> visited = new HashSet<>();
    Set<List<X509Certificate>> expanded = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<X509Certificate> pending = new ArrayDeque<>();

    X509Certificate endEntity = certificateChain.get(0);
    visited.add(endEntity);
    pending.add(endEntity);

    X509Certificate firstWithMissingIssuer = null;

    while (!pending.isEmpty()) {
      X509Certificate certificate = pending.remove();

      if (isRoot(certificate)) {
        return null;
      }

      List<List<X509Certificate>> issuerGroups = candidates.issuersOf(certificate);

      if (issuerGroups.isEmpty()) {
        if (firstWithMissingIssuer == null) {
          firstWithMissingIssuer = certificate;
        }
        continue;
      }

      for (List<X509Certificate> group : issuerGroups) {
        if (expanded.add(group)) {
          for (X509Certificate issuer : group) {
            if (visited.add(issuer)) {
              pending.add(issuer);
            }
          }
        }
      }
    }

    return firstWithMissingIssuer;
  }

  /**
   * Returns whether {@code certificate} is a root, which ends the search for issuers.
   *
   * <p>A self-issued certificate, whose subject and issuer names are equal, is a root unless its
   * authority key identifier names a key other than its own and its own key rejects its signature.
   * That exception is a CA key rollover certificate (RFC 5280 §6.1): the CA's new key signed by its
   * previous key, which is the issuer to look for. A certificate whose signature cannot be checked
   * at all counts as a root.
   */
  private static boolean isRoot(X509Certificate certificate) {
    if (!certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
      return false;
    }

    String authorityKeyIdentifier = authorityKeyIdentifier(certificate);
    String subjectKeyIdentifier = subjectKeyIdentifier(certificate);

    if (authorityKeyIdentifier == null
        || subjectKeyIdentifier == null
        || authorityKeyIdentifier.equals(subjectKeyIdentifier)) {
      return true;
    }

    // Path building never checks a trust anchor's authority key identifier, so a self-signed root
    // whose identifiers disagree can still be in use. Only its signature tells it apart from a
    // rollover certificate.
    return !isSignedByAnotherKey(certificate);
  }

  /**
   * Returns whether {@code certificate}'s own public key rejects its signature under both the
   * default providers and Bouncy Castle, which shows that another key signed it.
   *
   * <p>Returns {@code false} when the signature cannot be checked at all, such as for an algorithm
   * no provider supports, because that shows nothing about the signer.
   */
  private static boolean isSignedByAnotherKey(X509Certificate certificate) {
    try {
      PublicKey key = certificate.getPublicKey();

      try {
        certificate.verify(key);
      } catch (SignatureException | InvalidKeyException e) {
        // The default providers cannot verify some curves, such as Brainpool, so Bouncy Castle
        // makes the final check.
        certificate.verify(key, bouncyCastleProvider());
      }

      return false;
    } catch (SignatureException | InvalidKeyException e) {
      // Only Bouncy Castle's rejection reaches here; the default providers' is caught above.
      return true;
    } catch (GeneralSecurityException | RuntimeException e) {
      return false;
    }
  }

  private static String missingIssuerMessage(X509Certificate certificate) {
    String issuer = certificate.getIssuerX500Principal().getName();
    String subject = certificate.getSubjectX500Principal().getName();
    String keyIdentifier = authorityKeyIdentifier(certificate);

    if (keyIdentifier == null) {
      return String.format(
          "issuer '%s' of certificate '%s' was not found in the certificate chain, trust list,"
              + " or issuer list",
          issuer, subject);
    } else {
      return String.format(
          "issuer '%s' with key identifier %s of certificate '%s' was not found in the"
              + " certificate chain, trust list, or issuer list",
          issuer, keyIdentifier, subject);
    }
  }

  /**
   * Returns the key identifier in {@code certificate}'s AuthorityKeyIdentifier extension as
   * uppercase hex, or {@code null} if the extension or its key identifier is absent, empty, or
   * cannot be read.
   */
  private static @Nullable String authorityKeyIdentifier(X509Certificate certificate) {
    try {
      byte[] extensionValue =
          certificate.getExtensionValue(Extension.authorityKeyIdentifier.getId());
      if (extensionValue == null) {
        return null;
      }

      ASN1Primitive value = JcaX509ExtensionUtils.parseExtensionValue(extensionValue);
      if (value == null) {
        return null;
      }

      AuthorityKeyIdentifier authorityKeyIdentifier = AuthorityKeyIdentifier.getInstance(value);
      if (authorityKeyIdentifier == null) {
        return null;
      }

      return hexOrNull(authorityKeyIdentifier.getKeyIdentifierOctets());
    } catch (IOException | RuntimeException e) {
      // An extension that cannot be read identifies no key, so the issuer is matched by name alone.
      return null;
    }
  }

  /**
   * Returns the key identifier in {@code certificate}'s SubjectKeyIdentifier extension as uppercase
   * hex, or {@code null} if the extension is absent, empty, or cannot be read.
   */
  private static @Nullable String subjectKeyIdentifier(X509Certificate certificate) {
    try {
      byte[] extensionValue = certificate.getExtensionValue(Extension.subjectKeyIdentifier.getId());
      if (extensionValue == null) {
        return null;
      }

      ASN1Primitive value = JcaX509ExtensionUtils.parseExtensionValue(extensionValue);
      if (value == null) {
        return null;
      }

      SubjectKeyIdentifier subjectKeyIdentifier = SubjectKeyIdentifier.getInstance(value);
      if (subjectKeyIdentifier == null) {
        return null;
      }

      return hexOrNull(subjectKeyIdentifier.getKeyIdentifier());
    } catch (IOException | RuntimeException e) {
      // An extension that cannot be read identifies no key, so the certificate is matched by name
      // alone.
      return null;
    }
  }

  private static @Nullable String hexOrNull(byte @Nullable [] keyIdentifier) {
    if (keyIdentifier == null || keyIdentifier.length == 0) {
      return null;
    }

    return HEX.formatHex(keyIdentifier);
  }

  /**
   * The certificates available to complete a chain, grouped by subject name and subject key
   * identifier so the possible issuers of a certificate can be found without comparing it with
   * every certificate.
   */
  private static final class IssuerCandidates {

    private final Map<X500Principal, List<X509Certificate>> bySubject = new HashMap<>();

    private final Map<X500Principal, List<X509Certificate>> withoutKeyIdentifier = new HashMap<>();

    private final Map<SubjectKey, List<X509Certificate>> byKeyIdentifier = new HashMap<>();

    IssuerCandidates(Collection<X509Certificate> certificates) {
      for (X509Certificate certificate : certificates) {
        X500Principal subject = certificate.getSubjectX500Principal();
        String keyIdentifier = subjectKeyIdentifier(certificate);

        bySubject.computeIfAbsent(subject, s -> new ArrayList<>()).add(certificate);

        if (keyIdentifier == null) {
          withoutKeyIdentifier.computeIfAbsent(subject, s -> new ArrayList<>()).add(certificate);
        } else {
          byKeyIdentifier
              .computeIfAbsent(new SubjectKey(subject, keyIdentifier), k -> new ArrayList<>())
              .add(certificate);
        }
      }
    }

    /**
     * Returns the groups of certificates that may have issued {@code certificate}: those whose
     * subject name is its issuer name and, when both carry key identifiers, whose subject key
     * identifier is its authority key identifier. Empty if there are none.
     */
    List<List<X509Certificate>> issuersOf(X509Certificate certificate) {
      X500Principal issuer = certificate.getIssuerX500Principal();
      String keyIdentifier = authorityKeyIdentifier(certificate);

      if (keyIdentifier == null) {
        return Stream.of(bySubject.get(issuer)).filter(Objects::nonNull).toList();
      } else {
        return Stream.of(
                byKeyIdentifier.get(new SubjectKey(issuer, keyIdentifier)),
                withoutKeyIdentifier.get(issuer))
            .filter(Objects::nonNull)
            .toList();
      }
    }

    private record SubjectKey(X500Principal subject, String keyIdentifier) {}
  }

  /**
   * Validates the trusted certificate path represented by a {@link TrustAnchor} and a {@link
   * CertPath} that may or may not be empty, depending on the length of the path.
   *
   * <p>Each certificate is checked for validity, key usage, and revocation status. Whether a failed
   * check ultimately results in a thrown exception depends on the set of {@link ValidationCheck}s.
   * A revocation established by an applicable CRL is always enforced; {@link
   * ValidationCheck#REVOCATION_LISTS} decides whether an unknown revocation status is rejected or
   * tolerated and logged.
   *
   * <p>The function is meant to be used in conjunction with {@link #buildTrustedCertPath(List,
   * Collection, Collection)}, the result of which contains a {@link CertPath} and {@link
   * TrustAnchor} that form a trusted certificate path.
   *
   * @param certPath a {@link CertPath} containing 0 or more certificates leading to the trust
   *     anchor.
   * @param trustAnchor a {@link TrustAnchor} containing the root of trust for the path being
   *     validated.
   * @param crls the {@link X509CRL}s available for revocation checking, normally the trust list's
   *     CRLs. When these CRLs do not cover an issuer and {@link ValidationCheck#REVOCATION_LISTS}
   *     is present, a CRL may be retrieved from a distribution point named in the certificate.
   * @param validationChecks the set of {@link ValidationCheck}s to enforce.
   * @param endEntityIsClient {@code true} if the end-entity is a client, {@code false} if it is a
   *     server.
   * @throws UaException if a check from the set of {@link ValidationCheck}s failed.
   */
  public static void validateTrustedCertPath(
      CertPath certPath,
      TrustAnchor trustAnchor,
      Collection<X509CRL> crls,
      Set<ValidationCheck> validationChecks,
      boolean endEntityIsClient)
      throws UaException {

    validateTrustedCertPath(certPath, trustAnchor, crls, validationChecks, endEntityIsClient, null);
  }

  /**
   * Validates the trusted certificate path represented by a {@link TrustAnchor} and a {@link
   * CertPath} against policy-aware OPC UA certificate usage rules.
   *
   * @param certPath a {@link CertPath} containing 0 or more certificates leading to the trust
   *     anchor.
   * @param trustAnchor a {@link TrustAnchor} containing the root of trust for the path being
   *     validated.
   * @param crls the {@link X509CRL}s available for revocation checking, normally the trust list's
   *     CRLs.
   * @param validationChecks the set of {@link ValidationCheck}s to enforce.
   * @param endEntityIsClient {@code true} if the end-entity is a client, {@code false} if it is a
   *     server.
   * @param securityPolicyProfile the policy profile the end-entity certificate will be used with,
   *     or {@code null} for legacy RSA-era usage checks.
   * @throws UaException if a check from the set of {@link ValidationCheck}s failed.
   */
  public static void validateTrustedCertPath(
      CertPath certPath,
      TrustAnchor trustAnchor,
      Collection<X509CRL> crls,
      Set<ValidationCheck> validationChecks,
      boolean endEntityIsClient,
      @Nullable SecurityPolicyProfile securityPolicyProfile)
      throws UaException {

    X509Certificate anchorCert = trustAnchor.getTrustedCert();
    boolean anchorIsEndEntity = certPath.getCertificates().isEmpty();

    checkAnchorValidity(
        anchorCert, validationChecks, anchorIsEndEntity, endEntityIsClient, securityPolicyProfile);

    if (!anchorIsEndEntity) {
      // anchorCert is an issuer; validate the rest of the certPath
      List<CertPathValidatorException> unknownRevocationStatus =
          validateIssuedCertPath(
              certPath,
              trustAnchor,
              crls,
              validationChecks,
              endEntityIsClient,
              securityPolicyProfile);

      for (CertPathValidatorException e : unknownRevocationStatus) {
        X509Certificate certificate =
            (X509Certificate) certPath.getCertificates().get(e.getIndex());

        LOGGER.warn(
            "check suppressed: revocation status unknown for certificate '{}' issued by '{}': {}",
            certificate.getSubjectX500Principal().getName(),
            certificate.getIssuerX500Principal().getName(),
            e.getMessage());
      }
    }
  }

  /**
   * Validates a non-empty {@code certPath} whose {@code trustAnchor} is an issuer of the end-entity
   * certificate, including revocation checking against {@code crls}.
   *
   * <p>A revocation established by an applicable CRL always fails validation. When {@link
   * ValidationCheck#REVOCATION_LISTS} is absent, a certificate whose revocation status cannot be
   * established from {@code crls} does not fail validation; the reason is returned instead so the
   * caller can report it.
   *
   * @return the revocation checks that were tolerated because status could not be established, in
   *     ascending order of {@link CertPathValidatorException#getIndex()}; empty when status was
   *     established for every certificate or {@link ValidationCheck#REVOCATION_LISTS} is present.
   * @throws UaException if validation failed.
   */
  static List<CertPathValidatorException> validateIssuedCertPath(
      CertPath certPath,
      TrustAnchor trustAnchor,
      Collection<X509CRL> crls,
      Set<ValidationCheck> validationChecks,
      boolean endEntityIsClient,
      @Nullable SecurityPolicyProfile securityPolicyProfile)
      throws UaException {

    X509Certificate anchorCert = trustAnchor.getTrustedCert();

    try {
      CertPathValidator certPathValidator = CertPathValidator.getInstance("PKIX", "SUN");

      PKIXParameters parameters = new PKIXParameters(Set.of(trustAnchor));

      // The SUN PKIX validator verifies each link's signature using the default JCA providers,
      // which cannot handle Brainpool curves. Route signature verification to Bouncy Castle when
      // any certificate in the path uses such a curve, leaving the SUN validation flow (usage and
      // revocation checkers) otherwise unchanged.
      List<X509Certificate> pathCertificates = new ArrayList<>();
      certPath.getCertificates().stream()
          .map(X509Certificate.class::cast)
          .forEach(pathCertificates::add);
      configureSignatureProvider(parameters, pathCertificates, List.of(anchorCert));

      // As when the path was built. The peer can add issuers above a trusted certificate, so their
      // policy mappings reach this step as well.
      parameters.setPolicyMappingInhibited(true);

      parameters.addCertPathChecker(
          new OpcUaCertificateUsageChecker(
              certPath, validationChecks, endEntityIsClient, securityPolicyProfile));

      Collection<X509CRL> applicableCrls = selectApplicableCrls(crls, pathCertificates, anchorCert);

      if (!applicableCrls.isEmpty()) {
        parameters.addCertStore(
            CertStore.getInstance("Collection", new CollectionCertStoreParameters(applicableCrls)));
      }

      // Disable the provider's automatic revocation checking, whose options come from JDK security
      // properties, so only an explicitly configured checker runs.
      parameters.setRevocationEnabled(false);

      if (validationChecks.contains(ValidationCheck.REVOCATION_LISTS)) {
        parameters.addCertPathChecker(createRevocationChecker(certPathValidator, anchorCert));
        certPathValidator.validate(certPath, parameters);

        return List.of();
      } else {
        certPathValidator.validate(certPath, parameters);

        return checkSuppliedCrls(certPath, anchorCert, applicableCrls);
      }
    } catch (CertPathValidatorException e) {
      CertPath path = e.getCertPath();
      CertPathValidatorException.Reason reason = e.getReason();

      int failedAtIndex = e.getIndex();

      if (failedAtIndex < 0) {
        throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
      } else {
        X509Certificate failed = (X509Certificate) path.getCertificates().get(failedAtIndex);

        LOGGER.debug(
            "cert path validation failed at index={} reason={}, certificate={}",
            failedAtIndex,
            reason,
            failed.getSubjectX500Principal().getName());

        if (reason == BasicReason.REVOKED) {
          if (failedAtIndex == 0) {
            throw new UaException(StatusCodes.Bad_CertificateRevoked, e);
          } else {
            throw new UaException(StatusCodes.Bad_CertificateIssuerRevoked, e);
          }
        } else if (reason == BasicReason.UNDETERMINED_REVOCATION_STATUS) {
          if (failedAtIndex == 0) {
            throw new UaException(StatusCodes.Bad_CertificateRevocationUnknown, e);
          } else {
            throw new UaException(StatusCodes.Bad_CertificateIssuerRevocationUnknown, e);
          }
        } else if (reason == BasicReason.EXPIRED || reason == BasicReason.NOT_YET_VALID) {
          if (failedAtIndex == 0) {
            throw new UaException(StatusCodes.Bad_CertificateTimeInvalid, e);
          } else {
            throw new UaException(StatusCodes.Bad_CertificateIssuerTimeInvalid, e);
          }
        } else {
          throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
        }
      }
    } catch (GeneralSecurityException e) {
      throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
    }
  }

  /**
   * Checks each certificate in a validated {@code certPath} against {@code crls}. A certificate
   * whose issuer has no current CRL there has an unknown status; no CRL is retrieved for it.
   *
   * <p>The JDK's checker tries a certificate's distribution points whenever the CRLs it was given
   * do not settle the status, and has no option to turn that off. It is therefore used for one
   * certificate at a time, and only when {@code crls} holds a current CRL from that certificate's
   * issuer.
   *
   * @return the certificates whose status could not be established, in ascending order of {@link
   *     CertPathValidatorException#getIndex()}.
   * @throws CertPathValidatorException if a certificate is revoked. Its index is the certificate's
   *     position in {@code certPath}.
   */
  private static List<CertPathValidatorException> checkSuppliedCrls(
      CertPath certPath, X509Certificate anchorCert, Collection<X509CRL> crls)
      throws GeneralSecurityException {

    var unknownStatus = new ArrayDeque<CertPathValidatorException>();

    // Work down from the trust anchor, as path validation does, so that a revoked issuer is
    // reported rather than the certificates it issued.
    X509Certificate issuer = anchorCert;

    for (int i = certPath.getCertificates().size() - 1; i >= 0; i--) {
      X509Certificate certificate = (X509Certificate) certPath.getCertificates().get(i);

      try {
        checkRevocation(certificate, issuer, currentCrls(crls, issuer, issuer == anchorCert));
      } catch (CertPathValidatorException e) {
        var indexed = new CertPathValidatorException(e.getMessage(), e, certPath, i, e.getReason());

        if (e.getReason() == BasicReason.UNDETERMINED_REVOCATION_STATUS) {
          unknownStatus.addFirst(indexed);
        } else {
          throw indexed;
        }
      }

      issuer = certificate;
    }

    return List.copyOf(unknownStatus);
  }

  /** Checks {@code certificate} against {@code crls}, the current CRLs from its issuer. */
  private static void checkRevocation(
      X509Certificate certificate, X509Certificate issuer, Collection<X509CRL> crls)
      throws GeneralSecurityException {

    if (crls.isEmpty()) {
      throw new CertPathValidatorException(
          "no current CRL from the issuer was supplied",
          null,
          null,
          -1,
          BasicReason.UNDETERMINED_REVOCATION_STATUS);
    }

    CertPath certPath =
        CertificateFactory.getInstance("X.509").generateCertPath(List.of(certificate));

    // The issuer has already been validated as part of the whole path. Its name and key are all
    // that is needed here, and keep the JDK from judging it again as a trust anchor.
    var trustAnchor =
        new TrustAnchor(issuer.getSubjectX500Principal(), issuer.getPublicKey(), null);

    var parameters = new PKIXParameters(Set.of(trustAnchor));
    parameters.setRevocationEnabled(false);
    parameters.addCertStore(
        CertStore.getInstance("Collection", new CollectionCertStoreParameters(crls)));
    configureSignatureProvider(parameters, List.of(certificate), List.of(issuer));

    CertPathValidator certPathValidator = CertPathValidator.getInstance("PKIX", "SUN");
    parameters.addCertPathChecker(createRevocationChecker(certPathValidator, issuer));

    certPathValidator.validate(certPath, parameters);
  }

  /**
   * Returns the CRLs in {@code crls} that {@code issuer} may have signed and that are within their
   * validity period. The JDK ignores all others, so they can't establish a status.
   */
  private static List<X509CRL> currentCrls(
      Collection<X509CRL> crls, X509Certificate issuer, boolean issuerIsAnchor) {

    // RFC 5280 §6.3.3 (f): a KeyUsage extension must assert cRLSign. As in the JDK, a trust anchor
    // is exempt.
    boolean[] keyUsage = issuer.getKeyUsage();

    if (!issuerIsAnchor && keyUsage != null && !keyUsage[KEY_USAGE_CRL_SIGN]) {
      return List.of();
    }

    Instant now = Instant.now();

    return crls.stream()
        .filter(crl -> crl.getIssuerX500Principal().equals(issuer.getSubjectX500Principal()))
        .filter(crl -> !crl.getThisUpdate().toInstant().isAfter(now.plus(CRL_CLOCK_SKEW)))
        .filter(crl -> crl.getNextUpdate() != null)
        .filter(crl -> !crl.getNextUpdate().toInstant().isBefore(now.minus(CRL_CLOCK_SKEW)))
        .toList();
  }

  /**
   * Returns the JDK's PKIX revocation checker, configured to use CRLs only. An unknown revocation
   * status fails validation.
   *
   * <p>The checker never consults OCSP and is isolated from the JVM-wide {@code ocsp.*} security
   * properties. It evaluates the CRLs in the validation's cert stores and, when they do not settle
   * a certificate's status, those it can retrieve from the certificate's distribution points.
   */
  private static PKIXRevocationChecker createRevocationChecker(
      CertPathValidator certPathValidator, X509Certificate anchorCert) {

    var revocationChecker = (PKIXRevocationChecker) certPathValidator.getRevocationChecker();

    revocationChecker.setOptions(EnumSet.of(Option.PREFER_CRLS, Option.NO_FALLBACK));

    // The JDK initializes its checker from the global ocsp.* security properties even in CRL-only
    // mode: it parses ocsp.responderURL, and it looks a responder named by
    // ocsp.responderCertSubjectName (or the issuer/serial pair) up among this validation's trust
    // anchors and cert stores. Either step fails the whole validation when another component in
    // the JVM has set those properties for its own use. Values supplied through the public API
    // take precedence over the properties. OCSP is never consulted with PREFER_CRLS and
    // NO_FALLBACK, so the responder set here is never used; it exists only to keep unrelated OCSP
    // configuration out of CRL validation. If OCSP is ever enabled for this checker, this override
    // must be revisited.
    revocationChecker.setOcspResponder(UNUSED_OCSP_RESPONDER);
    revocationChecker.setOcspResponderCert(anchorCert);

    return revocationChecker;
  }

  /**
   * Removes CRLs that share an issuer name with a certificate in the path but were signed by a
   * different key.
   *
   * <p>PKIX chooses candidate CRLs by issuer name. That is ambiguous whenever a trust list holds
   * several CA certificates with the same subject name, which a Global Discovery Server produces as
   * a matter of course: a certificate group that offers more than one certificate type issues one
   * CA per type, all under the group's single configured subject name, and publishes a CRL for
   * each. Handed a same-named CRL signed by a different key alongside the right one, PKIX can lose
   * the usable CRL: it reports {@link BasicReason#UNDETERMINED_REVOCATION_STATUS} when status is
   * required, and can accept a revoked certificate when unknown status is tolerated.
   *
   * <p>A CRL whose issuer name matches nothing in the path is left alone; it belongs to some other
   * path and is not ours to judge.
   *
   * @param crls the CRLs from the trust list.
   * @param pathCertificates the certificates of the path being validated.
   * @param anchorCert the trust anchor certificate.
   * @return the CRLs that PKIX can unambiguously attribute to an issuer in the path.
   */
  private static Collection<X509CRL> selectApplicableCrls(
      Collection<X509CRL> crls,
      List<X509Certificate> pathCertificates,
      X509Certificate anchorCert) {

    var issuers = new ArrayList<X509Certificate>(pathCertificates);
    issuers.add(anchorCert);

    var applicable = new ArrayList<X509CRL>(crls.size());

    for (X509CRL crl : crls) {
      List<X509Certificate> candidates =
          issuers.stream()
              .filter(c -> c.getSubjectX500Principal().equals(crl.getIssuerX500Principal()))
              .collect(Collectors.toList());

      if (candidates.isEmpty() || candidates.stream().anyMatch(c -> verifies(crl, c))) {
        applicable.add(crl);
      } else {
        LOGGER.debug(
            "Discarding CRL from issuer={} that no same-named certificate in the path signed.",
            crl.getIssuerX500Principal().getName());
      }
    }

    return applicable;
  }

  private static boolean verifies(X509CRL crl, X509Certificate issuer) {
    try {
      // Use the same provider routing as path validation so unsupported SunEC curves do not
      // cause a valid CRL to be discarded before the revocation checker sees it.
      if (usesUnsupportedCurve(issuer)) {
        crl.verify(issuer.getPublicKey(), bouncyCastleProvider());
      } else {
        crl.verify(issuer.getPublicKey());
      }
      return true;
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  private static void checkAnchorValidity(
      X509Certificate anchorCert,
      Set<ValidationCheck> validationChecks,
      boolean endEntity,
      boolean endEntityIsClient,
      @Nullable SecurityPolicyProfile securityPolicyProfile)
      throws UaException {

    Set<String> criticalExtensions = anchorCert.getCriticalExtensionOIDs();
    if (criticalExtensions == null) criticalExtensions = Collections.emptySet();

    try {
      checkValidity(anchorCert, endEntity);
    } catch (UaException e) {
      if (validationChecks.contains(ValidationCheck.VALIDITY)) {
        throw e;
      } else {
        LOGGER.warn(
            "check suppressed: certificate failed validity check: {}",
            anchorCert.getSubjectX500Principal().getName());
      }
    }

    if (endEntity) {
      try {
        checkEndEntityKeyUsage(anchorCert, securityPolicyProfile);
      } catch (UaException e) {
        if (validationChecks.contains(ValidationCheck.KEY_USAGE_END_ENTITY)
            || criticalExtensions.contains(KEY_USAGE_OID)) {

          throw e;
        } else {
          LOGGER.warn(
              "check suppressed: certificate failed end-entity KeyUsage check: {}",
              anchorCert.getSubjectX500Principal().getName());
        }
      }

      try {
        checkEndEntityExtendedKeyUsage(anchorCert, endEntityIsClient, securityPolicyProfile);
      } catch (UaException e) {
        if (validationChecks.contains(ValidationCheck.EXTENDED_KEY_USAGE_END_ENTITY)
            || criticalExtensions.contains(EXTENDED_KEY_USAGE_OID)) {

          throw e;
        } else {
          LOGGER.warn(
              "check suppressed: certificate failed end-entity ExtendedKeyUsage check: {}",
              anchorCert.getSubjectX500Principal().getName());
        }
      }
    }
  }

  /**
   * Maximum number of verified presented intermediates retained for a single {@code (subject,
   * issuer)} pair, allowing same-DN CA key rollover while bounding parallel edges.
   */
  private static final int MAX_PRESENTED_CERTS_PER_SUBJECT_ISSUER = 2;

  /**
   * Maximum number of additional presented intermediates that share an already-seen {@code
   * (subject, issuer)} pair within a single path-preparation pass.
   */
  private static final int MAX_PRESENTED_SAME_EDGE_SPLITS = 2;

  private record SubjectIssuer(X500Principal subject, X500Principal issuer) {}

  /**
   * Reduces the presented certificates following the end-entity certificate to verified issuer
   * links reachable from the end-entity certificate (including paths through locally configured
   * intermediates).
   *
   * <p>The JDK path builder checks signatures only after completing a path, so presenting multiple
   * certificates with the same subject and issuer names at each level causes backtracking across
   * all combinations. Verifying each link up front preserves unordered chains, mixed configured
   * intermediate chains, cross-signed intermediates to distinct issuers, and bounded same-DN key
   * rollover while preventing parallel-edge blowup.
   */
  private static List<X509Certificate> linearizePresentedIntermediates(
      List<X509Certificate> certificateChain,
      Set<X509Certificate> configuredIntermediates,
      Set<X509Certificate> approvals,
      @Nullable Date date,
      CandidateLimitChecker candidateLimit)
      throws UaException {

    if (certificateChain.size() <= 1) {
      return List.of();
    }

    X509Certificate endEntity = certificateChain.get(0);
    if (endEntity.getSubjectX500Principal().equals(endEntity.getIssuerX500Principal())) {
      candidateLimit.recordLinearizationCheck();
      if (certificateIsSelfSigned(endEntity)) {
        return List.of();
      }
    }

    Date checkDate = date != null ? date : new Date();
    var pool = new ArrayList<X509Certificate>(certificateChain.size() - 1);
    var seen = new HashSet<X509Certificate>();
    seen.add(endEntity);

    for (int i = 1; i < certificateChain.size(); i++) {
      X509Certificate candidate = certificateChain.get(i);
      if (seen.add(candidate)
          && canIssue(candidate, approvals)
          && isValidAt(candidate, checkDate)) {
        pool.add(candidate);
      }
    }

    if (pool.isEmpty()) {
      return List.of();
    }

    var linearized = new ArrayList<X509Certificate>();
    boolean[] used = new boolean[pool.size()];
    Deque<X509Certificate> queue = new ArrayDeque<>();
    Set<X509Certificate> visited = new HashSet<>();
    Map<SubjectIssuer, Integer> verifiedEdgeCounts = new HashMap<>();
    int sameEdgeSplits = 0;
    queue.addLast(endEntity);
    visited.add(endEntity);

    while (!queue.isEmpty() && linearized.size() < pool.size()) {
      X509Certificate current = queue.removeFirst();
      X500Principal issuerPrincipal = current.getIssuerX500Principal();
      String aki = authorityKeyIdentifier(current);

      var preferred = new ArrayList<Integer>();
      var fallback = new ArrayList<Integer>();
      var other = new ArrayList<Integer>();

      for (int i = 0; i < pool.size(); i++) {
        if (used[i]) {
          continue;
        }
        X509Certificate candidate = pool.get(i);
        if (!candidate.getSubjectX500Principal().equals(issuerPrincipal)) {
          continue;
        }

        if (aki == null) {
          preferred.add(i);
        } else {
          String ski = subjectKeyIdentifier(candidate);
          if (aki.equals(ski)) {
            preferred.add(i);
          } else if (ski == null) {
            fallback.add(i);
          } else {
            other.add(i);
          }
        }
      }

      var orderedIndices =
          new ArrayList<Integer>(preferred.size() + fallback.size() + other.size());
      orderedIndices.addAll(preferred);
      orderedIndices.addAll(fallback);
      orderedIndices.addAll(other);

      for (int idx : orderedIndices) {
        X509Certificate candidate = pool.get(idx);

        // Self-signed certificates anchor a path rather than acting as intermediates.
        if (candidate.getSubjectX500Principal().equals(candidate.getIssuerX500Principal())) {
          candidateLimit.recordLinearizationCheck();
          if (certificateIsSelfSigned(candidate)) {
            used[idx] = true;
            continue;
          }
        }

        var edge =
            new SubjectIssuer(
                candidate.getSubjectX500Principal(), candidate.getIssuerX500Principal());
        int existingCount = verifiedEdgeCounts.getOrDefault(edge, 0);
        if (existingCount >= MAX_PRESENTED_CERTS_PER_SUBJECT_ISSUER
            || (existingCount > 0 && sameEdgeSplits >= MAX_PRESENTED_SAME_EDGE_SPLITS)) {
          continue;
        }

        candidateLimit.recordLinearizationCheck();
        if (verifies(current, candidate)) {
          used[idx] = true;
          verifiedEdgeCounts.put(edge, existingCount + 1);
          if (existingCount > 0) {
            sameEdgeSplits++;
          }
          linearized.add(candidate);
          if (visited.add(candidate)) {
            queue.addLast(candidate);
          }
        }
      }

      // Also follow matching locally configured issuers so peer-supplied intermediates above a
      // configured CA (e.g. leaf -> configured A -> peer-supplied B -> root) are retained.
      if (linearized.size() < pool.size() && !configuredIntermediates.isEmpty()) {
        var configuredPreferred = new ArrayList<X509Certificate>();
        var configuredFallback = new ArrayList<X509Certificate>();
        var configuredOther = new ArrayList<X509Certificate>();

        for (X509Certificate candidate : configuredIntermediates) {
          if (visited.contains(candidate)
              || !candidate.getSubjectX500Principal().equals(issuerPrincipal)
              || !isValidAt(candidate, checkDate)) {
            continue;
          }

          if (aki == null) {
            configuredPreferred.add(candidate);
          } else {
            String ski = subjectKeyIdentifier(candidate);
            if (aki.equals(ski)) {
              configuredPreferred.add(candidate);
            } else if (ski == null) {
              configuredFallback.add(candidate);
            } else {
              configuredOther.add(candidate);
            }
          }
        }

        var orderedConfigured =
            new ArrayList<X509Certificate>(
                configuredPreferred.size() + configuredFallback.size() + configuredOther.size());
        orderedConfigured.addAll(configuredPreferred);
        orderedConfigured.addAll(configuredFallback);
        orderedConfigured.addAll(configuredOther);

        for (X509Certificate candidate : orderedConfigured) {
          candidateLimit.recordLinearizationCheck();
          if (verifies(current, candidate) && visited.add(candidate)) {
            queue.addLast(candidate);
          }
        }
      }
    }

    return linearized;
  }

  private static boolean isValidAt(X509Certificate certificate, Date date) {
    try {
      certificate.checkValidity(date);
      return true;
    } catch (CertificateExpiredException | CertificateNotYetValidException e) {
      return false;
    }
  }

  private static boolean verifies(X509Certificate certificate, X509Certificate issuer) {
    PublicKey key = issuer.getPublicKey();

    try {
      if (usesUnsupportedCurve(issuer)) {
        certificate.verify(key, bouncyCastleProvider());
      } else {
        certificate.verify(key);
      }
      return true;
    } catch (NoSuchAlgorithmException e) {
      if (!usesUnsupportedCurve(issuer)) {
        try {
          certificate.verify(key, bouncyCastleProvider());
          return true;
        } catch (GeneralSecurityException | RuntimeException ignored) {
          return false;
        }
      }
      return false;
    } catch (GeneralSecurityException | RuntimeException e) {
      return false;
    }
  }

  /**
   * Builds a path from {@code certificate} to one of {@code trustAnchors}, keeping only
   * certificates that are within their validity period at {@code date}, or at the current time when
   * {@code date} is {@code null}.
   */
  private static PKIXCertPathBuilderResult buildCertPath(
      X509Certificate certificate,
      List<X509Certificate> presentedIntermediates,
      Collection<X509Certificate> trustedCertificates,
      Set<X509Certificate> configuredIntermediates,
      Set<TrustAnchor> trustAnchors,
      Set<X509Certificate> approvals,
      CandidateLimitChecker candidateLimit,
      @Nullable Date date)
      throws UaException {

    X509CertSelector selector = new X509CertSelector();
    selector.setCertificate(certificate);

    try {
      PKIXBuilderParameters builderParams = new PKIXBuilderParameters(trustAnchors, selector);

      // Add a CertStore containing potential intermediate certs. Self-signed certificates and
      // certificates not eligible to issue are excluded so only eligible non-self-signed CAs can
      // act as intermediates.
      var intermediates = new LinkedHashSet<X509Certificate>();

      for (X509Certificate c : presentedIntermediates) {
        if (canIssue(c, approvals) && !certificateIsSelfSigned(c)) {
          intermediates.add(c);
        }
      }
      intermediates.addAll(configuredIntermediates);

      if (!intermediates.isEmpty()) {
        CertStore certStore =
            CertStore.getInstance("Collection", new CollectionCertStoreParameters(intermediates));

        builderParams.addCertStore(certStore);
      }

      // The default PKIX CertPathBuilder verifies each link's signature using the default JCA
      // providers, which cannot handle Brainpool curves. Route signature verification to Bouncy
      // Castle when any candidate certificate uses such a curve, leaving every other PKIX behavior
      // (path building, anchor selection) unchanged.
      List<X509Certificate> anchorCertificates =
          trustAnchors.stream().map(TrustAnchor::getTrustedCert).collect(Collectors.toList());
      configureSignatureProvider(
          builderParams, List.of(certificate), intermediates, anchorCertificates);

      // Disable revocation checking in the CertPathBuilder; it will be
      // checked by a PKIXCertPathValidator after the CertPath is built.
      builderParams.setRevocationEnabled(false);

      // Following policy mappings can multiply the policies to track with every CA in the path.
      builderParams.setPolicyMappingInhibited(true);

      builderParams.addCertPathChecker(candidateLimit);
      builderParams.addCertPathChecker(candidateLimit.verificationChecker());

      if (date != null) {
        builderParams.setDate(date);
      }

      // Only the JDK's own builder ends when a checker throws an unchecked exception, which the
      // candidate limit depends on. Another provider's builder may go on with the next path.
      CertPathBuilder builder = CertPathBuilder.getInstance("PKIX", "SUN");

      var result = (PKIXCertPathBuilderResult) builder.build(builderParams);
      if (RootPathLengthChecker.permits(result)) {
        if (!hasEligibleIssuers(result, approvals)) {
          throw new CertPathBuilderException(
              "certificate path contains a certificate that is not eligible to issue certificates");
        }
        return result;
      }

      PKIXCertPathBuilderResult rebuilt =
          rebuildWithRootLimits(
              builder, builderParams, certificate, trustedCertificates, approvals);
      if (!hasEligibleIssuers(rebuilt, approvals)) {
        throw new CertPathBuilderException(
            "certificate path contains a certificate that is not eligible to issue certificates");
      }
      return rebuilt;
    } catch (GeneralSecurityException e) {
      // Presented certificates are only path candidates. Their validity cannot establish why
      // construction failed, so preserve the builder's failure instead of guessing from the list.
      throw new UaException(StatusCodes.Bad_SecurityChecksFailed, e);
    }
  }

  /**
   * Searches for a shorter path to the same root or a path to another root after the first path
   * exceeded its root's limit. Each search uses roots with the same limit because the PKIX checker
   * receives only the certificates below the selected root.
   */
  private static PKIXCertPathBuilderResult rebuildWithRootLimits(
      CertPathBuilder builder,
      PKIXBuilderParameters parameters,
      X509Certificate endEntity,
      Collection<X509Certificate> trustedCertificates,
      Set<X509Certificate> approvals)
      throws GeneralSecurityException {

    // Limits above the builder's maximum are equivalent. A maximum of -1 means unlimited.
    int maximum = parameters.getMaxPathLength();
    Map<Integer, Set<TrustAnchor>> rootsByLimit = new HashMap<>();
    for (TrustAnchor anchor : parameters.getTrustAnchors()) {
      int limit = anchor.getTrustedCert().getBasicConstraints();
      int effectiveLimit = maximum < 0 ? limit : Math.min(limit, maximum);
      rootsByLimit.computeIfAbsent(effectiveLimit, k -> new HashSet<>()).add(anchor);
    }

    PKIXCertPathBuilderResult untrusted = null;
    var failure =
        new CertPathBuilderException("certificate path exceeds root CA pathLenConstraint");

    for (Map.Entry<Integer, Set<TrustAnchor>> group : rootsByLimit.entrySet()) {
      var retry = (PKIXBuilderParameters) parameters.clone();
      retry.setTrustAnchors(group.getValue());

      // On JDK 17, setMaxPathLength(0) stops the search before it can even consider a
      // self-issued CA rollover. A checker lets PKIX backtrack only after it sees the path.
      retry.addCertPathChecker(new RootPathLengthChecker(endEntity, group.getKey()));

      try {
        var result = (PKIXCertPathBuilderResult) builder.build(retry);
        if (!hasEligibleIssuers(result, approvals)) {
          continue;
        }
        if (containsTrustedCertificate(result, trustedCertificates, approvals)) {
          return result;
        }

        // A complete path with no trusted certificate still distinguishes an untrusted chain
        // from a path-building failure, but another group may have a trusted path.
        untrusted = result;
      } catch (CertPathBuilderException e) {
        failure.addSuppressed(e);
      }
    }

    if (untrusted != null) {
      return untrusted;
    }

    throw failure;
  }

  /**
   * Check if {@code certificate}'s BasicConstraints extension asserts cA, which RFC 5280 §4.2.1.9
   * requires of any certificate whose key verifies the signatures of other certificates.
   *
   * <p>The KeyUsage keyCertSign bit does not make a certificate a CA. OPC UA self-signed
   * application certificates set keyCertSign without cA (OPC 10000-6 §6.2.2).
   *
   * @param certificate the {@link X509Certificate} to check.
   * @return {@code true} if {@code certificate}'s BasicConstraints extension asserts cA.
   */
  static boolean certificateIsCa(X509Certificate certificate) {
    return certificate.getBasicConstraints() >= 0;
  }

  /**
   * Return {@code true} if a given {@link X509Certificate} is self-signed.
   *
   * @return {@code true} if a given {@link X509Certificate} is self-signed.
   */
  static boolean certificateIsSelfSigned(X509Certificate cert) throws UaException {
    // Check that subject and issuer are the same
    if (!Objects.equals(cert.getSubjectX500Principal(), cert.getIssuerX500Principal())) {
      return false;
    }

    // Verify the certificate signature with its own public key.
    PublicKey key = cert.getPublicKey();

    try {
      cert.verify(key);
      return true;
    } catch (SignatureException | InvalidKeyException | NoSuchAlgorithmException e) {
      // The default JCA providers could not verify the signature. This happens for curves the
      // built-in providers cannot handle (e.g. Brainpool on SunEC, which throws SignatureException
      // "Curve not supported"), so retry with the resolved Bouncy Castle provider before concluding
      // the certificate is not self-signed. A genuine signature/key mismatch fails under BC too,
      // and is reported as "not self-signed".
      try {
        cert.verify(key, bouncyCastleProvider());
        return true;
      } catch (SignatureException | InvalidKeyException | NoSuchAlgorithmException bcException) {
        // Invalid signature or key under both providers: not self-signed.
        return false;
      } catch (Exception bcException) {
        throw new UaException(StatusCodes.Bad_CertificateInvalid, bcException);
      }
    } catch (Exception e) {
      throw new UaException(StatusCodes.Bad_CertificateInvalid, e);
    }
  }

  /**
   * Check that {@code certificate} is valid (the current date and time are within the validity
   * period).
   *
   * @param certificate the {@link X509Certificate} to check.
   * @param endEntity {@code true} if the certificate is the end entity, {@code false} if it's an
   *     issuer.
   * @throws UaException if the certificate is not valid.
   */
  public static void checkValidity(X509Certificate certificate, boolean endEntity)
      throws UaException {
    try {
      certificate.checkValidity();
    } catch (CertificateExpiredException e) {
      throw new UaException(
          endEntity
              ? StatusCodes.Bad_CertificateTimeInvalid
              : StatusCodes.Bad_CertificateIssuerTimeInvalid,
          String.format(
              "certificate is expired: %s - %s",
              certificate.getNotBefore(), certificate.getNotAfter()));
    } catch (CertificateNotYetValidException e) {
      throw new UaException(
          endEntity
              ? StatusCodes.Bad_CertificateTimeInvalid
              : StatusCodes.Bad_CertificateIssuerTimeInvalid,
          String.format(
              "certificate not yet valid: %s - %s",
              certificate.getNotBefore(), certificate.getNotAfter()));
    }
  }

  /**
   * Validate that one of {@code hostNames} matches a SubjectAltName DNSName or IPAddress entry in
   * the certificate.
   *
   * <p>DNSName entries are compared case-insensitively. IPAddress entries are compared by address
   * rather than by text, so that the same address written in different forms still matches; an
   * entry that is not an IP address literal never matches.
   *
   * @param certificate the certificate to validate against.
   * @param hostNames the host names or ip addresses to look for. IPv6 addresses may be given in
   *     either the bare or the bracketed URI form.
   * @throws UaException if there is no matching DNSName or IPAddress entry.
   */
  public static void checkHostnameOrIpAddress(X509Certificate certificate, String... hostNames)
      throws UaException {

    boolean dnsNameMatch =
        Arrays.stream(hostNames)
            .anyMatch(n -> {
              try {
                return checkSubjectAltNameField(
                    certificate,
                    SUBJECT_ALT_NAME_DNS_NAME,
                    fieldValue ->
                        (fieldValue instanceof String dnsName) && dnsName.equalsIgnoreCase(n));
              } catch (Throwable t) {
                return false;
              }
            });

    boolean ipAddressMatch =
        Arrays.stream(hostNames)
            .anyMatch(n -> {
              byte[] address = parseIpAddress(n);

              if (address == null) {
                return false;
              }

              try {
                return checkSubjectAltNameField(
                    certificate,
                    SUBJECT_ALT_NAME_IP_ADDRESS,
                    fieldValue ->
                        (fieldValue instanceof String s)
                            && Arrays.equals(address, parseIpAddress(s)));
              } catch (Throwable t) {
                return false;
              }
            });

    if (!(dnsNameMatch || ipAddressMatch)) {
      throw new UaException(StatusCodes.Bad_CertificateHostNameInvalid);
    }
  }

  public static void checkEndEntityKeyUsage(X509Certificate certificate) throws UaException {
    checkEndEntityKeyUsage(certificate, null);
  }

  /**
   * Check end-entity KeyUsage with {@link ValidationCheck} suppression applied.
   *
   * <p>ECC and Edwards-curve profiles always enforce their policy-specific KeyUsage rules. For
   * legacy RSA-era profiles (and the {@code null} profile) the end-entity KeyUsage check is
   * suppressible: {@link ValidationCheck#KEY_USAGE_END_ENTITY} is not part of {@link
   * ValidationCheck#NO_OPTIONAL_CHECKS}, so a failure is suppressed unless that check is active or
   * the KeyUsage extension is marked critical. This keeps legacy certificates that lack the
   * KeyUsage extension, or omit {@code nonRepudiation}/{@code dataEncipherment}, from being
   * rejected by default while still allowing strict enforcement to be opted into.
   *
   * @param certificate the end-entity certificate to check.
   * @param securityPolicyProfile the policy profile the certificate will be used with, or {@code
   *     null} for legacy RSA-era usage checks.
   * @param validationChecks the set of active {@link ValidationCheck}s.
   * @throws UaException if the KeyUsage check fails and is not suppressible.
   */
  public static void checkEndEntityKeyUsage(
      X509Certificate certificate,
      @Nullable SecurityPolicyProfile securityPolicyProfile,
      Set<ValidationCheck> validationChecks)
      throws UaException {

    try {
      checkEndEntityKeyUsage(certificate, securityPolicyProfile);
    } catch (UaException e) {
      // ECC/Edwards profiles always enforce their policy-specific KeyUsage rules.
      if (isEccOrEdwardsApplicationProfile(securityPolicyProfile)) {
        throw e;
      }

      Set<String> criticalExtensions = certificate.getCriticalExtensionOIDs();

      if (validationChecks.contains(ValidationCheck.KEY_USAGE_END_ENTITY)
          || (criticalExtensions != null && criticalExtensions.contains(KEY_USAGE_OID))) {

        throw e;
      }

      LOGGER.warn(
          "check suppressed: certificate failed end-entity KeyUsage check: {}",
          certificate.getSubjectX500Principal().getName());
    }
  }

  public static void checkEndEntityKeyUsage(
      X509Certificate certificate, @Nullable SecurityPolicyProfile securityPolicyProfile)
      throws UaException {

    boolean[] keyUsage = certificate.getKeyUsage();

    if (keyUsage == null) {
      throw new UaException(
          StatusCodes.Bad_CertificateUseNotAllowed, "KeyUsage extension not found");
    }

    boolean digitalSignature = hasKeyUsage(keyUsage, 0);
    boolean keyCertSign = hasKeyUsage(keyUsage, 5);

    if (!digitalSignature) {
      throw new UaException(
          StatusCodes.Bad_CertificateUseNotAllowed,
          "required KeyUsage 'digitalSignature' not found");
    }

    if (keyCertSignRequiredForSelfSigned(securityPolicyProfile)) {
      if (!keyCertSign && certificateIsSelfSigned(certificate)) {
        throw new UaException(
            StatusCodes.Bad_CertificateUseNotAllowed, "required KeyUsage 'keyCertSign' not found");
      }

      return;
    }

    boolean nonRepudiation = hasKeyUsage(keyUsage, 1);
    boolean keyEncipherment = hasKeyUsage(keyUsage, 2);
    boolean dataEncipherment = hasKeyUsage(keyUsage, 3);

    if (!nonRepudiation) {
      throw new UaException(
          StatusCodes.Bad_CertificateUseNotAllowed, "required KeyUsage 'nonRepudiation' not found");
    }

    if (!keyEncipherment) {
      throw new UaException(
          StatusCodes.Bad_CertificateUseNotAllowed,
          "required KeyUsage 'keyEncipherment' not found");
    }

    if (!dataEncipherment) {
      throw new UaException(
          StatusCodes.Bad_CertificateUseNotAllowed,
          "required KeyUsage 'dataEncipherment' not found");
    }

    if (!keyCertSign && certificateIsSelfSigned(certificate)) {
      throw new UaException(
          StatusCodes.Bad_CertificateUseNotAllowed, "required KeyUsage 'keyCertSign' not found");
    }
  }

  public static void checkEndEntityExtendedKeyUsage(
      X509Certificate certificate, boolean endEntityIsClient) throws UaException {

    checkEndEntityExtendedKeyUsage(certificate, endEntityIsClient, null);
  }

  public static void checkEndEntityExtendedKeyUsage(
      X509Certificate certificate,
      boolean endEntityIsClient,
      @Nullable SecurityPolicyProfile securityPolicyProfile)
      throws UaException {

    if (isEccOrEdwardsApplicationProfile(securityPolicyProfile)) {
      return;
    }

    try {
      List<String> extendedKeyUsage = certificate.getExtendedKeyUsage();

      if (extendedKeyUsage == null) {
        throw new UaException(
            StatusCodes.Bad_CertificateUseNotAllowed, "ExtendedKeyUsage extension not found");
      }

      if (endEntityIsClient && !extendedKeyUsage.contains(CLIENT_AUTH_OID)) {
        throw new UaException(
            StatusCodes.Bad_CertificateUseNotAllowed,
            "required ExtendedKeyUsage 'clientAuth' not found");
      }

      if (!endEntityIsClient && !extendedKeyUsage.contains(SERVER_AUTH_OID)) {
        throw new UaException(
            StatusCodes.Bad_CertificateUseNotAllowed,
            "required ExtendedKeyUsage 'serverAuth' not found");
      }
    } catch (CertificateParsingException e) {
      throw new UaException(StatusCodes.Bad_CertificateUseNotAllowed);
    }
  }

  private static boolean keyCertSignRequiredForSelfSigned(
      @Nullable SecurityPolicyProfile securityPolicyProfile) {

    return isEccOrEdwardsApplicationProfile(securityPolicyProfile);
  }

  private static boolean isEccOrEdwardsApplicationProfile(
      @Nullable SecurityPolicyProfile securityPolicyProfile) {

    if (securityPolicyProfile == null) {
      return false;
    }

    AuthAxis authAxis = securityPolicyProfile.authAxis();

    return authAxis == AuthAxis.ECDSA_NIST_P256_SHA256
        || authAxis == AuthAxis.ECDSA_NIST_P384_SHA384
        || authAxis == AuthAxis.ECDSA_BRAINPOOL_P256R1_SHA256
        || authAxis == AuthAxis.ECDSA_BRAINPOOL_P384R1_SHA384
        || authAxis == AuthAxis.ED25519
        || authAxis == AuthAxis.ED448;
  }

  private static boolean hasKeyUsage(boolean[] keyUsage, int bitIndex) {
    return keyUsage.length > bitIndex && keyUsage[bitIndex];
  }

  /**
   * Validate that the application URI matches the single SubjectAltName URI in the given
   * certificate (OPC 10000-6 §6.2.2).
   *
   * @param certificate the certificate to validate against.
   * @param applicationUri the URI to validate.
   * @throws UaException if the certificate does not contain exactly one URI, or if that URI does
   *     not match {@code applicationUri}.
   */
  public static void checkApplicationUri(X509Certificate certificate, String applicationUri)
      throws UaException {

    int uriEntryCount =
        CertificateUtil.getSubjectAltNameEntryCount(certificate, SUBJECT_ALT_NAME_URI);

    if (uriEntryCount != 1) {
      throw new UaException(
          StatusCodes.Bad_CertificateUriInvalid,
          uriEntryCount == 0
              ? "no match in certificate for application URI '" + applicationUri + "'"
              : "certificate contains multiple application URIs");
    }

    Optional<String> sanUri = CertificateUtil.getSanUri(certificate);

    if (sanUri.isEmpty() || !Objects.equals(applicationUri, sanUri.get())) {
      throw new UaException(
          StatusCodes.Bad_CertificateUriInvalid,
          "no match in certificate for application URI '" + applicationUri + "'");
    }
  }

  /**
   * Parse a textual IP address into its raw address bytes.
   *
   * <p>No name resolution is attempted: an argument that is not an IP address literal returns
   * {@code null} rather than being looked up.
   *
   * @param address an IPv4 or IPv6 address literal. IPv6 literals may be bracketed, as they appear
   *     in the host component of a URL (RFC 3986, section 3.2.2).
   * @return the raw address bytes, or {@code null} if {@code address} is not an IP address literal.
   */
  private static byte @Nullable [] parseIpAddress(String address) {
    String literal = address;

    if (literal.length() > 2 && literal.startsWith("[") && literal.endsWith("]")) {
      literal = literal.substring(1, literal.length() - 1);
    }

    // InetAddress.getByName() hands anything it cannot parse as a literal to the system resolver,
    // including some strings that contain ':'. Only call it with the two forms it always treats as
    // a literal: a strict dotted-quad, or a bracketed RFC 2732 IPv6 literal. A bracketed argument
    // that is not a valid IPv6 address is rejected outright rather than looked up.
    String candidate;

    if (IPV4_LITERAL.matcher(literal).matches()) {
      candidate = literal;
    } else if (literal.indexOf(':') >= 0) {
      candidate = "[" + literal + "]";
    } else {
      return null;
    }

    try {
      return InetAddress.getByName(candidate).getAddress();
    } catch (UnknownHostException e) {
      return null;
    }
  }

  /**
   * Test the value of some SubjectAlternativeNames field against a predicate.
   *
   * @param certificate an {@link X509Certificate}.
   * @param field the field id.
   * @param fieldPredicate a predicate to test the field value.
   * @return {@code true} if the field was found and the predicate tested true.
   */
  private static boolean checkSubjectAltNameField(
      X509Certificate certificate, int field, Predicate<Object> fieldPredicate) {

    for (Object value : CertificateUtil.getSubjectAltNameField(certificate, field)) {
      if (fieldPredicate.test(value)) {
        return true;
      }
    }

    return false;
  }

  public static @Nullable String getSubjectAltNameUri(X509Certificate certificate)
      throws UaException {

    return CertificateUtil.getSanUri(certificate).orElse(null);
  }

  /**
   * Configure the signature provider used by a PKIX path build or validation when the certificate
   * material requires a curve the JDK's default JCA providers cannot verify.
   *
   * <p>Brainpool ECDSA signatures cannot be verified by the built-in providers (SunEC throws "Curve
   * not supported"). When a Brainpool certificate is present, the resolved Bouncy Castle provider
   * is registered (append-only, lowest precedence) so it can be selected by name as the PKIX
   * signature provider; this leaves provider selection for every other algorithm unchanged. For
   * non-Brainpool material no signature provider is set, so the default JCA behavior is fully
   * preserved.
   *
   * @param parameters the {@link PKIXParameters} (or {@link PKIXBuilderParameters}) to configure.
   * @param certificateGroups the certificate collections that make up the path and trust material.
   */
  @SafeVarargs
  private static void configureSignatureProvider(
      PKIXParameters parameters, Collection<X509Certificate>... certificateGroups) {

    boolean needsBouncyCastle =
        Arrays.stream(certificateGroups)
            .flatMap(Collection::stream)
            .anyMatch(CertificateValidationUtil::usesUnsupportedCurve);

    if (!needsBouncyCastle) {
      return;
    }

    Provider provider = bouncyCastleProvider();

    // PKIXParameters resolves the signature provider by name, so the resolved instance must be a
    // registered provider. Register it append-only (lowest precedence) when absent; this is
    // monotonic and race-safe and never changes selection for algorithms the default providers
    // already handle.
    if (Security.getProvider(provider.getName()) == null) {
      Security.addProvider(provider);
    }

    parameters.setSigProvider(provider.getName());
  }

  /**
   * Return {@code true} if {@code certificate} uses an EC curve the JDK's default JCA providers
   * cannot verify (currently the Brainpool curves used by OPC UA ECC policies).
   *
   * @param certificate the certificate to inspect.
   * @return {@code true} if the certificate's public key uses an unsupported curve.
   */
  private static boolean usesUnsupportedCurve(X509Certificate certificate) {
    if (!(certificate.getPublicKey() instanceof ECPublicKey ecPublicKey)) {
      return false;
    }

    ECParameterSpec params = ecPublicKey.getParams();

    return isSameCurve(BRAINPOOL_P256R1, params)
        || isSameCurve(BRAINPOOL_P384R1, params)
        || isSameCurve(BRAINPOOL_P512R1, params);
  }

  static boolean isSameCurve(@Nullable ECParameterSpec expected, @Nullable ECParameterSpec actual) {

    if (expected == null || actual == null) {
      return false;
    }

    return Objects.equals(expected.getCurve(), actual.getCurve())
        && Objects.equals(expected.getGenerator(), actual.getGenerator())
        && Objects.equals(expected.getOrder(), actual.getOrder())
        && expected.getCofactor() == actual.getCofactor();
  }

  @Nullable
  private static ECParameterSpec brainpoolParameterSpec(String curveName) {
    try {
      AlgorithmParameters parameters =
          AlgorithmParameters.getInstance("EC", new BouncyCastleProvider());
      parameters.init(new ECGenParameterSpec(curveName));

      return parameters.getParameterSpec(ECParameterSpec.class);
    } catch (GeneralSecurityException e) {
      // Bouncy Castle is on the classpath wherever ECC policies are configured, but if the curve
      // cannot be resolved here, Brainpool detection simply degrades to "not detected" rather than
      // failing class initialization.
      LOGGER.debug("could not resolve Brainpool curve '{}' for signature routing", curveName, e);
      return null;
    }
  }

  /**
   * Resolve the Bouncy Castle {@link Provider}, preferring an already-registered instance and
   * falling back to a shared instance otherwise. Mirrors the resolution used elsewhere in the stack
   * (e.g. {@code SecurityProviderSupport}).
   *
   * @return the resolved Bouncy Castle {@link Provider}.
   */
  static Provider bouncyCastleProvider() {
    Provider provider = Security.getProvider(BC_PROVIDER_NAME);

    return provider != null ? provider : BC_FALLBACK;
  }
}
