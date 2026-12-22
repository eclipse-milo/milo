/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.channel;

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.lang.reflect.Field;
import java.security.KeyPair;
import java.security.Provider;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.channel.ChunkDecoder.DecodedMessage;
import org.eclipse.milo.opcua.stack.core.channel.ChunkEncoder.EncodedMessage;
import org.eclipse.milo.opcua.stack.core.channel.messages.MessageType;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.security.SecurityProviderResolver;
import org.eclipse.milo.opcua.stack.core.security.SecurityProviderResolver.ProviderProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@NullMarked
@Isolated("Changes the provider that the channel codecs use")
@Tag("bouncy-castle")
class ProviderInteropTest {

  private static final ChannelParameters PARAMETERS =
      new ChannelParameters(0, 65536, 65536, 0, 0, 65536, 65536, 0);

  /** The resolver that the channel codecs share. */
  private final SecurityProviderResolver resolver;

  /**
   * The resolver's cache. An entry in it decides which provider the codecs use for a policy, and
   * there is no other way to choose one per peer.
   */
  private final Map<SecurityPolicy, ProviderProfile> resolvedProviders;

  private final Map<SecurityPolicy, ProviderProfile> previousProviders;

  @SuppressWarnings("unchecked")
  ProviderInteropTest() throws Exception {
    Field resolverField = SecureChannelStrategies.class.getDeclaredField("PROVIDER_RESOLVER");
    resolverField.setAccessible(true);
    resolver = (SecurityProviderResolver) resolverField.get(null);

    Field cacheField = SecurityProviderResolver.class.getDeclaredField("profileCache");
    cacheField.setAccessible(true);
    resolvedProviders = (Map<SecurityPolicy, ProviderProfile>) cacheField.get(resolver);

    previousProviders = Map.copyOf(resolvedProviders);
  }

  @AfterEach
  void restoreProviders() {
    resolvedProviders.clear();
    resolvedProviders.putAll(previousProviders);
  }

  // Peers that use the same provider also share its faults: both compute the same wrong value and
  // accept it. The JDK's ChaCha20-Poly1305 on Java 17 does that with the buffers a channel uses
  // (JDK-8297972), and a test that runs Milo against itself on the JDK cannot see it. So one peer
  // here uses the JDK and the other Bouncy Castle. The Brainpool policies are left out because the
  // JDK does not have those curves.
  @ParameterizedTest
  @MethodSource("policiesThatTheJdkCanRun")
  void peersWithDifferentProvidersExchangeMessages(SecurityPolicy policy) throws Exception {
    exchangeMessages(policy, ProviderProfile.JDK, ProviderProfile.BOUNCY_CASTLE);
  }

  // A PKCS#11 module can be the first provider in the JVM's list, have the algorithms, and still
  // refuse every key that it did not make. The next provider must then get a try. That works only
  // while each operation hands over its key or parameters inside the loop over the providers.
  @ParameterizedTest
  @MethodSource("policiesThatTheJdkCanRun")
  void peersSkipProviderThatRefusesTheirKeys(SecurityPolicy policy) throws Exception {
    var provider = new RefusingProvider();
    Security.insertProviderAt(provider, 1);
    try {
      exchangeMessages(policy, ProviderProfile.JDK, ProviderProfile.JDK);
    } finally {
      Security.removeProvider(provider.getName());
    }
  }

  private static Stream<SecurityPolicy> policiesThatTheJdkCanRun() {
    return Stream.of(
        SecurityPolicy.ECC_nistP256_AesGcm,
        SecurityPolicy.ECC_nistP256_ChaChaPoly,
        SecurityPolicy.ECC_nistP384_AesGcm,
        SecurityPolicy.ECC_nistP384_ChaChaPoly,
        SecurityPolicy.ECC_curve25519_AesGcm,
        SecurityPolicy.ECC_curve25519_ChaChaPoly,
        SecurityPolicy.ECC_curve448_AesGcm,
        SecurityPolicy.ECC_curve448_ChaChaPoly,
        SecurityPolicy.RSA_DH_AesGcm,
        SecurityPolicy.RSA_DH_ChaChaPoly);
  }

