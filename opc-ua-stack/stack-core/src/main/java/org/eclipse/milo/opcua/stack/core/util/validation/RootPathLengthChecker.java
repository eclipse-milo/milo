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
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.PKIXCertPathChecker;
import java.security.cert.PKIXReason;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Applies a root CA's pathLenConstraint during PKIX path building (OPC 10000-6 §6.2.4, RFC 5280
 * §4.2.1.9). The JDK leaves trust anchor constraints to the application.
 */
final class RootPathLengthChecker extends PKIXCertPathChecker {

  private final X509Certificate endEntity;
  private final int limit;
  private int depth;

  RootPathLengthChecker(X509Certificate endEntity, int limit) {
    this.endEntity = endEntity;
    this.limit = limit;
  }

  static boolean permits(PKIXCertPathBuilderResult result) {
    List<? extends Certificate> path = result.getCertPath().getCertificates();
    int limit = result.getTrustAnchor().getTrustedCert().getBasicConstraints();

    // The target is first and the trust anchor is outside the path. A self-signed target
    // that anchors its own path has an empty path, even when it is not a CA (limit -1).
    if (path.isEmpty() || path.size() - 1 <= limit) {
      return true;
    }

    long intermediates =
        path.stream()
            .skip(1)
            .map(X509Certificate.class::cast)
            .filter(RootPathLengthChecker::countsAgainstLimit)
            .count();

    return intermediates <= limit;
  }

  @Override
  public void init(boolean forward) throws CertPathValidatorException {
    if (forward) {
      throw new CertPathValidatorException("forward checking not supported");
    }

    depth = 0;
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
  public void check(Certificate cert, Collection<String> unresolvedCritExts)
      throws CertPathValidatorException {

    if (endEntity.equals(cert) || !countsAgainstLimit((X509Certificate) cert)) {
      return;
    }

    if (++depth > limit) {
      throw new CertPathValidatorException(
          "certificate path exceeds root CA pathLenConstraint",
          null,
          null,
          -1,
          PKIXReason.PATH_TOO_LONG);
    }
  }

  private static boolean countsAgainstLimit(X509Certificate certificate) {
    // A key rollover certificate is self-issued even though its old key signed the new key.
    return !certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal());
  }
}
