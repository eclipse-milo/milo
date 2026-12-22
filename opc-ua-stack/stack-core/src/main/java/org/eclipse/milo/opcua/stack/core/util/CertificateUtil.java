/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import static org.eclipse.milo.opcua.stack.core.util.DigestUtil.sha1;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.cert.CRL;
import java.security.cert.CRLException;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.util.internal.X509ExtensionReader;
import org.eclipse.milo.opcua.stack.core.util.internal.X509ExtensionReader.GeneralName;

public class CertificateUtil {

  public static final int SUBJECT_ALT_NAME_DNS_NAME = 2;
  public static final int SUBJECT_ALT_NAME_IP_ADDRESS = 7;
  public static final int SUBJECT_ALT_NAME_URI = 6;

  /**
   * Decode a DER-encoded X.509 certificate.
   *
   * @param certificateBytes the DER-encoded certificate bytes.
   * @return an {@link X509Certificate}.
   * @throws UaException if decoding the certificate fails.
   */
  public static X509Certificate decodeCertificate(byte[] certificateBytes) throws UaException {
    Objects.requireNonNull(certificateBytes, "certificateBytes cannot be null");

    return decodeCertificate(new ByteArrayInputStream(certificateBytes));
  }

  /**
   * Decode a DER-encoded X.509 certificate.
   *
   * @param inputStream the {@link InputStream} containing DER-encoded certificate bytes.
   * @return an {@link X509Certificate}.
   * @throws UaException if decoding the certificate fails.
   */
  public static X509Certificate decodeCertificate(InputStream inputStream) throws UaException {
    return decodeCertificates(inputStream).get(0);
  }

  /**
   * Decode either a sequence of DER-encoded X.509 certificates or a PKCS#7 certificate chain.
   *
   * @param certificateBytes the byte[] to decode from.
   * @return a {@link List} of certificates decoded from {@code certificateBytes}.
   * @throws UaException if decoding fails.
   */
  public static List<X509Certificate> decodeCertificates(byte[] certificateBytes)
      throws UaException {
    return decodeCertificates(new ByteArrayInputStream(certificateBytes));
  }

  /**
   * Decode either a sequence of DER-encoded X.509 certificates or a PKCS#7 certificate chain.
   *
   * @param inputStream the {@link InputStream} to decode from.
   * @return a {@link List} of certificates decoded from {@code inputStream}.
   * @throws UaException if decoding fails.
   */
  public static List<X509Certificate> decodeCertificates(InputStream inputStream)
      throws UaException {
    Objects.requireNonNull(inputStream, "inputStream cannot be null");

    CertificateFactory factory;

    try {
      factory = CertificateFactory.getInstance("X.509");
    } catch (CertificateException e) {
      throw new UaException(StatusCodes.Bad_InternalError, e);
    }

    try {
      Collection<? extends Certificate> certificates = factory.generateCertificates(inputStream);

      return certificates.stream().map(X509Certificate.class::cast).collect(Collectors.toList());
    } catch (CertificateException e) {
      throw new UaException(StatusCodes.Bad_CertificateInvalid, e);
    }
  }

  /**
   * Decode a DER-encoded X.509 CRL.
   *
   * @param crlBytes the DER-encoded CRL bytes.
   * @return an {@link X509CRL}.
   * @throws UaException if decoding the CRL fails or the bytes contain no CRL.
   */
  public static X509CRL decodeCrl(byte[] crlBytes) throws UaException {
    Objects.requireNonNull(crlBytes, "crlBytes cannot be null");

    return decodeCrl(new ByteArrayInputStream(crlBytes));
  }

  /**
   * Decode a DER-encoded X.509 CRL.
   *
   * @param inputStream the {@link InputStream} containing DER-encoded CRL bytes.
   * @return an {@link X509CRL}.
   * @throws UaException if decoding the CRL fails or the stream contains no CRL.
   */
  public static X509CRL decodeCrl(InputStream inputStream) throws UaException {
    List<X509CRL> crls = decodeCrls(inputStream);

    if (crls.isEmpty()) {
      throw new UaException(StatusCodes.Bad_DecodingError, "no CRL found");
    }

    return crls.get(0);
  }

