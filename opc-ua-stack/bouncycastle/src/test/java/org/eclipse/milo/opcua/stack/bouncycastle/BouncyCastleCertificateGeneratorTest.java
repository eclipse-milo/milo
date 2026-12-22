/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.bouncycastle;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.security.KeyPair;
import java.security.cert.X509Certificate;
import org.eclipse.milo.opcua.stack.core.util.CertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class BouncyCastleCertificateGeneratorTest {

  // An application extends this generator to change one extension. The others have to stay what
  // Milo's own generator writes, and the two share no code that would keep them the same.
  @Test
  @Tag("bouncy-castle")
  void certificateHasTheSameContentAsOneFromTheDefaultGenerator() throws Exception {
    KeyPair keyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);

    X509Certificate expected = build(keyPair, new SelfSignedCertificateGenerator());
    X509Certificate actual = build(keyPair, new BouncyCastleCertificateGenerator());

    assertArrayEquals(
        expected.getSubjectX500Principal().getEncoded(),
        actual.getSubjectX500Principal().getEncoded());

    assertEquals(expected.getSigAlgOID(), actual.getSigAlgOID());
    assertEquals(expected.getCriticalExtensionOIDs(), actual.getCriticalExtensionOIDs());
    assertEquals(expected.getNonCriticalExtensionOIDs(), actual.getNonCriticalExtensionOIDs());

    for (String oid : expected.getNonCriticalExtensionOIDs()) {
      assertArrayEquals(expected.getExtensionValue(oid), actual.getExtensionValue(oid), oid);
    }
  }

  private static X509Certificate build(KeyPair keyPair, CertificateGenerator generator)
      throws Exception {

    return new SelfSignedCertificateBuilder(keyPair, generator)
        .setCommonName("Milo Example")
        .setOrganization("digitalpetri")
        .setOrganizationalUnit("dev")
        .setLocalityName("Folsom")
        .setStateName("CA")
        .setCountryCode("US")
        .setApplicationUri("urn:example:server")
        .addDnsName("example.com")
        .addIpAddress("192.0.2.1")
        .build();
  }
}
