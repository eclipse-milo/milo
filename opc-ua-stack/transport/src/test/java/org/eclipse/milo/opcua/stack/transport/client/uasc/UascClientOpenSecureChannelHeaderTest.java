/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client.uasc;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.HashedWheelTimer;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeysListener;
import org.eclipse.milo.opcua.stack.core.channel.ServerSecureChannel;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.OpenSecureChannelResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.tcp.SecurityFixture;
import org.eclipse.milo.opcua.stack.transport.client.tcp.TestServerCertificateValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Checks the client makes on the security header of an OpenSecureChannel response. */
class UascClientOpenSecureChannelHeaderTest extends SecurityFixture {

  private static final SecurityPolicy POLICY = SecurityPolicy.Basic256Sha256;

  private static final ChannelParameters PARAMETERS =
      new ChannelParameters(65535, 65535, 8192, 0, 65535, 65535, 8192, 0);

  private final HashedWheelTimer wheelTimer = new HashedWheelTimer();
  private final AtomicInteger tokensInstalled = new AtomicInteger();
  private final CompletableFuture<ClientSecureChannel> handshake = new CompletableFuture<>();
  private final ServerSide server = new ServerSide();
  private EmbeddedChannel channel;

  @BeforeEach
  void openChannel() throws Exception {
    server.setKeyPair(serverKeyPair);
    server.setLocalCertificate(serverCertificate);
    server.setLocalCertificateChain(new X509Certificate[] {serverCertificate});
    server.setRemoteCertificate(clientCertificateBytes);
    server.setSecurityPolicy(POLICY);
    server.setMessageSecurityMode(MessageSecurityMode.SignAndEncrypt);
    server.setChannelId(1);

    channel = new EmbeddedChannel();
    channel
        .pipeline()
        .addLast(
            new UascClientMessageHandler(
                config(),
                application(),
                new AtomicLong(1)::getAndIncrement,
                handshake,
                new ArrayList<>(),
                PARAMETERS));
    channel.runPendingTasks();
  }

  @AfterEach
  void closeChannel() {
    channel.finishAndReleaseAll();
    wheelTimer.stop();
  }

  // Part 6 §6.7.7: the response has the SecurityPolicy of the request, and a thumbprint that is not
  // the receiver's is Bad_CertificateInvalid, whoever the sender is. The key of the endpoint's
  // certificate signs each response here, so decryption and signature are fine and only the header
  // shows the mismatch. The client used to complete the handshake with "None" and with another
  // trusted sender.
  //
  // A valid response arrives in the same read. Netty hands it over while the channel closes, and it
  // must not install its token then.
  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedHeaders")
  void refusesResponseWhoseHeaderDoesNotMatchTheChannel(
      String name,
      SecurityPolicy policy,
      X509Certificate sender,
      X509Certificate receiver,
      long expectedStatus)
      throws Exception {

    server.setHeader(policy, sender, receiver);
    ByteBuf refused = server.response(1);

    server.setHeader(POLICY, serverCertificate, clientCertificate);
    ByteBuf valid = server.response(2);

    channel.writeInbound(Unpooled.wrappedBuffer(refused, valid));

    assertEquals(expectedStatus, handshakeFailure());
    assertEquals(0, tokensInstalled.get(), "no token is installed on a failed channel");
  }

  // The same goes for a valid response behind one whose header is right, but that is not intact.
  @Test
  void discardsResponseBehindOneThatIsNotIntact() throws Exception {
    server.setHeader(POLICY, serverCertificate, clientCertificate);

    ByteBuf damaged = server.response(1);
    int lastByte = damaged.writerIndex() - 1;
    damaged.setByte(lastByte, damaged.getByte(lastByte) ^ 1);

    channel.writeInbound(Unpooled.wrappedBuffer(damaged, server.response(2)));

    assertEquals(StatusCodes.Bad_SecurityChecksFailed, handshakeFailure());
    assertEquals(0, tokensInstalled.get(), "no token is installed on a failed channel");
  }

  static Stream<Arguments> refusedHeaders() {
    // The client's validator trusts the server's certificates, not the client's own.
    X509Certificate untrustedCertificate = clientCertificate;

    return Stream.of(
        Arguments.of(
            "SecurityPolicy None",
            SecurityPolicy.None,
            serverCertificate,
            clientCertificate,
            StatusCodes.Bad_SecurityChecksFailed),
        Arguments.of(
            "another receiver and an untrusted sender",
            POLICY,
            untrustedCertificate,
            clientCertificate4096,
            StatusCodes.Bad_CertificateInvalid),
        Arguments.of(
            "another trusted sender",
            POLICY,
            serverCertificate4096,
            clientCertificate,
            StatusCodes.Bad_SecurityChecksFailed));
  }