  /**
   * Decode either a sequence of DER-encoded X.509 CRLs or a PKCS#7 CRL set.
   *
   * @param crlBytes the byte[] to decode from.
   * @return a {@link List} of CRLs decoded from {@code crlBytes}.
   * @throws UaException if decoding fails.
   */
  public static List<X509CRL> decodeCrls(byte[] crlBytes) throws UaException {
    Objects.requireNonNull(crlBytes, "crlBytes cannot be null");

    return decodeCrls(new ByteArrayInputStream(crlBytes));
  }

  /**
   * Decode either a sequence of DER-encoded X.509 CRLs or a PKCS#7 CRL set.
   *
   * @param inputStream the {@link InputStream} to decode from.
   * @return a {@link List} of CRLs decoded from {@code inputStream}.
   * @throws UaException if decoding fails.
   */
  public static List<X509CRL> decodeCrls(InputStream inputStream) throws UaException {
    Objects.requireNonNull(inputStream, "inputStream cannot be null");

    CertificateFactory factory;

    try {
      factory = CertificateFactory.getInstance("X.509");
    } catch (CertificateException e) {
      throw new UaException(StatusCodes.Bad_InternalError, e);
    }

    try {
      Collection<? extends CRL> crls = factory.generateCRLs(inputStream);

      return crls.stream()
          .filter(X509CRL.class::isInstance)
          .map(X509CRL.class::cast)
          .collect(Collectors.toList());
    } catch (CRLException e) {
      throw new UaException(StatusCodes.Bad_DecodingError, e);
    }
  }

  /**
   * Generate a PKCS #10 certificate signing request that asks for a certificate like {@code
   * certificate}, for example to renew it.
   *
   * <p>The request has the subject of {@code certificate} and its URIs, DNS names and IP addresses.
   * The key usages and the signature algorithm follow from the key, as described in {@link
   * CertificateSigningRequestBuilder}.
   *
   * @param keyPair the {@link KeyPair} to request a certificate for.
   * @param certificate the {@link X509Certificate} to take the names from.
   * @return the DER-encoded request.
   * @throws Exception if creating the signing request fails for any reason.
   */
  public static ByteString generateCsr(KeyPair keyPair, X509Certificate certificate)
      throws Exception {

    List<byte[]> subjectAltNames = new ArrayList<>();
    for (GeneralName name : X509ExtensionReader.subjectAltNames(certificate)) {
      boolean isWanted =
          name.isKind(SUBJECT_ALT_NAME_DNS_NAME)
              || name.isKind(SUBJECT_ALT_NAME_IP_ADDRESS)
              || name.isKind(SUBJECT_ALT_NAME_URI);

      if (isWanted && name.value() != null) {
        subjectAltNames.add(name.encoded());
      }
    }

    return new CertificateSigningRequestBuilder(
            keyPair, certificate.getSubjectX500Principal(), subjectAltNames)
        .build();
  }

  /**
   * Get a PEM-encoded String containing a PKCS #10 certificate signing request.
   *
   * @param csr the DER-encoded request.
   * @return a PEM-encoded String containing a PKCS #10 CSR.
   */
  public static String getCsrPem(ByteString csr) {
    String newline = System.lineSeparator();
    var encoder = Base64.getMimeEncoder(64, newline.getBytes(StandardCharsets.US_ASCII));

    return "-----BEGIN CERTIFICATE REQUEST-----"
        + newline
        + encoder.encodeToString(csr.bytesOrEmpty())
        + newline
        + "-----END CERTIFICATE REQUEST-----"
        + newline;
  }

