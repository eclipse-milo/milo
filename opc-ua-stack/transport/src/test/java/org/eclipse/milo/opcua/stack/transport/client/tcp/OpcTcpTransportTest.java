/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client.tcp;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.transport.TestPortAllocator.allocatePort;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.nio.NioEventLoopGroup;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder.EncodedMessage;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeysListener;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeyset;
import org.eclipse.milo.opcua.stack.core.channel.messages.AcknowledgeMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.HelloMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageDecoder;
import org.eclipse.milo.opcua.stack.core.channel.messages.TcpMessageEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.FiniteFieldDhKeyAgreementUtil;
import org.eclipse.milo.opcua.stack.core.security.MemoryCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.MemoryTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.SecurityTokenRequestType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.GetEndpointsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.SecureChannelHandshakeException;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Execution(ExecutionMode.CONCURRENT)
@SuppressWarnings("LoggingSimilarMessage")
class OpcTcpTransportTest extends SecurityFixture {

  private static final Logger LOGGER = LoggerFactory.getLogger(OpcTcpTransportTest.class);

  private static final Map<KeyFamily, FamilyMaterial> CACHED_MATERIALS = new ConcurrentHashMap<>();

  private InetSocketAddress serverAddress;
  private OpcServerTransport serverTransport;

  @AfterEach
  void unbindServerTransport() throws Exception {
    if (serverTransport != null) {
      serverTransport.unbind();
    }
  }

  private static Stream<Arguments> provideSecurityParameters() {
    return Stream.of(
        Arguments.of(SecurityPolicy.None, MessageSecurityMode.None),
        Arguments.of(SecurityPolicy.Basic256Sha256, MessageSecurityMode.Sign),
        Arguments.of(SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt),
        Arguments.of(SecurityPolicy.Aes128_Sha256_RsaOaep, MessageSecurityMode.Sign),
        Arguments.of(SecurityPolicy.Aes128_Sha256_RsaOaep, MessageSecurityMode.SignAndEncrypt),
        Arguments.of(SecurityPolicy.Aes256_Sha256_RsaPss, MessageSecurityMode.Sign),
        Arguments.of(SecurityPolicy.Aes256_Sha256_RsaPss, MessageSecurityMode.SignAndEncrypt));
  }

  // These policies deliberately recombine the same certificate and ephemeral-key families with both
  // AEAD chunk-protection strategies, so transport tests catch accidental policy-specific wiring.
  private static Stream<EnhancedSecurityParameters> provideCurrentEnhancedSecurityParameters() {
    return Stream.of(
            SecurityPolicy.ECC_nistP256_AesGcm,
            SecurityPolicy.ECC_nistP256_ChaChaPoly,
            SecurityPolicy.ECC_nistP384_AesGcm,
            SecurityPolicy.ECC_nistP384_ChaChaPoly,
            SecurityPolicy.ECC_brainpoolP256r1_AesGcm,
            SecurityPolicy.ECC_brainpoolP256r1_ChaChaPoly,
            SecurityPolicy.ECC_curve25519_AesGcm,
            SecurityPolicy.ECC_curve25519_ChaChaPoly,
            SecurityPolicy.ECC_curve448_AesGcm,
            SecurityPolicy.ECC_curve448_ChaChaPoly,
            SecurityPolicy.ECC_brainpoolP384r1_AesGcm,
            SecurityPolicy.ECC_brainpoolP384r1_ChaChaPoly,
            SecurityPolicy.RSA_DH_AesGcm,
            SecurityPolicy.RSA_DH_ChaChaPoly)
        .map(OpcTcpTransportTest::enhancedParameters);
  }

  private static Stream<EnhancedSecurityParameters>
      provideRepresentativeEnhancedSignSecurityParameters() {
    return Stream.of(SecurityPolicy.ECC_nistP256_AesGcm, SecurityPolicy.ECC_curve25519_ChaChaPoly)
        .map(OpcTcpTransportTest::enhancedParameters);
  }

  private static Stream<EnhancedSecurityParameters>
      provideRepresentativeEnhancedRenewalSecurityParameters() {
    return Stream.of(
            SecurityPolicy.ECC_nistP256_AesGcm,
            SecurityPolicy.ECC_curve25519_ChaChaPoly,
            SecurityPolicy.RSA_DH_AesGcm)
        .map(OpcTcpTransportTest::enhancedParameters);
  }

  private static Stream<EnhancedSecurityParameters>
      provideMalformedEphemeralKeySecurityParameters() {
    return Stream.of(
            SecurityPolicy.ECC_nistP256_AesGcm,
            SecurityPolicy.ECC_curve25519_ChaChaPoly,
            SecurityPolicy.RSA_DH_AesGcm)
        .map(OpcTcpTransportTest::enhancedParameters);
  }

  private static Stream<EnhancedSecurityParameters> provideWrongThumbprintSecurityParameters() {
    return Stream.of(SecurityPolicy.ECC_nistP256_AesGcm, SecurityPolicy.RSA_DH_AesGcm)
        .map(OpcTcpTransportTest::enhancedParameters);
  }

  private static Stream<EnhancedSecurityParameters> provideInvalidOpnSignatureSecurityParameters() {
    return Stream.of(SecurityPolicy.ECC_nistP256_AesGcm, SecurityPolicy.ECC_curve25519_ChaChaPoly)
        .map(OpcTcpTransportTest::enhancedParameters);
  }

  private static Stream<EnhancedSecurityParameters>
      provideWrongLocalCertificateTypeSecurityParameters() {
    return Stream.of(SecurityPolicy.ECC_nistP256_AesGcm, SecurityPolicy.ECC_curve25519_ChaChaPoly)
        .map(OpcTcpTransportTest::enhancedParameters);
  }

  private static EnhancedSecurityParameters enhancedParameters(SecurityPolicy policy) {
    KeyFamily family = keyFamilyFor(policy);
    FamilyMaterial material =
        CACHED_MATERIALS.computeIfAbsent(family, OpcTcpTransportTest::createFamilyMaterial);

    return new EnhancedSecurityParameters(
        policy,
        material.client(),
        material.server(),
        material.wrongServer(),
        material.mismatchedClient(),
        malformedPublicKeyFor(family));
  }

  private static KeyFamily keyFamilyFor(SecurityPolicy policy) {
    return switch (policy) {
      case ECC_nistP256_AesGcm, ECC_nistP256_ChaChaPoly -> KeyFamily.NIST_P256;
      case ECC_nistP384_AesGcm, ECC_nistP384_ChaChaPoly -> KeyFamily.NIST_P384;
      case ECC_brainpoolP256r1_AesGcm, ECC_brainpoolP256r1_ChaChaPoly -> KeyFamily.BRAINPOOL_P256;
      case ECC_brainpoolP384r1_AesGcm, ECC_brainpoolP384r1_ChaChaPoly -> KeyFamily.BRAINPOOL_P384;
      case ECC_curve25519_AesGcm, ECC_curve25519_ChaChaPoly -> KeyFamily.ED25519;
      case ECC_curve448_AesGcm, ECC_curve448_ChaChaPoly -> KeyFamily.ED448;
      case RSA_DH_AesGcm, RSA_DH_ChaChaPoly -> KeyFamily.RSA_DH;
      default -> throw new IllegalArgumentException("unsupported enhanced policy: " + policy);
    };
  }

  private static ByteString malformedPublicKeyFor(KeyFamily family) {
    return switch (family) {
      case NIST_P256 -> malformedNistP256PublicKey();
      case NIST_P384 -> malformedNistP384PublicKey();
      case BRAINPOOL_P256 -> malformedBrainpoolP256PublicKey();
      case BRAINPOOL_P384 -> malformedBrainpoolP384PublicKey();
      case ED25519 -> malformedX25519PublicKey();
      case ED448 -> malformedX448PublicKey();
      case RSA_DH -> malformedFfdhe3072PublicKey();
    };
  }

