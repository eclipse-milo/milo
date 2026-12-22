/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.security.auth.x500.X500Principal;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.util.CertificateKeyUsage;
import org.eclipse.milo.opcua.stack.core.util.CertificateSigningRequestBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.internal.X509Encoder.NameAttribute;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

@NullMarked
class X509EncoderTest {

  /** The first Ed25519 key pair of RFC 8032, section 7.1. */
  private static final String PUBLIC_KEY =
      "302a300506032b6570032100"
          + "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";

  private static final String PRIVATE_KEY =
      "302e020100300506032b657004220420"
          + "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60";

  /** Made with the certificate builder of Bouncy Castle 1.87. */
  private static final String CERTIFICATE =
      """
      MIIDFjCCAsigAwIBAgICAP8wBQYDK2VwMIHIMRQwEgYDVQQDDAtLw7xobGFubGFnZTEVMBMGA1UECgwM
      RWNsaXBzZSBNaWxvMYGLMIGIBgNVBAsMgYDDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8
      w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8
      w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvDELMAkGA1UEBhMCREUwIBcNNDkxMjMxMjM1
      OTU5WhgPMjA1MDAxMDEwMDAwMDBaMIHIMRQwEgYDVQQDDAtLw7xobGFubGFnZTEVMBMGA1UECgwMRWNs
      aXBzZSBNaWxvMYGLMIGIBgNVBAsMgYDDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zD
      vMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zD
      vMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvMO8w7zDvDELMAkGA1UEBhMCREUwKjAFBgMrZXADIQDXWpgB
      grEKt9VL/tPJZAc6DuFy89qmIyWvAhpo9wdRGqOB0TCBzjAfBgNVHSMEGDAWgBRbJ6pViReXcOR1dbFi
      od7Ze4v8bTAJBgNVHRMEAjAAMAsGA1UdDwQEAwIChDAdBgNVHSUEFjAUBggrBgEFBQcDAgYIKwYBBQUH
      AwEwVQYDVR0RBE4wTIYVdXJuOmVjbGlwc2U6bWlsbzp0ZXN0gglsb2NhbGhvc3SHBMCoAQqHEABk/5sA
      AAAAAAAAAMAAAgGHEAAAAAAAAAAAAAD//8AAAgEwHQYDVR0OBBYEFFsnqlWJF5dw5HV1sWKh3tl7i/xt
      MAUGAytlcANBAPMU95nMqTBmjP84vQgRc7zFNn903Og+7Qz+r2UGibuB4G7UOfWNFHvoUO8/uNzrfow1
      w4Tc8sVLG0GrZaodTQE=
      """;

  /** Made with the signing request builder of Bouncy Castle 1.87. */
  private static final String SIGNING_REQUEST =
      """
      MIIBGDCBywIBADAhMRAwDgYDVQQKEwdFY2xpcHNlMQ0wCwYDVQQDEwRNaWxvMCowBQYDK2VwAyEA11qY
      AYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURqgdzB1BgkqhkiG9w0BCQ4xaDBmMDEGA1UdEQQqMCiG
      FXVybjplY2xpcHNlOm1pbG86dGVzdIIJbG9jYWxob3N0hwTAqAEKMA4GA1UdDwEB/wQEAwIGQDATBgNV
      HSUEDDAKBggrBgEFBQcDAjAMBgNVHRMBAf8EAjAAMAUGAytlcANBAJLJ2lt+ZczCR71UwwAeP87bRySg
      NJa9SVSuY5usdEonvKRA2ovTL86YIJXo+6KNzq/yKlHAe2WWyR4r8Dz4DAM=
      """;

