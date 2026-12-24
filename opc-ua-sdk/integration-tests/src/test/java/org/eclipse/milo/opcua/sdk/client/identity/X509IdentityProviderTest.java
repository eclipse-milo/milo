/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.identity;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.security.KeyPair;
import java.security.cert.X509Certificate;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfigBuilder;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestClient;
import org.eclipse.milo.opcua.sdk.test.TestServer.TestIdentityCertificate;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.junit.jupiter.api.Test;

public class X509IdentityProviderTest extends AbstractClientServerTest {

  private static final KeyPair UNTRUSTED_KEY_PAIR;
  private static final X509Certificate UNTRUSTED_CERTIFICATE;

  static {
    try {
      UNTRUSTED_KEY_PAIR = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
      UNTRUSTED_CERTIFICATE =
          new SelfSignedCertificateBuilder(UNTRUSTED_KEY_PAIR)
              .setCommonName("UntrustedIdentity")
              .setApplicationUri("urn:eclipse:milo:test:untrusted")
              .build();
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @Test
  public void testX509IdentityProviderConnection() throws Exception {
    var session = client.getSession();
    assertNotNull(session);
  }

  @Test
  public void testX509IdentityProviderWithUntrustedCertificate() throws Exception {
    OpcUaClient untrustedClient =
        TestClient.create(
            server,
            configBuilder ->
                configBuilder.setIdentityProvider(
                    new X509IdentityProvider(
                        UNTRUSTED_CERTIFICATE, UNTRUSTED_KEY_PAIR.getPrivate())));

    assertThrows(UaException.class, untrustedClient::connect);

    untrustedClient.disconnect();
  }

  @Override
  protected void customizeClientConfig(OpcUaClientConfigBuilder configBuilder) {
    TestIdentityCertificate identityCert = testServer.getIdentityCertificate1();
    configBuilder.setIdentityProvider(
        new X509IdentityProvider(identityCert.certificate(), identityCert.keyPair().getPrivate()));
  }
}
