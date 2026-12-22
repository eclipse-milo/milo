/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client.uasc;

import io.netty.channel.Channel;
import io.netty.util.DefaultAttributeMap;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.StringJoiner;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity;
import org.eclipse.milo.opcua.stack.core.channel.SecureChannel;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;

/**
 * Client-side {@link SecureChannel} state used by the OPC UA TCP client transport.
 *
 * <p>The client channel starts with the endpoint security configuration selected by the client:
 * policy, message security mode, local certificate identity, and remote server certificate. As
 * OpenSecureChannel responses arrive, the transport updates the channel id, negotiated nonces,
 * Netty channel, and {@link ChannelSecurity} token/key material used by symmetric service messages.
 *
 * <p>For symmetric traffic, the client sends with client keys and receives with server keys. The
 * {@link #getEncryptionKeys(ChannelSecurity.SecurityKeys)} and {@link
 * #getDecryptionKeys(ChannelSecurity.SecurityKeys)} implementations provide that role-specific
 * mapping for the shared chunk codecs.
 */
public class ClientSecureChannel extends DefaultAttributeMap implements SecureChannel {

  private volatile Channel channel;
  private volatile long channelId = 0;
  private volatile ChannelSecurity channelSecurity;
  private volatile ByteString localNonce = ByteString.NULL_VALUE;
  private volatile ByteString remoteNonce = ByteString.NULL_VALUE;
  private volatile ByteString channelThumbprint = ByteString.NULL_VALUE;

  private final KeyPair keyPair;
  private final X509Certificate localCertificate;
  private final List<X509Certificate> localCertificateChain;
  private final X509Certificate remoteCertificate;
  private final List<X509Certificate> remoteCertificateChain;
  private final SecurityPolicy securityPolicy;
  private final MessageSecurityMode messageSecurityMode;

  public ClientSecureChannel(
      SecurityPolicy securityPolicy, MessageSecurityMode messageSecurityMode) {
    this(null, null, null, null, null, securityPolicy, messageSecurityMode);
  }

  public ClientSecureChannel(
      KeyPair keyPair,
      X509Certificate localCertificate,
      List<X509Certificate> localCertificateChain,
      X509Certificate remoteCertificate,
      List<X509Certificate> remoteCertificateChain,
      SecurityPolicy securityPolicy,
      MessageSecurityMode messageSecurityMode) {

    this.keyPair = keyPair;
    this.localCertificate = localCertificate;
    this.localCertificateChain = localCertificateChain;
    this.remoteCertificate = remoteCertificate;
    this.remoteCertificateChain = remoteCertificateChain;
    this.securityPolicy = securityPolicy;
    this.messageSecurityMode = messageSecurityMode;
  }

  public void setChannel(Channel channel) {
    this.channel = channel;
  }

  public void setChannelId(long channelId) {
    this.channelId = channelId;
  }

  public void setChannelSecurity(ChannelSecurity channelSecurity) {
    this.channelSecurity = channelSecurity;
  }

  public void setLocalNonce(ByteString localNonce) {
    this.localNonce = localNonce;
  }

  public void setRemoteNonce(ByteString remoteNonce) {
    this.remoteNonce = remoteNonce;
  }

  /**
   * Store the SecureChannel-enhancement thumbprint produced by the first OpenSecureChannel
   * response.
   *
   * @param channelThumbprint the channel thumbprint used by later session signatures.
   */
  public void setChannelThumbprint(ByteString channelThumbprint) {
    this.channelThumbprint = channelThumbprint;
  }

  public Channel getChannel() {
    return channel;
  }

  @Override
  public long getChannelId() {
    return channelId;
  }

  @Override
  public KeyPair getKeyPair() {
    return keyPair;
  }

  @Override
  public ByteString getLocalNonce() {
    return localNonce;
  }

  @Override
  public ByteString getRemoteNonce() {
    return remoteNonce;
  }

  @Override
  public SecurityPolicy getSecurityPolicy() {
    return securityPolicy;
  }

  @Override
  public MessageSecurityMode getMessageSecurityMode() {
    return messageSecurityMode;
  }

  @Override
  public X509Certificate getLocalCertificate() {
    return localCertificate;
  }

  @Override
  public List<X509Certificate> getLocalCertificateChain() {
    return localCertificateChain;
  }

  @Override
  public X509Certificate getRemoteCertificate() {
    return remoteCertificate;
  }

  @Override
  public List<X509Certificate> getRemoteCertificateChain() {
    return remoteCertificateChain;
  }

  @Override
  public ChannelSecurity getChannelSecurity() {
    return channelSecurity;
  }

  @Override
  public ByteString getChannelThumbprint() {
    return channelThumbprint;
  }

  @Override
  public ChannelSecurity.SecretKeys getEncryptionKeys(ChannelSecurity.SecurityKeys securityKeys) {
    return securityKeys.getClientKeys();
  }

  @Override
  public ChannelSecurity.SecretKeys getDecryptionKeys(ChannelSecurity.SecurityKeys securityKeys) {
    return securityKeys.getServerKeys();
  }

  @Override
  public String toString() {
    return new StringJoiner(", ", getClass().getSimpleName() + "{", "}")
        .add("channelId=" + channelId)
        .add("securityPolicy=" + securityPolicy)
        .toString();
  }
}
