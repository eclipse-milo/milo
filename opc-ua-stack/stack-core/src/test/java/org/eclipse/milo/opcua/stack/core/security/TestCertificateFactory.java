/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.security;

import java.security.KeyPair;
import java.security.NoSuchAlgorithmException;
import java.security.cert.X509Certificate;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;

public class TestCertificateFactory extends AbstractCertificateFactory {

  private static final AtomicLong CERTIFICATE_COUNTER = new AtomicLong();

  private static final class RsaKeyPool {
    private static final KeyPair[] KEYS = createKeys();
    private static final AtomicInteger NEXT = new AtomicInteger();

    private static KeyPair[] createKeys() {
      try {
        return new KeyPair[] {
          SelfSignedCertificateGenerator.generateRsaKeyPair(2048),
          SelfSignedCertificateGenerator.generateRsaKeyPair(2048),
          SelfSignedCertificateGenerator.generateRsaKeyPair(2048),
          SelfSignedCertificateGenerator.generateRsaKeyPair(2048)
        };
      } catch (NoSuchAlgorithmException e) {
        throw new RuntimeException(e);
      }
    }

    static KeyPair next() {
      return KEYS[Math.floorMod(NEXT.getAndIncrement(), KEYS.length)];
    }
  }

  @Override
  public KeyPair createKeyPair(NodeId nodeId) {
    assert nodeId.equals(NodeIds.RsaSha256ApplicationCertificateType);

    return createRsaSha256KeyPair();
  }

  @Override
  public X509Certificate[] createCertificateChain(NodeId nodeId, KeyPair keyPair) {
    assert nodeId.equals(NodeIds.RsaSha256ApplicationCertificateType);

    return createRsaSha256CertificateChain(keyPair);
  }

  @Override
  public KeyPair createRsaSha256KeyPair() {
    return RsaKeyPool.next();
  }

  @Override
  public X509Certificate[] createRsaSha256CertificateChain(KeyPair keyPair) {
    String applicationUri = "urn:eclipse:milo:test";

    SelfSignedCertificateBuilder builder =
        new SelfSignedCertificateBuilder(keyPair)
            .setCommonName(
                "Eclipse Milo OPC UA Test Server " + CERTIFICATE_COUNTER.incrementAndGet())
            .setOrganization("digitalpetri")
            .setOrganizationalUnit("dev")
            .setLocalityName("Folsom")
            .setStateName("CA")
            .setCountryCode("US")
            .setApplicationUri(applicationUri)
            .addIpAddress("127.0.0.1")
            .addDnsName("localhost");

    try {
      return new X509Certificate[] {builder.build()};
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }
}
