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

import java.security.cert.CertPathValidatorException;
import java.security.cert.Certificate;
import java.security.cert.PKIXCertPathChecker;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Ends a certificate path search that examines too many candidate certificates or performs too many
 * verification steps.
 *
 * <p>The JDK searches depth first and checks signatures only once a path is complete, so a few
 * certificates that can follow each other in any order give it a vast number of paths to try. Use
 * one instance for all path builds of a validation. They share its forward-candidate,
 * final-verification, and linearization-signature-check counts.
 */
final class CandidateLimitChecker extends PKIXCertPathChecker {

  /**
   * Candidates examined during forward path search in one validation, retries included. A build
   * normally examines each certificate of a path once. The rest is room for trust and issuer lists
   * with many intermediate CA certificates that share a name, each of which is a candidate. The
   * builder does not show trust anchors to a checker, so they do not count.
   */
  static final int MAX_CANDIDATES = 500;

  /**
   * Certificates checked during PKIX final path verification across all builds of one validation,
   * retries included. Forward checkers are skipped during final verification, so a non-forward
   * companion checker tracks this budget separately.
   */
  static final int MAX_VERIFICATIONS = 500;

  /**
   * Signature checks performed while ordering presented intermediate certificates across all builds
   * of one validation.
   */
  static final int MAX_LINEARIZATION_CHECKS = 32;

  /** Shared with the clones the path builder makes for each branch of its search. */
  private final AtomicInteger examined = new AtomicInteger();

  /** Shared with the non-forward verification checker and its clones. */
  private final AtomicInteger verified = new AtomicInteger();

  /** Signature checks performed while reducing presented intermediates to a linear chain. */
  private final AtomicInteger linearizationChecks = new AtomicInteger();

  /**
   * Returns a non-forward checker that shares this validation's final verification budget.
   *
   * @return a non-forward {@link PKIXCertPathChecker} enforcing {@link #MAX_VERIFICATIONS}.
   */
  PKIXCertPathChecker verificationChecker() {
    return new VerificationLimitChecker(verified);
  }

  /** Records one signature verification performed while ordering presented intermediates. */
  void recordLinearizationCheck() {
    if (linearizationChecks.incrementAndGet() > MAX_LINEARIZATION_CHECKS) {
      throw new LimitExceededException(
          "ordering presented certificates required more than "
              + MAX_LINEARIZATION_CHECKS
              + " signature checks");
    }
  }

  @Override
  public void init(boolean forward) {
    // The count spans all builds of a validation, so it does not start over here.
  }

  @Override
  public boolean isForwardCheckingSupported() {
    // Forward checkers see every candidate. Others see only the certificates of complete paths.
    return true;
  }

  @Override
  public Set<String> getSupportedExtensions() {
    return Set.of();
  }

  /**
   * {@inheritDoc}
   *
   * @throws LimitExceededException if the limit is exceeded. The path builder would only go on to
   *     the next candidate after a {@link java.security.cert.CertPathValidatorException}.
   */
  @Override
  public void check(Certificate cert, Collection<String> unresolvedCritExts) {
    if (examined.incrementAndGet() > MAX_CANDIDATES) {
      throw new LimitExceededException();
    }
  }

  private static final class VerificationLimitChecker extends PKIXCertPathChecker {

    private final AtomicInteger verified;

    VerificationLimitChecker(AtomicInteger verified) {
      this.verified = verified;
    }

    @Override
    public void init(boolean forward) throws CertPathValidatorException {
      if (forward) {
        throw new CertPathValidatorException("forward checking not supported");
      }
      // The count spans all builds and candidate paths of a validation, so it does not reset here.
    }

    @Override
    public boolean isForwardCheckingSupported() {
      return false;
    }

    @Override
    public Set<String> getSupportedExtensions() {
      return Set.of();
    }

    @Override
    public void check(Certificate cert, Collection<String> unresolvedCritExts) {
      if (verified.incrementAndGet() > MAX_VERIFICATIONS) {
        throw new LimitExceededException(
            "path building verified more than " + MAX_VERIFICATIONS + " certificates");
      }
    }
  }

  /** Thrown out of the path builder to end the whole validation. */
  static final class LimitExceededException extends RuntimeException {

    LimitExceededException() {
      this("path building examined more than " + MAX_CANDIDATES + " candidate certificates");
    }

    LimitExceededException(String message) {
      super(message);
    }
  }
}
