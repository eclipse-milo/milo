/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.jspecify.annotations.Nullable;

public class EndpointConfig {

  private final TransportProfile transportProfile;
  private final String bindAddress;
  private final int bindPort;
  private final String hostname;
  private final String path;
  private final Supplier<X509Certificate> certificateSupplier;
  private final @Nullable EndpointCertificateConfig endpointCertificateConfig;
  private final SecurityPolicy securityPolicy;
  private final MessageSecurityMode securityMode;
  private final List<UserTokenPolicy> tokenPolicies;

  private EndpointConfig(
      TransportProfile transportProfile,
      String bindAddress,
      int bindPort,
      String hostname,
      String path,
      Supplier<X509Certificate> certificateSupplier,
      @Nullable EndpointCertificateConfig endpointCertificateConfig,
      SecurityPolicy securityPolicy,
      MessageSecurityMode securityMode,
      List<UserTokenPolicy> tokenPolicies) {

    this.transportProfile = transportProfile;
    this.bindAddress = bindAddress;
    this.bindPort = bindPort;
    this.hostname = hostname;
    this.path = path;
    this.certificateSupplier = certificateSupplier;
    this.endpointCertificateConfig = endpointCertificateConfig;
    this.securityPolicy = securityPolicy;
    this.securityMode = securityMode;
    this.tokenPolicies = List.copyOf(tokenPolicies);

    validateTokenPolicies();
  }

  public TransportProfile getTransportProfile() {
    return transportProfile;
  }

  public String getBindAddress() {
    return bindAddress;
  }

  public int getBindPort() {
    return bindPort;
  }

  public String getHostname() {
    return hostname;
  }

  public String getPath() {
    return path;
  }

  @Nullable
  public X509Certificate getCertificate() {
    return certificateSupplier.get();
  }

  /**
   * Get the certificate selection request for this endpoint.
   *
   * @return an {@link Optional} containing the certificate selection request, if configured.
   */
  public Optional<EndpointCertificateConfig> getEndpointCertificateConfig() {
    return Optional.ofNullable(endpointCertificateConfig);
  }

  public SecurityPolicy getSecurityPolicy() {
    return securityPolicy;
  }

  public MessageSecurityMode getSecurityMode() {
    return securityMode;
  }

  public List<UserTokenPolicy> getTokenPolicies() {
    return tokenPolicies;
  }

  String getEffectiveTokenSecurityPolicyUri(UserTokenPolicy tokenPolicy) {
    String securityPolicyUri = tokenPolicy.getSecurityPolicyUri();

    return securityPolicyUri == null || securityPolicyUri.isEmpty()
        ? securityPolicy.getUri()
        : securityPolicyUri;
  }

  /** Returns a copy of this configuration with {@code tokenPolicies} in place of its own. */
  EndpointConfig withTokenPolicies(List<UserTokenPolicy> tokenPolicies) {
    return new EndpointConfig(
        transportProfile,
        bindAddress,
        bindPort,
        hostname,
        path,
        certificateSupplier,
        endpointCertificateConfig,
        securityPolicy,
        securityMode,
        tokenPolicies);
  }

  private void validateTokenPolicies() {
    for (UserTokenPolicy tokenPolicy : tokenPolicies) {
      if (tokenPolicy.getTokenType() == UserTokenType.Certificate
          && SecurityPolicy.None.getUri().equals(getEffectiveTokenSecurityPolicyUri(tokenPolicy))) {

        throw new IllegalArgumentException(
            "X.509 user token policy cannot use SecurityPolicy.None: " + tokenPolicy.getPolicyId());
      }
    }
  }