  private static FamilyMaterial createFamilyMaterial(KeyFamily family) {
    try {
      String prefix = family.name().toLowerCase();
      return new FamilyMaterial(
          certificateFor(family, prefix + "-client"),
          certificateFor(family, prefix + "-server"),
          certificateFor(family, "wrong-" + prefix + "-server"),
          certificateFor(family, "wrong-" + prefix + "-client-key"));
    } catch (Exception e) {
      throw new RuntimeException("failed to generate test certificates for " + family, e);
    }
  }

  private static CertificateMaterial certificateFor(KeyFamily family, String commonName)
      throws Exception {
    return switch (family) {
      case NIST_P256 -> nistP256Certificate(commonName);
      case NIST_P384 -> nistP384Certificate(commonName);
      case BRAINPOOL_P256 -> brainpoolP256Certificate(commonName);
      case BRAINPOOL_P384 -> brainpoolP384Certificate(commonName);
      case ED25519 -> ed25519Certificate(commonName);
      case ED448 -> ed448Certificate(commonName);
      case RSA_DH -> rsaCertificate(commonName);
    };
  }

  @ParameterizedTest
  @MethodSource("provideSecurityParameters")
  void connectThenDisconnect(SecurityPolicy securityPolicy, MessageSecurityMode messageSecurityMode)
      throws Exception {
    OpcServerTransport serverTransport = bindServerTransport(securityPolicy, messageSecurityMode);

    var applicationContext =
        new ClientApplicationContext() {
          @Override
          public EndpointDescription getEndpoint() {
            return newEndpointDescription(securityPolicy, messageSecurityMode);
          }

          @Override
          public Optional<CertificateIdentity> getCertificateIdentity(
              SecurityPolicyProfile securityPolicyProfile) {
            return identity(clientKeyPair, clientCertificate);
          }

          @Override
          public CertificateValidator getCertificateValidator() {
            return new TestServerCertificateValidator(serverCertificate);
          }

          @Override
          public EncodingContext getEncodingContext() {
            return DefaultEncodingContext.INSTANCE;
          }

          @Override
          public UInteger getRequestTimeout() {
            return uint(5_000);
          }
        };

    OpcTcpClientTransportConfig config = OpcTcpClientTransportConfig.newBuilder().build();

    var transport = new OpcTcpClientTransport(config);

    LOGGER.debug("connecting...");
    transport.connect(applicationContext).get();
    LOGGER.debug("connected");

    LOGGER.debug("disconnecting...");
    transport.disconnect().get();
    LOGGER.debug("disconnected");

    LOGGER.debug("unbinding server transport...");
    serverTransport.unbind();
    LOGGER.debug("server transport unbound");
  }

  @Test
  void openUnsecuredChannelAgainstSecuredEndpoint() throws Exception {
    // Opening a SecureChannel with no security should be allowed even if all the configured
    // endpoints require security. This is to give the receiving server application a chance
    // to allow unsecured Discovery services to be implemented even when security is otherwise
    // required.

    OpcServerTransport serverTransport =
        bindServerTransport(SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt);

    var applicationContext =
        new ClientApplicationContext() {
          @Override
          public EndpointDescription getEndpoint() {
            return newEndpointDescription(SecurityPolicy.None, MessageSecurityMode.None);
          }

          @Override
          public Optional<CertificateIdentity> getCertificateIdentity(
              SecurityPolicyProfile securityPolicyProfile) {
            return identity(clientKeyPair, clientCertificate);
          }

          @Override
          public CertificateValidator getCertificateValidator() {
            return new TestServerCertificateValidator(serverCertificate);
          }

          @Override
          public EncodingContext getEncodingContext() {
            return DefaultEncodingContext.INSTANCE;
          }

          @Override
          public UInteger getRequestTimeout() {
            return uint(5_000);
          }
        };

    OpcTcpClientTransportConfig config = OpcTcpClientTransportConfig.newBuilder().build();

    var transport = new OpcTcpClientTransport(config);

    LOGGER.debug("connecting...");
    transport.connect(applicationContext).get();
    LOGGER.debug("connected");

    LOGGER.debug("disconnecting...");
    transport.disconnect().get();
    LOGGER.debug("disconnected");

    LOGGER.debug("unbinding server transport...");
    serverTransport.unbind();
    LOGGER.debug("server transport unbound");
  }