  private void exchangeMessages(
      SecurityPolicy policy, ProviderProfile clientProvider, ProviderProfile serverProvider)
      throws Exception {

    var client = new Peer(new ClientSecureChannel(), policy, clientProvider);
    var server = new Peer(new ServerSecureChannel(), policy, serverProvider);
    client.channel.setRemoteCertificate(server.certificate.getEncoded());
    server.channel.setRemoteCertificate(client.certificate.getEncoded());

    openSecureChannel(client, server);

    byte[] body = new byte[10_000];
    new Random(0).nextBytes(body);

    for (var mode : List.of(MessageSecurityMode.Sign, MessageSecurityMode.SignAndEncrypt)) {
      client.channel.setMessageSecurityMode(mode);
      server.channel.setMessageSecurityMode(mode);

      assertArrayEquals(body, server.receive(client.send(body)));
      assertArrayEquals(body, client.receive(server.send(body)));
    }
  }

  /**
   * Exchanges signed messages that carry only the peers' ephemeral public keys, and derives the
   * channel's symmetric keys from them.
   */
  private static void openSecureChannel(Peer client, Peer server) throws Exception {
    EncodedMessage request = client.sendOpen(client.nonce, null);
    byte[] requestSignature = requireNonNull(request.getSignature());
    ByteString clientNonce = server.receiveOpen(request, null);

    EncodedMessage response = server.sendOpen(server.nonce, requestSignature);
    ByteString serverNonce = client.receiveOpen(response, requestSignature);

    client.installKeys(clientNonce, serverNonce, serverNonce);
    server.installKeys(clientNonce, serverNonce, clientNonce);
  }

  private static KeyPair applicationKeyPair(SecurityPolicyProfile profile) throws Exception {
    return switch (profile.authAxis()) {
      case ECDSA_NIST_P256_SHA256 -> SelfSignedCertificateGenerator.generateNistP256KeyPair();
      case ECDSA_NIST_P384_SHA384 -> SelfSignedCertificateGenerator.generateNistP384KeyPair();
      case ED25519 -> SelfSignedCertificateGenerator.generateEd25519KeyPair();
      case ED448 -> SelfSignedCertificateGenerator.generateEd448KeyPair();
      case RSA_PKCS1_SHA256 -> SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
      default -> throw new IllegalArgumentException("profile: " + profile);
    };
  }

  /**
   * One side of the channel. It uses its own provider for everything the channel codecs resolve one
   * for: key agreement, key derivation, chunk protection and the ECC signatures. RSA signatures
   * always come from the JVM's default provider.
   */
  private final class Peer {

    private final ChunkEncoder encoder = new ChunkEncoder(PARAMETERS);
    private final ChunkDecoder decoder = new ChunkDecoder(PARAMETERS, EncodingLimits.DEFAULT);

    private final ServerSecureChannel channel;
    private final SecurityPolicy policy;
    private final ProviderProfile provider;
    private final X509Certificate certificate;
    private final KeyPair ephemeralKeyPair;
    private final ByteString nonce;

    private Peer(ServerSecureChannel channel, SecurityPolicy policy, ProviderProfile provider)
        throws Exception {

      this.channel = channel;
      this.policy = policy;
      this.provider = provider;

      KeyPair applicationKeyPair = applicationKeyPair(policy.getProfile());
      certificate = new SelfSignedCertificateBuilder(applicationKeyPair).build();

      channel.setChannelId(1L);
      channel.setSecurityPolicy(policy);
      channel.setMessageSecurityMode(MessageSecurityMode.SignAndEncrypt);
      channel.setKeyPair(applicationKeyPair);
      channel.setLocalCertificate(certificate);
      channel.setLocalCertificateChain(new X509Certificate[] {certificate});

      useProvider();
      ephemeralKeyPair = ChannelSecurity.generateEphemeralKeyPair(policy.getProfile());
      nonce = ChannelSecurity.encodeEphemeralPublicKey(policy.getProfile(), ephemeralKeyPair);
    }

    private EncodedMessage sendOpen(ByteString nonce, byte @Nullable [] requestSignature)
        throws Exception {

      useProvider();
      ByteBuf body = Unpooled.wrappedBuffer(nonce.bytesOrEmpty());

      return encoder.encodeAsymmetric(
          channel, 1L, body, MessageType.OpenSecureChannel, requestSignature);
    }