  public String getEndpointUrl() {
    String scheme = transportProfile.getScheme();
    String p = path.isEmpty() || path.startsWith("/") ? path : "/" + path;

    return String.format("%s://%s:%s%s", scheme, hostname, bindPort, p);
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (o == null || getClass() != o.getClass()) return false;
    EndpointConfig that = (EndpointConfig) o;
    return bindPort == that.bindPort
        && transportProfile == that.transportProfile
        && Objects.equals(bindAddress, that.bindAddress)
        && Objects.equals(hostname, that.hostname)
        && Objects.equals(path, that.path)
        && Objects.equals(getCertificate(), that.getCertificate())
        && Objects.equals(endpointCertificateConfig, that.endpointCertificateConfig)
        && securityPolicy == that.securityPolicy
        && securityMode == that.securityMode
        && Objects.equals(tokenPolicies, that.tokenPolicies);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        transportProfile,
        bindAddress,
        bindPort,
        hostname,
        path,
        getCertificate(),
        endpointCertificateConfig,
        securityPolicy,
        securityMode,
        tokenPolicies);
  }

  @Override
  public String toString() {
    return new StringJoiner(", ", getClass().getSimpleName() + "{", "}")
        .add("transportProfile=" + transportProfile)
        .add("bindAddress=" + bindAddress)
        .add("bindPort=" + bindPort)
        .add("hostname=" + hostname)
        .add("path=" + path)
        .add("certificate=" + getCertificate())
        .add("endpointCertificateConfig=" + endpointCertificateConfig)
        .add("securityPolicy=" + securityPolicy)
        .add("securityMode=" + securityMode)
        .add("tokenPolicies=" + tokenPolicies)
        .toString();
  }

  public static Builder newBuilder() {
    return new Builder();
  }

  public static class Builder {

    /** A {@link UserTokenPolicy} for anonymous access. */
    static final UserTokenPolicy USER_TOKEN_POLICY_ANONYMOUS =
        new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null);

    TransportProfile transportProfile = TransportProfile.TCP_UASC_UABINARY;
    String bindAddress = "localhost";
    int bindPort = Stack.DEFAULT_TCP_PORT;
    String hostname = "localhost";
    String path = "";
    Supplier<X509Certificate> certificateSupplier = () -> null;
    @Nullable EndpointCertificateConfig endpointCertificateConfig;
    SecurityPolicy securityPolicy = SecurityPolicy.None;
    MessageSecurityMode securityMode = MessageSecurityMode.None;
    List<UserTokenPolicy> tokenPolicies = new ArrayList<>();

    public Builder setTransportProfile(TransportProfile transportProfile) {
      this.transportProfile = transportProfile;
      return this;
    }

    public Builder setBindAddress(String bindAddress) {
      this.bindAddress = bindAddress;
      return this;
    }

    public Builder setBindPort(int bindPort) {
      this.bindPort = bindPort;
      return this;
    }

    public Builder setHostname(String hostname) {
      this.hostname = hostname;
      return this;
    }

    public Builder setPath(String path) {
      this.path = path;
      return this;
    }

    public Builder setCertificate(@Nullable X509Certificate certificate) {
      this.certificateSupplier = () -> certificate;
      return this;
    }

    public Builder setCertificate(Supplier<X509Certificate> certificateSupplier) {
      this.certificateSupplier = certificateSupplier;
      return this;
    }

    /**
     * Set the certificate selection request for this endpoint.
     *
     * <p>Leave this unset when the endpoint should advertise the fixed certificate configured with
     * {@link #setCertificate(X509Certificate)} or {@link #setCertificate(Supplier)}. A secure
     * endpoint without a fixed certificate or selection request uses the server certificate
     * manager's DefaultApplicationGroup.
     *
     * @param endpointCertificateConfig the certificate selection request, or {@code null} to use
     *     the configured certificate supplier or the implicit DefaultApplicationGroup.
     * @return this builder.
     */
    public Builder setEndpointCertificateConfig(
        @Nullable EndpointCertificateConfig endpointCertificateConfig) {

      this.endpointCertificateConfig = endpointCertificateConfig;
      return this;
    }

    public Builder setSecurityPolicy(SecurityPolicy securityPolicy) {
      this.securityPolicy = securityPolicy;
      return this;
    }

    public Builder setSecurityMode(MessageSecurityMode securityMode) {
      this.securityMode = securityMode;
      return this;
    }

    public Builder addTokenPolicy(UserTokenPolicy tokenPolicy) {
      tokenPolicies.add(tokenPolicy);
      return this;
    }

    public Builder addTokenPolicies(UserTokenPolicy... tokenPolicies) {
      Collections.addAll(this.tokenPolicies, tokenPolicies);
      return this;
    }

    private Builder addTokenPolicies(List<UserTokenPolicy> tokenPolicies) {
      this.tokenPolicies.addAll(tokenPolicies);
      return this;
    }

    public Builder copy() {
      return new Builder()
          .setTransportProfile(transportProfile)
          .setBindAddress(bindAddress)
          .setBindPort(bindPort)
          .setHostname(hostname)
          .setPath(path)
          .setCertificate(certificateSupplier)
          .setEndpointCertificateConfig(endpointCertificateConfig)
          .setSecurityPolicy(securityPolicy)
          .setSecurityMode(securityMode)
          .addTokenPolicies(tokenPolicies);
    }

    public EndpointConfig build() {
      if (securityPolicy != SecurityPolicy.None || securityMode != MessageSecurityMode.None) {

        if (securityPolicy == SecurityPolicy.None) {
          throw new IllegalArgumentException("securityPolicy: " + securityPolicy);
        }
        if (securityMode != MessageSecurityMode.Sign
            && securityMode != MessageSecurityMode.SignAndEncrypt) {
          throw new IllegalArgumentException("securityMode: " + securityMode);
        }
      }

      switch (transportProfile) {
        case HTTPS_UAXML:
        case HTTPS_UAJSON:
        case WSS_UASC_UABINARY:
        case WSS_UAJSON:
          throw new IllegalArgumentException("unsupported transport: " + transportProfile);

        default:
          break;
      }

      List<UserTokenPolicy> tokenPolicies = this.tokenPolicies;

      if (tokenPolicies.isEmpty()) {
        tokenPolicies.add(USER_TOKEN_POLICY_ANONYMOUS);
      }

      return new EndpointConfig(
          transportProfile,
          bindAddress,
          bindPort,
          hostname,
          path,
          certificateSupplier,
          endpointCertificateConfig,
          securityPolicy,
          securityMode,
          tokenPolicies);
    }
  }
}
