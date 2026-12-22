/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.channel;

import io.netty.util.DefaultAttributeMap;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.StringJoiner;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;

/**
 * Server-side {@link SecureChannel} state used by the OPC UA TCP server transport.
 *
 * <p>The server channel is populated as the server receives and accepts OpenSecureChannel requests.
 * The opening handshake installs the selected security policy, client and server nonces,
 * application-instance certificates, channel id, and eventually {@link ChannelSecurity} token/key
 * material for symmetric chunks.
 *
 * <p>For symmetric traffic, the server sends with server keys and receives with client keys. The
 * {@link #getEncryptionKeys(ChannelSecurity.SecurityKeys)} and {@link
 * #getDecryptionKeys(ChannelSecurity.SecurityKeys)} implementations provide that role-specific
 * mapping for the shared chunk codecs.
 */
public class ServerSecureChannel extends DefaultAttributeMap implements SecureChannel {

  private volatile long channelId = 0;
  private volatile ChannelSecurity channelSecurity;
  private volatile ByteString localNonce = ByteString.NULL_VALUE;
  private volatile ByteString remoteNonce = ByteString.NULL_VALUE;
  private volatile ByteString channelThumbprint = ByteString.NULL_VALUE;

  private volatile KeyPair keyPair;
  private volatile X509Certificate localCertificate;
  private volatile List<X509Certificate> localCertificateChain;

  private volatile X509Certificate remoteCertificate;
  private volatile List<X509Certificate> remoteCertificateChain;

  private volatile SecurityPolicy securityPolicy;
  private volatile MessageSecurityMode messageSecurityMode;

  public void setChannelId(long channelId) {
    this.channelId = channelId;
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

  public void setChannelSecurity(ChannelSecurity channelSecurity) {
    this.channelSecurity = channelSecurity;
  }

  public void setKeyPair(KeyPair keyPair) {
    this.keyPair = keyPair;
  }

  public void setLocalCertificate(X509Certificate localCertificate) {
    this.localCertificate = localCertificate;
  }

  public void setLocalCertificateChain(X509Certificate[] localCertificateChain) {
    this.localCertificateChain = Arrays.asList(localCertificateChain);
  }

  public void setRemoteCertificate(byte[] certificateBytes) throws UaException {
    remoteCertificate = CertificateUtil.decodeCertificate(certificateBytes);
    remoteCertificateChain = CertificateUtil.decodeCertificates(certificateBytes);
  }

  public void setSecurityPolicy(SecurityPolicy securityPolicy) {
    this.securityPolicy = securityPolicy;
  }

  public void setMessageSecurityMode(MessageSecurityMode messageSecurityMode) {
    this.messageSecurityMode = messageSecurityMode;
  }

  @Override
  public KeyPair getKeyPair() {
    return keyPair;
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
  public SecurityPolicy getSecurityPolicy() {
    return securityPolicy;
  }

  @Override
  public MessageSecurityMode getMessageSecurityMode() {
    return messageSecurityMode;
  }

  @Override
  public long getChannelId() {
    return channelId;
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
    return securityKeys.getServerKeys();
  }

  @Override
  public ChannelSecurity.SecretKeys getDecryptionKeys(ChannelSecurity.SecurityKeys securityKeys) {
    return securityKeys.getClientKeys();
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
  public String toString() {
    return new StringJoiner(", ", getClass().getSimpleName() + "{", "}")
        .add("channelId=" + channelId)
        .add("securityPolicy=" + securityPolicy)
        .toString();
  }
}