    private ByteString receiveOpen(EncodedMessage message, byte @Nullable [] requestSignature)
        throws Exception {

      useProvider();

      return ByteString.of(
          takeBody(
              decoder.decodeAsymmetric(channel, message.getMessageChunks(), requestSignature)));
    }

    private void installKeys(ByteString clientNonce, ByteString serverNonce, ByteString peerNonce)
        throws Exception {

      useProvider();
      ChannelSecurity.SecurityKeys keys =
          ChannelSecurity.generateKeyPair(
              channel, ephemeralKeyPair, clientNonce, serverNonce, peerNonce);

      var token = new ChannelSecurityToken(uint(1), uint(1), DateTime.now(), uint(60_000));
      channel.setChannelSecurity(new ChannelSecurity(keys, token));
    }

    private EncodedMessage send(byte[] body) throws Exception {
      useProvider();

      return encoder.encodeSymmetric(
          channel, 2L, Unpooled.wrappedBuffer(body), MessageType.SecureMessage);
    }

    private byte[] receive(EncodedMessage message) throws Exception {
      useProvider();

      return takeBody(decoder.decodeSymmetric(channel, message.getMessageChunks()));
    }

    private void useProvider() throws Exception {
      resolvedProviders.put(policy, provider);

      assertEquals(provider, resolver.resolve(policy.getProfile()));
    }

    private byte[] takeBody(DecodedMessage message) {
      try {
        return ByteBufUtil.getBytes(message.getMessage());
      } finally {
        message.getMessage().release();
      }
    }
  }

  /**
   * Has the algorithms of the policies, but refuses their keys and parameters, because it runs an
   * unrelated algorithm of the JDK under each name.
   */
  private static final class RefusingProvider extends Provider {

    private static final Map<String, String> ALGORITHMS =
        Map.ofEntries(
            Map.entry("KeyPairGenerator.EC", "RSA"),
            Map.entry("KeyPairGenerator.DiffieHellman", "RSA"),
            Map.entry("KeyFactory.EC", "RSA"),
            Map.entry("KeyFactory.X25519", "RSA"),
            Map.entry("KeyFactory.X448", "RSA"),
            Map.entry("KeyFactory.DiffieHellman", "RSA"),
            Map.entry("KeyAgreement.ECDH", "DiffieHellman"),
            Map.entry("KeyAgreement.X25519", "DiffieHellman"),
            Map.entry("KeyAgreement.X448", "DiffieHellman"),
            Map.entry("KeyAgreement.DiffieHellman", "X25519"),
            Map.entry("Mac.HmacSHA256", "HmacPBESHA256"),
            Map.entry("Mac.HmacSHA384", "HmacPBESHA384"),
            Map.entry("Cipher.AES/GCM/NoPadding", "DES"),
            Map.entry("Cipher.ChaCha20-Poly1305", "DES"),
            Map.entry("Signature.SHA256withECDSAinP1363Format", "SHA256withRSA"),
            Map.entry("Signature.SHA384withECDSAinP1363Format", "SHA256withRSA"),
            Map.entry("Signature.Ed25519", "SHA256withRSA"),
            Map.entry("Signature.Ed448", "SHA256withRSA"));

    private RefusingProvider() {
      super("Refusing", "1", "Refuses every key");
    }

    @Override
    public @Nullable Service getService(String type, String algorithm) {
      String unrelated = ALGORITHMS.get(type + "." + algorithm);

      if (unrelated == null) {
        return null;
      }

      return Security.getProviders(type + "." + unrelated)[0].getService(type, unrelated);
    }
  }

  /** A client's view of the channel: it encrypts with the client keys. */
  private static final class ClientSecureChannel extends ServerSecureChannel {

    @Override
    public ChannelSecurity.SecretKeys getEncryptionKeys(ChannelSecurity.SecurityKeys securityKeys) {
      return securityKeys.getClientKeys();
    }

    @Override
    public ChannelSecurity.SecretKeys getDecryptionKeys(ChannelSecurity.SecurityKeys securityKeys) {
      return securityKeys.getServerKeys();
    }
  }
}