  // The disconnect action falls back to closing the channel after 5 seconds, so these tests bound
  // disconnect() well inside that timeout to show the channel close completed it.
  @Test
  void disconnectSendsCloseSecureChannelAndCompletesWhenChannelCloses() throws Exception {
    OpcServerTransport serverTransport =
        bindServerTransport(SecurityPolicy.None, MessageSecurityMode.None);

    var closeSecureChannelSent = new CountDownLatch(1);

    OpcTcpClientTransportConfig config =
        OpcTcpClientTransportConfig.newBuilder()
            .setChannelPipelineCustomizer(
                pipeline ->
                    pipeline.addFirst(
                        new ChannelOutboundHandlerAdapter() {
                          @Override
                          public void write(
                              ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
                              throws Exception {

                            if (msg instanceof ByteBuf buffer
                                && buffer.readableBytes() >= 3
                                && buffer.getByte(buffer.readerIndex()) == 'C'
                                && buffer.getByte(buffer.readerIndex() + 1) == 'L'
                                && buffer.getByte(buffer.readerIndex() + 2) == 'O') {

                              closeSecureChannelSent.countDown();
                            }
                            super.write(ctx, msg, promise);
                          }
                        }))
            .build();

    var transport = new OpcTcpClientTransport(config);

    try {
      transport.connect(noSecurityClientApplicationContext()).get();
      Channel channel = transport.getChannelFsm().getChannel().get();

      transport.disconnect().get(2, TimeUnit.SECONDS);

      assertEquals(0, closeSecureChannelSent.getCount());
      assertFalse(channel.isOpen());
    } finally {
      serverTransport.unbind();
    }
  }

  // When the application calls disconnect() at about the same moment the connection closes, the
  // ChannelFsm can evaluate Disconnect before the ChannelInactive event queued by the close. The
  // disconnect action then runs against a channel that is already closed.
  @Test
  void disconnectCompletesWhenChannelClosedBeforeDisconnectActionRuns() throws Exception {
    OpcServerTransport serverTransport =
        bindServerTransport(SecurityPolicy.None, MessageSecurityMode.None);

    ExecutorService executor = Executors.newSingleThreadExecutor();

    try {
      var transport =
          new OpcTcpClientTransport(
              OpcTcpClientTransportConfig.newBuilder().setExecutor(executor).build());

      transport.connect(noSecurityClientApplicationContext()).get();
      Channel channel = transport.getChannelFsm().getChannel().get();

      // Hold the ChannelFsm's only executor thread so Disconnect is queued before the
      // ChannelInactive event from the close below.
      var release = new CountDownLatch(1);
      executor.execute(
          () -> {
            try {
              release.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });

      CompletableFuture<Unit> disconnected = transport.disconnect();
      channel.close().sync();
      release.countDown();

      disconnected.get(2, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
      serverTransport.unbind();
    }
  }

  // Servers such as Milo's RateLimitingHandler accept a TCP connection and immediately close it
  // without sending Acknowledge. connect() must fail promptly with Bad_ConnectionClosed rather
  // than waiting out the acknowledge timeout and reporting Bad_Timeout.
  @Test
  void connectFailsImmediatelyWithBadConnectionClosedWhenServerClosesBeforeAcknowledge()
      throws Exception {
    InetAddress loopback = InetAddress.getLoopbackAddress();
    var serverSocket = new ServerSocket(0, 50, loopback);
    Thread acceptLoop =
        new Thread(
            () -> {
              while (!serverSocket.isClosed()) {
                try (Socket socket = serverSocket.accept()) {
                  socket.setSoTimeout(5_000);
                  // Send FIN without Acknowledge, then drain any client Hello bytes until the
                  // client closes so the OS does not emit RST on close().
                  socket.shutdownOutput();
                  socket.getInputStream().readAllBytes();
                } catch (IOException ignored) {
                  // Server socket closed during teardown or client closed early.
                }
              }
            },
            "accept-and-close-peer");
    acceptLoop.setDaemon(true);
    acceptLoop.start();

    try {
      String host =
          loopback instanceof Inet6Address
              ? "[" + loopback.getHostAddress() + "]"
              : loopback.getHostAddress();
      String endpointUrl = "opc.tcp://" + host + ":" + serverSocket.getLocalPort() + "/test";

      var endpoint =
          new EndpointDescription(
              endpointUrl,
              null,
              ByteString.NULL_VALUE,
              MessageSecurityMode.None,
              SecurityPolicy.None.getUri(),
              null,
              TransportProfile.TCP_UASC_UABINARY.getUri(),
              ubyte(0));

      var applicationContext =
          new ClientApplicationContext() {
            @Override
            public EndpointDescription getEndpoint() {
              return endpoint;
            }

            @Override
            public Optional<CertificateIdentity> getCertificateIdentity(
                SecurityPolicyProfile securityPolicyProfile) {
              return Optional.empty();
            }

            @Override
            public CertificateValidator getCertificateValidator() {
              return new CertificateValidator.InsecureCertificateValidator();
            }

            @Override
            public EncodingContext getEncodingContext() {
              return DefaultEncodingContext.INSTANCE;
            }

            @Override
            public UInteger getRequestTimeout() {
              return uint(30_000);
            }
          };

      OpcTcpClientTransportConfig config =
          OpcTcpClientTransportConfig.newBuilder().setAcknowledgeTimeout(uint(30_000)).build();

      var transport = new OpcTcpClientTransport(config);

      try {
        ExecutionException failure =
            assertThrows(
                ExecutionException.class,
                () -> transport.connect(applicationContext).get(5, TimeUnit.SECONDS),
                "connect() must fail well inside the 30s acknowledge timeout");

        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
          assertFalse(
              cause instanceof SecureChannelHandshakeException,
              "closure before Acknowledge must not be wrapped in SecureChannelHandshakeException");
        }

        assertEquals(
            StatusCodes.Bad_ConnectionClosed,
            UaException.extractStatusCode(failure).orElseThrow().value());
      } finally {
        transport.disconnect().get(5, TimeUnit.SECONDS);
      }
    } finally {
      serverSocket.close();
      acceptLoop.join(TimeUnit.SECONDS.toMillis(5));
    }

    assertFalse(acceptLoop.isAlive(), "accept loop thread must exit after closing server socket");
  }

  private ClientApplicationContext noSecurityClientApplicationContext() {
    return clientApplicationContext(
        SecurityPolicy.None,
        new CertificateMaterial(clientKeyPair, clientCertificate, clientCertificateBytes),
        new CertificateMaterial(serverKeyPair, serverCertificate, serverCertificateBytes),
        MessageSecurityMode.None);
  }

  @ParameterizedTest
  @MethodSource("provideCurrentEnhancedSecurityParameters")
  void connectThenDisconnectWithCurrentEnhancedPolicies(EnhancedSecurityParameters parameters)
      throws Exception {

    MessageSecurityMode messageSecurityMode = MessageSecurityMode.SignAndEncrypt;
    OpcServerTransport serverTransport =
        bindServerTransport(
            parameters.securityPolicy(),
            messageSecurityMode,
            parameters.server(),
            parameters.client().certificate());

    try {
      var applicationContext =
          clientApplicationContext(
              parameters.securityPolicy(), parameters.client(), parameters.server());

      OpcTcpClientTransportConfig config = OpcTcpClientTransportConfig.newBuilder().build();

      var transport = new OpcTcpClientTransport(config);

      LOGGER.debug("connecting with {}...", parameters.securityPolicy());
      transport.connect(applicationContext).get();
      LOGGER.debug("connected with {}", parameters.securityPolicy());

      LOGGER.debug("disconnecting...");
      transport.disconnect().get();
      LOGGER.debug("disconnected");
    } finally {
      LOGGER.debug("unbinding server transport...");
      serverTransport.unbind();
      LOGGER.debug("server transport unbound");
    }
  }

  @ParameterizedTest
  @MethodSource("provideRepresentativeEnhancedSignSecurityParameters")
  void connectThenDisconnectWithCurrentEnhancedSignPolicies(EnhancedSecurityParameters parameters)
      throws Exception {

    MessageSecurityMode messageSecurityMode = MessageSecurityMode.Sign;
    OpcServerTransport serverTransport =
        bindServerTransport(
            parameters.securityPolicy(),
            messageSecurityMode,
            parameters.server(),
            parameters.client().certificate());

    try {
      var applicationContext =
          clientApplicationContext(
              parameters.securityPolicy(),
              parameters.client(),
              parameters.server(),
              messageSecurityMode);

      OpcTcpClientTransportConfig config = OpcTcpClientTransportConfig.newBuilder().build();

      var transport = new OpcTcpClientTransport(config);

      LOGGER.debug("connecting with {} / Sign...", parameters.securityPolicy());
      transport.connect(applicationContext).get();
      LOGGER.debug("connected with {} / Sign", parameters.securityPolicy());

      LOGGER.debug("disconnecting...");
      transport.disconnect().get();
      LOGGER.debug("disconnected");
    } finally {
      LOGGER.debug("unbinding server transport...");
      serverTransport.unbind();
      LOGGER.debug("server transport unbound");
    }
  }

  // Renewal must perform a second enhanced ephemeral-key exchange and install a distinct token, not
  // reuse the Issue exchange key material.
  @ParameterizedTest
  @MethodSource("provideRepresentativeEnhancedRenewalSecurityParameters")
  void secureChannelRenewsWithCurrentEnhancedPolicies(EnhancedSecurityParameters parameters)
      throws Exception {

    assertSecureChannelRenews(
        parameters.securityPolicy(),
        parameters.client(),
        parameters.server(),
        OpcTcpClientTransportConfig.newBuilder().setChannelLifetime(uint(300)).build(),
        OpcTcpServerTransportConfig.newBuilder()
            .setMinimumSecureChannelLifetime(uint(300))
            .setMaximumSecureChannelLifetime(uint(300))
            .build());
  }

  @Test
  void secureChannelRenewsWithCurrentEnhancedSignPolicy() throws Exception {
    EnhancedSecurityParameters parameters = enhancedParameters(SecurityPolicy.ECC_nistP256_AesGcm);

    assertSecureChannelRenews(
        parameters.securityPolicy(),
        parameters.client(),
        parameters.server(),
        MessageSecurityMode.Sign,
        OpcTcpClientTransportConfig.newBuilder().setChannelLifetime(uint(300)).build(),
        OpcTcpServerTransportConfig.newBuilder()
            .setMinimumSecureChannelLifetime(uint(300))
            .setMaximumSecureChannelLifetime(uint(300))
            .build());
  }

  // RSA renewal is the long-standing path; exercising it here protects legacy
  // OpenSecureChannel Issue/Renew behavior while ECC renewal support evolves beside it.
  @Test
  void secureChannelRenewsWithRsaPolicy() throws Exception {
    assertSecureChannelRenews(
        SecurityPolicy.Basic256Sha256,
        new CertificateMaterial(clientKeyPair, clientCertificate, clientCertificateBytes),
        new CertificateMaterial(serverKeyPair, serverCertificate, serverCertificateBytes),
        OpcTcpClientTransportConfig.newBuilder().setChannelLifetime(uint(300)).build(),
        OpcTcpServerTransportConfig.newBuilder()
            .setMinimumSecureChannelLifetime(uint(300))
            .setMaximumSecureChannelLifetime(uint(300))
            .build());
  }

  // A malformed ClientNonce for enhanced policies is malformed key-agreement input; the server must
  // reject it before issuing a usable token.
  @ParameterizedTest
  @MethodSource("provideMalformedEphemeralKeySecurityParameters")
  void openSecureChannelRejectsMalformedEphemeralPublicKeys(EnhancedSecurityParameters parameters)
      throws Exception {

    OpcServerTransport serverTransport =
        bindServerTransport(
            parameters.securityPolicy(),
            MessageSecurityMode.SignAndEncrypt,
            parameters.server(),
            parameters.client().certificate());

    try (Socket socket = new Socket()) {
      ChannelParameters channelParameters = openRawTcpChannel(socket);

      writeRawOpenSecureChannelRequest(
          socket,
          channelParameters,
          parameters.securityPolicy(),
          parameters.client().keyPair(),
          parameters.client().certificate(),
          parameters.server().certificate(),
          parameters.malformedEphemeralPublicKey());

      assertRawOpenSecureChannelRejected(socket);
    } finally {
      serverTransport.unbind();
    }
  }

  // The asymmetric header thumbprint selects the server certificate identity. A client that points
  // at a different certificate must not be allowed to open a channel.
  @ParameterizedTest
  @MethodSource("provideWrongThumbprintSecurityParameters")
  void openSecureChannelRejectsWrongReceiverThumbprint(EnhancedSecurityParameters parameters)
      throws Exception {

    OpcServerTransport serverTransport =
        bindServerTransport(
            parameters.securityPolicy(),
            MessageSecurityMode.SignAndEncrypt,
            parameters.server(),
            parameters.client().certificate());
    OpcTcpClientTransport transport =
        new OpcTcpClientTransport(OpcTcpClientTransportConfig.newBuilder().build());

    try {
      ClientApplicationContext applicationContext =
          clientApplicationContext(
              parameters.securityPolicy(), parameters.client(), parameters.wrongServer());

      assertThrows(ExecutionException.class, () -> transport.connect(applicationContext).get());
    } finally {
      disconnectQuietly(transport);
      serverTransport.unbind();
    }
  }

  // The OPN signature authenticates the sender certificate. Signing with a different private key
  // must fail even when the certificate itself is trusted.
  @ParameterizedTest
  @MethodSource("provideInvalidOpnSignatureSecurityParameters")
  void openSecureChannelRejectsInvalidOpnSignatures(EnhancedSecurityParameters parameters)
      throws Exception {

    OpcServerTransport serverTransport =
        bindServerTransport(
            parameters.securityPolicy(),
            MessageSecurityMode.SignAndEncrypt,
            parameters.server(),
            parameters.client().certificate());

    try (Socket socket = new Socket()) {
      ChannelParameters channelParameters = openRawTcpChannel(socket);
      ByteString clientNonce =
          ChannelSecurity.encodeEphemeralPublicKey(
              parameters.securityPolicy().getProfile(),
              ChannelSecurity.generateEphemeralKeyPair(parameters.securityPolicy().getProfile()));

      writeRawOpenSecureChannelRequest(
          socket,
          channelParameters,
          parameters.securityPolicy(),
          parameters.mismatchedClient().keyPair(),
          parameters.client().certificate(),
          parameters.server().certificate(),
          clientNonce);

      assertRawOpenSecureChannelRejected(socket);
    } finally {
      serverTransport.unbind();
    }
  }

  // Local fallback identities still need to match the selected ECC authentication family. This
  // check stays ECC-only because RSA certificates are the correct family for RSA-DH policies.
  @ParameterizedTest
  @MethodSource("provideWrongLocalCertificateTypeSecurityParameters")
  void openSecureChannelRejectsWrongLocalCertificateType(EnhancedSecurityParameters parameters)
      throws Exception {

    CertificateMaterial rsaClient =
        new CertificateMaterial(clientKeyPair, clientCertificate, clientCertificateBytes);
    OpcServerTransport serverTransport =
        bindServerTransport(
            parameters.securityPolicy(),
            MessageSecurityMode.SignAndEncrypt,
            parameters.server(),
            rsaClient.certificate());
    OpcTcpClientTransport transport =
        new OpcTcpClientTransport(OpcTcpClientTransportConfig.newBuilder().build());

    try {
      ClientApplicationContext applicationContext =
          clientApplicationContext(parameters.securityPolicy(), rsaClient, parameters.server());

      assertThrows(ExecutionException.class, () -> transport.connect(applicationContext).get());
    } finally {
      disconnectQuietly(transport);
      serverTransport.unbind();
    }
  }

  // Part 6 6.7.5 binds the channel thumbprint and security mode on the first response only; an
  // established channel may be renewed but never re-issued. A second Issue would otherwise take the
  // renewal-style key-derivation path (chaining off the current input key material) while the peer
  // believed it performed a fresh issue, and would re-bind the channel thumbprint/mode out from
  // under any sessions already created on the channel. The server must reject the repeat Issue
  // instead. Driven over a None channel so the raw OpenSecureChannel request/response framing is
  // deterministic without asymmetric crypto. A single encoder is shared across both requests so the
  // asymmetric sequence number advances and the second Issue reaches the issue-rejection check
  // rather than tripping the decoder's sequence-number validation first.
  @Test
  void openSecureChannelRejectsRepeatIssueOnEstablishedChannel() throws Exception {
    OpcServerTransport serverTransport =
        bindServerTransport(SecurityPolicy.None, MessageSecurityMode.None);

    try (Socket socket = new Socket()) {
      ChannelParameters channelParameters = openRawTcpChannel(socket);
      ChunkEncoder chunkEncoder = new ChunkEncoder(channelParameters);

      // First Issue establishes the channel; the response carries the server-assigned channel id.
      writeRawNoneOpenSecureChannelRequest(
          socket, chunkEncoder, 0L, 1L, SecurityTokenRequestType.Issue);
      OpenSecureChannelResponse firstResponse =
          readOpenSecureChannelResponse(socket, channelParameters);
      long establishedChannelId = firstResponse.getSecurityToken().getChannelId().longValue();

      // A second valid Issue on the now-established channel must be rejected rather than re-issued.
      writeRawNoneOpenSecureChannelRequest(
          socket, chunkEncoder, establishedChannelId, 2L, SecurityTokenRequestType.Issue);
      assertRawOpenSecureChannelRejected(socket);
    } finally {
      serverTransport.unbind();
    }
  }

  // Part 4 5.6.2.1: "Each SecureChannel exists until it is explicitly closed or until the last
  // token has expired and the overlap period has elapsed." The server closed the channel at 100%
  // of the lifetime, so a Renew that arrived a little late found it closed. The overlap is a
  // quarter of the lifetime. A 4 s lifetime leaves the 120% Renew 200 ms before the close.
  @ParameterizedTest
  @ValueSource(doubles = {1.10, 1.20})
  void renewAfterLifetimeWithinOverlapRenewsSecureChannel(double renewAt) throws Exception {
    long lifetime = 4_000L;

    OpcServerTransport serverTransport = bindNoneServerTransport(lifetime);

    try (Socket socket = new Socket()) {
      ChannelParameters channelParameters = openRawTcpChannel(socket);
      ChunkEncoder chunkEncoder = new ChunkEncoder(channelParameters);

      writeRawNoneOpenSecureChannelRequest(
          socket, chunkEncoder, 0L, 1L, SecurityTokenRequestType.Issue);
      ChannelSecurityToken issued =
          readOpenSecureChannelResponse(socket, channelParameters).getSecurityToken();
      long issuedAt = System.nanoTime();

      assertFalse(
          serverClosesWithin(socket, issuedAt, (long) (lifetime * renewAt)),
          "server closed the SecureChannel before the overlap elapsed");

      long channelId = issued.getChannelId().longValue();
      writeRawNoneOpenSecureChannelRequest(
          socket, chunkEncoder, channelId, 2L, SecurityTokenRequestType.Renew);
      ChannelSecurityToken renewed =
          readOpenSecureChannelResponse(socket, channelParameters).getSecurityToken();

      assertEquals(channelId, renewed.getChannelId().longValue());
      assertNotEquals(issued.getTokenId(), renewed.getTokenId());
    } finally {
      serverTransport.unbind();
    }
  }

  // The overlap ends: a SecureChannel that isn't renewed is closed once its last token has expired
  // and a quarter of its lifetime has passed, well before 140% of it.
  @Test
  void secureChannelNotRenewedClosesOnceOverlapElapses() throws Exception {
    long lifetime = 4_000L;

    OpcServerTransport serverTransport = bindNoneServerTransport(lifetime);

    try (Socket socket = new Socket()) {
      ChannelParameters channelParameters = openRawTcpChannel(socket);
      ChunkEncoder chunkEncoder = new ChunkEncoder(channelParameters);

      writeRawNoneOpenSecureChannelRequest(
          socket, chunkEncoder, 0L, 1L, SecurityTokenRequestType.Issue);
      readOpenSecureChannelResponse(socket, channelParameters);
      long issuedAt = System.nanoTime();

      assertTrue(
          serverClosesWithin(socket, issuedAt, lifetime * 140 / 100),
          "server kept the SecureChannel open after the overlap elapsed");
    } finally {
      serverTransport.unbind();
    }
  }

  // A Renew that reaches the server in time must not lose its channel to the lifetime close. The
  // close ran on a shared timer thread, so it could fire while the event loop was still processing
  // the Renew: the server answered the Renew, then closed the channel just after the client
  // installed the new token. The server's SecurityKeysListener runs on the event loop as the Renew
  // is processed. Sleeping there stands in for a busy event loop, and holds the Renew, sent at 75%
  // of the lifetime, past the close at 125%.
  @Test
  void renewProcessedPastCloseDeadlineKeepsSecureChannelOpen() throws Exception {
    long lifetime = 1_000L;

    var serverTokens = new AtomicInteger();
    var clientTokens = new CountDownLatch(2);

    SecurityKeysListener serverKeysListener =
        keyset -> {
          if (serverTokens.incrementAndGet() == 2) {
            try {
              Thread.sleep(lifetime * 3 / 4);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        };

    var client = new CertificateMaterial(clientKeyPair, clientCertificate, clientCertificateBytes);
    var server = new CertificateMaterial(serverKeyPair, serverCertificate, serverCertificateBytes);

    // An event loop of its own, so the stall holds up no other test's server.
    var serverEventLoop = new NioEventLoopGroup(1);

    OpcServerTransport serverTransport =
        bindServerTransport(
            SecurityPolicy.Basic256Sha256,
            MessageSecurityMode.SignAndEncrypt,
            server,
            client.certificate(),
            serverKeysListener,
            OpcTcpServerTransportConfig.newBuilder()
                .setEventLoop(serverEventLoop)
                .setMinimumSecureChannelLifetime(uint(lifetime))
                .setMaximumSecureChannelLifetime(uint(lifetime))
                .build());

    var transport =
        new OpcTcpClientTransport(
            OpcTcpClientTransportConfig.newBuilder().setChannelLifetime(uint(lifetime)).build());

    try {
      transport
          .connect(
              clientApplicationContext(
                  SecurityPolicy.Basic256Sha256,
                  client,
                  server,
                  MessageSecurityMode.SignAndEncrypt,
                  keyset -> clientTokens.countDown()))
          .get();

      Channel channel = transport.getChannelFsm().getChannel().get(5, TimeUnit.SECONDS);

      assertTrue(clientTokens.await(5, TimeUnit.SECONDS), "client did not renew its token");
      assertFalse(
          channel.closeFuture().await(lifetime, TimeUnit.MILLISECONDS),
          "server closed the SecureChannel after answering its Renew");
    } finally {
      disconnectQuietly(transport);
      serverTransport.unbind();
      serverEventLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }
  }

  // Part 6 6.7.7: "a Bad_SecureChannelTokenUnknown error shall be reported if the TokenId refers to
  // a SecurityToken that has expired". The overlap keeps a channel open for a late Renew, not for
  // requests secured with its expired token. A token also expires its lifetime after it was
  // issued when a Renew has replaced it: Part 6 6.7.4 has the server accept the old token "until
  // that SecurityToken expires".
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void requestSecuredWithExpiredTokenIsRefused(boolean replacedByRenew) throws Exception {
    long lifetime = 2_000L;

    OpcServerTransport serverTransport = bindNoneServerTransport(lifetime);

    try (Socket socket = new Socket()) {
      ChannelParameters channelParameters = openRawTcpChannel(socket);
      ChunkEncoder chunkEncoder = new ChunkEncoder(channelParameters);

      writeRawNoneOpenSecureChannelRequest(
          socket, chunkEncoder, 0L, 1L, SecurityTokenRequestType.Issue);
      ChannelSecurityToken token =
          readOpenSecureChannelResponse(socket, channelParameters).getSecurityToken();
      long issuedAt = System.nanoTime();

      writeRawNoneServiceRequest(socket, chunkEncoder, token, 2L);
      ByteBuf answer = Unpooled.wrappedBuffer(readRawMessage(socket));

      assertEquals(
          MessageType.SecureMessage,
          MessageType.fromMediumInt(answer.getMediumLE(0)),
          "server did not answer a request secured with a valid token");

      if (replacedByRenew) {
        // Halfway through the lifetime, so the newer token is still valid when the old one expires.
        assertFalse(
            serverClosesWithin(socket, issuedAt, lifetime / 2),
            "server closed the SecureChannel before its lifetime elapsed");

        writeRawNoneOpenSecureChannelRequest(
            socket,
            chunkEncoder,
            token.getChannelId().longValue(),
            3L,
            SecurityTokenRequestType.Renew);
        readOpenSecureChannelResponse(socket, channelParameters);
      }

      // After the token has expired, and before the close at 125% of its lifetime.
      assertFalse(
          serverClosesWithin(socket, issuedAt, lifetime * 9 / 8),
          "server closed the SecureChannel before the overlap elapsed");

      writeRawNoneServiceRequest(socket, chunkEncoder, token, 4L);
      ByteBuf response = Unpooled.wrappedBuffer(readRawMessage(socket));

      assertEquals(
          MessageType.Error,
          MessageType.fromMediumInt(response.getMediumLE(0)),
          "server answered a request secured with an expired token");
      ErrorMessage error = TcpMessageDecoder.decodeError(response);
      assertEquals(StatusCodes.Bad_SecureChannelTokenUnknown, error.getError().value());
    } finally {
      serverTransport.unbind();
    }
  }

  private void assertSecureChannelRenews(
      SecurityPolicy securityPolicy,
      CertificateMaterial client,
      CertificateMaterial server,
      OpcTcpClientTransportConfig clientConfig,
      OpcTcpServerTransportConfig serverConfig)
      throws Exception {

    assertSecureChannelRenews(
        securityPolicy,
        client,
        server,
        MessageSecurityMode.SignAndEncrypt,
        clientConfig,
        serverConfig);
  }

  private void assertSecureChannelRenews(
      SecurityPolicy securityPolicy,
      CertificateMaterial client,
      CertificateMaterial server,
      MessageSecurityMode messageSecurityMode,
      OpcTcpClientTransportConfig clientConfig,
      OpcTcpServerTransportConfig serverConfig)
      throws Exception {

    CountDownLatch clientTokensCreated = new CountDownLatch(2);
    CountDownLatch serverTokensCreated = new CountDownLatch(2);
    var clientTokenIds = ConcurrentHashMap.<Long>newKeySet();
    var serverTokenIds = ConcurrentHashMap.<Long>newKeySet();
    var serverChannelIds = ConcurrentHashMap.<Long>newKeySet();

    SecurityKeysListener clientKeysListener =
        keyset -> recordToken(keyset, clientTokenIds, clientTokensCreated);
    SecurityKeysListener serverKeysListener =
        keyset -> {
          serverChannelIds.add(keyset.channelId());
          recordToken(keyset, serverTokenIds, serverTokensCreated);
        };

    OpcServerTransport serverTransport =
        bindServerTransport(
            securityPolicy,
            messageSecurityMode,
            server,
            client.certificate(),
            serverKeysListener,
            serverConfig);
    OpcTcpClientTransport transport = new OpcTcpClientTransport(clientConfig);

    try {
      ClientApplicationContext applicationContext =
          clientApplicationContext(
              securityPolicy, client, server, messageSecurityMode, clientKeysListener);

      transport.connect(applicationContext).get();

      assertTrue(
          clientTokensCreated.await(5, TimeUnit.SECONDS),
          "client did not install a renewed SecureChannel token");
      assertTrue(
          serverTokensCreated.await(5, TimeUnit.SECONDS),
          "server did not install a renewed SecureChannel token");
      assertTrue(clientTokenIds.size() >= 2, "client token ids were not renewed");
      assertTrue(serverTokenIds.size() >= 2, "server token ids were not renewed");
      // A refused Renew also yields a second token, from the channel the client reconnects with.
      assertEquals(1, serverChannelIds.size(), "the client reconnected instead of renewing");
    } finally {
      disconnectQuietly(transport);
      serverTransport.unbind();
    }
  }

  private static void recordToken(
      SecurityKeyset keyset, java.util.Set<Long> tokenIds, CountDownLatch latch) {

    tokenIds.add(keyset.tokenId());
    latch.countDown();
  }

  private static void disconnectQuietly(OpcTcpClientTransport transport) {
    try {
      transport.disconnect().get(5, TimeUnit.SECONDS);
    } catch (Exception ignored) {
      // The assertions in these tests are about the OpenSecureChannel path; failed handshakes can
      // leave no connected channel to close.
    }
  }

  private ClientApplicationContext clientApplicationContext(
      SecurityPolicy securityPolicy, CertificateMaterial client, CertificateMaterial server) {

    return clientApplicationContext(
        securityPolicy, client, server, MessageSecurityMode.SignAndEncrypt, null);
  }

  private ClientApplicationContext clientApplicationContext(
      SecurityPolicy securityPolicy,
      CertificateMaterial client,
      CertificateMaterial server,
      MessageSecurityMode messageSecurityMode) {

    return clientApplicationContext(securityPolicy, client, server, messageSecurityMode, null);
  }

  private ClientApplicationContext clientApplicationContext(
      SecurityPolicy securityPolicy,
      CertificateMaterial client,
      CertificateMaterial server,
      MessageSecurityMode messageSecurityMode,
      SecurityKeysListener securityKeysListener) {

    return new ClientApplicationContext() {
      @Override
      public EndpointDescription getEndpoint() {
        return newEndpointDescription(
            securityPolicy, messageSecurityMode, server.certificateBytes());
      }

      @Override
      public Optional<CertificateIdentity> getCertificateIdentity(
          SecurityPolicyProfile securityPolicyProfile) {
        return identity(client.keyPair(), client.certificate());
      }

      @Override
      public CertificateValidator getCertificateValidator() {
        return new TestServerCertificateValidator(server.certificate());
      }

      @Override
      public EncodingContext getEncodingContext() {
        return DefaultEncodingContext.INSTANCE;
      }

      @Override
      public UInteger getRequestTimeout() {
        return uint(5_000);
      }

      @Override
      public SecurityKeysListener getSecurityKeysListener() {
        return securityKeysListener;
      }
    };
  }

  private OpcServerTransport bindNoneServerTransport(long secureChannelLifetime) throws Exception {
    return bindServerTransport(
        SecurityPolicy.None,
        MessageSecurityMode.None,
        new CertificateMaterial(serverKeyPair, serverCertificate, serverCertificateBytes),
        clientCertificate,
        null,
        OpcTcpServerTransportConfig.newBuilder()
            .setMinimumSecureChannelLifetime(uint(secureChannelLifetime))
            .setMaximumSecureChannelLifetime(uint(secureChannelLifetime))
            .build());
  }

  private OpcServerTransport bindServerTransport(
      SecurityPolicy securityPolicy, MessageSecurityMode messageSecurityMode) throws Exception {

    return bindServerTransport(
        securityPolicy,
        messageSecurityMode,
        new CertificateMaterial(serverKeyPair, serverCertificate, serverCertificateBytes),
        clientCertificate);
  }

  private OpcServerTransport bindServerTransport(
      SecurityPolicy securityPolicy,
      MessageSecurityMode messageSecurityMode,
      CertificateMaterial server,
      X509Certificate trustedClientCertificate)
      throws Exception {

    return bindServerTransport(
        securityPolicy,
        messageSecurityMode,
        server,
        trustedClientCertificate,
        null,
        OpcTcpServerTransportConfig.newBuilder().build());
  }

  private OpcServerTransport bindServerTransport(
      SecurityPolicy securityPolicy,
      MessageSecurityMode messageSecurityMode,
      CertificateMaterial server,
      X509Certificate trustedClientCertificate,
      SecurityKeysListener securityKeysListener,
      OpcTcpServerTransportConfig config)
      throws Exception {

    var applicationContext =
        new ServerApplicationContext() {

          // A client opens a channel with SecureChannelId 0 and the server refuses a Renew for it,
          // so a channel given id 0 could never renew.
          private final AtomicLong secureChannelId = new AtomicLong(1L);
          private final AtomicLong secureChannelTokenId = new AtomicLong(0L);

          @Override
          public List<EndpointDescription> getEndpointDescriptions() {
            return List.of(
                newEndpointDescription(
                    securityPolicy, messageSecurityMode, server.certificateBytes()));
          }

          @Override
          public EncodingContext getEncodingContext() {
            return DefaultEncodingContext.INSTANCE;
          }

          @Override
          public CertificateManager getCertificateManager() {
            try {
              return new TestCertificateManager(
                  server.keyPair(),
                  server.certificate(),
                  new TestServerCertificateValidator(trustedClientCertificate));
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          }

          @Override
          public Long getNextSecureChannelId() {
            return secureChannelId.getAndIncrement();
          }

          @Override
          public Long getNextSecureChannelTokenId() {
            return secureChannelTokenId.getAndIncrement();
          }

          @Override
          public CompletableFuture<UaResponseMessageType> handleServiceRequest(
              ServiceRequestContext context, UaRequestMessageType requestMessage) {

            LOGGER.debug("request: {}", requestMessage);

            return CompletableFuture.failedFuture(new RuntimeException("not implemented"));
          }

          @Override
          public SecurityKeysListener getSecurityKeysListener() {
            return securityKeysListener;
          }
        };

    serverAddress = new InetSocketAddress("localhost", allocatePort());
    serverTransport = new OpcTcpServerTransport(config);
    serverTransport.bind(applicationContext, serverAddress);
    return serverTransport;
  }

  private ChannelParameters openRawTcpChannel(Socket socket) throws Exception {
    socket.connect(serverAddress);
    socket.setSoTimeout(3_000);

    EncodingLimits encodingLimits = DefaultEncodingContext.INSTANCE.getEncodingLimits();
    var hello =
        new HelloMessage(
            0L,
            encodingLimits.getMaxChunkSize(),
            encodingLimits.getMaxChunkSize(),
            encodingLimits.getMaxMessageSize(),
            encodingLimits.getMaxChunkCount(),
            endpointUrl());

    ByteBuf helloBuffer = TcpMessageEncoder.encode(hello);
    try {
      writeByteBuf(socket.getOutputStream(), helloBuffer);
    } finally {
      helloBuffer.release();
    }

    byte[] acknowledgeBytes = readRawMessage(socket);
    ByteBuf acknowledgeBuffer = Unpooled.wrappedBuffer(acknowledgeBytes);

    try {
      assertEquals(
          MessageType.Acknowledge, MessageType.fromMediumInt(acknowledgeBuffer.getMediumLE(0)));

      acknowledgeBuffer.skipBytes(3 + 1 + 4);

      AcknowledgeMessage acknowledge = AcknowledgeMessage.decode(acknowledgeBuffer);

      long localReceiveBufferSize =
          Math.min(acknowledge.getSendBufferSize(), encodingLimits.getMaxChunkSize());
      long localSendBufferSize =
          Math.min(acknowledge.getReceiveBufferSize(), encodingLimits.getMaxChunkSize());

      return new ChannelParameters(
          encodingLimits.getMaxMessageSize(),
          Math.toIntExact(localReceiveBufferSize),
          Math.toIntExact(localSendBufferSize),
          encodingLimits.getMaxChunkCount(),
          Math.toIntExact(acknowledge.getMaxMessageSize()),
          Math.toIntExact(acknowledge.getReceiveBufferSize()),
          Math.toIntExact(acknowledge.getSendBufferSize()),
          Math.toIntExact(acknowledge.getMaxChunkCount()));
    } finally {
      acknowledgeBuffer.release();
    }
  }

  private static void writeRawOpenSecureChannelRequest(
      Socket socket,
      ChannelParameters channelParameters,
      SecurityPolicy securityPolicy,
      KeyPair signingKeyPair,
      X509Certificate senderCertificate,
      X509Certificate receiverCertificate,
      ByteString clientNonce)
      throws Exception {

    var secureChannel =
        new ClientSecureChannel(
            signingKeyPair,
            senderCertificate,
            List.of(senderCertificate),
            receiverCertificate,
            List.of(receiverCertificate),
            securityPolicy,
            MessageSecurityMode.SignAndEncrypt);

    secureChannel.setLocalNonce(clientNonce);

    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(5_000), null);

    var request =
        new OpenSecureChannelRequest(
            header,
            uint(0),
            SecurityTokenRequestType.Issue,
            MessageSecurityMode.SignAndEncrypt,
            clientNonce,
            uint(60_000));

    ByteBuf messageBuffer = Unpooled.buffer();
    var binaryEncoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);

    try {
      binaryEncoder.setBuffer(messageBuffer);
      binaryEncoder.encodeMessage(null, request);

      EncodedMessage encodedMessage =
          new ChunkEncoder(channelParameters)
              .encodeAsymmetric(secureChannel, 1L, messageBuffer, MessageType.OpenSecureChannel);

      try {
        for (ByteBuf chunk : encodedMessage.getMessageChunks()) {
          writeByteBuf(socket.getOutputStream(), chunk);
        }
      } finally {
        encodedMessage.getMessageChunks().forEach(ByteBuf::release);
      }
    } finally {
      messageBuffer.release();
    }
  }

  private static void writeRawNoneOpenSecureChannelRequest(
      Socket socket,
      ChunkEncoder chunkEncoder,
      long secureChannelId,
      long requestId,
      SecurityTokenRequestType requestType)
      throws Exception {

    var secureChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
    secureChannel.setChannelId(secureChannelId);

    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(5_000), null);

    var request =
        new OpenSecureChannelRequest(
            header,
            uint(0),
            requestType,
            MessageSecurityMode.None,
            ByteString.NULL_VALUE,
            uint(60_000));

    ByteBuf messageBuffer = Unpooled.buffer();
    var binaryEncoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);

    try {
      binaryEncoder.setBuffer(messageBuffer);
      binaryEncoder.encodeMessage(null, request);

      EncodedMessage encodedMessage =
          chunkEncoder.encodeAsymmetric(
              secureChannel, requestId, messageBuffer, MessageType.OpenSecureChannel);

      try {
        for (ByteBuf chunk : encodedMessage.getMessageChunks()) {
          writeByteBuf(socket.getOutputStream(), chunk);
        }
      } finally {
        encodedMessage.getMessageChunks().forEach(ByteBuf::release);
      }
    } finally {
      messageBuffer.release();
    }
  }

  /** Writes a request secured, over SecurityPolicy None, with {@code token}. */
  private static void writeRawNoneServiceRequest(
      Socket socket, ChunkEncoder chunkEncoder, ChannelSecurityToken token, long requestId)
      throws Exception {

    var secureChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
    secureChannel.setChannelId(token.getChannelId().longValue());
    secureChannel.setChannelSecurity(new ChannelSecurity(null, token));

    var header =
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(requestId), uint(0), null, uint(5_000), null);

    var request = new GetEndpointsRequest(header, null, null, null);

    ByteBuf messageBuffer = Unpooled.buffer();
    var binaryEncoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);