  // The JDK reads certificates that break the rules of DER and RFC 5280, so a test that only parses
  // one does not notice a mistake here, while a stricter peer may refuse the certificate. This one
  // has the values that have rules of their own: a time on each side of 2050, a serial number with
  // the top bit set, lengths from 128 on, named bits, an Ed25519 signature without parameters, and
  // IPv6 addresses that end with an IPv4 one, which Netty and the JDK turn into other addresses.
  @Test
  void encodesTheSameCertificateAsBouncyCastle() throws Exception {
    KeyPair keyPair = keyPair();

    Map<NameAttribute, String> name = new LinkedHashMap<>();
    name.put(NameAttribute.COMMON_NAME, "Kühlanlage");
    name.put(NameAttribute.ORGANIZATION, "Eclipse Milo");
    name.put(NameAttribute.ORGANIZATIONAL_UNIT, "ü".repeat(64));
    name.put(NameAttribute.COUNTRY, "DE");

    List<byte[]> extensions =
        List.of(
            X509Encoder.authorityKeyIdentifier(keyPair.getPublic()),
            X509Encoder.basicConstraintsNotCa(false),
            X509Encoder.keyUsage(
                false,
                EnumSet.of(
                    CertificateKeyUsage.DIGITAL_SIGNATURE, CertificateKeyUsage.KEY_CERT_SIGN)),
            X509Encoder.extendedKeyUsage(List.of(X509Encoder.CLIENT_AUTH, X509Encoder.SERVER_AUTH)),
            X509Encoder.subjectAltName(
                List.of(
                    X509Encoder.uri("urn:eclipse:milo:test"),
                    X509Encoder.dnsName("localhost"),
                    X509Encoder.ipAddress("192.168.1.10"),
                    X509Encoder.ipAddress("64:ff9b::192.0.2.1"),
                    X509Encoder.ipAddress("::ffff:192.0.2.1"))),
            X509Encoder.subjectKeyIdentifier(keyPair.getPublic()));

    byte[] certificate =
        X509Encoder.selfSignedCertificate(
            X509Encoder.name(name),
            BigInteger.valueOf(255),
            Instant.parse("2049-12-31T23:59:59Z"),
            Instant.parse("2050-01-01T00:00:00Z"),
            extensions,
            keyPair,
            "Ed25519");

    assertEquals(CERTIFICATE.replace("\n", ""), Base64.getEncoder().encodeToString(certificate));
  }

  // RFC 4055 requires a NULL after the identifier of an RSA signature algorithm. The JDK and
  // OpenSSL accept a certificate without it, so nothing else here would notice.
  @Test
  void rsaSignatureAlgorithmHasNullParameters() throws Exception {
    KeyPair keyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);

    byte[] certificate = new SelfSignedCertificateBuilder(keyPair).build().getEncoded();

    String sha256WithRsa = "06092a864886f70d01010b";
    String nullValue = "0500";
    assertTrue(HexFormat.of().formatHex(certificate).contains(sha256WithRsa + nullValue));
  }

  // The JDK cannot read a signing request. Bouncy Castle reads one that breaks the rules of DER,
  // while the GDS or CA that gets it may refuse it. The setters replace what the key asks for.
  @Test
  void encodesTheSameSigningRequestAsBouncyCastle() throws Exception {
    ByteString request =
        new CertificateSigningRequestBuilder(
                keyPair(), new X500Principal("CN=Milo,O=Eclipse"), "urn:eclipse:milo:test")
            .addDnsName("localhost")
            .addIpAddress("192.168.1.10")
            .setKeyUsage(EnumSet.of(CertificateKeyUsage.NON_REPUDIATION))
            .setExtendedKeyUsage(List.of(X509Encoder.CLIENT_AUTH))
            .build();

    assertEquals(
        SIGNING_REQUEST.replace("\n", ""),
        Base64.getEncoder().encodeToString(request.bytesOrEmpty()));
  }

  private static KeyPair keyPair() throws Exception {
    HexFormat hex = HexFormat.of();
    KeyFactory keyFactory = KeyFactory.getInstance("Ed25519");

    PublicKey publicKey =
        keyFactory.generatePublic(new X509EncodedKeySpec(hex.parseHex(PUBLIC_KEY)));
    PrivateKey privateKey =
        keyFactory.generatePrivate(new PKCS8EncodedKeySpec(hex.parseHex(PRIVATE_KEY)));

    return new KeyPair(publicKey, privateKey);
  }
}
