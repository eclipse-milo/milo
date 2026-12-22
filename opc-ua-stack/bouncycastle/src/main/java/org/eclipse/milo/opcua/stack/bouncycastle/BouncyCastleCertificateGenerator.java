/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.bouncycastle;

import static java.util.Objects.requireNonNullElse;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.eclipse.milo.opcua.stack.core.util.CertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Generates self-signed certificates with Bouncy Castle.
 *
 * <p>Use it instead of {@link SelfSignedCertificateGenerator} for one of two reasons:
 *
 * <ul>
 *   <li>To change an extension. Each {@code add} method writes one or two of them. Override it to
 *       write something else or nothing.
 *   <li>To sign with an algorithm that {@link SelfSignedCertificateGenerator} does not support.
 * </ul>
 *
 * <p>Pass it to the constructor of {@link SelfSignedCertificateBuilder}. The defaults are those for
 * an RSA application certificate. For a key of another kind, override {@link #addKeyUsage} and
 * {@link #addExtendedKeyUsage}.
 */
@NullMarked
public class BouncyCastleCertificateGenerator implements CertificateGenerator {

  @Override
  public X509Certificate generateSelfSigned(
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
      throws Exception {

    X500NameBuilder nameBuilder = new X500NameBuilder();

    // Common Name and Organization are required attributes.
    nameBuilder.addRDN(BCStyle.CN, requireNonNullElse(commonName, "not configured"));
    nameBuilder.addRDN(BCStyle.O, requireNonNullElse(organization, "not configured"));

    // Optional attributes; only add if non-null and non-empty.

    if (organizationalUnit != null && !organizationalUnit.isEmpty()) {
      nameBuilder.addRDN(BCStyle.OU, organizationalUnit);
    }
    if (localityName != null && !localityName.isEmpty()) {
      nameBuilder.addRDN(BCStyle.L, localityName);
    }
    if (stateName != null && !stateName.isEmpty()) {
      nameBuilder.addRDN(BCStyle.ST, stateName);
    }
    if (countryCode != null && !countryCode.isEmpty()) {
      nameBuilder.addRDN(BCStyle.C, countryCode);
    }

    X500Name name = nameBuilder.build();

    // Using the current timestamp as the certificate serial number
    BigInteger certSerialNumber = new BigInteger(Long.toString(System.currentTimeMillis()));

    SubjectPublicKeyInfo subjectPublicKeyInfo =
        SubjectPublicKeyInfo.getInstance(keyPair.getPublic().getEncoded());

    X509v3CertificateBuilder certificateBuilder =
        new X509v3CertificateBuilder(
            name,
            certSerialNumber,
            notBefore,
            notAfter,
            Locale.ENGLISH,
            name,
            subjectPublicKeyInfo);

    BasicConstraints basicConstraints = new BasicConstraints(false);

    // Authority Key Identifier
    addAuthorityKeyIdentifier(certificateBuilder, keyPair);

    // Basic Constraints
    addBasicConstraints(certificateBuilder, basicConstraints);

    // Key Usage
    addKeyUsage(certificateBuilder);

    // Extended Key Usage
    addExtendedKeyUsage(certificateBuilder);

    // Subject Alternative Name
    addSubjectAlternativeNames(certificateBuilder, keyPair, applicationUri, dnsNames, ipAddresses);

    Provider registered = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
    Provider provider = registered != null ? registered : new BouncyCastleProvider();

    ContentSigner contentSigner =
        new JcaContentSignerBuilder(signatureAlgorithm)
            .setProvider(provider)
            .build(keyPair.getPrivate());

    X509CertificateHolder certificateHolder = certificateBuilder.build(contentSigner);

    return new JcaX509CertificateConverter().getCertificate(certificateHolder);
  }

  /** Adds the SubjectAltName extension, if there are names, and the SubjectKeyIdentifier. */
  protected void addSubjectAlternativeNames(
      X509v3CertificateBuilder certificateBuilder,
      KeyPair keyPair,
      @Nullable String applicationUri,
      List<String> dnsNames,
      List<String> ipAddresses)
      throws CertIOException, NoSuchAlgorithmException {

    List<GeneralName> generalNames = new ArrayList<>();

    if (applicationUri != null && !applicationUri.isBlank()) {
      generalNames.add(new GeneralName(GeneralName.uniformResourceIdentifier, applicationUri));
    }

    dnsNames.stream()
        .distinct()
        .map(s -> new GeneralName(GeneralName.dNSName, s))
        .forEach(generalNames::add);

    ipAddresses.stream()
        .distinct()
        .map(s -> new GeneralName(GeneralName.iPAddress, s))
        .forEach(generalNames::add);

    if (!generalNames.isEmpty()) {
      certificateBuilder.addExtension(
          Extension.subjectAlternativeName,
          false,
          new GeneralNames(generalNames.toArray(new GeneralName[] {})));
    }

    // Subject Key Identifier
    certificateBuilder.addExtension(
        Extension.subjectKeyIdentifier,
        false,
        new JcaX509ExtensionUtils().createSubjectKeyIdentifier(keyPair.getPublic()));
  }

  /** Adds the ExtendedKeyUsage extension, with clientAuth and serverAuth. */
  protected void addExtendedKeyUsage(X509v3CertificateBuilder certificateBuilder)
      throws CertIOException {
    certificateBuilder.addExtension(
        Extension.extendedKeyUsage,
        false,
        new ExtendedKeyUsage(
            new KeyPurposeId[] {KeyPurposeId.id_kp_clientAuth, KeyPurposeId.id_kp_serverAuth}));
  }

  /** Adds the KeyUsage extension, with the usages of a self-signed RSA application certificate. */
  protected void addKeyUsage(X509v3CertificateBuilder certificateBuilder) throws CertIOException {
    certificateBuilder.addExtension(
        Extension.keyUsage,
        false,
        new KeyUsage(
            KeyUsage.dataEncipherment
                | KeyUsage.digitalSignature
                | KeyUsage.keyCertSign
                | KeyUsage.keyEncipherment
                | KeyUsage.nonRepudiation));
  }

  /**
   * Adds the BasicConstraints extension.
   *
   * @param basicConstraints the default, which says that the application is not a CA.
   */
  protected void addBasicConstraints(
      X509v3CertificateBuilder certificateBuilder, BasicConstraints basicConstraints)
      throws CertIOException {

    certificateBuilder.addExtension(Extension.basicConstraints, false, basicConstraints);
  }

  /** Adds the AuthorityKeyIdentifier extension, which names the key of {@code keyPair}. */
  protected void addAuthorityKeyIdentifier(
      X509v3CertificateBuilder certificateBuilder, KeyPair keyPair)
      throws CertIOException, NoSuchAlgorithmException {

    certificateBuilder.addExtension(
        Extension.authorityKeyIdentifier,
        false,
        new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(keyPair.getPublic()));
  }
}
