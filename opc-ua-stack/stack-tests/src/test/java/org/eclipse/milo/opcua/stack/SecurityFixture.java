/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack;

import java.security.Key;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.junit.jupiter.api.BeforeEach;

public abstract class SecurityFixture {

  private static final String CLIENT_ALIAS = "client-test-certificate";
  private static final String SERVER_ALIAS = "server-test-certificate";
  private static final String CLIENT_ALIAS_4096 = "client-4096";
  private static final String SERVER_ALIAS_4096 = "server-4096";
  private static final char[] PASSWORD = "test".toCharArray();

  protected volatile X509Certificate clientCertificate;
  protected volatile byte[] clientCertificateBytes;
  protected volatile KeyPair clientKeyPair;

  protected volatile X509Certificate clientCertificate4096;
  protected volatile byte[] clientCertificateBytes4096;
  protected volatile KeyPair clientKeyPair4096;

  protected volatile X509Certificate serverCertificate;
  protected volatile byte[] serverCertificateBytes;
  protected volatile KeyPair serverKeyPair;

  protected volatile X509Certificate serverCertificate4096;
  protected volatile byte[] serverCertificateBytes4096;
  protected volatile KeyPair serverKeyPair4096;

  protected volatile CertificateManager serverCertificateManager;
  protected volatile CertificateValidator serverCertificateValidator;

  private static final class KeyMaterial {
    static final KeyMaterial INSTANCE = load();

    final X509Certificate clientCertificate;
    final byte[] clientCertificateBytes;
    final KeyPair clientKeyPair;

    final X509Certificate clientCertificate4096;
    final byte[] clientCertificateBytes4096;
    final KeyPair clientKeyPair4096;

    final X509Certificate serverCertificate;
    final byte[] serverCertificateBytes;
    final KeyPair serverKeyPair;

    final X509Certificate serverCertificate4096;
    final byte[] serverCertificateBytes4096;
    final KeyPair serverKeyPair4096;

    final CertificateValidator serverCertificateValidator;
    final CertificateManager serverCertificateManager;

    private KeyMaterial(
        X509Certificate clientCertificate,
        byte[] clientCertificateBytes,
        KeyPair clientKeyPair,
        X509Certificate clientCertificate4096,
        byte[] clientCertificateBytes4096,
        KeyPair clientKeyPair4096,
        X509Certificate serverCertificate,
        byte[] serverCertificateBytes,
        KeyPair serverKeyPair,
        X509Certificate serverCertificate4096,
        byte[] serverCertificateBytes4096,
        KeyPair serverKeyPair4096,
        CertificateValidator serverCertificateValidator,
        CertificateManager serverCertificateManager) {
      this.clientCertificate = clientCertificate;
      this.clientCertificateBytes = clientCertificateBytes;
      this.clientKeyPair = clientKeyPair;
      this.clientCertificate4096 = clientCertificate4096;
      this.clientCertificateBytes4096 = clientCertificateBytes4096;
      this.clientKeyPair4096 = clientKeyPair4096;
      this.serverCertificate = serverCertificate;
      this.serverCertificateBytes = serverCertificateBytes;
      this.serverKeyPair = serverKeyPair;
      this.serverCertificate4096 = serverCertificate4096;
      this.serverCertificateBytes4096 = serverCertificateBytes4096;
      this.serverKeyPair4096 = serverKeyPair4096;
      this.serverCertificateValidator = serverCertificateValidator;
      this.serverCertificateManager = serverCertificateManager;
    }

