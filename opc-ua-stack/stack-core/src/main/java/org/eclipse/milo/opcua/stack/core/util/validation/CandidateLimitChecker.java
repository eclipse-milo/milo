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

import java.security.cert.Certificate;
import java.security.cert.PKIXCertPathChecker;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Ends a certificate path search that examines too many candidate certificates.
 *
 * <p>The JDK searches depth first and checks signatures only once a path is complete, so a few
 * certificates that can follow each other in any order give it a vast number of paths to try. Use
 * one instance for all path builds of a validation. They share its count.
 */
final class CandidateLimitChecker extends PKIXCertPathChecker {

  /**
   * Candidates examined during one validation, retries included. A build normally examines each
   * certificate of a path once. The rest is room for trust and issuer lists with many intermediate
   * CA certificates that share a name, each of which is a candidate. The builder does not show
   * trust anchors to a checker, so they do not count.
   */
  static final int MAX_CANDIDATES = 500;

  /** Shared with the clones the path builder makes for each branch of its search. */
  private final AtomicInteger examined = new AtomicInteger();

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

  /** Thrown out of the path builder to end the whole validation. */
  static final class LimitExceededException extends RuntimeException {

    LimitExceededException() {
      super("path building examined more than " + MAX_CANDIDATES + " candidate certificates");
    }
  }
}
