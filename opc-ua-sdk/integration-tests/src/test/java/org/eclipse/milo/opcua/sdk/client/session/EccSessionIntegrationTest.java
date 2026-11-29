/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.session;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.netty.channel.Channel;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfigBuilder;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.UaSession;
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.sdk.client.identity.X509IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectManager;
import org.eclipse.milo.opcua.sdk.client.reverse.ReverseConnectSelector;
import org.eclipse.milo.opcua.sdk.server.EndpointCertificateConfig;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.CompositeValidator;
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.X509IdentityValidator;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTarget;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetHandle;
import org.eclipse.milo.opcua.sdk.test.DelegatingSessionServiceSet;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.sdk.test.TestPortAllocator;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeyset;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.EccEncryptedSecret;
import org.eclipse.milo.opcua.stack.core.security.EnhancedUserTokenAdditionalHeader;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.TrustListManager;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.AdditionalParametersType;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.KeyValuePair;
import org.eclipse.milo.opcua.stack.core.types.structured.SignatureData;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfigBuilder;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfigBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * End-to-end enhanced-policy session coverage through the Milo public client/server APIs.
 *
 * <p>These tests deliberately sit above the helper-unit tests: they prove that endpoint
 * advertisement, SecureChannel issue/renew, CreateSession additional headers, ActivateSession
 * signatures, user-token encryption, and basic service calls all agree across SDK and stack module
 * boundaries. The class name follows the original ECC coverage, but the matrix also includes the
 * RSA-DH policies that reuse the same enhanced SecureChannel and token-secret boundaries.
 */
@Execution(ExecutionMode.CONCURRENT)
class EccSessionIntegrationTest {

  private static final Object READ_WRITE_LOCK = new Object();

  private static final String SERVER_URI = "urn:eclipse:milo:ecc-session-test:server";
  private static final String CLIENT_URI = "urn:eclipse:milo:ecc-session-test:client";
  private static final String USERNAME = "user1";
  private static final String PASSWORD = "password";
  private static final int RENEWAL_TEST_LIFETIME_MILLIS = 5_000;

  private static final Map<CertificateKey, CertificateMaterial> CERTIFICATES =
      new LinkedHashMap<>();

  private static RunningServer sharedStandardServer;
  private static RunningServer sharedRenewalServer;

  @BeforeAll
  static void startSharedServers() throws Exception {
    sharedStandardServer = startSharedMultiEndpointServer(b -> {});
    sharedRenewalServer =
        startSharedMultiEndpointServer(
            b ->
                b.setMinimumSecureChannelLifetime(uint(RENEWAL_TEST_LIFETIME_MILLIS))
                    .setMaximumSecureChannelLifetime(uint(RENEWAL_TEST_LIFETIME_MILLIS)));
  }

  @AfterAll
  static void stopSharedServers() throws Exception {
    Exception failure = null;
    if (sharedStandardServer != null) {
      try {
        sharedStandardServer.close();
      } catch (Exception e) {
        failure = e;
      } finally {
        sharedStandardServer = null;
      }
    }
    if (sharedRenewalServer != null) {
      try {
        sharedRenewalServer.close();
      } catch (Exception e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      } finally {
        sharedRenewalServer = null;
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private static RunningServer startSharedMultiEndpointServer(
      java.util.function.Consumer<OpcTcpServerTransportConfigBuilder> configureTransport)
      throws Exception {

    int port = freePort();
    List<CertificateMaterial> serverCertificates =
        List.of(
            certificate(NodeIds.EccNistP256ApplicationCertificateType, "server", SERVER_URI),
            certificate(NodeIds.EccNistP384ApplicationCertificateType, "server", SERVER_URI),
            certificate(NodeIds.EccBrainpoolP256r1ApplicationCertificateType, "server", SERVER_URI),
            certificate(NodeIds.EccBrainpoolP384r1ApplicationCertificateType, "server", SERVER_URI),
            certificate(NodeIds.EccCurve25519ApplicationCertificateType, "server", SERVER_URI),
            certificate(NodeIds.EccCurve448ApplicationCertificateType, "server", SERVER_URI),
            certificate(NodeIds.RsaSha256ApplicationCertificateType, "server", SERVER_URI));
    CertificateManager certificateManager =
        certificateManager(serverCertificates.toArray(CertificateMaterial[]::new));

    Set<EndpointConfig> endpoints = new LinkedHashSet<>();
    for (PolicySpec spec : ALL_ENHANCED_POLICIES) {
      endpoints.add(
          secureEndpoint(
              port,
              spec.policy(),
              spec.certificateTypeId(),
              MessageSecurityMode.SignAndEncrypt,
              certificatePolicy(spec.policy())));
    }
    for (PolicySpec spec : ALL_ECC_POLICIES) {
      endpoints.add(
          secureEndpoint(
              port,
              spec.policy(),
              spec.certificateTypeId(),
              MessageSecurityMode.Sign,
              certificatePolicy(spec.policy())));
    }
    endpoints.add(
        secureEndpoint(
            port,
            SecurityPolicy.Basic256Sha256,
            NodeIds.RsaSha256ApplicationCertificateType,
            MessageSecurityMode.SignAndEncrypt,
            certificatePolicy(SecurityPolicy.Basic256Sha256)));
    endpoints.add(discoveryEndpoint(port));

    return startServer(endpoints, certificateManager, configureTransport, server -> {});
  }

  // Anonymous activation still exercises CreateSession/ActivateSession over each enhanced
  // SecureChannel family.
  @ParameterizedTest
  @MethodSource("representativeEnhancedPolicies")
  void activatesAnonymousSessionAndReadsWrites(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertAnonymousSessionReadsWrites(
        securityPolicy, certificateTypeId, MessageSecurityMode.SignAndEncrypt);
  }

  // ECC Sign uses tag-only AEAD chunk protection, so the session layer should behave the same as it
  // does over SignAndEncrypt aside from confidentiality.
  @ParameterizedTest
  @MethodSource("representativeEccSignPolicies")
  void activatesAnonymousSessionAndReadsWritesWithEccSign(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertAnonymousSessionReadsWrites(securityPolicy, certificateTypeId, MessageSecurityMode.Sign);
  }

  private static void assertAnonymousSessionReadsWrites(
      SecurityPolicy securityPolicy, NodeId certificateTypeId, MessageSecurityMode securityMode)
      throws Exception {

    CertificateGroup clientCertificateGroup =
        certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));
    OpcUaClient client =
        connectClient(
            sharedStandardServer,
            securityPolicy,
            securityMode,
            AnonymousProvider.INSTANCE,
            clientCertificateGroup,
            b -> {});

    try {
      readWriteTestNode(client, sharedStandardServer.namespaceIndex());
    } finally {
      disconnectQuietly(client);
    }
  }

  // Enhanced policies sign CreateSession and ActivateSession over the ChannelThumbprint of the
  // SecureChannel that carries them (Part 4 §6.1.8). A reverse-connect transport must report the
  // thumbprint of the channel the Server opened, or the Server rejects the Session's signatures.
  @Test
  void activatesSessionOverReverseConnect() throws Exception {
    SecurityPolicy securityPolicy = SecurityPolicy.ECC_nistP256_AesGcm;
    OpcUaServer server = sharedStandardServer.server();

    EndpointDescription endpoint =
        server.getApplicationContext().getEndpointDescriptions().stream()
            .filter(e -> securityPolicy.getUri().equals(e.getSecurityPolicyUri()))
            .filter(e -> e.getSecurityMode() == MessageSecurityMode.SignAndEncrypt)
            .findFirst()
            .orElseThrow();

    ReverseConnectManager manager =
        ReverseConnectManager.builder()
            .addBindAddress(new InetSocketAddress("localhost", 0))
            .build();
    manager.startup();

    OpcUaClient client =
        OpcUaClient.createReverseConnect(
            OpcUaClientConfig.builder()
                .setEndpoint(endpoint)
                .setApplicationName(
                    LocalizedText.english("Eclipse Milo enhanced-policy test client"))
                .setApplicationUri(CLIENT_URI)
                .setRequestTimeout(uint(5_000))
                .setCertificateGroup(
                    certificateGroup(
                        certificate(
                            NodeIds.EccNistP256ApplicationCertificateType, "client", CLIENT_URI)))
                .build(),
            manager,
            ReverseConnectSelector.any());

    ReverseConnectTargetHandle target = null;
    try {
      CompletableFuture<OpcUaClient> connected = client.connectAsync();

      InetSocketAddress listener =
          (InetSocketAddress) manager.snapshot().listeners().get(0).boundAddress();
      target =
          server.addReverseConnectTarget(
              ReverseConnectTarget.builder()
                  .setClientListenerUrl("opc.tcp://localhost:" + listener.getPort())
                  .setEndpointUrl(sharedStandardServer.endpointUrl())
                  .build());

      connected.get(10, TimeUnit.SECONDS);

      readWriteTestNode(client, sharedStandardServer.namespaceIndex());
    } finally {
      if (target != null) {
        target.remove().get(5, TimeUnit.SECONDS);
      }
      disconnectQuietly(client);
      manager.shutdown();
    }
  }

  // Username activation proves the CreateSession additional header and EccEncryptedSecret
  // token-secret path across every executable ECC and RSA-DH profile.
  @ParameterizedTest
  @MethodSource("currentEnhancedPolicies")
  void activatesUsernameSessionAndReadsWrites(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertUsernameSessionReadsWrites(
        securityPolicy, certificateTypeId, MessageSecurityMode.SignAndEncrypt);
  }

  // Username activation over ECC Sign proves the encrypted token secret and channel-bound
  // ActivateSession signature are independent of symmetric payload encryption.
  @ParameterizedTest
  @MethodSource("representativeEccSignPolicies")
  void activatesUsernameSessionAndReadsWritesWithEccSign(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertUsernameSessionReadsWrites(securityPolicy, certificateTypeId, MessageSecurityMode.Sign);
  }

  private static void assertUsernameSessionReadsWrites(
      SecurityPolicy securityPolicy, NodeId certificateTypeId, MessageSecurityMode securityMode)
      throws Exception {

    CertificateGroup clientCertificateGroup =
        certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));
    OpcUaClient client =
        connectClient(
            sharedStandardServer,
            securityPolicy,
            securityMode,
            new UsernameProvider(USERNAME, PASSWORD),
            clientCertificateGroup,
            b -> {});