  private long handshakeFailure() {
    ExecutionException failure =
        assertThrows(ExecutionException.class, () -> handshake.get(1, TimeUnit.SECONDS));

    return UaException.extractStatusCode(failure).orElseThrow().value();
  }

  /**
   * The server's side of the channel. It signs and encrypts each response with the certificates and
   * SecurityPolicy the client opened the channel for, whatever the response's header says.
   */
  private static final class ServerSide extends ServerSecureChannel {

    private final ChunkEncoder chunkEncoder = new ChunkEncoder(PARAMETERS);

    private SecurityPolicy headerPolicy;
    private X509Certificate headerSender;
    private X509Certificate headerReceiver;

    void setHeader(SecurityPolicy policy, X509Certificate sender, X509Certificate receiver) {
      headerPolicy = policy;
      headerSender = sender;
      headerReceiver = receiver;
    }

    ByteBuf response(int tokenId) throws Exception {
      var response =
          new OpenSecureChannelResponse(
              new ResponseHeader(DateTime.now(), uint(0), StatusCode.GOOD, null, null, null),
              uint(0),
              new ChannelSecurityToken(uint(1), uint(tokenId), DateTime.now(), uint(3_600_000)),
              NonceUtil.generateNonce(POLICY));

      ByteBuf message = Unpooled.buffer();
      new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE)
          .setBuffer(message)
          .encodeMessage(null, response);

      List<ByteBuf> chunks =
          chunkEncoder
              .encodeAsymmetric(this, tokenId, message, MessageType.OpenSecureChannel)
              .getMessageChunks();

      return Unpooled.wrappedBuffer(chunks.toArray(ByteBuf[]::new));
    }

    @Override
    public SecurityPolicy getSecurityPolicy() {
      return headerPolicy;
    }

    @Override
    public SecurityPolicyProfile getSecurityPolicyProfile() {
      return POLICY.getProfile();
    }

    @Override
    public boolean isAsymmetricSigningEnabled() {
      return true;
    }

    @Override
    public boolean isAsymmetricEncryptionEnabled() {
      return true;
    }

    @Override
    public ByteString getLocalCertificateChainBytes() throws UaException {
      return headerSender != null
          ? CertificateUtil.getCertificateChainBytes(List.of(headerSender))
          : ByteString.NULL_VALUE;
    }

    @Override
    public ByteString getRemoteCertificateThumbprint() throws UaException {
      return headerReceiver != null
          ? CertificateUtil.thumbprint(headerReceiver)
          : ByteString.NULL_VALUE;
    }
  }

  private UascClientConfig config() {
    return new UascClientConfig() {
      @Override
      public UInteger getAcknowledgeTimeout() {
        return uint(60_000);
      }

      @Override
      public UInteger getChannelLifetime() {
        return uint(3_600_000);
      }

      @Override
      public HashedWheelTimer getWheelTimer() {
        return wheelTimer;
      }
    };
  }

  private ClientApplicationContext application() {
    var endpoint =
        new EndpointDescription(
            "opc.tcp://localhost:0/test",
            null,
            ByteString.of(serverCertificateBytes),
            MessageSecurityMode.SignAndEncrypt,
            POLICY.getUri(),
            null,
            null,
            ubyte(0));

    return new ClientApplicationContext() {
      @Override
      public EndpointDescription getEndpoint() {
        return endpoint;
      }

      @Override
      public Optional<CertificateIdentity> getCertificateIdentity(SecurityPolicyProfile profile) {
        return Optional.of(
            new CertificateIdentity(
                null, null, clientKeyPair, new X509Certificate[] {clientCertificate}));
      }

      @Override
      public CertificateValidator getCertificateValidator() {
        return new TestServerCertificateValidator(serverCertificate, serverCertificate4096);
      }

      @Override
      public EncodingContext getEncodingContext() {
        return DefaultEncodingContext.INSTANCE;
      }

      @Override
      public UInteger getRequestTimeout() {
        return uint(60_000);
      }

      @Override
      public SecurityKeysListener getSecurityKeysListener() {
        return keyset -> tokensInstalled.incrementAndGet();
      }
    };
  }
}