    try {
      binaryEncoder.setBuffer(messageBuffer);
      binaryEncoder.encodeMessage(null, request);

      EncodedMessage encodedMessage =
          chunkEncoder.encodeSymmetric(
              secureChannel, requestId, messageBuffer, MessageType.SecureMessage);

      try {
        for (ByteBuf chunk : encodedMessage.getMessageChunks()) {
          writeByteBuf(socket.getOutputStream(), chunk);
        }
      } finally {
        encodedMessage.getMessageChunks().forEach(ByteBuf::release);
      }
    } finally {
      messageBuffer.release();
    }
  }

  /**
   * Reads the raw socket until {@code millis} have passed since {@code startNanos}, and returns
   * whether the server closed the connection before then. The server must send nothing meanwhile.
   */
  private static boolean serverClosesWithin(Socket socket, long startNanos, long millis)
      throws IOException {

    try {
      while (true) {
        long remaining = millis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (remaining <= 0) {
          return false;
        }

        socket.setSoTimeout((int) remaining);
        try {
          if (socket.getInputStream().read() == -1) {
            return true;
          }
          fail("unexpected byte from the server");
        } catch (SocketTimeoutException e) {
          // Still open.
        } catch (IOException e) {
          return true;
        }
      }
    } finally {
      socket.setSoTimeout(3_000);
    }
  }

  /**
   * Reads and decodes a single {@code None}-policy OpenSecureChannel response from the raw socket.
   * No crypto is required because the channel is unsecured; the chunk is decoded only to recover
   * the server-assigned channel id from the security token.
   */
  private static OpenSecureChannelResponse readOpenSecureChannelResponse(
      Socket socket, ChannelParameters channelParameters) throws Exception {

    byte[] responseBytes = readRawMessage(socket);
    ByteBuf responseBuffer = Unpooled.wrappedBuffer(responseBytes);

    assertEquals(
        MessageType.OpenSecureChannel, MessageType.fromMediumInt(responseBuffer.getMediumLE(0)));

    var secureChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
    var chunkDecoder =
        new ChunkDecoder(channelParameters, DefaultEncodingContext.INSTANCE.getEncodingLimits());

    var message =
        chunkDecoder.decodeAsymmetric(secureChannel, List.of(responseBuffer)).getMessage();

    try {
      var binaryDecoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
      return (OpenSecureChannelResponse) binaryDecoder.setBuffer(message).decodeMessage(null);
    } finally {
      message.release();
    }
  }

  private static void assertRawOpenSecureChannelRejected(Socket socket) throws Exception {
    byte[] responseBytes;

    try {
      responseBytes = readRawMessage(socket);
    } catch (EOFException e) {
      return;
    } catch (SocketTimeoutException e) {
      fail("server did not reject the OpenSecureChannel request");
      return;
    }

    ByteBuf responseBuffer = Unpooled.wrappedBuffer(responseBytes);
    try {
      assertNotEquals(
          MessageType.OpenSecureChannel, MessageType.fromMediumInt(responseBuffer.getMediumLE(0)));
    } finally {
      responseBuffer.release();
    }
  }

  private static void writeByteBuf(OutputStream outputStream, ByteBuf buffer) throws IOException {
    byte[] bytes = new byte[buffer.readableBytes()];
    buffer.getBytes(buffer.readerIndex(), bytes);
    outputStream.write(bytes);
    outputStream.flush();
  }

  private static byte[] readRawMessage(Socket socket) throws IOException {
    InputStream inputStream = socket.getInputStream();
    byte[] header = inputStream.readNBytes(8);

    if (header.length == 0) {
      throw new EOFException("connection closed");
    }
    if (header.length < 8) {
      throw new EOFException("incomplete message header");
    }

    int messageLength =
        (header[4] & 0xFF)
            | ((header[5] & 0xFF) << 8)
            | ((header[6] & 0xFF) << 16)
            | ((header[7] & 0xFF) << 24);
    byte[] message = Arrays.copyOf(header, messageLength);
    byte[] body = inputStream.readNBytes(messageLength - 8);

    if (body.length < messageLength - 8) {
      throw new EOFException("incomplete message body");
    }

    System.arraycopy(body, 0, message, 8, body.length);

    return message;
  }

  private static ByteString malformedNistP256PublicKey() {
    byte[] offCurvePoint = new byte[64];
    offCurvePoint[63] = 1;

    return ByteString.of(offCurvePoint);
  }

  private static ByteString malformedNistP384PublicKey() {
    byte[] offCurvePoint = new byte[96];
    offCurvePoint[95] = 1;

    return ByteString.of(offCurvePoint);
  }

  private static ByteString malformedBrainpoolP256PublicKey() {
    byte[] offCurvePoint = new byte[64];
    offCurvePoint[63] = 1;

    return ByteString.of(offCurvePoint);
  }

  private static ByteString malformedBrainpoolP384PublicKey() {
    byte[] offCurvePoint = new byte[96];
    offCurvePoint[95] = 1;

    return ByteString.of(offCurvePoint);
  }

  private static ByteString malformedX25519PublicKey() {
    byte[] lowOrderPoint = new byte[32];
    lowOrderPoint[0] = 1;

    return ByteString.of(lowOrderPoint);
  }

  private static ByteString malformedX448PublicKey() {
    byte[] lowOrderPoint = new byte[56];
    lowOrderPoint[0] = 1;

    return ByteString.of(lowOrderPoint);
  }

  private static ByteString malformedFfdhe3072PublicKey() {
    return ByteString.of(new byte[FiniteFieldDhKeyAgreementUtil.FFDHE_3072_PUBLIC_KEY_LENGTH]);
  }

  private EndpointDescription newEndpointDescription(
      SecurityPolicy securityPolicy, MessageSecurityMode messageSecurityMode) {

    return newEndpointDescription(securityPolicy, messageSecurityMode, serverCertificateBytes);
  }

  private EndpointDescription newEndpointDescription(
      SecurityPolicy securityPolicy, MessageSecurityMode messageSecurityMode, byte[] certificate) {

    return new EndpointDescription(
        endpointUrl(),
        new ApplicationDescription(
            "uri:server",
            "productUri",
            LocalizedText.NULL_VALUE,
            ApplicationType.Server,
            null,
            null,
            new String[] {endpointUrl()}),
        ByteString.of(certificate),
        messageSecurityMode,
        securityPolicy.getUri(),
        new UserTokenPolicy[] {
          new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null)
        },
        TransportProfile.TCP_UASC_UABINARY.getUri(),
        ubyte(0));
  }

  private String endpointUrl() {
    return "opc.tcp://localhost:" + serverAddress.getPort();
  }

  private static CertificateMaterial nistP256Certificate(String commonName) throws Exception {
    return eccCertificate(SelfSignedCertificateGenerator.generateNistP256KeyPair(), commonName);
  }

  private static CertificateMaterial nistP384Certificate(String commonName) throws Exception {
    return eccCertificate(SelfSignedCertificateGenerator.generateNistP384KeyPair(), commonName);
  }

  private static CertificateMaterial ed25519Certificate(String commonName) throws Exception {
    return eccCertificate(SelfSignedCertificateGenerator.generateEd25519KeyPair(), commonName);
  }

  private static CertificateMaterial ed448Certificate(String commonName) throws Exception {
    return eccCertificate(SelfSignedCertificateGenerator.generateEd448KeyPair(), commonName);
  }

  private static CertificateMaterial brainpoolP256Certificate(String commonName) throws Exception {
    return eccCertificate(
        SelfSignedCertificateGenerator.generateBrainpoolP256r1KeyPair(), commonName);
  }

  private static CertificateMaterial brainpoolP384Certificate(String commonName) throws Exception {
    return eccCertificate(
        SelfSignedCertificateGenerator.generateBrainpoolP384r1KeyPair(), commonName);
  }

  private static CertificateMaterial rsaCertificate(String commonName) throws Exception {
    KeyPair keyPair = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    X509Certificate certificate =
        new SelfSignedCertificateBuilder(keyPair)
            .setCommonName(commonName)
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:test:" + commonName)
            .build();

    return new CertificateMaterial(keyPair, certificate, certificate.getEncoded());
  }

  private static CertificateMaterial eccCertificate(KeyPair keyPair, String commonName)
      throws Exception {

    X509Certificate certificate =
        SelfSignedCertificateBuilder.forEccApplicationCertificate(keyPair)
            .setCommonName(commonName)
            .setOrganization("Eclipse Milo")
            .setApplicationUri("urn:test:" + commonName)
            .build();

    return new CertificateMaterial(keyPair, certificate, certificate.getEncoded());
  }

  private enum KeyFamily {
    NIST_P256,
    NIST_P384,
    BRAINPOOL_P256,
    BRAINPOOL_P384,
    ED25519,
    ED448,
    RSA_DH
  }

  private record FamilyMaterial(
      CertificateMaterial client,
      CertificateMaterial server,
      CertificateMaterial wrongServer,
      CertificateMaterial mismatchedClient) {}

  private record EnhancedSecurityParameters(
      SecurityPolicy securityPolicy,
      CertificateMaterial client,
      CertificateMaterial server,
      CertificateMaterial wrongServer,
      CertificateMaterial mismatchedClient,
      ByteString malformedEphemeralPublicKey) {}

  // Transport-level contexts are fixed-identity stubs: the same identity is presented regardless of
  // the requested profile, leaving policy compatibility to the client message handler.
  private static Optional<CertificateIdentity> identity(
      KeyPair keyPair, X509Certificate certificate) {

    DefaultCertificateGroup group =
        DefaultCertificateGroup.forIdentity(
            keyPair,
            new X509Certificate[] {certificate},
            new MemoryTrustListManager(),
            new MemoryCertificateQuarantine(),
            new CertificateValidator.InsecureCertificateValidator());

    return group.getCertificateIdentities().stream().findFirst();
  }

  private record CertificateMaterial(
      KeyPair keyPair, X509Certificate certificate, byte[] certificateBytes) {}
}
