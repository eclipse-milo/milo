/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.security;

import static org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil.buildTrustedCertPath;
import static org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil.validateTrustedCertPath;

import java.security.cert.CertPath;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil;
import org.eclipse.milo.opcua.stack.core.util.validation.ValidationCheck;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DefaultServerCertificateValidator implements CertificateValidator {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(DefaultServerCertificateValidator.class);

  /**
   * The most certificates of one rejected chain that are added to the quarantine. A longer chain is
   * rejected for its length alone, and adding all of it could push every other certificate out.
   */
  static final int MAX_QUARANTINED_CERTIFICATES = 16;

  private final TrustListManager trustListManager;
  private final Set<ValidationCheck> validationChecks;
  private final CertificateQuarantine certificateQuarantine;
  private final Set<X509Certificate> approvedUriIssuers;

  /**
   * Create a {@link DefaultServerCertificateValidator} that performs no optional validation checks.
   *
   * @param trustListManager the configured {@link TrustListManager}.
   * @param certificateQuarantine the {@link CertificateQuarantine} to use.
   */
  public DefaultServerCertificateValidator(
      TrustListManager trustListManager, CertificateQuarantine certificateQuarantine) {

    this(trustListManager, ValidationCheck.NO_OPTIONAL_CHECKS, certificateQuarantine);
  }

  /**
   * Create a {@link DefaultServerCertificateValidator} that performs a given set of optional
   * validation checks.
   *
   * @param trustListManager the configured {@link TrustListManager}.
   * @param validationChecks the set of optional {@link ValidationCheck}s to perform.
   * @param certificateQuarantine the {@link CertificateQuarantine} to use.
   */
  public DefaultServerCertificateValidator(
      TrustListManager trustListManager,
      Set<ValidationCheck> validationChecks,
      CertificateQuarantine certificateQuarantine) {

    this(trustListManager, validationChecks, certificateQuarantine, Set.of());
  }

  /**
   * Creates a validator with explicit approval for self-signed CAs whose URI subject alternative
   * name and KeyUsage would otherwise identify them as possible application certificates.
   *
   * <p>Use this only for known CAs. Approval applies to the exact certificate, including its
   * encoding, and must be renewed when the CA certificate changes. The CA must still be supplied by
   * the trust list, issuer list or peer. The path must contain a trusted certificate and pass all
   * other checks. See {@link CertificateValidationUtil#buildTrustedCertPath(List, Collection,
   * Collection, Set)}.
   *
   * @param trustListManager the configured trust list manager.
   * @param validationChecks the optional validation checks to perform.
   * @param certificateQuarantine the quarantine for rejected certificates.
   * @param approvedUriIssuers the exact CA certificates to approve, copied at construction.
   */
  public DefaultServerCertificateValidator(
      TrustListManager trustListManager,
      Set<ValidationCheck> validationChecks,
      CertificateQuarantine certificateQuarantine,
      Set<X509Certificate> approvedUriIssuers) {

    this.trustListManager = trustListManager;
    this.validationChecks = Set.copyOf(validationChecks);
    this.certificateQuarantine = certificateQuarantine;
    this.approvedUriIssuers = Set.copyOf(approvedUriIssuers);
  }

  @Override
  public void validateCertificateChain(
      List<X509Certificate> certificateChain,
      @Nullable String applicationUri,
      String @Nullable [] validHostnames)
      throws UaException {

    validateCertificateChain(certificateChain, applicationUri, validHostnames, null);
  }

  @Override
  public void validateCertificateChain(
      List<X509Certificate> certificateChain,
      @Nullable String applicationUri,
      String @Nullable [] validHostnames,
      @Nullable SecurityPolicyProfile securityPolicyProfile)
      throws UaException {

    validateCertificateChainAndGetPath(
        certificateChain, applicationUri, validHostnames, securityPolicyProfile);
  }

  /**
   * Validate {@code certificateChain} exactly as {@link #validateCertificateChain(List, String,
   * String[], SecurityPolicyProfile)} does, and return the certificate path and trust anchor that
   * validation accepted.
   *
   * <p>Use the result instead of building the path again with {@link
   * CertificateValidationUtil#buildTrustedCertPath(List, Collection, Collection)}. When more than
   * one trusted certificate can anchor the chain, such as a CA certificate and its renewal under
   * the same name and key, a second build may choose a different anchor than the one validated
   * here.
   *
   * <p>As with {@code validateCertificateChain}, a chain for which no trusted path can be built is
   * added to this validator's {@link CertificateQuarantine}, though no more than its first 16
   * certificates, and failures are reported with the same status codes.
   *
   * @param certificateChain the certificate chain to validate, beginning with the end-entity
   *     certificate.
   * @param applicationUri the applicationUri of the remote endpoint. Ignored if {@code null}.
   * @param validHostnames the valid hostnames for the remote endpoint. Ignored if {@code null}.
   * @param securityPolicyProfile the policy profile the certificate will be used with, or {@code
   *     null} for legacy validation rules.
   * @return the {@link PKIXCertPathBuilderResult} whose {@link CertPath} and {@link TrustAnchor}
   *     passed validation.
   * @throws UaException if {@code certificateChain} is not trusted or validation fails.
   */
  public PKIXCertPathBuilderResult validateCertificateChainAndGetPath(
      List<X509Certificate> certificateChain,
      @Nullable String applicationUri,
      String @Nullable [] validHostnames,
      @Nullable SecurityPolicyProfile securityPolicyProfile)
      throws UaException {

    TrustListSnapshot trustListSnapshot = trustListManager.getSnapshot();
    PKIXCertPathBuilderResult certPathResult;

    try {
      certPathResult =
          buildTrustedCertPath(
              certificateChain,
              trustListSnapshot.trustedCertificates(),
              trustListSnapshot.issuerCertificates(),
              approvedUriIssuers);
    } catch (UaException e) {
      certificateChain.stream()
          .limit(MAX_QUARANTINED_CERTIFICATES)
          .forEach(certificateQuarantine::addRejectedCertificate);

      LOGGER.debug("validateCertificateChain failed, underlying status: {}", e.getStatusCode(), e);

      // Part 4 §6.1.3 and Part 6 §6.7.7 require a generic error until trust is established.
      // buildTrustedCertPath reports a validity error only for a chain with a trusted path, so
      // that error is reported as it is for a trusted self-signed certificate. The Security
      // Policy Check comes before the Validity Period check, and its failure is masked too.
      if (e.getStatusCode().value() == StatusCodes.Bad_CertificateTimeInvalid
          && meetsSecurityPolicy(certificateChain.get(0), securityPolicyProfile)) {

        throw new UaException(StatusCodes.Bad_CertificateTimeInvalid);
      }

      throw new UaException(StatusCodes.Bad_SecurityChecksFailed);
    }

    try {
      List<X509CRL> crls = new ArrayList<>();
      crls.addAll(trustListSnapshot.trustedCrls());
      crls.addAll(trustListSnapshot.issuerCrls());

      validateTrustedCertPath(
          certPathResult.getCertPath(),
          certPathResult.getTrustAnchor(),
          crls,
          validationChecks,
          true,
          securityPolicyProfile);

      if (securityPolicyProfile != null) {
        CertificateCompatibility.checkCompatible(
            securityPolicyProfile, certificateChain.get(0), validationChecks);
      }
    } catch (UaException e) {
      long statusCode = e.getStatusCode().value();

      LOGGER.debug("validateCertificateChain failed, underlying status: {}", e.getStatusCode(), e);

      if (statusCode == StatusCodes.Bad_CertificatePolicyCheckFailed
          || statusCode == StatusCodes.Bad_CertificateRevoked
          || statusCode == StatusCodes.Bad_CertificateIssuerRevoked
          || statusCode == StatusCodes.Bad_CertificateRevocationUnknown
          || statusCode == StatusCodes.Bad_CertificateIssuerRevocationUnknown) {
        // Part 4 §6.1.3 requires masking policy failures and established revocation, and
        // recommends the same public status when revocation information is unavailable.

        throw new UaException(StatusCodes.Bad_SecurityChecksFailed);
      } else {
        throw new UaException(e.getStatusCode());
      }
    }

    if (applicationUri != null) {
      X509Certificate certificate = certificateChain.get(0);

      try {
        CertificateValidationUtil.checkApplicationUri(certificate, applicationUri);
      } catch (UaException e) {
        if (validationChecks.contains(ValidationCheck.APPLICATION_URI)) {
          LOGGER.debug(
              "validateCertificateChain failed, underlying status: {}", e.getStatusCode(), e);

          throw e;
        } else {
          LOGGER.warn(
              "check suppressed: certificate failed application uri check: {} != {}",
              applicationUri,
              CertificateValidationUtil.getSubjectAltNameUri(certificate));
        }
      }
    }

    return certPathResult;
  }

  /**
   * Returns whether {@code certificate}'s public key is one {@code securityPolicyProfile} can use,
   * or {@code true} when no profile is given.
   */
  private static boolean meetsSecurityPolicy(
      X509Certificate certificate, @Nullable SecurityPolicyProfile securityPolicyProfile) {

    if (securityPolicyProfile == null) {
      return true;
    }

    try {
      CertificateCompatibility.checkPublicKey(securityPolicyProfile, certificate.getPublicKey());

      return true;
    } catch (UaException e) {
      LOGGER.debug("certificate failed security policy check: {}", e.getMessage());

      return false;
    }
  }
}