    private static KeyMaterial load() {
      try {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");

        keyStore.load(
            SecurityFixture.class.getClassLoader().getResourceAsStream("test-keystore.pfx"),
            PASSWORD);

        X509Certificate clientCertificate = null;
        byte[] clientCertificateBytes = null;
        KeyPair clientKeyPair = null;
        Key clientPrivateKey = keyStore.getKey(CLIENT_ALIAS, PASSWORD);
        if (clientPrivateKey instanceof PrivateKey) {
          clientCertificate = (X509Certificate) keyStore.getCertificate(CLIENT_ALIAS);
          clientCertificateBytes = clientCertificate.getEncoded();

          PublicKey clientPublicKey = clientCertificate.getPublicKey();
          clientKeyPair = new KeyPair(clientPublicKey, (PrivateKey) clientPrivateKey);
        }

        X509Certificate clientCertificate4096 = null;
        byte[] clientCertificateBytes4096 = null;
        KeyPair clientKeyPair4096 = null;
        Key clientPrivateKey4096 = keyStore.getKey(CLIENT_ALIAS_4096, PASSWORD);
        if (clientPrivateKey4096 instanceof PrivateKey) {
          clientCertificate4096 = (X509Certificate) keyStore.getCertificate(CLIENT_ALIAS_4096);
          clientCertificateBytes4096 = clientCertificate4096.getEncoded();

          PublicKey clientPublicKey = clientCertificate4096.getPublicKey();
          clientKeyPair4096 = new KeyPair(clientPublicKey, (PrivateKey) clientPrivateKey4096);
        }

        X509Certificate serverCertificate = null;
        byte[] serverCertificateBytes = null;
        KeyPair serverKeyPair = null;
        Key serverPrivateKey = keyStore.getKey(SERVER_ALIAS, PASSWORD);
        if (serverPrivateKey instanceof PrivateKey) {
          serverCertificate = (X509Certificate) keyStore.getCertificate(SERVER_ALIAS);
          serverCertificateBytes = serverCertificate.getEncoded();

          PublicKey serverPublicKey = serverCertificate.getPublicKey();
          serverKeyPair = new KeyPair(serverPublicKey, (PrivateKey) serverPrivateKey);
        }

        X509Certificate serverCertificate4096 = null;
        byte[] serverCertificateBytes4096 = null;
        KeyPair serverKeyPair4096 = null;
        Key serverPrivateKey4096 = keyStore.getKey(SERVER_ALIAS_4096, PASSWORD);
        if (serverPrivateKey4096 instanceof PrivateKey) {
          serverCertificate4096 = (X509Certificate) keyStore.getCertificate(SERVER_ALIAS_4096);
          serverCertificateBytes4096 = serverCertificate4096.getEncoded();

          PublicKey serverPublicKey = serverCertificate4096.getPublicKey();
          serverKeyPair4096 = new KeyPair(serverPublicKey, (PrivateKey) serverPrivateKey4096);
        }

        CertificateValidator serverCertificateValidator =
            new TestServerCertificateValidator(clientCertificate);

        CertificateManager serverCertificateManager =
            new TestCertificateManager(
                serverKeyPair, serverCertificate, serverCertificateValidator);

        return new KeyMaterial(
            clientCertificate,
            clientCertificateBytes,
            clientKeyPair,
            clientCertificate4096,
            clientCertificateBytes4096,
            clientKeyPair4096,
            serverCertificate,
            serverCertificateBytes,
            serverKeyPair,
            serverCertificate4096,
            serverCertificateBytes4096,
            serverKeyPair4096,
            serverCertificateValidator,
            serverCertificateManager);
      } catch (Exception e) {
        throw new ExceptionInInitializerError(e);
      }
    }
  }

  @BeforeEach
  public void setUp() throws Exception {
    KeyMaterial material = KeyMaterial.INSTANCE;

    clientCertificate = material.clientCertificate;
    clientCertificateBytes = material.clientCertificateBytes;
    clientKeyPair = material.clientKeyPair;

    clientCertificate4096 = material.clientCertificate4096;
    clientCertificateBytes4096 = material.clientCertificateBytes4096;
    clientKeyPair4096 = material.clientKeyPair4096;

    serverCertificate = material.serverCertificate;
    serverCertificateBytes = material.serverCertificateBytes;
    serverKeyPair = material.serverKeyPair;

    serverCertificate4096 = material.serverCertificate4096;
    serverCertificateBytes4096 = material.serverCertificateBytes4096;
    serverKeyPair4096 = material.serverKeyPair4096;

    serverCertificateValidator = material.serverCertificateValidator;
    serverCertificateManager = material.serverCertificateManager;
  }
}
