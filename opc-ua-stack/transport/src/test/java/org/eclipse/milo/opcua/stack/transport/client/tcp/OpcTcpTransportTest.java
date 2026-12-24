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
import java.util.ArrayList;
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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity.SecurityKeys;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder.EncodedMessage;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeysListener;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeyset;
import org.eclipse.milo.opcua.stack.core.channel.messages.AcknowledgeMessage;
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
import org.eclipse.milo.opcua.stack.core.types.structured.CloseSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.GetEndpointsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.ChannelStateObservable.ChannelState;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.SecureChannelHandshakeException;
import org.eclipse.milo.opcua.stack.transport.client.uasc.ClientSecureChannel;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfigBuilder;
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

  private static final String FALLBACK_THREAD = "milo-rejected-execution-fallback-";

  private static final Map<KeyFamily, FamilyMaterial> CACHED_MATERIALS = new ConcurrentHashMap<>();

  // The client renews at 75% of the lifetime and the server closes the channel at 125%, so a
  // Renew has half the lifetime, 1 s, to be sent and processed under load.
  private static final long RENEWAL_TEST_LIFETIME = 2_000L;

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

  // The channel state machine completes connect() and disconnect() from inside a transition, and
  // the transport defers each completion until it has published the new channel state. A
  // completion the executor rejects must still run, on a fallback thread, after that state is
  // published, and the state machine's own steps must run there too.
  @Test
  void connectAndDisconnectCompleteOnFallbackWhileTheExecutorRejects() throws Exception {
    OpcServerTransport serverTransport =
        bindServerTransport(SecurityPolicy.None, MessageSecurityMode.None);

    var clientEventLoop = new NioEventLoopGroup(1);
    ExecutorService rejecting =
        new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
          @Override
          public void execute(Runnable command) {
            throw new RejectedExecutionException("saturated");
          }
        };

    try {
      var transport =
          new OpcTcpClientTransport(
              OpcTcpClientTransportConfig.newBuilder()
                  .setEventLoop(clientEventLoop)
                  .setExecutor(rejecting)
                  .build());

      String connectedOn =
          observeCompletion(
                  transport, () -> transport.connect(noSecurityClientApplicationContext()))
              .get(5, TimeUnit.SECONDS);
      assertTrue(connectedOn.startsWith(FALLBACK_THREAD), connectedOn);
      assertTrue(connectedOn.endsWith(" " + ChannelState.CONNECTED), connectedOn);

      String disconnectedOn =
          observeCompletion(transport, transport::disconnect).get(5, TimeUnit.SECONDS);
      assertTrue(disconnectedOn.startsWith(FALLBACK_THREAD), disconnectedOn);
      assertTrue(disconnectedOn.endsWith(" " + ChannelState.DISCONNECTED), disconnectedOn);
    } finally {
      clientEventLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS);
      rejecting.shutdownNow();
      serverTransport.unbind();
    }
  }

  private static CompletableFuture<String> observeCompletion(
      OpcTcpClientTransport transport, Supplier<CompletableFuture<Unit>> operation) {

    // Gate the dedicated client event loop so the handshake or socket close cannot race the
    // continuation registration. A continuation attached after completion runs on the caller.
    var release = new CompletableFuture<Void>();
    transport.getConfig().getEventLoop().execute(release::join);

    try {
      return operation
          .get()
          .thenApply(u -> Thread.currentThread().getName() + " " + transport.getChannelState());
    } finally {
      release.complete(null);
    }
  }

  // The pipeline customizer runs after the UASC handlers are installed, as
  // OpcTcpClientTransportConfigBuilder documents. A handler it adds at the tail therefore never
  // sees
  // the client's Hello, which the acknowledge handler writes toward the head; one it adds at the
  // head does, carrying the endpoint URL of the application's endpoint.
  @Test
  void customizerRunsAfterUascHandlersAndHelloCarriesEndpointUrl() throws Exception {
    OpcServerTransport serverTransport =
        bindServerTransport(SecurityPolicy.None, MessageSecurityMode.None);

    ClientApplicationContext applicationContext = noSecurityClientApplicationContext();

    var helloSeenAtTail = new AtomicBoolean(false);
    var helloEndpointUrl = new CompletableFuture<String>();

    OpcTcpClientTransportConfig config =
        OpcTcpClientTransportConfig.newBuilder()
            .setChannelPipelineCustomizer(
                pipeline -> {
                  pipeline.addFirst(
                      new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void write(
                            ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
                            throws Exception {

                          if (msg instanceof ByteBuf buffer && isHello(buffer)) {
                            HelloMessage hello = TcpMessageDecoder.decodeHello(buffer.duplicate());
                            helloEndpointUrl.complete(hello.getEndpointUrl());
                          }
                          super.write(ctx, msg, promise);
                        }
                      });

                  pipeline.addLast(
                      new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void write(
                            ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
                            throws Exception {

                          if (msg instanceof ByteBuf buffer && isHello(buffer)) {
                            helloSeenAtTail.set(true);
                          }
                          super.write(ctx, msg, promise);
                        }
                      });
                })
            .build();

    var transport = new OpcTcpClientTransport(config);

    try {
      transport.connect(applicationContext).get(5, TimeUnit.SECONDS);

      assertEquals(
          applicationContext.getEndpoint().getEndpointUrl(),
          helloEndpointUrl.get(5, TimeUnit.SECONDS));
      assertFalse(helloSeenAtTail.get(), "a tail handler must not see the client Hello");
    } finally {
      disconnectQuietly(transport);
      serverTransport.unbind();
    }
  }

  private static boolean isHello(ByteBuf buffer) {
    return buffer.readableBytes() >= 3
        && buffer.getByte(buffer.readerIndex()) == 'H'
        && buffer.getByte(buffer.readerIndex() + 1) == 'E'
        && buffer.getByte(buffer.readerIndex() + 2) == 'L';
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
        OpcTcpClientTransportConfig.newBuilder()
            .setChannelLifetime(uint(RENEWAL_TEST_LIFETIME))
            .build(),
        lifetimeConfig(RENEWAL_TEST_LIFETIME).build());
  }

  @Test
  void secureChannelRenewsWithCurrentEnhancedSignPolicy() throws Exception {
    EnhancedSecurityParameters parameters = enhancedParameters(SecurityPolicy.ECC_nistP256_AesGcm);

    assertSecureChannelRenews(
        parameters.securityPolicy(),
        parameters.client(),
        parameters.server(),
        MessageSecurityMode.Sign,
        OpcTcpClientTransportConfig.newBuilder()
            .setChannelLifetime(uint(RENEWAL_TEST_LIFETIME))
            .build(),
        lifetimeConfig(RENEWAL_TEST_LIFETIME).build());
  }

  // RSA renewal is the long-standing path; exercising it here protects legacy
  // OpenSecureChannel Issue/Renew behavior while ECC renewal support evolves beside it.
  @Test
  void secureChannelRenewsWithRsaPolicy() throws Exception {
    assertSecureChannelRenews(
        SecurityPolicy.Basic256Sha256,
        new CertificateMaterial(clientKeyPair, clientCertificate, clientCertificateBytes),
        new CertificateMaterial(serverKeyPair, serverCertificate, serverCertificateBytes),
        OpcTcpClientTransportConfig.newBuilder()
            .setChannelLifetime(uint(RENEWAL_TEST_LIFETIME))
            .build(),
        lifetimeConfig(RENEWAL_TEST_LIFETIME).build());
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
      writeRawIssueOpenSecureChannelRequest(socket, chunkEncoder, 0L, 1L);
      OpenSecureChannelResponse firstResponse =
          readOpenSecureChannelResponse(socket, channelParameters);
      long establishedChannelId = firstResponse.getSecurityToken().getChannelId().longValue();

      // A second valid Issue on the now-established channel must be rejected rather than re-issued.
      writeRawIssueOpenSecureChannelRequest(socket, chunkEncoder, establishedChannelId, 2L);
      assertRawOpenSecureChannelRejected(socket);
    } finally {
      serverTransport.unbind();
    }
  }

  // Part 4 5.6.2.1: "Each SecureChannel exists until it is explicitly closed or until the last
  // token has expired and the overlap period has elapsed." The server closed the channel at 100%
  // of the lifetime, so a Renew sent a little after that found it closed.
  @Test
  void renewAfterLifetimeWithinOverlapRenewsSecureChannel() throws Exception {
    long lifetime = 4_000L;

    OpcServerTransport serverTransport =
        bindServerTransport(
            SecurityPolicy.None, MessageSecurityMode.None, null, lifetimeConfig(lifetime).build());

    try (var channel = new RawSecureChannel(SecurityPolicy.None, MessageSecurityMode.None)) {
      ChannelSecurityToken issued = channel.openSecureChannel(SecurityTokenRequestType.Issue);
      long issuedAt = System.nanoTime();

      // At 110% the token has expired, and 600 ms of the overlap remain.
      assertFalse(
          channel.serverClosesWithin(issuedAt, lifetime * 110 / 100),
          "server closed the SecureChannel before the overlap elapsed");

      ChannelSecurityToken renewed = channel.openSecureChannel(SecurityTokenRequestType.Renew);

      assertEquals(issued.getChannelId(), renewed.getChannelId());
      assertNotEquals(issued.getTokenId(), renewed.getTokenId());
    } finally {
      serverTransport.unbind();
    }
  }

  // A Renew that reaches the server in time must not lose its channel to the lifetime close. The
  // close ran on a shared timer thread, so it could fire while the event loop was still processing
  // the Renew: the server answered the Renew, then closed the channel just after the client
  // installed the new token. Here the server's application stalls the event loop as it hands out
  // the Renew's token id, which stands in for a busy event loop or slow key derivation. The client
  // renews at 75% of the lifetime, and the stall runs past the close due at 125%.
  @Test
  void renewProcessedPastCloseDeadlineKeepsSecureChannelOpen() throws Exception {
    long lifetime = 1_000L;

    var tokenIds = new AtomicLong(0L);
    var renewedAt = new AtomicLong(0L);

    LongSupplier nextSecureChannelTokenId =
        () -> {
          long tokenId = tokenIds.getAndIncrement();
          if (tokenId == 1L) {
            sleepUninterruptibly(lifetime * 3 / 4);
            renewedAt.set(System.nanoTime());
          }
          return tokenId;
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
            null,
            lifetimeConfig(lifetime).setEventLoop(serverEventLoop).build(),
            nextSecureChannelTokenId);

    var transport =
        new OpcTcpClientTransport(
            OpcTcpClientTransportConfig.newBuilder().setChannelLifetime(uint(lifetime)).build());

    var clientTokens = new CountDownLatch(2);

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

      // A close that came due during the stall runs right after the Renew is answered. Watch the
      // channel until the renewed token expires, before the close its own lifetime brings.
      long untilRenewedTokenExpires = lifetime - elapsedMillis(renewedAt.get());

      assertFalse(
          channel.closeFuture().await(untilRenewedTokenExpires, TimeUnit.MILLISECONDS),
          "server closed the SecureChannel after answering its Renew");
    } finally {
      disconnectQuietly(transport);
      serverTransport.unbind();
      serverEventLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }
  }

  // Part 4 5.6.2.2: a token expires once its lifetime, added to its CreatedAt time, has passed, and
  // the channel's close counts from the same instant. The server armed the close only after its
  // SecurityKeysListener returned, so a slow listener lengthened the overlap by its own delay.
  @Test
  void slowSecurityKeysListenerDoesNotDelayLifetimeClose() throws Exception {
    long lifetime = 2_000L;
    long stall = 1_000L;

    var keysCreatedAt = new AtomicLong(0L);

    SecurityKeysListener serverKeysListener =
        keyset -> {
          keysCreatedAt.compareAndSet(0L, System.nanoTime());
          sleepUninterruptibly(stall);
        };

    // An event loop of its own, so the stall holds up no other test's server.
    var serverEventLoop = new NioEventLoopGroup(1);

    OpcServerTransport serverTransport =
        bindServerTransport(
            SecurityPolicy.Basic256Sha256,
            MessageSecurityMode.Sign,
            serverKeysListener,
            lifetimeConfig(lifetime).setEventLoop(serverEventLoop).build());

    try (var channel =
        new RawSecureChannel(SecurityPolicy.Basic256Sha256, MessageSecurityMode.Sign)) {
      channel.openSecureChannel(SecurityTokenRequestType.Issue);

      // The close is due 2.5 s after the token was issued, not 2.5 s after the listener returned.
      assertTrue(
          channel.serverClosesWithin(keysCreatedAt.get(), lifetime * 5 / 4 + stall / 2),
          "server delayed the SecureChannel's close by the time its listener took");
    } finally {
      serverTransport.unbind();
      serverEventLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }
  }

  // Part 6 6.7.7: "If the Message is secured with symmetric algorithms, then a
  // Bad_SecureChannelTokenUnknown error shall be reported if the TokenId refers to a SecurityToken
  // that has expired", and the server sends the Error and closes the channel. The overlap keeps a
  // channel open for a late Renew, not for requests secured with its expired token. Part 6 6.7.4
  // has the server accept a token that a Renew replaced "until that SecurityToken expires": still
  // after the Renew, and no longer once its own lifetime has passed.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void signedRequestSecuredWithExpiredTokenIsRefused(boolean replacedByRenew) throws Exception {
    long lifetime = 4_000L;

    OpcServerTransport serverTransport =
        bindServerTransport(
            SecurityPolicy.Basic256Sha256,
            MessageSecurityMode.Sign,
            null,
            lifetimeConfig(lifetime).build());

    try (var channel =
        new RawSecureChannel(SecurityPolicy.Basic256Sha256, MessageSecurityMode.Sign)) {
      ChannelSecurityToken token = channel.openSecureChannel(SecurityTokenRequestType.Issue);
      long issuedAt = System.nanoTime();

      if (replacedByRenew) {
        // Halfway through the lifetime, so the newer token is still valid when this one expires.
        assertFalse(
            channel.serverClosesWithin(issuedAt, lifetime / 2),
            "server closed the SecureChannel before its lifetime elapsed");

        channel.openSecureChannel(SecurityTokenRequestType.Renew);
      }

      channel.sendRequest(token);
      assertEquals(
          MessageType.SecureMessage,
          channel.readMessageType(),
          "server refused a request secured with a token that had not expired");

      // After the token has expired, and before the close at 125% of its lifetime.
      assertFalse(
          channel.serverClosesWithin(issuedAt, lifetime * 9 / 8),
          "server closed the SecureChannel before the overlap elapsed");

      channel.sendRequest(token);
      assertEquals(
          List.of(StatusCodes.Bad_SecureChannelTokenUnknown),
          channel.readErrorsUntilClose(),
          "server did not refuse the expired token with one Error and close the channel");
    } finally {
      serverTransport.unbind();
    }
  }

  // Part 6 6.7.4, of SecurityMode None: "Receivers shall still ignore invalid or expired
  // TokenIds". A request on an unsecured channel is answered in the overlap, though its token has
  // expired.
  @Test
  void unsecuredRequestWithExpiredTokenIsAnswered() throws Exception {
    long lifetime = 4_000L;

    OpcServerTransport serverTransport =
        bindServerTransport(
            SecurityPolicy.None, MessageSecurityMode.None, null, lifetimeConfig(lifetime).build());

    try (var channel = new RawSecureChannel(SecurityPolicy.None, MessageSecurityMode.None)) {
      ChannelSecurityToken token = channel.openSecureChannel(SecurityTokenRequestType.Issue);
      long issuedAt = System.nanoTime();

      assertFalse(
          channel.serverClosesWithin(issuedAt, lifetime * 9 / 8),
          "server closed the SecureChannel before the overlap elapsed");

      channel.sendRequest(token);
      assertEquals(
          MessageType.SecureMessage,
          channel.readMessageType(),
          "server refused an unsecured request because its TokenId had expired");
    } finally {
      serverTransport.unbind();
    }
  }

  // Part 6 7.1.4: a server that finds a CloseSecureChannel request fails its security checks
  // "shall report the error and close the socket". One secured with an expired token is refused
  // with an Error before the close; one secured with a valid token just closes the channel.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closeSecureChannelSecuredWithExpiredTokenIsRefused(boolean tokenExpired) throws Exception {
    long lifetime = 4_000L;

    OpcServerTransport serverTransport =
        bindServerTransport(
            SecurityPolicy.Basic256Sha256,
            MessageSecurityMode.Sign,
            null,
            lifetimeConfig(lifetime).build());

    try (var channel =
        new RawSecureChannel(SecurityPolicy.Basic256Sha256, MessageSecurityMode.Sign)) {
      ChannelSecurityToken token = channel.openSecureChannel(SecurityTokenRequestType.Issue);
      long issuedAt = System.nanoTime();

      // Halfway through the lifetime, or after the token has expired and before the close.
      long sendAt = tokenExpired ? lifetime * 9 / 8 : lifetime / 2;
      assertFalse(
          channel.serverClosesWithin(issuedAt, sendAt),
          "server closed the SecureChannel before the overlap elapsed");

      channel.sendCloseSecureChannel(token);

      List<Long> expectedErrors =
          tokenExpired ? List.of(StatusCodes.Bad_SecureChannelTokenUnknown) : List.of();
      assertEquals(expectedErrors, channel.readErrorsUntilClose());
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

  private static OpcTcpServerTransportConfigBuilder lifetimeConfig(long secureChannelLifetime) {
    return OpcTcpServerTransportConfig.newBuilder()
        .setMinimumSecureChannelLifetime(uint(secureChannelLifetime))
        .setMaximumSecureChannelLifetime(uint(secureChannelLifetime));
  }

  /** Binds a server with the fixture's RSA certificates, trusting the fixture's client. */
  private OpcServerTransport bindServerTransport(
      SecurityPolicy securityPolicy,
      MessageSecurityMode messageSecurityMode,
      SecurityKeysListener securityKeysListener,
      OpcTcpServerTransportConfig config)
      throws Exception {

    return bindServerTransport(
        securityPolicy,
        messageSecurityMode,
        new CertificateMaterial(serverKeyPair, serverCertificate, serverCertificateBytes),
        clientCertificate,
        securityKeysListener,
        config);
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

    var secureChannelTokenIds = new AtomicLong(0L);

    return bindServerTransport(
        securityPolicy,
        messageSecurityMode,
        server,
        trustedClientCertificate,
        securityKeysListener,
        config,
        secureChannelTokenIds::getAndIncrement);
  }

  private OpcServerTransport bindServerTransport(
      SecurityPolicy securityPolicy,
      MessageSecurityMode messageSecurityMode,
      CertificateMaterial server,
      X509Certificate trustedClientCertificate,
      SecurityKeysListener securityKeysListener,
      OpcTcpServerTransportConfig config,
      LongSupplier nextSecureChannelTokenId)
      throws Exception {

    var applicationContext =
        new ServerApplicationContext() {

          // A client opens a channel with SecureChannelId 0 and the server refuses a Renew for it,
          // so a channel given id 0 could never renew.
          private final AtomicLong secureChannelId = new AtomicLong(1L);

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
            return nextSecureChannelTokenId.getAsLong();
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

  private static void writeRawIssueOpenSecureChannelRequest(
      Socket socket, ChunkEncoder chunkEncoder, long secureChannelId, long requestId)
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
            SecurityTokenRequestType.Issue,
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

  /**
   * A client SecureChannel over a raw socket, so a test decides when it renews and which of its
   * tokens secures each message. The fixture's RSA certificates secure a channel that isn't
   * SecurityPolicy None.
   */
  private final class RawSecureChannel implements AutoCloseable {

    private final Socket socket = new Socket();
    private final ClientSecureChannel secureChannel;
    private final ChannelParameters channelParameters;
    private final ChunkEncoder chunkEncoder;

    private long lastRequestId = 0L;

    RawSecureChannel(SecurityPolicy securityPolicy, MessageSecurityMode securityMode)
        throws Exception {

      channelParameters = openRawTcpChannel(socket);
      chunkEncoder = new ChunkEncoder(channelParameters);

      secureChannel =
          securityPolicy == SecurityPolicy.None
              ? new ClientSecureChannel(securityPolicy, securityMode)
              : new ClientSecureChannel(
                  clientKeyPair,
                  clientCertificate,
                  List.of(clientCertificate),
                  serverCertificate,
                  List.of(serverCertificate),
                  securityPolicy,
                  securityMode);
    }

    /** Issues or renews a token and installs it, keeping the token it replaces as the previous. */
    ChannelSecurityToken openSecureChannel(SecurityTokenRequestType requestType) throws Exception {
      boolean secured = secureChannel.getSecurityPolicy() != SecurityPolicy.None;

      ByteString clientNonce =
          secured
              ? NonceUtil.generateNonce(secureChannel.getSecurityPolicy())
              : ByteString.NULL_VALUE;
      secureChannel.setLocalNonce(clientNonce);

      write(
          new OpenSecureChannelRequest(
              requestHeader(),
              uint(0),
              requestType,
              secureChannel.getMessageSecurityMode(),
              clientNonce,
              uint(60_000)),
          MessageType.OpenSecureChannel);

      OpenSecureChannelResponse response = readOpenSecureChannelResponse();
      ChannelSecurityToken token = response.getSecurityToken();

      SecurityKeys keys = null;
      if (secured) {
        secureChannel.setRemoteNonce(response.getServerNonce());
        keys =
            ChannelSecurity.generateKeyPair(secureChannel, clientNonce, response.getServerNonce());
      }

      ChannelSecurity replaced = secureChannel.getChannelSecurity();
      secureChannel.setChannelId(token.getChannelId().longValue());
      secureChannel.setChannelSecurity(
          new ChannelSecurity(
              keys,
              token,
              replaced != null ? replaced.getCurrentKeys() : null,
              replaced != null ? replaced.getCurrentToken() : null));

      return token;
    }

    /** Sends a request secured with {@code token}, the channel's current or previous token. */
    void sendRequest(ChannelSecurityToken token) throws Exception {
      writeSecuredWith(
          token,
          new GetEndpointsRequest(requestHeader(), null, null, null),
          MessageType.SecureMessage);
    }

    /** Sends a CloseSecureChannel request secured with {@code token}. */
    void sendCloseSecureChannel(ChannelSecurityToken token) throws Exception {
      writeSecuredWith(
          token, new CloseSecureChannelRequest(requestHeader()), MessageType.CloseSecureChannel);
    }

    MessageType readMessageType() throws Exception {
      return MessageType.fromMediumInt(
          Unpooled.wrappedBuffer(readRawMessage(socket)).getMediumLE(0));
    }

    /**
     * Reads until the server closes the connection, and returns the status of each Error message it
     * sent before closing. The server must send nothing else.
     */
    List<Long> readErrorsUntilClose() throws Exception {
      var errors = new ArrayList<Long>();

      while (true) {
        ByteBuf message;
        try {
          message = Unpooled.wrappedBuffer(readRawMessage(socket));
        } catch (SocketTimeoutException e) {
          return fail("server neither answered nor closed the connection");
        } catch (IOException e) {
          return errors;
        }

        assertEquals(
            MessageType.Error,
            MessageType.fromMediumInt(message.getMediumLE(0)),
            "server answered instead of closing the connection");

        errors.add(TcpMessageDecoder.decodeError(message).getError().value());
      }
    }

    boolean serverClosesWithin(long startNanos, long millis) throws IOException {
      return OpcTcpTransportTest.serverClosesWithin(socket, startNanos, millis);
    }

    @Override
    public void close() throws IOException {
      socket.close();
    }

    private void writeSecuredWith(
        ChannelSecurityToken token, UaRequestMessageType request, MessageType messageType)
        throws Exception {

      ChannelSecurity installed = secureChannel.getChannelSecurity();

      SecurityKeys keys =
          token.getTokenId().equals(installed.getCurrentToken().getTokenId())
              ? installed.getCurrentKeys()
              : installed.getPreviousKeys().orElse(null);

      secureChannel.setChannelSecurity(new ChannelSecurity(keys, token));
      try {
        write(request, messageType);
      } finally {
        secureChannel.setChannelSecurity(installed);
      }
    }

    private void write(UaRequestMessageType request, MessageType messageType) throws Exception {
      ByteBuf messageBuffer = Unpooled.buffer();

      try {
        var binaryEncoder = new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE);
        binaryEncoder.setBuffer(messageBuffer);
        binaryEncoder.encodeMessage(null, request);

        long requestId = ++lastRequestId;
        EncodedMessage encodedMessage =
            messageType == MessageType.OpenSecureChannel
                ? chunkEncoder.encodeAsymmetric(
                    secureChannel, requestId, messageBuffer, messageType)
                : chunkEncoder.encodeSymmetric(
                    secureChannel, requestId, messageBuffer, messageType);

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

    private OpenSecureChannelResponse readOpenSecureChannelResponse() throws Exception {
      ByteBuf responseBuffer = Unpooled.wrappedBuffer(readRawMessage(socket));

      assertEquals(
          MessageType.OpenSecureChannel,
          MessageType.fromMediumInt(responseBuffer.getMediumLE(0)),
          "server did not answer the OpenSecureChannel request");

      var chunkDecoder =
          new ChunkDecoder(channelParameters, DefaultEncodingContext.INSTANCE.getEncodingLimits());
      ByteBuf message =
          chunkDecoder.decodeAsymmetric(secureChannel, List.of(responseBuffer)).getMessage();

      try {
        var binaryDecoder = new OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE);
        return (OpenSecureChannelResponse) binaryDecoder.setBuffer(message).decodeMessage(null);
      } finally {
        message.release();
      }
    }

    private RequestHeader requestHeader() {
      return new RequestHeader(
          NodeId.NULL_VALUE,
          DateTime.now(),
          uint(lastRequestId + 1),
          uint(0),
          null,
          uint(5_000),
          null);
    }
  }

  private static long elapsedMillis(long startNanos) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
  }

  private static void sleepUninterruptibly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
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
        long remaining = millis - elapsedMillis(startNanos);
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

  /**
   * Assert that the server refused an OpenSecureChannel request. A server that issues a token keeps
   * the connection open. One that refuses the request closes it, with no reply, after an Error, or,
   * once the request's security is verified, after an OpenSecureChannel message that carries a
   * ServiceFault (Part 6 §6.7.4).
   */
  private static void assertRawOpenSecureChannelRejected(Socket socket) throws Exception {
    try {
      readRawMessage(socket);
      readRawMessage(socket);

      fail("server sent a second message instead of closing the connection");
    } catch (EOFException e) {
      // The server closed the connection.
    } catch (SocketTimeoutException e) {
      fail("server kept the connection open after the OpenSecureChannel request");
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