    try {
      readWriteTestNode(client, sharedStandardServer.namespaceIndex());
    } finally {
      disconnectQuietly(client);
    }
  }

  // X509 (Certificate) activation proves the channel-bound user-token signature path for enhanced
  // policies: the user certificate signs the Part 4 §6.1.8 Table 101 layout, RSA-DH leaves the
  // SignatureData algorithm URI empty, and ECC user keys sign via ECDSA/EdDSA.
  @ParameterizedTest
  @MethodSource("representativeEnhancedPolicies")
  void activatesX509SessionAndReadsWrites(SecurityPolicy securityPolicy, NodeId certificateTypeId)
      throws Exception {

    assertX509SessionReadsWrites(
        securityPolicy, certificateTypeId, MessageSecurityMode.SignAndEncrypt);
  }

  // X509 activation over ECC Sign proves the channel-bound user-token signature is independent of
  // symmetric payload encryption.
  @ParameterizedTest
  @MethodSource("representativeEccSignPolicies")
  void activatesX509SessionAndReadsWritesWithEccSign(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertX509SessionReadsWrites(securityPolicy, certificateTypeId, MessageSecurityMode.Sign);
  }

  // X509 activation over a legacy (RSA) channel exercises the client leaf-extraction branch and the
  // server legacy candidate loop, which the enhanced-only matrix never reaches.
  @Test
  void activatesLegacyX509SessionAndReadsWrites() throws Exception {
    assertX509SessionReadsWrites(
        SecurityPolicy.Basic256Sha256,
        NodeIds.RsaSha256ApplicationCertificateType,
        MessageSecurityMode.SignAndEncrypt);
  }

  private static void assertX509SessionReadsWrites(
      SecurityPolicy securityPolicy, NodeId certificateTypeId, MessageSecurityMode securityMode)
      throws Exception {

    CertificateGroup clientCertificateGroup =
        certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));

    // The user identity certificate is independent of the application certificate, but uses the
    // same key type as the user-token policy so ECC policies sign with a matching EC key.
    CertificateMaterial identity = certificate(certificateTypeId, "x509-user", CLIENT_URI);
    X509IdentityProvider identityProvider =
        new X509IdentityProvider(identity.certificateChain()[0], identity.keyPair().getPrivate());

    OpcUaClient client =
        connectClient(
            sharedStandardServer,
            securityPolicy,
            securityMode,
            identityProvider,
            clientCertificateGroup,
            b -> {});

    try {
      readWriteTestNode(client, sharedStandardServer.namespaceIndex());
    } finally {
      disconnectQuietly(client);
    }
  }

  // Renewal is profile-sensitive because nonces, sequence numbers, and AEAD keys are all
  // profile-specific. The 5 s lifetime gives a nominal 1.25 s margin between the client's 75%
  // renewal trigger and the server's close timer so concurrent runs under CPU load do not expire
  // the channel; waiting for a new token after connect() returns and asserting channel-id and
  // active-channel continuity ensure a pre-activation renewal or silent reconnect cannot pass.
  @ParameterizedTest
  @MethodSource("representativeEnhancedPolicies")
  void renewsSecureChannelWithActiveSession(SecurityPolicy securityPolicy, NodeId certificateTypeId)
      throws Exception {

    assertSecureChannelRenewsWithActiveSession(
        securityPolicy, certificateTypeId, MessageSecurityMode.SignAndEncrypt);
  }

  // ECC Sign renewals must install fresh AEAD keys on the original SecureChannel and keep the
  // active Session usable after renewal.
  @ParameterizedTest
  @MethodSource("representativeEccSignPolicies")
  void renewsSecureChannelWithActiveSessionOverEccSign(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertSecureChannelRenewsWithActiveSession(
        securityPolicy, certificateTypeId, MessageSecurityMode.Sign);
  }

  private static void assertSecureChannelRenewsWithActiveSession(
      SecurityPolicy securityPolicy, NodeId certificateTypeId, MessageSecurityMode securityMode)
      throws Exception {

    List<SecurityKeyset> observedKeysets = new ArrayList<>();
    AtomicReference<CompletableFuture<SecurityKeyset>> postActivationRenewal =
        new AtomicReference<>();

    CertificateGroup clientCertificateGroup =
        certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));
    OpcUaClient client =
        connectClient(
            sharedRenewalServer,
            securityPolicy,
            securityMode,
            clientCertificateGroup,
            b -> b.setChannelLifetime(uint(RENEWAL_TEST_LIFETIME_MILLIS)),
            b ->
                b.setSecurityKeysListener(
                    keyset -> {
                      synchronized (observedKeysets) {
                        observedKeysets.add(keyset);
                        CompletableFuture<SecurityKeyset> waiter = postActivationRenewal.get();
                        if (waiter != null) {
                          waiter.complete(keyset);
                        }
                      }
                    }));

    try {
      Channel initialChannel = activeTcpChannel(client);

      SecurityKeyset initialKeyset;
      SecurityKeyset preRenewalKeyset;
      CompletableFuture<SecurityKeyset> renewalAfterActivation = new CompletableFuture<>();
      synchronized (observedKeysets) {
        assertFalse(
            observedKeysets.isEmpty(),
            "client did not install initial SecureChannel keys during connect");
        initialKeyset = observedKeysets.get(0);
        preRenewalKeyset = observedKeysets.get(observedKeysets.size() - 1);
        postActivationRenewal.set(renewalAfterActivation);
      }

      assertEquals(
          initialKeyset.channelId(),
          preRenewalKeyset.channelId(),
          "expected connect() to stay on the initial SecureChannel, not a replacement channel");

      SecurityKeyset renewedKeyset;
      try {
        renewedKeyset = renewalAfterActivation.get(10, TimeUnit.SECONDS);
      } catch (TimeoutException e) {
        fail("client did not observe SecureChannel renewal with an active Session", e);
        return;
      }

      assertEquals(
          initialKeyset.channelId(),
          renewedKeyset.channelId(),
          "expected renewal on the original SecureChannel, not a replacement channel");
      assertNotEquals(
          preRenewalKeyset.tokenId(),
          renewedKeyset.tokenId(),
          "expected SecureChannel renewal to issue a new security token");

      readWriteTestNode(client, sharedRenewalServer.namespaceIndex());

      assertTrue(
          initialChannel.isActive(),
          "original TCP channel closed before post-renewal read/write completed");
      synchronized (observedKeysets) {
        for (SecurityKeyset keyset : observedKeysets) {
          assertEquals(
              initialKeyset.channelId(),
              keyset.channelId(),
              "SecureChannel was replaced before post-renewal read/write completed");
        }
      }
    } finally {
      disconnectQuietly(client);
    }
  }

  // Reconnection reactivates the existing Session on a new SecureChannel; the ActivateSession
  // signature must be verified against the new channel thumbprint, not the stale channel. After the
  // Part 6 6.8.2 single-use fix the reactivation also exercises EphemeralKey rotation: the client
  // sends the negotiated ECDHPolicyUri again and adopts the fresh receiver key the server returns.
  // The explicit rotation assertions live in rotatesUserTokenEphemeralKeyOnReactivation.
  @ParameterizedTest
  @MethodSource("representativeEnhancedPolicies")
  void reactivatesUsernameSessionOnNewSecureChannel(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertUsernameSessionReactivatesOnNewSecureChannel(
        securityPolicy, certificateTypeId, MessageSecurityMode.SignAndEncrypt);
  }

  // Reconnection over ECC Sign must bind the reactivated Session to the new signed-only channel.
  @ParameterizedTest
  @MethodSource("representativeEccSignPolicies")
  void reactivatesUsernameSessionOnNewSecureChannelOverEccSign(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertUsernameSessionReactivatesOnNewSecureChannel(
        securityPolicy, certificateTypeId, MessageSecurityMode.Sign);
  }

  private static void assertUsernameSessionReactivatesOnNewSecureChannel(
      SecurityPolicy securityPolicy, NodeId certificateTypeId, MessageSecurityMode securityMode)
      throws Exception {

    CountDownLatch sessionActive = new CountDownLatch(2);

    CertificateGroup clientCertificateGroup =
        certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));
    OpcUaClient client =
        createClient(
            sharedStandardServer,
            securityPolicy,
            securityMode,
            new UsernameProvider(USERNAME, PASSWORD),
            clientCertificateGroup,
            b -> {},
            b -> {});
    client.addSessionActivityListener(
        new SessionActivityListener() {
          @Override
          public void onSessionActive(UaSession session) {
            sessionActive.countDown();
          }
        });

    try {
      client.connect();
      closeActiveTcpChannel(client);

      assertTrue(
          sessionActive.await(10, TimeUnit.SECONDS),
          "session did not reactivate after channel drop");
      readWriteTestNode(client, sharedStandardServer.namespaceIndex());
    } finally {
      disconnectQuietly(client);
    }
  }

  // Reactivation must rebind the channel-bound user-token signature to the NEW channel thumbprint
  // and reassociate the SAME Session rather than silently falling back to a fresh CreateSession.
  // The token signature is built inside the deferred request supplier, so it signs over the
  // post-reconnect channel; if the server reconstructed it over the stale channel configuration,
  // the reactivation would be rejected and the client would create a brand-new session (new id).
  @ParameterizedTest
  @MethodSource("representativeEnhancedPolicies")
  void reactivatesX509SessionOnNewSecureChannel(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertX509SessionReactivatesOnNewSecureChannel(
        securityPolicy, certificateTypeId, MessageSecurityMode.SignAndEncrypt);
  }

  // Reconnection over ECC Sign must reassociate the same X509 Session on the new signed-only
  // channel.
  @ParameterizedTest
  @MethodSource("representativeEccSignPolicies")
  void reactivatesX509SessionOnNewSecureChannelOverEccSign(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    assertX509SessionReactivatesOnNewSecureChannel(
        securityPolicy, certificateTypeId, MessageSecurityMode.Sign);
  }

  private static void assertX509SessionReactivatesOnNewSecureChannel(
      SecurityPolicy securityPolicy, NodeId certificateTypeId, MessageSecurityMode securityMode)
      throws Exception {

    CountDownLatch sessionActive = new CountDownLatch(2);

    CertificateGroup clientCertificateGroup =
        certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));

    CertificateMaterial identity = certificate(certificateTypeId, "x509-user", CLIENT_URI);
    OpcUaClient client =
        createClient(
            sharedStandardServer,
            securityPolicy,
            securityMode,
            new X509IdentityProvider(
                identity.certificateChain()[0], identity.keyPair().getPrivate()),
            clientCertificateGroup,
            b -> {},
            b -> {});
    client.addSessionActivityListener(
        new SessionActivityListener() {
          @Override
          public void onSessionActive(UaSession session) {
            sessionActive.countDown();
          }
        });

    try {
      client.connect();

      // Capture the Session id before the channel drop; a true reassociation keeps it stable,
      // whereas a fall-back to a fresh CreateSession would change it. This assertion is the
      // regression guard for the reactivation user-token verification using the new channel.
      NodeId initialSessionId = client.getSession().getSessionId();

      closeActiveTcpChannel(client);

      assertTrue(
          sessionActive.await(10, TimeUnit.SECONDS),
          "session did not reactivate after channel drop");
      readWriteTestNode(client, sharedStandardServer.namespaceIndex());

      assertEquals(
          initialSessionId,
          client.getSession().getSessionId(),
          "expected reactivation to reuse the same Session, but the client fell back to a new"
              + " CreateSession");
    } finally {
      disconnectQuietly(client);
    }
  }

  // Part 6 6.8.2 requires the receiver EphemeralKey to be single-use: a successful ActivateSession
  // must return a fresh key and the server must not reuse the consumed one. This drives a real
  // username session through CreateSession + two ActivateSessions (reconnect forces the second) and
  // asserts the server rotated the receiver key, proving both the request ECDHPolicyUri is honored
  // and a new signed key is returned in the response.
  @Test
  void rotatesUserTokenEphemeralKeyOnReactivation() throws Exception {
    SecurityPolicy securityPolicy = SecurityPolicy.ECC_nistP256_AesGcm;
    NodeId certificateTypeId = NodeIds.EccNistP256ApplicationCertificateType;

    List<ByteString> rotatedReceiverKeys = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch sessionActive = new CountDownLatch(2);

    try (RunningServer running =
        startSecureServer(
            securityPolicy,
            certificateTypeId,
            MessageSecurityMode.SignAndEncrypt,
            b -> {},
            server -> registerEphemeralKeyCapture(server, securityPolicy, rotatedReceiverKeys))) {

      CertificateGroup clientCertificateGroup =
          certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));
      OpcUaClient client =
          createClient(
              running,
              securityPolicy,
              MessageSecurityMode.SignAndEncrypt,
              new UsernameProvider(USERNAME, PASSWORD),
              clientCertificateGroup,
              b -> {},
              b -> {});
      client.addSessionActivityListener(
          new SessionActivityListener() {
            @Override
            public void onSessionActive(UaSession session) {
              sessionActive.countDown();
            }
          });

      try {
        client.connect();
        closeActiveTcpChannel(client);

        assertTrue(
            sessionActive.await(10, TimeUnit.SECONDS),
            "session did not reactivate after channel drop");
        readWriteTestNode(client, running.namespaceIndex());
      } finally {
        disconnectQuietly(client);
      }
    }

    // At least the initial activation plus the reactivation should each have issued a key.
    assertTrue(
        rotatedReceiverKeys.size() >= 2,
        "expected the server to return a fresh EphemeralKey on each activation");
    assertNotEquals(
        rotatedReceiverKeys.get(0),
        rotatedReceiverKeys.get(1),
        "server reused the receiver EphemeralKey across activations");
  }

  private static void registerEphemeralKeyCapture(
      OpcUaServer server, SecurityPolicy tokenPolicy, List<ByteString> capturedKeys) {

    var capturingServiceSet =
        new DelegatingSessionServiceSet(server) {
          @Override
          public ActivateSessionResponse onActivateSession(
              ServiceRequestContext context, ActivateSessionRequest request) throws UaException {

            ActivateSessionResponse response = super.onActivateSession(context, request);

            EnhancedUserTokenAdditionalHeader.decodeResponse(
                    server.getStaticEncodingContext(),
                    response.getResponseHeader().getAdditionalHeader(),
                    tokenPolicy)
                .ifPresent(key -> capturedKeys.add(key.getPublicKey()));

            return response;
          }
        };

    for (EndpointConfig endpoint : server.getConfig().getEndpoints()) {
      server.addServiceSet(endpoint.getPath(), capturingServiceSet);
    }
  }

  // Malformed CreateSession additional-header data must be rejected by the server session layer.
  @Test
  void rejectsMalformedCreateSessionAdditionalHeader() throws Exception {
    SecurityPolicy securityPolicy = SecurityPolicy.ECC_nistP256_AesGcm;
    NodeId certificateTypeId = NodeIds.EccNistP256ApplicationCertificateType;

    CertificateGroup clientCertificateGroup =
        certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));
    OpcUaClient client =
        createClient(
            sharedStandardServer,
            securityPolicy,
            new MalformedHeaderUsernameProvider(),
            clientCertificateGroup,
            b -> {},
            b -> {});

    try {
      UaException exception = assertThrows(UaException.class, client::connect);

      assertEquals(StatusCodes.Bad_DecodingError, exception.getStatusCode().getValue());
    } finally {
      disconnectQuietly(client);
    }
  }

  // Part 4 (7.41) forbids enhanced username-token encryption over a None SecureChannel because the
  // channel cannot negotiate the ephemeral key material required to protect the password.
  @Test
  void rejectsEnhancedUsernameTokenOverNoneChannel() throws Exception {
    SecurityPolicy tokenPolicy = SecurityPolicy.ECC_nistP256_AesGcm;

    try (RunningServer running = startNoneEndpointWithoutCertificate(tokenPolicy)) {
      CertificateGroup clientCertificateGroup =
          certificateGroup(
              certificate(NodeIds.EccNistP256ApplicationCertificateType, "client", CLIENT_URI));
      OpcUaClient client =
          createClient(
              running,
              SecurityPolicy.None,
              new UsernameProvider(USERNAME, PASSWORD),
              clientCertificateGroup,
              b -> {},
              b -> {});

      try {
        UaException exception = assertThrows(UaException.class, client::connect);

        assertEquals(StatusCodes.Bad_SecurityPolicyRejected, exception.getStatusCode().getValue());
      } finally {
        disconnectQuietly(client);
      }
    }
  }

  // The whole point of the channel-bound ActivateSession signature is that the server rejects a
  // clientSignature that does not verify against the enhanced data layout for this SecureChannel. A
  // silently-accepting verifyClientSignature would let a replayed or wrong-key signature activate
  // the session, so a tampered enhanced-policy signature must surface
  // Bad_ApplicationSignatureInvalid.
  @Test
  void serverRejectsTamperedClientSignatureOnEnhancedChannel() throws Exception {
    assertServerRejectsTamperedClientSignature(
        SecurityPolicy.ECC_nistP256_AesGcm, NodeIds.EccNistP256ApplicationCertificateType);
  }

  // The legacy RSA layout flows through the same verifyClientSignature method as the enhanced
  // policies, so it must reject a tampered clientSignature too; this guards against the rework
  // weakening the historical RSA path while only the enhanced path is exercised positively.
  @Test
  void serverRejectsTamperedClientSignatureOnLegacyChannel() throws Exception {
    assertServerRejectsTamperedClientSignature(
        SecurityPolicy.Basic256Sha256, NodeIds.RsaSha256ApplicationCertificateType);
  }

  private static void assertServerRejectsTamperedClientSignature(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    try (RunningServer running =
        startSecureServer(
            securityPolicy,
            certificateTypeId,
            MessageSecurityMode.SignAndEncrypt,
            b -> {},
            EccSessionIntegrationTest::registerTamperedClientSignature)) {

      CertificateGroup clientCertificateGroup =
          certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));
      OpcUaClient client =
          createClient(
              running,
              securityPolicy,
              MessageSecurityMode.SignAndEncrypt,
              AnonymousProvider.INSTANCE,
              clientCertificateGroup,
              b -> {},
              b -> {});

      try {
        UaException exception = assertThrows(UaException.class, client::connect);

        assertEquals(
            StatusCodes.Bad_ApplicationSignatureInvalid, exception.getStatusCode().getValue());
      } finally {
        disconnectQuietly(client);
      }
    }
  }

  // The user-token (X509) signature path must reject a tampered signature too. Because the suite
  // uses a trust-all X509 validator, a regression that stopped verifying the user-token signature
  // would otherwise go unnoticed. A flipped signature byte must surface Bad_IdentityTokenInvalid.
  @Test
  void serverRejectsTamperedUserTokenSignatureOnEnhancedChannel() throws Exception {
    assertServerRejectsTamperedUserTokenSignature(
        SecurityPolicy.ECC_nistP256_AesGcm, NodeIds.EccNistP256ApplicationCertificateType);
  }

  // The legacy RSA user-token signature flows through the same verification gate, so it must also
  // reject a tampered signature; this guards the historical RSA path the enhanced matrix skips.
  @Test
  void serverRejectsTamperedUserTokenSignatureOnLegacyChannel() throws Exception {
    assertServerRejectsTamperedUserTokenSignature(
        SecurityPolicy.Basic256Sha256, NodeIds.RsaSha256ApplicationCertificateType);
  }

  private static void assertServerRejectsTamperedUserTokenSignature(
      SecurityPolicy securityPolicy, NodeId certificateTypeId) throws Exception {

    try (RunningServer running =
        startSecureServer(
            securityPolicy,
            certificateTypeId,
            MessageSecurityMode.SignAndEncrypt,
            b -> {},
            EccSessionIntegrationTest::registerTamperedUserTokenSignature)) {

      CertificateGroup clientCertificateGroup =
          certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));

      CertificateMaterial identity = certificate(certificateTypeId, "x509-user", CLIENT_URI);
      OpcUaClient client =
          createClient(
              running,
              securityPolicy,
              MessageSecurityMode.SignAndEncrypt,
              new X509IdentityProvider(
                  identity.certificateChain()[0], identity.keyPair().getPrivate()),
              clientCertificateGroup,
              b -> {},
              b -> {});

      try {
        UaException exception = assertThrows(UaException.class, client::connect);

        assertEquals(StatusCodes.Bad_IdentityTokenInvalid, exception.getStatusCode().getValue());
      } finally {
        disconnectQuietly(client);
      }
    }
  }

  // Part 4 (6.1.8, Table 101) requires channel-bound inputs for an enhanced user-token signature.
  // A legacy secured channel cannot supply them, so the only advertised certificate policy is
  // unusable. Exhausting the advertised policies must reject the identity before signing.
  @Test
  void rejectsEnhancedX509TokenOverLegacyChannel() throws Exception {
    SecurityPolicy channelPolicy = SecurityPolicy.Basic256Sha256;
    NodeId channelCertificateType = NodeIds.RsaSha256ApplicationCertificateType;
    SecurityPolicy tokenPolicy = SecurityPolicy.ECC_nistP256_AesGcm;

    try (RunningServer running =
        startSecureServer(
            channelPolicy,
            channelCertificateType,
            MessageSecurityMode.SignAndEncrypt,
            certificatePolicy(tokenPolicy),
            b -> {},
            server -> {})) {

      CertificateGroup clientCertificateGroup =
          certificateGroup(certificate(channelCertificateType, "client", CLIENT_URI));

      // The user identity certificate matches the enhanced token policy's key type.
      CertificateMaterial identity =
          certificate(NodeIds.EccNistP256ApplicationCertificateType, "x509-user", CLIENT_URI);
      OpcUaClient client =
          createClient(
              running,
              channelPolicy,
              MessageSecurityMode.SignAndEncrypt,
              new X509IdentityProvider(
                  identity.certificateChain()[0], identity.keyPair().getPrivate()),
              clientCertificateGroup,
              b -> {},
              b -> {});

      try {
        UaException exception = assertThrows(UaException.class, client::connect);

        assertEquals(StatusCodes.Bad_IdentityTokenRejected, exception.getStatusCode().getValue());
      } finally {
        disconnectQuietly(client);
      }
    }
  }

  // The client side of the binding is symmetric: a CreateSession serverSignature that does not
  // verify against the enhanced data layout (here, the same bytes with one flipped) must fail the
  // session FSM rather than letting the client trust a substituted server identity.
  @Test
  void clientRejectsTamperedServerSignatureOnEnhancedChannel() throws Exception {
    SecurityPolicy securityPolicy = SecurityPolicy.ECC_nistP256_AesGcm;
    NodeId certificateTypeId = NodeIds.EccNistP256ApplicationCertificateType;

    try (RunningServer running =
        startSecureServer(
            securityPolicy,
            certificateTypeId,
            MessageSecurityMode.SignAndEncrypt,
            b -> {},
            EccSessionIntegrationTest::registerTamperedServerSignature)) {

      CertificateGroup clientCertificateGroup =
          certificateGroup(certificate(certificateTypeId, "client", CLIENT_URI));
      OpcUaClient client =
          createClient(
              running,
              securityPolicy,
              MessageSecurityMode.SignAndEncrypt,
              AnonymousProvider.INSTANCE,
              clientCertificateGroup,
              b -> {},
              b -> {});

      try {
        UaException exception = assertThrows(UaException.class, client::connect);

        assertEquals(StatusCodes.Bad_SecurityChecksFailed, exception.getStatusCode().getValue());
      } finally {
        disconnectQuietly(client);
      }
    }
  }

  private static void registerTamperedClientSignature(OpcUaServer server) {
    var tamperingServiceSet =
        new DelegatingSessionServiceSet(server) {
          @Override
          public ActivateSessionResponse onActivateSession(
              ServiceRequestContext context, ActivateSessionRequest request) throws UaException {

            ActivateSessionRequest tampered =
                new ActivateSessionRequest(
                    request.getRequestHeader(),
                    tamper(request.getClientSignature()),
                    request.getClientSoftwareCertificates(),
                    request.getLocaleIds(),
                    request.getUserIdentityToken(),
                    request.getUserTokenSignature());

            return super.onActivateSession(context, tampered);
          }
        };

    for (EndpointConfig endpoint : server.getConfig().getEndpoints()) {
      server.addServiceSet(endpoint.getPath(), tamperingServiceSet);
    }
  }

  private static void registerTamperedUserTokenSignature(OpcUaServer server) {
    var tamperingServiceSet =
        new DelegatingSessionServiceSet(server) {
          @Override
          public ActivateSessionResponse onActivateSession(
              ServiceRequestContext context, ActivateSessionRequest request) throws UaException {

            ActivateSessionRequest tampered =
                new ActivateSessionRequest(
                    request.getRequestHeader(),
                    request.getClientSignature(),
                    request.getClientSoftwareCertificates(),
                    request.getLocaleIds(),
                    request.getUserIdentityToken(),
                    tamper(request.getUserTokenSignature()));

            return super.onActivateSession(context, tampered);
          }
        };

    for (EndpointConfig endpoint : server.getConfig().getEndpoints()) {
      server.addServiceSet(endpoint.getPath(), tamperingServiceSet);
    }
  }

  private static void registerTamperedServerSignature(OpcUaServer server) {
    var tamperingServiceSet =
        new DelegatingSessionServiceSet(server) {
          @Override
          public CreateSessionResponse onCreateSession(
              ServiceRequestContext context, CreateSessionRequest request) throws UaException {

            CreateSessionResponse response = super.onCreateSession(context, request);

            return new CreateSessionResponse(
                response.getResponseHeader(),
                response.getSessionId(),
                response.getAuthenticationToken(),
                response.getRevisedSessionTimeout(),
                response.getServerNonce(),
                response.getServerCertificate(),
                response.getServerEndpoints(),
                response.getServerSoftwareCertificates(),
                tamper(response.getServerSignature()),
                response.getMaxRequestMessageSize());
          }
        };

    for (EndpointConfig endpoint : server.getConfig().getEndpoints()) {
      server.addServiceSet(endpoint.getPath(), tamperingServiceSet);
    }
  }

  // Flip the last signature byte, preserving the algorithm and length so verification fails on the
  // cryptographic check rather than on a length or layout guard.
  private static SignatureData tamper(SignatureData signature) {
    byte[] bytes = signature.getSignature().bytesOrEmpty().clone();
    if (bytes.length == 0) {
      throw new IllegalStateException("expected a non-empty signature to tamper");
    }
    bytes[bytes.length - 1] ^= (byte) 0xFF;

    return new SignatureData(signature.getAlgorithm(), ByteString.of(bytes));
  }

  private static OpcUaClient connectClient(
      RunningServer running,
      SecurityPolicy securityPolicy,
      IdentityProvider identityProvider,
      CertificateGroup clientCertificateGroup,
      java.util.function.Consumer<OpcTcpClientTransportConfigBuilder> configureTransport)
      throws UaException {

    return connectClient(
        running,
        securityPolicy,
        defaultSecurityMode(securityPolicy),
        identityProvider,
        clientCertificateGroup,
        configureTransport);
  }

  private static OpcUaClient connectClient(
      RunningServer running,
      SecurityPolicy securityPolicy,
      MessageSecurityMode securityMode,
      IdentityProvider identityProvider,
      CertificateGroup clientCertificateGroup,
      java.util.function.Consumer<OpcTcpClientTransportConfigBuilder> configureTransport)
      throws UaException {

    OpcUaClient client =
        createClient(
            running,
            securityPolicy,
            securityMode,
            identityProvider,
            clientCertificateGroup,
            configureTransport,
            b -> {});
    client.connect();

    return client;
  }

  private static OpcUaClient connectClient(
      RunningServer running,
      SecurityPolicy securityPolicy,
      CertificateGroup clientCertificateGroup,
      java.util.function.Consumer<OpcTcpClientTransportConfigBuilder> configureTransport,
      java.util.function.Consumer<OpcUaClientConfigBuilder> configureClient)
      throws UaException {

    return connectClient(
        running,
        securityPolicy,
        defaultSecurityMode(securityPolicy),
        clientCertificateGroup,
        configureTransport,
        configureClient);
  }

  private static OpcUaClient connectClient(
      RunningServer running,
      SecurityPolicy securityPolicy,
      MessageSecurityMode securityMode,
      CertificateGroup clientCertificateGroup,
      java.util.function.Consumer<OpcTcpClientTransportConfigBuilder> configureTransport,
      java.util.function.Consumer<OpcUaClientConfigBuilder> configureClient)
      throws UaException {

    OpcUaClient client =
        createClient(
            running,
            securityPolicy,
            securityMode,
            AnonymousProvider.INSTANCE,
            clientCertificateGroup,
            configureTransport,
            configureClient);
    client.connect();

    return client;
  }

  private static OpcUaClient createClient(
      RunningServer running,
      SecurityPolicy securityPolicy,
      IdentityProvider identityProvider,
      CertificateGroup clientCertificateGroup,
      java.util.function.Consumer<OpcTcpClientTransportConfigBuilder> configureTransport,
      java.util.function.Consumer<OpcUaClientConfigBuilder> configureClient)
      throws UaException {

    return createClient(
        running,
        securityPolicy,
        defaultSecurityMode(securityPolicy),
        identityProvider,
        clientCertificateGroup,
        configureTransport,
        configureClient);
  }

  private static OpcUaClient createClient(
      RunningServer running,
      SecurityPolicy securityPolicy,
      MessageSecurityMode securityMode,
      IdentityProvider identityProvider,
      CertificateGroup clientCertificateGroup,
      java.util.function.Consumer<OpcTcpClientTransportConfigBuilder> configureTransport,
      java.util.function.Consumer<OpcUaClientConfigBuilder> configureClient)
      throws UaException {

    return OpcUaClient.create(
        running.endpointUrl(),
        endpoints ->
            endpoints.stream()
                .filter(e -> securityPolicy.getUri().equals(e.getSecurityPolicyUri()))
                .filter(e -> e.getSecurityMode() == securityMode)
                .filter(
                    e -> {
                      String endpointUrl = e.getEndpointUrl();
                      return endpointUrl == null || !endpointUrl.endsWith("/discovery");
                    })
                .findFirst(),
        configureTransport,
        b -> {
          b.setApplicationName(LocalizedText.english("Eclipse Milo enhanced-policy test client"))
              .setApplicationUri(CLIENT_URI)
              .setRequestTimeout(uint(5_000))
              .setCertificateGroup(clientCertificateGroup)
              .setIdentityProvider(identityProvider);

          configureClient.accept(b);
        });
  }

  private static MessageSecurityMode defaultSecurityMode(SecurityPolicy securityPolicy) {
    return securityPolicy == SecurityPolicy.None
        ? MessageSecurityMode.None
        : MessageSecurityMode.SignAndEncrypt;
  }

  private static RunningServer startSecureServer(
      SecurityPolicy securityPolicy,
      NodeId certificateTypeId,
      java.util.function.Consumer<OpcTcpServerTransportConfigBuilder> configureTransport)
      throws Exception {

    return startSecureServer(
        securityPolicy, certificateTypeId, MessageSecurityMode.SignAndEncrypt, configureTransport);
  }

  private static RunningServer startSecureServer(
      SecurityPolicy securityPolicy,
      NodeId certificateTypeId,
      MessageSecurityMode securityMode,
      java.util.function.Consumer<OpcTcpServerTransportConfigBuilder> configureTransport)
      throws Exception {

    return startSecureServer(
        securityPolicy, certificateTypeId, securityMode, configureTransport, server -> {});
  }

  private static RunningServer startSecureServer(
      SecurityPolicy securityPolicy,
      NodeId certificateTypeId,
      MessageSecurityMode securityMode,
      java.util.function.Consumer<OpcTcpServerTransportConfigBuilder> configureTransport,
      java.util.function.Consumer<OpcUaServer> configureServer)
      throws Exception {

    return startSecureServer(
        securityPolicy,
        certificateTypeId,
        securityMode,
        certificatePolicy(securityPolicy),
        configureTransport,
        configureServer);
  }

  private static EndpointConfig secureEndpoint(
      int port,
      SecurityPolicy securityPolicy,
      NodeId certificateTypeId,
      MessageSecurityMode securityMode,
      UserTokenPolicy certificateTokenPolicy) {
    return EndpointConfig.newBuilder()
        .setBindAddress("localhost")
        .setHostname("localhost")
        .setBindPort(port)
        .setPath("/ecc")
        .setEndpointCertificateConfig(
            EndpointCertificateConfig.newBuilder().setCertificateTypeId(certificateTypeId).build())
        .setSecurityPolicy(securityPolicy)
        .setSecurityMode(securityMode)
        .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
        .addTokenPolicies(anonymousPolicy(), usernamePolicy(securityPolicy), certificateTokenPolicy)
        .build();
  }

  private static EndpointConfig discoveryEndpoint(int port) {
    return EndpointConfig.newBuilder()
        .setBindAddress("localhost")
        .setHostname("localhost")
        .setBindPort(port)
        .setPath("/ecc/discovery")
        .setSecurityPolicy(SecurityPolicy.None)
        .setSecurityMode(MessageSecurityMode.None)
        .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
        .addTokenPolicy(anonymousPolicy())
        .build();
  }

  private static RunningServer startSecureServer(
      SecurityPolicy securityPolicy,
      NodeId certificateTypeId,
      MessageSecurityMode securityMode,
      UserTokenPolicy certificateTokenPolicy,
      java.util.function.Consumer<OpcTcpServerTransportConfigBuilder> configureTransport,
      java.util.function.Consumer<OpcUaServer> configureServer)
      throws Exception {

    int port = freePort();
    CertificateMaterial serverCertificate = certificate(certificateTypeId, "server", SERVER_URI);
    CertificateManager certificateManager = certificateManager(serverCertificate);
    EndpointConfig secureEndpoint =
        secureEndpoint(
            port, securityPolicy, certificateTypeId, securityMode, certificateTokenPolicy);
    EndpointConfig discoveryEndpoint = discoveryEndpoint(port);

    Set<EndpointConfig> endpoints = new LinkedHashSet<>();
    endpoints.add(secureEndpoint);
    endpoints.add(discoveryEndpoint);

    return startServer(endpoints, certificateManager, configureTransport, configureServer);
  }

  private static RunningServer startNoneEndpointWithoutCertificate(SecurityPolicy tokenPolicy)
      throws Exception {

    int port = freePort();
    CertificateManager certificateManager =
        certificateManager(
            certificate(
                NodeIds.EccNistP256ApplicationCertificateType, "unused-server", SERVER_URI));
    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setBindAddress("localhost")
            .setHostname("localhost")
            .setBindPort(port)
            .setPath("/ecc")
            .setSecurityPolicy(SecurityPolicy.None)
            .setSecurityMode(MessageSecurityMode.None)
            .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
            .addTokenPolicy(usernamePolicy(tokenPolicy))
            .build();

    return startServer(Set.of(endpoint), certificateManager, b -> {});
  }

  private static RunningServer startServer(
      Set<EndpointConfig> endpoints,
      CertificateManager certificateManager,
      java.util.function.Consumer<OpcTcpServerTransportConfigBuilder> configureTransport)
      throws Exception {

    return startServer(endpoints, certificateManager, configureTransport, server -> {});
  }

  private static RunningServer startServer(
      Set<EndpointConfig> endpoints,
      CertificateManager certificateManager,
      java.util.function.Consumer<OpcTcpServerTransportConfigBuilder> configureTransport,
      java.util.function.Consumer<OpcUaServer> configureServer)
      throws Exception {

    OpcUaServerConfig config =
        OpcUaServerConfig.builder()
            .setApplicationUri(SERVER_URI)
            .setApplicationName(LocalizedText.english("Eclipse Milo enhanced-policy test server"))
            .setProductUri("urn:eclipse:milo:ecc-session-test")
            .setEndpoints(endpoints)
            .setCertificateManager(certificateManager)
            .setIdentityValidator(
                new CompositeValidator(
                    AnonymousIdentityValidator.INSTANCE,
                    new UsernameIdentityValidator(
                        auth ->
                            USERNAME.equals(auth.getUsername())
                                && PASSWORD.equals(auth.getPassword())),
                    // Trust any client identity certificate: this suite exercises the user-token
                    // signature handshake, not the trust decision (covered by
                    // X509IdentityProviderTest).
                    new X509IdentityValidator(certificate -> true)))
            .build();

    OpcTcpServerTransportConfigBuilder transportBuilder = OpcTcpServerTransportConfig.newBuilder();
    configureTransport.accept(transportBuilder);
    OpcTcpServerTransportConfig transportConfig = transportBuilder.build();
    OpcUaServer server =
        new OpcUaServer(
            config,
            transportProfile -> {
              if (transportProfile == TransportProfile.TCP_UASC_UABINARY) {
                return new OpcTcpServerTransport(transportConfig);
              } else {
                throw new IllegalArgumentException(
                    "unexpected transport profile: " + transportProfile);
              }
            });

    TestNamespace namespace = new TestNamespace(server);
    namespace.startup();
    configureServer.accept(server);
    server.startup().get();

    String endpointUrl =
        endpoints.stream()
            .filter(endpoint -> !endpoint.getEndpointUrl().endsWith("/discovery"))
            .findFirst()
            .orElseThrow()
            .getEndpointUrl();

    return new RunningServer(
        server, namespace, endpointUrl, namespace.getNamespaceIndex().intValue());
  }

  private static void readWriteTestNode(OpcUaClient client, int namespaceIndex) throws UaException {
    UaVariableNode testNode =
        (UaVariableNode) client.getAddressSpace().getNode(new NodeId(namespaceIndex, "TestInt32"));

    synchronized (READ_WRITE_LOCK) {
      Number before =
          Objects.requireNonNull(
              assertInstanceOf(Integer.class, testNode.readValue().value().value()));
      int after = before.intValue() + 1;

      testNode.writeValue(new Variant(after));

      assertEquals(after, testNode.readValue().value().value());
    }
  }

  private static CertificateManager certificateManager(CertificateMaterial... certificates) {
    return new DefaultCertificateManager(certificateGroup(certificates));
  }

  private static CertificateGroup certificateGroup(CertificateMaterial... certificates) {
    return new TestCertificateGroup(List.of(certificates));
  }

  private static synchronized CertificateMaterial certificate(
      NodeId certificateTypeId, String commonName, String applicationUri) throws Exception {

    CertificateKey key = new CertificateKey(certificateTypeId, commonName, applicationUri);
    CertificateMaterial existing = CERTIFICATES.get(key);
    if (existing != null) {
      return existing;
    }

    KeyPair keyPair;
    if (NodeIds.EccNistP256ApplicationCertificateType.equals(certificateTypeId)) {
      keyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
    } else if (NodeIds.EccNistP384ApplicationCertificateType.equals(certificateTypeId)) {
      keyPair = SelfSignedCertificateGenerator.generateNistP384KeyPair();
    } else if (NodeIds.EccBrainpoolP256r1ApplicationCertificateType.equals(certificateTypeId)) {
      keyPair = SelfSignedCertificateGenerator.generateBrainpoolP256r1KeyPair();
    } else if (NodeIds.EccBrainpoolP384r1ApplicationCertificateType.equals(certificateTypeId)) {
      keyPair = SelfSignedCertificateGenerator.generateBrainpoolP384r1KeyPair();
    } else if (NodeIds.EccCurve25519ApplicationCertificateType.equals(certificateTypeId)) {
      keyPair = SelfSignedCertificateGenerator.generateEd25519KeyPair();
    } else if (NodeIds.EccCurve448ApplicationCertificateType.equals(certificateTypeId)) {
      keyPair = SelfSignedCertificateGenerator.generateEd448KeyPair();
    } else if (NodeIds.RsaSha256ApplicationCertificateType.equals(certificateTypeId)) {
      keyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    } else {
      throw new IllegalArgumentException("certificateTypeId: " + certificateTypeId);
    }

    X509Certificate certificate =
        certificateBuilder(certificateTypeId, keyPair)
            .setCommonName(commonName)
            .setOrganization("Eclipse Milo")
            .setApplicationUri(applicationUri)
            .addDnsName("localhost")
            .build();

    CertificateMaterial created =
        new CertificateMaterial(certificateTypeId, keyPair, new X509Certificate[] {certificate});
    CERTIFICATES.put(key, created);

    return created;
  }

  private static UserTokenPolicy anonymousPolicy() {
    return new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null);
  }

  private static UserTokenPolicy usernamePolicy(SecurityPolicy securityPolicy) {
    return new UserTokenPolicy(
        "username", UserTokenType.UserName, null, null, securityPolicy.getUri());
  }

  private static UserTokenPolicy certificatePolicy(SecurityPolicy securityPolicy) {
    return new UserTokenPolicy(
        "certificate", UserTokenType.Certificate, null, null, securityPolicy.getUri());
  }

  private static SelfSignedCertificateBuilder certificateBuilder(
      NodeId certificateTypeId, KeyPair keyPair) {

    if (NodeIds.RsaSha256ApplicationCertificateType.equals(certificateTypeId)) {
      return new SelfSignedCertificateBuilder(keyPair);
    } else {
      return SelfSignedCertificateBuilder.forEccApplicationCertificate(keyPair);
    }
  }

  private record PolicySpec(SecurityPolicy policy, NodeId certificateTypeId) {}

  private static final List<PolicySpec> ALL_ECC_POLICIES =
      List.of(
          new PolicySpec(
              SecurityPolicy.ECC_nistP256_AesGcm, NodeIds.EccNistP256ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_nistP256_ChaChaPoly,
              NodeIds.EccNistP256ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_nistP384_AesGcm, NodeIds.EccNistP384ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_nistP384_ChaChaPoly,
              NodeIds.EccNistP384ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_brainpoolP256r1_AesGcm,
              NodeIds.EccBrainpoolP256r1ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_brainpoolP256r1_ChaChaPoly,
              NodeIds.EccBrainpoolP256r1ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_curve25519_AesGcm,
              NodeIds.EccCurve25519ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_curve25519_ChaChaPoly,
              NodeIds.EccCurve25519ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_curve448_AesGcm, NodeIds.EccCurve448ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_curve448_ChaChaPoly,
              NodeIds.EccCurve448ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_brainpoolP384r1_AesGcm,
              NodeIds.EccBrainpoolP384r1ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.ECC_brainpoolP384r1_ChaChaPoly,
              NodeIds.EccBrainpoolP384r1ApplicationCertificateType));

  private static final List<PolicySpec> ALL_RSA_DH_POLICIES =
      List.of(
          new PolicySpec(SecurityPolicy.RSA_DH_AesGcm, NodeIds.RsaSha256ApplicationCertificateType),
          new PolicySpec(
              SecurityPolicy.RSA_DH_ChaChaPoly, NodeIds.RsaSha256ApplicationCertificateType));

  private static final List<PolicySpec> ALL_ENHANCED_POLICIES =
      Stream.concat(ALL_ECC_POLICIES.stream(), ALL_RSA_DH_POLICIES.stream()).toList();

  // The full matrix pairs each executable enhanced policy with the application certificate type
  // that should be selected for both endpoint advertisement and client identity selection.
  private static Stream<Arguments> currentEnhancedPolicies() {
    return ALL_ENHANCED_POLICIES.stream()
        .map(spec -> Arguments.of(spec.policy(), spec.certificateTypeId()));
  }

  // Representative covering set across every key-agreement family, curve family, and AEAD cipher.
  private static Stream<Arguments> representativeEnhancedPolicies() {
    return Stream.of(
        Arguments.of(
            SecurityPolicy.ECC_nistP256_AesGcm, NodeIds.EccNistP256ApplicationCertificateType),
        Arguments.of(
            SecurityPolicy.ECC_brainpoolP256r1_ChaChaPoly,
            NodeIds.EccBrainpoolP256r1ApplicationCertificateType),
        Arguments.of(
            SecurityPolicy.ECC_curve25519_ChaChaPoly,
            NodeIds.EccCurve25519ApplicationCertificateType),
        Arguments.of(SecurityPolicy.RSA_DH_AesGcm, NodeIds.RsaSha256ApplicationCertificateType));
  }

  // Representative covering set for tag-only AEAD Sign mode across both ciphers and signature
  // types.
  private static Stream<Arguments> representativeEccSignPolicies() {
    return Stream.of(
        Arguments.of(
            SecurityPolicy.ECC_nistP256_AesGcm, NodeIds.EccNistP256ApplicationCertificateType),
        Arguments.of(
            SecurityPolicy.ECC_curve25519_ChaChaPoly,
            NodeIds.EccCurve25519ApplicationCertificateType));
  }

  private static int freePort() throws Exception {
    return TestPortAllocator.allocatePort();
  }

  private static void disconnectQuietly(OpcUaClient client) {
    try {
      client.disconnectAsync().get(2, TimeUnit.SECONDS);
    } catch (Exception ignored) {
      // Best-effort cleanup; the test failure, if any, is already being reported.
    }
  }

  private static Channel activeTcpChannel(OpcUaClient client) throws Exception {
    OpcTcpClientTransport transport = (OpcTcpClientTransport) client.getTransport();
    return transport.getChannelFsm().getChannel().get(5, TimeUnit.SECONDS);
  }

  private static void closeActiveTcpChannel(OpcUaClient client) throws Exception {
    activeTcpChannel(client).close().sync();
  }

  private record RunningServer(
      OpcUaServer server, TestNamespace namespace, String endpointUrl, int namespaceIndex)
      implements AutoCloseable {

    @Override
    public void close() throws Exception {
      namespace.shutdown();
      server.shutdown().get(2, TimeUnit.SECONDS);
    }
  }

  private record CertificateMaterial(
      NodeId certificateTypeId, KeyPair keyPair, X509Certificate[] certificateChain) {}

  private record CertificateKey(
      NodeId certificateTypeId, String commonName, String applicationUri) {}

  private record TestCertificateGroup(Map<NodeId, CertificateMaterial> certificates)
      implements CertificateGroup {

    private TestCertificateGroup(List<CertificateMaterial> certificates) {
      this(toCertificateMap(certificates));
    }

    private static Map<NodeId, CertificateMaterial> toCertificateMap(
        List<CertificateMaterial> certificates) {

      Map<NodeId, CertificateMaterial> certificateMap =
          certificates.stream()
              .collect(
                  Collectors.toMap(
                      CertificateMaterial::certificateTypeId,
                      Function.identity(),
                      (left, right) -> right,
                      LinkedHashMap::new));

      return Collections.unmodifiableMap(certificateMap);
    }

    @Override
    public List<NodeId> getSupportedCertificateTypeIds() {
      return List.copyOf(certificates.keySet());
    }

    @Override
    public TrustListManager getTrustListManager() {
      throw new UnsupportedOperationException();
    }

    @Override
    public CertificateQuarantine getCertificateQuarantine() {
      throw new UnsupportedOperationException();
    }

    @Override
    public List<Entry> getCertificateEntries() {
      return certificates.values().stream()
          .map(
              certificate ->
                  new CertificateGroup.Entry(
                      certificate.certificateTypeId(), certificate.certificateChain()))
          .toList();
    }

    @Override
    public boolean hasCertificate(NodeId certificateTypeId) {
      return certificates.containsKey(certificateTypeId);
    }

    @Override
    public Optional<KeyPair> getKeyPair(NodeId certificateTypeId) {
      return Optional.ofNullable(certificates.get(certificateTypeId))
          .map(CertificateMaterial::keyPair);
    }

    @Override
    public Optional<X509Certificate[]> getCertificateChain(NodeId certificateTypeId) {
      return Optional.ofNullable(certificates.get(certificateTypeId))
          .map(CertificateMaterial::certificateChain)
          .map(X509Certificate[]::clone);
    }

    @Override
    public void updateCertificate(
        NodeId certificateTypeId, KeyPair keyPair, X509Certificate[] certificateChain) {
      throw new UnsupportedOperationException();
    }

    @Override
    public CertificateValidator getCertificateValidator() {
      return new CertificateValidator.InsecureCertificateValidator();
    }
  }

  // Sends a structurally valid AdditionalParametersType whose ECDHPolicyUri is the wrong Variant
  // type. This is the malformed payload the server must reject with Bad_DecodingError rather than a
  // header it should tolerantly ignore (Part 4): an undecodable or unrecognized header is treated
  // as
  // "no negotiation requested", so only a decoded AdditionalParametersType with a malformed
  // parameter exercises the decode-error branch.
  private static final class MalformedHeaderUsernameProvider extends UsernameProvider {

    private MalformedHeaderUsernameProvider() {
      super(USERNAME, PASSWORD);
    }

    @Override
    public ExtensionObject getCreateSessionAdditionalHeader(
        EncodingContext context, EndpointDescription endpoint) {

      AdditionalParametersType parameters =
          new AdditionalParametersType(
              new KeyValuePair[] {
                new KeyValuePair(
                    new QualifiedName(0, EccEncryptedSecret.ECDH_POLICY_URI_PARAMETER),
                    Variant.ofInt32(0))
              });

      return ExtensionObject.encode(context, parameters);
    }
  }
}
