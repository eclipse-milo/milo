/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.cert.X509Certificate;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfigBuilder;
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.sdk.test.TestServer;
import org.eclipse.milo.opcua.sdk.test.TestServer.TestIdentityCertificate;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Which logins the server refuses once a client has failed too many of them. */
class FailedLoginTest {

  private static final int MAX_FAILED_LOGINS = 3;

  private static final IdentityProvider VALID = new UsernameProvider("user1", "password");
  private static final IdentityProvider INVALID = new UsernameProvider("user1", "wrong");

  private TestServer testServer;

  @BeforeEach
  void startServer() throws Exception {
    testServer =
        TestServer.create(
            new OpcUaServerConfigLimits() {
              @Override
              public UInteger getMaxFailedLoginsPerClient() {
                return uint(MAX_FAILED_LOGINS);
              }

              @Override
              public long getFailedLoginWindow() {
                return HOURS.toMillis(1);
              }
            });

    testServer.getServer().startup().get(10, SECONDS);
  }

  @AfterEach
  void stopServer() throws Exception {
    testServer.getServer().shutdown().get(10, SECONDS);
  }

  // Part 4 §5.7.3.1 has the Server detect a Client "by IP address for unsecured connections or by
  // the ApplicationUri for secured connections". By address alone, one misconfigured client would
  // keep out every client behind the same proxy; by ApplicationUri alone, an unsecured client could
  // give another one each time. Neither keeps out a client that logs in anonymously.
  @Test
  void aClientIsKnownByApplicationUriWhenSecuredAndByAddressOtherwise() throws Exception {
    var client =
        new TestIdentityCertificate(
            testServer.getClientCertificate(), testServer.getClientKeyPair());

    TestIdentityCertificate otherClient = testServer.getIdentityCertificate1();
    trustClient(otherClient.certificate());

    for (int i = 0; i < MAX_FAILED_LOGINS; i++) {
      assertLoginFails(StatusCodes.Bad_IdentityTokenInvalid, () -> connect(client, INVALID));
    }

    assertLoginFails(StatusCodes.Bad_ServerTooBusy, () -> connect(client, VALID));
    connect(otherClient, VALID).disconnect();
    connect("urn:client", VALID).disconnect();

    for (int i = 0; i < MAX_FAILED_LOGINS; i++) {
      String applicationUri = "urn:client:" + i;
      assertLoginFails(
          StatusCodes.Bad_IdentityTokenInvalid, () -> connect(applicationUri, INVALID));
    }

    assertLoginFails(StatusCodes.Bad_ServerTooBusy, () -> connect("urn:client", VALID));

    connect(client, new AnonymousProvider()).disconnect();
    connect("urn:client", new AnonymousProvider()).disconnect();
  }

  // The client took a refused user change for one that may have been applied, and replaced its
  // Session. The server then refused the new one as well, which left the client without any.
  @Test
  void anActiveSessionOutlivesARefusedUserChange() throws Exception {
    OpcUaClient client = connect("urn:client", VALID);

    try {
      NodeId sessionId = client.getSession().getSessionId();

      for (int i = 0; i < MAX_FAILED_LOGINS; i++) {
        assertLoginFails(
            StatusCodes.Bad_IdentityTokenInvalid, () -> connect("urn:client", INVALID));
      }

      assertLoginFails(StatusCodes.Bad_ServerTooBusy, () -> client.changeIdentity(VALID));

      DataValue state =
          client.readValue(0.0, TimestampsToReturn.Neither, NodeIds.Server_ServerStatus_State);

      assertTrue(state.statusCode().isGood());
      assertEquals(sessionId, client.getSession().getSessionId());
    } finally {
      client.disconnect();
    }
  }

  private static void assertLoginFails(long statusCode, Executable login) {
    UaException failure = assertThrows(UaException.class, login);

    assertEquals(statusCode, failure.getStatusCode().value());
  }

  private void trustClient(X509Certificate certificate) {
    CertificateGroup applicationGroup =
        testServer
            .getServer()
            .getConfig()
            .getCertificateManager()
            .getDefaultApplicationGroup()
            .orElseThrow();

    applicationGroup.getTrustListManager().addTrustedCertificate(certificate);
  }

  /** Connect over a secured channel, as the application the certificate belongs to. */
  private OpcUaClient connect(TestIdentityCertificate client, IdentityProvider identityProvider)
      throws UaException {

    return connect(
        SecurityPolicy.Basic256Sha256,
        identityProvider,
        config ->
            config.setCertificateIdentity(
                client.keyPair(), new X509Certificate[] {client.certificate()}));
  }

  /** Connect over an unsecured channel, where a client can give any ApplicationUri. */
  private OpcUaClient connect(String applicationUri, IdentityProvider identityProvider)
      throws UaException {

    return connect(
        SecurityPolicy.None, identityProvider, config -> config.setApplicationUri(applicationUri));
  }

  private OpcUaClient connect(
      SecurityPolicy securityPolicy,
      IdentityProvider identityProvider,
      Consumer<OpcUaClientConfigBuilder> customizeConfig)
      throws UaException {

    String endpointUrl =
        testServer.getServer().getConfig().getEndpoints().iterator().next().getEndpointUrl();

    OpcUaClient client =
        OpcUaClient.create(
            endpointUrl,
            endpoints ->
                endpoints.stream()
                    .filter(e -> securityPolicy.getUri().equals(e.getSecurityPolicyUri()))
                    .findFirst(),
            transport -> {},
            config -> {
              config
                  .setIdentityProvider(identityProvider)
                  .setSessionRetryPolicy((step, failure) -> false)
                  .setRequestTimeout(uint(5_000));

              customizeConfig.accept(config);
            });

    client.connect();

    return client;
  }
}
