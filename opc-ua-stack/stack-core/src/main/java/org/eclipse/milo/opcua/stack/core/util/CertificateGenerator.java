/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Makes the certificate that a {@link SelfSignedCertificateBuilder} describes.
 *
 * <p>The builder decides on the subject, the alternative names, the validity and the signature
 * algorithm. The generator decides on everything else, such as the key usage. {@link
 * SelfSignedCertificateGenerator} is the default. To change or add extensions, extend {@code
 * BouncyCastleCertificateGenerator} from the module {@code milo-bouncycastle}, or implement this
 * interface with another library.
 */
@NullMarked
public interface CertificateGenerator {

  /**
   * Makes a certificate for {@code keyPair} and signs it with the same key pair.
   *
   * @param keyPair the key pair.
   * @param notBefore when the certificate becomes valid.
   * @param notAfter when the certificate expires.
   * @param commonName the common name (CN) of the subject.
   * @param organization the organization (O) of the subject.
   * @param organizationalUnit the organizational unit (OU) of the subject, or {@code null}.
   * @param localityName the locality (L) of the subject, or {@code null}.
   * @param stateName the state or province (ST) of the subject, or {@code null}.
   * @param countryCode the country (C) of the subject, two letters, or {@code null}.
   * @param applicationUri the application URI, or {@code null}.
   * @param dnsNames the host names of the application.
   * @param ipAddresses the IP addresses of the application, as text.
   * @param signatureAlgorithm the JCA name of the signature algorithm.
   * @return the certificate.
   * @throws Exception if the certificate cannot be encoded or signed.
   */
  X509Certificate generateSelfSigned(
      KeyPair keyPair,
      Date notBefore,
      Date notAfter,
      String commonName,
      String organization,
      @Nullable String organizationalUnit,
      @Nullable String localityName,
      @Nullable String stateName,
      @Nullable String countryCode,
      @Nullable String applicationUri,
      List<String> dnsNames,
      List<String> ipAddresses,
      String signatureAlgorithm)
      throws Exception;
}