  /**
   * Extract the values of a given SubjectAltName field from an {@link X509Certificate}.
   *
   * <p>The fields are numbered as in GeneralName (RFC 5280, 4.2.1.6). The values are {@link
   * String}s, and a malformed one is left out. Only otherName (0), x400Address (3) and ediPartyName
   * (5) are not decoded or checked. Each of their values is a {@code byte[]}, the encoding of a
   * SEQUENCE with the content that is in the certificate.
   *
   * @param certificate the certificate.
   * @param field the field number.
   * @return a list of values for the given field, or an empty list if none are present.
   * @see #SUBJECT_ALT_NAME_IP_ADDRESS
   * @see #SUBJECT_ALT_NAME_DNS_NAME
   * @see #SUBJECT_ALT_NAME_URI
   */
  public static List<Object> getSubjectAltNameField(X509Certificate certificate, int field) {
    List<Object> values = new ArrayList<>();

    for (GeneralName name : X509ExtensionReader.subjectAltNames(certificate)) {
      Object value = name.isKind(field) ? name.value() : null;
      if (value != null) {
        values.add(value);
      }
    }

    return values;
  }

  /**
   * Count the raw SubjectAltName entries with the given field number, including entries whose
   * values fail decoding or validation. If the extension cannot be split into entries, none are
   * counted.
   *
   * @param certificate the certificate.
   * @param field the field number, as in {@link #getSubjectAltNameField}.
   * @return the number of raw SubjectAltName entries with number {@code field}.
   */
  public static int getSubjectAltNameEntryCount(X509Certificate certificate, int field) {
    int count = 0;

    for (GeneralName name : X509ExtensionReader.subjectAltNames(certificate)) {
      if (name.isKind(field)) {
        count++;
      }
    }

    return count;
  }

  /**
   * Get the URI from the {@code certificate}'s Subject Alternative Name extension, if it's present.
   *
   * @param certificate the certificate to get the URI from.
   * @return the value of the SAN URI, if present.
   */
  public static Optional<String> getSanUri(X509Certificate certificate) {
    List<Object> values = getSubjectAltNameField(certificate, SUBJECT_ALT_NAME_URI);

    return values.stream().filter(v -> v instanceof String).map(String.class::cast).findFirst();
  }

  /**
   * Get the DNS names from the {@code certificate}'s Subject Alternative Name extension, if it's
   * present.
   *
   * @param certificate the certificate to get the DNS names from.
   * @return the values of the SAN DNS names, or empty list if none are present.
   */
  public static List<String> getSanDnsNames(X509Certificate certificate) {
    List<Object> values = getSubjectAltNameField(certificate, SUBJECT_ALT_NAME_DNS_NAME);

    return values.stream()
        .filter(v -> v instanceof String)
        .map(String.class::cast)
        .collect(Collectors.toList());
  }

  /**
   * Get the IP addresses from the {@code certificate}'s Subject Alternative Name extension, if it's
   * present.
   *
   * @param certificate the certificate to get the IP addresses from.
   * @return the values of the SAN IP addresses, or empty list if none are present.
   */
  public static List<String> getSanIpAddresses(X509Certificate certificate) {
    List<Object> values = getSubjectAltNameField(certificate, SUBJECT_ALT_NAME_IP_ADDRESS);

    return values.stream()
        .filter(v -> v instanceof String)
        .map(String.class::cast)
        .collect(Collectors.toList());
  }

  public static ByteString thumbprint(X509Certificate certificate) throws UaException {
    try {
      return ByteString.of(sha1(certificate.getEncoded()));
    } catch (CertificateEncodingException e) {
      throw new UaException(StatusCodes.Bad_CertificateInvalid, e);
    }
  }

  public static ByteString getCertificateChainBytes(List<X509Certificate> certificateChain)
      throws UaException {
    var encoded = new ByteArrayOutputStream();

    for (X509Certificate certificate : certificateChain) {
      try {
        encoded.writeBytes(certificate.getEncoded());
      } catch (CertificateEncodingException e) {
        throw new UaException(StatusCodes.Bad_CertificateInvalid, e);
      }
    }

    return ByteString.of(encoded.toByteArray());
  }
}
