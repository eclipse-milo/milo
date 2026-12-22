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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfiles;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.internal.TestCertificateBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Certificates with Brainpool keys in an application that does not have Bouncy Castle. Only the
 * Maven profile {@code without-bouncy-castle} runs these tests. The certificates are stored here
 * because nothing in that run can make them. They are valid until 2126.
 */
@EnabledIfSystemProperty(named = "milo.test.withoutBouncyCastle", matches = "true")
class WithoutBouncyCastleTest {

  /** A CA with a key on the curve brainpoolP256r1. */
  private static final String BRAINPOOL_CA =
      """
      MIIBejCCASCgAwIBAgIILgE3MDfk+zwwCgYIKoZIzj0EAwIwFzEVMBMGA1UEAwwMQnJhaW5wb29s
      IENBMCAXDTI2MDEwMTAwMDAwMFoYDzIxMjYwMTAxMDAwMDAwWjAXMRUwEwYDVQQDDAxCcmFpbnBv
      b2wgQ0EwWjAUBgcqhkjOPQIBBgkrJAMDAggBAQcDQgAEM6C9/ZbIjtwRWd4m9hUsML4jkInNqthP
      2BU2ona5+VctgWb92dh1ZCbfORwlzP5oZ/IFpChmHlKzFswWPtUdn6NTMFEwDwYDVR0TAQH/BAUw
      AwEB/zAdBgNVHQ4EFgQUTFUNpthWS4ZLCf2R1qDdpGmZLVEwHwYDVR0jBBgwFoAUTFUNpthWS4ZL
      Cf2R1qDdpGmZLVEwCgYIKoZIzj0EAwIDSAAwRQIhAJWybmqNJ5CM2EIQz979otqrOSeMyLxHRbaE
      FzZd5dDyAiAh8I+Q3yMZp5rFFXWRQBKlcZTDuTDXvVpKqtvY/wwQLg==
      """;

  /** A certificate with a NIST P-256 key, issued by {@link #BRAINPOOL_CA}. */
  private static final String ISSUED_BY_BRAINPOOL_CA =
      """
      MIIBtzCCAV6gAwIBAgIIFT5ljAe8SScwCgYIKoZIzj0EAwIwFzEVMBMGA1UEAwwMQnJhaW5wb29s
      IENBMCAXDTI2MDEwMTAwMDAwMFoYDzIxMjYwMTAxMDAwMDAwWjARMQ8wDQYDVQQDDAZEZXZpY2Uw
      WTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAARg4fB7F/N6i7SueeYsXbVziwjctDKnnRByHtjvyyWM
      SEL/p29hc2UlGzlOnaA3FjITtseYIpssTsVXSMy5KcQco4GXMIGUMAwGA1UdEwEB/wQCMAAwHQYD
      VR0RBBYwFIYSdXJuOmV4YW1wbGU6ZGV2aWNlMB0GA1UdDgQWBBQrjwRBDT2z85Fx43woJtYl7+tR
      fzBGBgNVHSMEPzA9gBRMVQ2m2FZLhksJ/ZHWoN2kaZktUaEbpBkwFzEVMBMGA1UEAwwMQnJhaW5w
      b29sIENBggguATcwN+T7PDAKBggqhkjOPQQDAgNHADBEAiBwSkgBAR3gIRp8QlDuoM0reJRVTIIJ
      VcX+VbRucp/5CQIgbe64E/T/5F/7Hywr9Za+DxYWceRhXn1EI8q5TB38hts=
      """;

  /**
   * A self-signed certificate with a key on the curve brainpoolP256r1. Its key usage is only
   * digitalSignature, although OPC UA requires keyCertSign for a self-signed certificate.
   */
  private static final String SELF_SIGNED_WITHOUT_KEY_CERT_SIGN =
      """
      MIIBlDCCATugAwIBAgIJAOWGvQnR+KooMAoGCCqGSM49BAMCMA8xDTALBgNVBAMMBFNlbGYwIBcN
      MjYwMTAxMDAwMDAwWhgPMjEyNjAxMDEwMDAwMDBaMA8xDTALBgNVBAMMBFNlbGYwWjAUBgcqhkjO
      PQIBBgkrJAMDAggBAQcDQgAEEBJtBn6tJqycJpyWrro646aU7jos73mFvoWmLbudg5kQONif/s2X
      qfgW3Lg+DNtqg8Er5NhVVll7YlBUNaaetaN9MHswDAYDVR0TAQH/BAIwADAOBgNVHQ8BAf8EBAMC
      B4AwGwYDVR0RBBQwEoYQdXJuOmV4YW1wbGU6c2VsZjAdBgNVHQ4EFgQUr1z1Cl6C/n6XGhkEOybu
      TxX90mkwHwYDVR0jBBgwFoAUr1z1Cl6C/n6XGhkEOybuTxX90mkwCgYIKoZIzj0EAwIDRwAwRAIg
      fnUtXdkehNHpStsXh2R0es5HMW6dzF3kRMcTCb5eZ5QCIC4TJqSNjBQnZJCGLaiJXV12FYWz355n
      Lnew6YthAMzl
      """;

