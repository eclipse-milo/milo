/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import java.security.cert.X509Certificate;
import java.util.List;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.jspecify.annotations.Nullable;

/**
 * Validates server certificates against the ApplicationUri and host name of one endpoint.
 *
 * <p>{@link OpcUaClient} gives this validator to its transport, which passes neither value when it
 * opens a SecureChannel because not every channel leads to a Session. The values passed by the
 * caller are ignored. The delegate decides which checks are optional, and receives {@code null} for
 * a value the endpoint does not have.
 */
final class EndpointCertificateValidator implements CertificateValidator {

  private final CertificateValidator delegate;
  private final @Nullable String endpointApplicationUri;
  private final String @Nullable [] endpointHostnames;

  EndpointCertificateValidator(CertificateValidator delegate, EndpointDescription endpoint) {
    this.delegate = delegate;

    ApplicationDescription server = endpoint.getServer();
    endpointApplicationUri = server != null ? server.getApplicationUri() : null;

    String host = EndpointUtil.getHost(endpoint.getEndpointUrl());
    endpointHostnames = host != null ? new String[] {host} : null;
  }

  @Override
  public void validateCertificateChain(
      List<X509Certificate> certificateChain,
      @Nullable String applicationUri,
      String @Nullable [] validHostnames)
      throws UaException {

    delegate.validateCertificateChain(certificateChain, endpointApplicationUri, endpointHostnames);
  }

  @Override
  public void validateCertificateChain(
      List<X509Certificate> certificateChain,
      @Nullable String applicationUri,
      String @Nullable [] validHostnames,
      @Nullable SecurityPolicyProfile securityPolicyProfile)
      throws UaException {

    delegate.validateCertificateChain(
        certificateChain, endpointApplicationUri, endpointHostnames, securityPolicyProfile);
  }
}
