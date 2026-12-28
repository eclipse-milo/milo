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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.SecureChannel;
import org.eclipse.milo.opcua.stack.core.channel.ServerSecureChannel;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.CertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.TrustListManager;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SignatureData;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransportFactory;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies bounds on client-supplied fields retained by {@link SessionManager} during CreateSession
 * and ActivateSession.
 */
class SessionManagerInputLimitsTest {

  private static final String ENDPOINT_URL = "opc.tcp://localhost:4840/test";
  private static final NodeId CERT_GROUP = new NodeId(2, "test-group");
  private static final UserTokenPolicy ANONYMOUS_POLICY =
      new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null);

  private static final OpcServerTransportFactory NO_OP_TRANSPORTS =
      transportProfile ->
          new OpcServerTransport() {
            @Override
            public void bind(
                ServerApplicationContext applicationContext, InetSocketAddress bindAddress) {}

            @Override
            public void unbind() {}
          };

  private static KeyPair serverKeyPair;
  private static X509Certificate serverCertificate;
  private static X509Certificate clientCertificate;
  private static ByteString clientCertificateBytes;

  private static OpcUaServer server;
  private static SessionManager sessions;
  private static EndpointDescription noneEndpoint;
  private static EndpointDescription securedEndpoint;

  @BeforeAll
  static void setUpSharedServer() throws Exception {
    serverKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    serverCertificate =
        new SelfSignedCertificateBuilder(serverKeyPair)
            .setApplicationUri("urn:test:server")
            .build();

    KeyPair clientKeyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    clientCertificate =
        new SelfSignedCertificateBuilder(clientKeyPair)
            .setApplicationUri("urn:test:client")
            .build();
    clientCertificateBytes = ByteString.of(clientCertificate.getEncoded());

    CertificateGroup group =
        new CertificateGroup() {
          @Override
          public List<NodeId> getSupportedCertificateTypeIds() {
            return List.of(NodeIds.RsaSha256ApplicationCertificateType);
          }

          @Override
          public boolean hasCertificate(NodeId certificateTypeId) {
            return NodeIds.RsaSha256ApplicationCertificateType.equals(certificateTypeId);
          }

          @Override
          public List<Entry> getCertificateEntries() {
            return List.of(
                new Entry(
                    NodeIds.RsaSha256ApplicationCertificateType,
                    new X509Certificate[] {serverCertificate}));
          }

          @Override
          public Optional<KeyPair> getKeyPair(NodeId certificateTypeId) {
            return hasCertificate(certificateTypeId)
                ? Optional.of(serverKeyPair)
                : Optional.empty();
          }

          @Override
          public Optional<X509Certificate[]> getCertificateChain(NodeId certificateTypeId) {
            return hasCertificate(certificateTypeId)
                ? Optional.of(new X509Certificate[] {serverCertificate})
                : Optional.empty();
          }

          @Override
          public CertificateValidator getCertificateValidator() {
            return new CertificateValidator.InsecureCertificateValidator();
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
          public void updateCertificate(
              NodeId certificateTypeId, KeyPair keyPair, X509Certificate[] certificateChain) {
            throw new UnsupportedOperationException();
          }
        };

    var certificateManager = new DefaultCertificateManager();
    certificateManager.addCertificateGroup(CERT_GROUP, group);

    EndpointConfig noneConfig =
        EndpointConfig.newBuilder()
            .setBindAddress("localhost")
            .setBindPort(4840)
            .setHostname("localhost")
            .setPath("/test")
            .setSecurityPolicy(SecurityPolicy.None)
            .setSecurityMode(MessageSecurityMode.None)
            .addTokenPolicy(ANONYMOUS_POLICY)
            .build();

    EndpointConfig securedConfig =
        EndpointConfig.newBuilder()
            .setBindAddress("localhost")
            .setBindPort(4840)
            .setHostname("localhost")
            .setPath("/test")
            .setSecurityPolicy(SecurityPolicy.Basic256Sha256)
            .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
            .setEndpointCertificateConfig(
                EndpointCertificateConfig.newBuilder().setCertificateGroupId(CERT_GROUP).build())
            .addTokenPolicy(ANONYMOUS_POLICY)
            .build();

    OpcUaServerConfig config =
        OpcUaServerConfig.builder()
            .setApplicationUri("urn:test:server")
            .setProductUri("urn:test:product")
            .setCertificateManager(certificateManager)
            .setEndpoints(new LinkedHashSet<>(List.of(noneConfig, securedConfig)))
            .build();

    server = new OpcUaServer(config, NO_OP_TRANSPORTS);
    sessions = server.getSessionManager();

    noneEndpoint =
        server.getApplicationContext().getEndpointDescriptions().stream()
            .filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri()))
            .findFirst()
            .orElseThrow();
    securedEndpoint =
        server.getApplicationContext().getEndpointDescriptions().stream()
            .filter(e -> SecurityPolicy.Basic256Sha256.getUri().equals(e.getSecurityPolicyUri()))
            .findFirst()
            .orElseThrow();
  }

  @AfterAll
  static void tearDownSharedServer() {
    if (sessions != null) {
      sessions.shutdown();
    }
  }

  @AfterEach
  void closeSessions() {
    sessions.getAllSessions().forEach(s -> s.close(true));
  }

  // Part 4 §5.7.2.2 specifies clientNonce length as 32 to 128 bytes inclusive; nonces longer than
  // 128 bytes must be rejected with Bad_NonceInvalid on both unsecured and secured channels before
  // allocating a Session.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void createSessionRejectsClientNonceAbove128Bytes(boolean secured) throws Exception {
    ServiceRequestContext context = secured ? securedContext(1L) : noneContext(1L);
    ByteString clientCert = secured ? clientCertificateBytes : ByteString.NULL_VALUE;

    CreateSessionRequest maxValid =
        createSessionRequest(
            defaultClientDescription(),
            null,
            ENDPOINT_URL,
            "valid-nonce-session",
            NonceUtil.generateNonce(128),
            clientCert);
    CreateSessionResponse created = sessions.createSession(context, maxValid);
    assertEquals(1, sessions.getAllSessions().size());
    sessions.getAllSessions().forEach(s -> s.close(true));

    CreateSessionRequest oversized =
        createSessionRequest(
            defaultClientDescription(),
            null,
            ENDPOINT_URL,
            "oversized-nonce-session",
            NonceUtil.generateNonce(129),
            clientCert);
    UaException exception =
        assertThrows(UaException.class, () -> sessions.createSession(context, oversized));

    assertEquals(StatusCodes.Bad_NonceInvalid, exception.getStatusCode().value());
    assertTrue(
        sessions.getAllSessions().isEmpty(),
        "rejected CreateSession must not create or retain a Session (created="
            + created.getSessionId()
            + ")");
  }

  // CreateSession must bound client-supplied strings before retaining them on a Session while
  // still accepting values right at each field's limit.
  @ParameterizedTest(name = "{0}")
  @MethodSource("stringLimitCases")
  void createSessionRejectsOversizedRetainedStrings(
      String fieldName, int maxLength, Function<String, CreateSessionRequest> requestFactory)
      throws Exception {

    ServiceRequestContext context = noneContext(1L);

    CreateSessionRequest atLimit = requestFactory.apply("a".repeat(maxLength));
    sessions.createSession(context, atLimit);
    assertEquals(1, sessions.getAllSessions().size(), fieldName + " at limit should succeed");
    sessions.getAllSessions().forEach(s -> s.close(true));

    CreateSessionRequest overLimit = requestFactory.apply("a".repeat(maxLength + 1));
    UaException exception =
        assertThrows(UaException.class, () -> sessions.createSession(context, overLimit));

    assertEquals(
        StatusCodes.Bad_InvalidArgument,
        exception.getStatusCode().value(),
        fieldName + " exceeding limit should fail with Bad_InvalidArgument");
    assertTrue(
        sessions.getAllSessions().isEmpty(),
        fieldName + " rejection must not create or retain a Session");
  }

  // Client ApplicationDescription.discoveryUrls is not used for client sessions and must not be
  // retained on the Session's stored ApplicationDescription.
  @Test
  void createSessionDoesNotRetainClientDiscoveryUrls() throws Exception {
    String[] discoveryUrls = new String[64];
    Arrays.fill(discoveryUrls, "opc.tcp://client.example.org:4840/discovery");

    ApplicationDescription clientDescription =
        new ApplicationDescription(
            "urn:test:client",
            "urn:test:client-product",
            new LocalizedText("en-US", "test client"),
            ApplicationType.Client,
            "urn:test:gateway",
            "urn:test:profile",
            discoveryUrls);

    CreateSessionRequest request =
        createSessionRequest(
            clientDescription,
            "urn:test:server",
            ENDPOINT_URL,
            "discovery-urls-session",
            NonceUtil.generateNonce(32),
            ByteString.NULL_VALUE);

    sessions.createSession(noneContext(1L), request);

    Session session = sessions.getAllSessions().get(0);
    ApplicationDescription stored = session.getClientDescription();

    assertNull(stored.getDiscoveryUrls(), "discoveryUrls must not be retained on Session");
    assertEquals("urn:test:client", stored.getApplicationUri());
    assertEquals("urn:test:client-product", stored.getProductUri());
    assertEquals(new LocalizedText("en-US", "test client"), stored.getApplicationName());
    assertEquals(ApplicationType.Client, stored.getApplicationType());
    assertEquals("urn:test:gateway", stored.getGatewayServerUri());
    assertEquals("urn:test:profile", stored.getDiscoveryProfileUri());
  }

  // Stripping discoveryUrls must preserve an unknown numeric ApplicationType value retained by the
  // decoder instead of turning it into null.
  @Test
  void createSessionPreservesUnknownApplicationTypeWhenDroppingDiscoveryUrls() throws Exception {
    ByteBuf buffer = Unpooled.buffer();
    ApplicationDescription decoded;
    try {
      OpcUaBinaryEncoder encoder =
          new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE).setBuffer(buffer);
      encoder.encodeString(null, "urn:test:unknown-type-client");
      encoder.encodeString(null, "urn:test:product");
      encoder.encodeLocalizedText(null, new LocalizedText("en-US", "unknown type"));
      encoder.encodeInt32(null, 99);
      encoder.encodeString(null, "urn:test:gateway");
      encoder.encodeString(null, "urn:test:profile");
      encoder.encodeStringArray(null, new String[] {"opc.tcp://client.example.org:4840"});

      OpcUaBinaryDecoder decoder =
          new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE).setBuffer(buffer);
      decoded =
          new ApplicationDescription.Codec().decodeType(DefaultEncodingContext.INSTANCE, decoder);
    } finally {
      buffer.release();
    }

    assertNull(decoded.getApplicationType());
    assertEquals(99, decoded.getApplicationTypeValue());

    CreateSessionRequest request =
        createSessionRequest(
            decoded,
            "urn:test:server",
            ENDPOINT_URL,
            "unknown-app-type-session",
            NonceUtil.generateNonce(32),
            ByteString.NULL_VALUE);

    sessions.createSession(noneContext(1L), request);

    Session session = sessions.getAllSessions().get(0);
    ApplicationDescription stored = session.getClientDescription();

    assertNull(stored.getDiscoveryUrls());
    assertNull(stored.getApplicationType());
    assertEquals(99, stored.getApplicationTypeValue());
    assertEquals("urn:test:unknown-type-client", stored.getApplicationUri());
  }

  // ActivateSession must bound localeIds count and entry length across initial activation,
  // same-channel reactivation, and replacement-channel reactivation without overwriting prior
  // localeIds when rejected.
  @Test
  void activateSessionBoundsLocaleIds() throws Exception {
    ServiceRequestContext channel1 = noneContext(1L);
    ServiceRequestContext channel2 = noneContext(2L);

    CreateSessionResponse created =
        sessions.createSession(
            channel1,
            createSessionRequest(
                defaultClientDescription(),
                null,
                ENDPOINT_URL,
                "locale-session",
                NonceUtil.generateNonce(32),
                ByteString.NULL_VALUE));
    NodeId token = created.getAuthenticationToken();
    Session session = sessions.getAllSessions().get(0);

    String[] tooManyLocales = new String[33];
    Arrays.fill(tooManyLocales, "en-US");
    String[] oversizedLocale = new String[] {"x".repeat(65)};

    // Initial activation rejects both >32 entries and >64-char entries without activating.
    assertEquals(
        StatusCodes.Bad_InvalidArgument,
        assertThrows(
                UaException.class,
                () -> sessions.activateSession(channel1, activateRequest(token, tooManyLocales)))
            .getStatusCode()
            .value());
    assertEquals(
        StatusCodes.Bad_InvalidArgument,
        assertThrows(
                UaException.class,
                () -> sessions.activateSession(channel1, activateRequest(token, oversizedLocale)))
            .getStatusCode()
            .value());
    assertNull(session.getLocaleIds());

    // Control: 32 entries of 64 characters each succeeds.
    String[] maxValidLocales = new String[32];
    Arrays.fill(maxValidLocales, "l".repeat(64));
    sessions.activateSession(channel1, activateRequest(token, maxValidLocales));
    assertArrayEquals(maxValidLocales, session.getLocaleIds());

    // Same-channel and replacement-channel reactivation reject excessive localeIds and keep prior.
    for (ServiceRequestContext targetChannel : List.of(channel1, channel2)) {
      for (String[] invalidLocales : List.of(tooManyLocales, oversizedLocale)) {
        UaException exception =
            assertThrows(
                UaException.class,
                () ->
                    sessions.activateSession(
                        targetChannel, activateRequest(token, invalidLocales)));
        assertEquals(StatusCodes.Bad_InvalidArgument, exception.getStatusCode().value());
        assertArrayEquals(maxValidLocales, session.getLocaleIds());
      }
    }
  }

  private static Stream<Arguments> stringLimitCases() {
    return Stream.of(
        Arguments.of(
            "sessionName",
            4096,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        defaultClientDescription(),
                        null,
                        ENDPOINT_URL,
                        value,
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)),
        Arguments.of(
            "endpointUrl",
            4096,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        defaultClientDescription(),
                        null,
                        value,
                        "test-session",
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)),
        Arguments.of(
            "serverUri",
            4096,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        defaultClientDescription(),
                        value,
                        ENDPOINT_URL,
                        "test-session",
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)),
        Arguments.of(
            "clientDescription.applicationUri",
            4096,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        new ApplicationDescription(
                            value,
                            "urn:test:product",
                            LocalizedText.english("client"),
                            ApplicationType.Client,
                            null,
                            null,
                            null),
                        null,
                        ENDPOINT_URL,
                        "test-session",
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)),
        Arguments.of(
            "clientDescription.productUri",
            4096,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        new ApplicationDescription(
                            "urn:test:client",
                            value,
                            LocalizedText.english("client"),
                            ApplicationType.Client,
                            null,
                            null,
                            null),
                        null,
                        ENDPOINT_URL,
                        "test-session",
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)),
        Arguments.of(
            "clientDescription.gatewayServerUri",
            4096,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        new ApplicationDescription(
                            "urn:test:client",
                            "urn:test:product",
                            LocalizedText.english("client"),
                            ApplicationType.Client,
                            value,
                            null,
                            null),
                        null,
                        ENDPOINT_URL,
                        "test-session",
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)),
        Arguments.of(
            "clientDescription.discoveryProfileUri",
            4096,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        new ApplicationDescription(
                            "urn:test:client",
                            "urn:test:product",
                            LocalizedText.english("client"),
                            ApplicationType.Client,
                            null,
                            value,
                            null),
                        null,
                        ENDPOINT_URL,
                        "test-session",
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)),
        Arguments.of(
            "clientDescription.applicationName.text",
            512,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        new ApplicationDescription(
                            "urn:test:client",
                            "urn:test:product",
                            new LocalizedText("en-US", value),
                            ApplicationType.Client,
                            null,
                            null,
                            null),
                        null,
                        ENDPOINT_URL,
                        "test-session",
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)),
        Arguments.of(
            "clientDescription.applicationName.locale",
            64,
            (Function<String, CreateSessionRequest>)
                value ->
                    createSessionRequest(
                        new ApplicationDescription(
                            "urn:test:client",
                            "urn:test:product",
                            new LocalizedText(value, "client"),
                            ApplicationType.Client,
                            null,
                            null,
                            null),
                        null,
                        ENDPOINT_URL,
                        "test-session",
                        NonceUtil.generateNonce(32),
                        ByteString.NULL_VALUE)));
  }

  private static ApplicationDescription defaultClientDescription() {
    return new ApplicationDescription(
        "urn:test:client",
        "urn:test:client-product",
        LocalizedText.english("client"),
        ApplicationType.Client,
        null,
        null,
        null);
  }

  private static CreateSessionRequest createSessionRequest(
      ApplicationDescription clientDescription,
      @Nullable String serverUri,
      @Nullable String endpointUrl,
      @Nullable String sessionName,
      ByteString clientNonce,
      ByteString clientCertificate) {

    return new CreateSessionRequest(
        requestHeader(NodeId.NULL_VALUE),
        clientDescription,
        serverUri,
        endpointUrl,
        sessionName,
        clientNonce,
        clientCertificate,
        60_000.0,
        uint(0));
  }

  private static ActivateSessionRequest activateRequest(
      NodeId authToken, String @Nullable [] localeIds) {

    return new ActivateSessionRequest(
        requestHeader(authToken),
        new SignatureData(null, null),
        null,
        localeIds,
        null,
        new SignatureData(null, null));
  }

  private static RequestHeader requestHeader(NodeId authToken) {
    return new RequestHeader(authToken, DateTime.now(), uint(1), uint(0), null, uint(10_000), null);
  }

  private static ServiceRequestContext noneContext(long channelId) {
    var secureChannel = new ServerSecureChannel();
    secureChannel.setChannelId(channelId);
    secureChannel.setSecurityPolicy(SecurityPolicy.None);
    secureChannel.setMessageSecurityMode(MessageSecurityMode.None);

    return context(secureChannel, noneEndpoint);
  }

  private static ServiceRequestContext securedContext(long channelId) throws Exception {
    var secureChannel = new ServerSecureChannel();
    secureChannel.setChannelId(channelId);
    secureChannel.setSecurityPolicy(SecurityPolicy.Basic256Sha256);
    secureChannel.setMessageSecurityMode(MessageSecurityMode.SignAndEncrypt);
    secureChannel.setLocalCertificate(serverCertificate);
    secureChannel.setLocalCertificateChain(new X509Certificate[] {serverCertificate});
    secureChannel.setKeyPair(serverKeyPair);
    secureChannel.setRemoteCertificate(clientCertificateBytes.bytesOrEmpty());

    return context(secureChannel, securedEndpoint);
  }

  private static ServiceRequestContext context(
      SecureChannel secureChannel, EndpointDescription endpoint) {

    return new ServiceRequestContext() {
      @Override
      public String getEndpointUrl() {
        return ENDPOINT_URL;
      }

      @Override
      public TransportProfile getTransportProfile() {
        return TransportProfile.TCP_UASC_UABINARY;
      }

      @Override
      public Channel getChannel() {
        throw new UnsupportedOperationException();
      }

      @Override
      public SecureChannel getSecureChannel() {
        return secureChannel;
      }

      @Override
      public Optional<EndpointDescription> getEndpoint() {
        return Optional.of(endpoint);
      }

      @Override
      public Long receivedAtNanos() {
        return System.nanoTime();
      }

      @Override
      public InetAddress clientAddress() {
        return InetAddress.getLoopbackAddress();
      }
    };
  }
}