  // The JDK can parse these certificates but cannot check their signatures. Its own error does not
  // say so. It is "the trustAnchors parameter must be non-empty", or that no path was found.
  @Test
  void errorForBrainpoolIssuerNamesTheMissingModule() throws Exception {
    X509Certificate ca = decode(BRAINPOOL_CA);
    X509Certificate device = decode(ISSUED_BY_BRAINPOOL_CA);

    UaException e =
        assertThrows(
            UaException.class,
            () ->
                CertificateValidationUtil.buildTrustedCertPath(
                    List.of(device), List.of(ca), List.of()));

    assertEquals(StatusCodes.Bad_SecurityChecksFailed, e.getStatusCode().value());
    assertTrue(e.getMessage().contains("milo-bouncycastle"), e.getMessage());
  }

  // An application can lose Bouncy Castle in an upgrade and keep its trust list. A CA in there that
  // is now unusable must not keep the peers of the other CAs out.
  @Test
  void brainpoolCaInTheTrustListDoesNotAffectOtherPeers() throws Exception {
    KeyPair caKeyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    X509Certificate ca = TestCertificateBuilder.selfSigned(caKeyPair).setCa().build();

    KeyPair keyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    X509Certificate device =
        TestCertificateBuilder.issued(keyPair, ca, caKeyPair.getPrivate())
            .setCommonName("Device")
            .build();

    X509Certificate brainpoolCa = decode(BRAINPOOL_CA);

    var result =
        CertificateValidationUtil.buildTrustedCertPath(
            List.of(device), List.of(brainpoolCa, ca), List.of(brainpoolCa));

    assertEquals(ca, result.getTrustAnchor().getTrustedCert());
  }

  // Names do not have to be unique, for example after a CA got a new key. The key identifier in the
  // device's certificate says that its issuer is not the Brainpool CA but one that is missing.
  @Test
  void brainpoolCaIsNotBlamedForTheMissingIssuerWithTheSameName() throws Exception {
    X509Certificate brainpoolCa = decode(BRAINPOOL_CA);

    KeyPair caKeyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    X509Certificate ca =
        TestCertificateBuilder.selfSigned(caKeyPair).setCommonName("Brainpool CA").setCa().build();

    KeyPair keyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    X509Certificate device =
        TestCertificateBuilder.issued(keyPair, ca, caKeyPair.getPrivate())
            .setCommonName("Device")
            .build();

    UaException e =
        assertThrows(
            UaException.class,
            () ->
                CertificateValidationUtil.buildTrustedCertPath(
                    List.of(device), List.of(brainpoolCa), List.of()));

    assertEquals(StatusCodes.Bad_CertificateChainIncomplete, e.getStatusCode().value());
  }

  // Whether this certificate is self-signed cannot be found out here. That must not count as "no",
  // because then the missing key usage would be accepted.
  @Test
  void keyUsageCheckFailsIfTheSignatureCannotBeChecked() throws Exception {
    X509Certificate certificate = decode(SELF_SIGNED_WITHOUT_KEY_CERT_SIGN);

    SecurityPolicyProfile profile =
        SecurityPolicyProfiles.get(SecurityPolicy.ECC_brainpoolP256r1_AesGcm);

    UaException e =
        assertThrows(
            UaException.class,
            () -> CertificateValidationUtil.checkEndEntityKeyUsage(certificate, profile));

    assertTrue(e.getMessage().contains("milo-bouncycastle"), e.getMessage());
  }

  private static X509Certificate decode(String base64) throws UaException {
    return CertificateUtil.decodeCertificate(Base64.getMimeDecoder().decode(base64));
  }
}
