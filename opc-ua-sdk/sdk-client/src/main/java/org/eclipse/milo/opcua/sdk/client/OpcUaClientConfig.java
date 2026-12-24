/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.stack.core.ReturnDiagnostics;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeysListener;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentitySelectionContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentitySelector;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateIdentitySelector;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishRequest;

public interface OpcUaClientConfig {

  /**
   * Get the configured endpoint to connect to.
   *
   * <p>When an {@link #getEndpointResolver() EndpointResolver} is configured, the client may later
   * connect with a refreshed description of this same endpoint, for example after the server's
   * application certificate has been replaced. The configuration itself is immutable; call {@link
   * OpcUaClient#getEndpoint()} for the endpoint the client currently connects with.
   *
   * @return the configured {@link EndpointDescription}.
   * @see OpcUaClient#getEndpoint()
   */
  EndpointDescription getEndpoint();

  /**
   * Get the endpoints that were returned during discovery, i.e., during the GetEndpoints service
   * call.
   *
   * <p>If not empty, and Session endpoint validation is enabled, this list will be compared with
   * the list returned by the Server in the CreateSessionResponse when a Session is created.
   *
   * @return the endpoints that were returned during discovery.
   * @see #isSessionEndpointValidationEnabled()
   */
  List<EndpointDescription> getDiscoveryEndpoints();

  /**
   * Get the resolver used to refresh {@link #getEndpoint()} after SecureChannel establishment fails
   * on a secured endpoint.
   *
   * @return the refresh strategy, or empty to always connect with the configured endpoint.
   */
  default Optional<EndpointResolver> getEndpointResolver() {
    return Optional.empty();
  }

  /**
   * Get the {@link CertificateGroup} holding this client's identity and trust material.
   *
   * <p>A client configures at most one group, either directly with {@link
   * OpcUaClientConfigBuilder#setCertificateGroup} or as the group of one the builder creates for
   * {@link OpcUaClientConfigBuilder#setCertificateIdentity}. A secured endpoint requires a group
   * holding an identity compatible with the endpoint's security policy; without one, connecting
   * fails with {@code Bad_ConfigurationError}. A {@link
   * org.eclipse.milo.opcua.stack.core.security.SecurityPolicy#None} endpoint needs no group.
   *
   * @return the configured {@link CertificateGroup}, or empty when none is configured.
   */
  default Optional<CertificateGroup> getCertificateGroup() {
    return Optional.empty();
  }

  /**
   * Get the selector used with {@link #getCertificateGroup()} to choose a local client identity.
   *
   * @return the certificate identity selector.
   */
  default CertificateIdentitySelector getCertificateIdentitySelector() {
    return DefaultCertificateIdentitySelector.create();
  }

  /**
   * Get the requested certificate type for client identity selection.
   *
   * @return the requested certificate type ID, or empty when the policy should choose.
   */
  default Optional<NodeId> getCertificateTypeId() {
    return Optional.empty();
  }

  /**
   * Get a local certificate identity for the chosen endpoint security policy.
   *
   * @param securityPolicyProfile the selected endpoint security-policy profile.
   * @return the selected identity, or empty when no {@link CertificateGroup} is configured or no
   *     identity in the group matches.
   * @throws UaException if the selector fails while evaluating identities.
   */
  default Optional<CertificateIdentity> getCertificateIdentity(
      SecurityPolicyProfile securityPolicyProfile) throws UaException {

    Optional<CertificateGroup> certificateGroup = getCertificateGroup();

    if (certificateGroup.isEmpty()) {
      return Optional.empty();
    }

    CertificateIdentitySelectionContext context =
        CertificateIdentitySelectionContext.forClientConnectionSetup(
            List.of(certificateGroup.get()),
            securityPolicyProfile,
            getCertificateTypeId().orElse(null));

    return getCertificateIdentitySelector().select(context);
  }

  /**
   * Get the {@link CertificateValidator} this client will use to validate server certificates when
   * connecting.
   *
   * <p>Unless set explicitly, this is the validator of the configured {@link CertificateGroup}, or
   * an insecure validator when no group is configured.
   *
   * @return the validator this client will use to validate server certificates when connecting.
   */
  CertificateValidator getCertificateValidator();

  /**
   * @return the name of the client application, as a {@link LocalizedText}.
   */
  LocalizedText getApplicationName();

  /**
   * The explicitly configured client application URI.
   *
   * <p>When empty, the client derives the URI from its effective certificate identity; see {@link
   * OpcUaClient#resolveApplicationUri(CertificateIdentity)}.
   *
   * @return the explicitly configured client application URI, or empty when it should be derived
   *     from the effective certificate identity.
   */
  Optional<String> getApplicationUri();

  /**
   * @return the URI for the client's application product.
   */
  String getProductUri();

  /**
   * @return a {@link Supplier} for the session name.
   */
  Supplier<String> getSessionName();

  /**
   * @return the locale ids in priority order for localized strings.
   */
  String[] getSessionLocaleIds();

  /**
   * @return the session timeout, in milliseconds, to request.
   */
  UInteger getSessionTimeout();

  /**
   * @return the request timeout, in milliseconds.
   */
  UInteger getRequestTimeout();

  /**
   * @return the {@link EncodingLimits} used by this client.
   */
  EncodingLimits getEncodingLimits();

  /**
   * @return the maximum size for a response from the server.
   */
  UInteger getMaxResponseMessageSize();

  /**
   * @return the maximum number of outstanding {@link PublishRequest}s allowed at any given time.
   */
  UInteger getMaxPendingPublishRequests();

  /**
   * Get the initial {@link IdentityProvider} used when activating a session.
   *
   * <p>The configuration itself is immutable. Calling {@link
   * OpcUaClient#changeIdentity(IdentityProvider)} or {@link
   * OpcUaClient#changeIdentityAsync(IdentityProvider)} overrides the active identity provider for
   * subsequent reactivations and new Sessions opened by that client without changing the value
   * returned here.
   *
   * @return the initial {@link IdentityProvider} configured for the client.
   */
  IdentityProvider getIdentityProvider();

  /**
   * @return the number of consecutive keep-alive request failures allowed before a connection is
   *     determined to be in error state.
   */
  UInteger getKeepAliveFailuresAllowed();

  /**
   * @return the interval, in milliseconds, between consecutive keep-alive requests.
   */
  UInteger getKeepAliveInterval();

  /**
   * @return the amount of time to wait, in milliseconds, for a keep-alive request before timing
   *     out.
   */
  UInteger getKeepAliveTimeout();

  /**
   * Whether the client validates the endpoints returned in {@code CreateSessionResponse} against
   * the discovery endpoints for the current connection attempt.
   *
   * <p>The discovery endpoints come from {@link #getDiscoveryEndpoints()} initially, or from {@link
   * #getEndpointResolver()} after an endpoint refresh. When enabled and the discovery endpoints for
   * the current connection attempt contain at least one endpoint for the current transport profile,
   * the client compares the discovery and session endpoint lists for that transport profile on all
   * OPC UA Part 4 §5.5.1 fields (including {@code endpointUrl}), ignoring order and repeated
   * equivalent endpoints, and rejects the session with {@link SessionEndpointMismatchException}
   * (status {@code Bad_SecurityChecksFailed}) if they differ. Callers can detect this failure via
   * {@link UaException#extract(Throwable, Class)}. Validation is skipped if the discovery endpoints
   * for the current connection attempt have no endpoints matching the current transport profile.
   *
   * <p>The client does not filter either list by host. Because servers filter both {@code
   * GetEndpoints} and {@code CreateSession} responses by the host in the request URL, both requests
   * must resolve to the same endpoint list for the current transport profile. When connecting
   * through NAT, a DNS alias, or another unadvertised address where the host advertised in the
   * selected endpoint is unreachable, rewrite the selected endpoint's host (for example with {@link
   * org.eclipse.milo.opcua.stack.core.util.EndpointUtil#updateUrl(EndpointDescription, String)}) so
   * discovery and session creation target the same host.
   *
   * @return {@code true} if validation of the endpoints returned in {@code CreateSessionResponse}
   *     against the discovery endpoints for the current connection attempt is enabled.
   * @see #getDiscoveryEndpoints()
   * @see #getEndpointResolver()
   */
  boolean isSessionEndpointValidationEnabled();

  /**
   * Get the {@link SecurityKeysListener} to be notified when symmetric security keys are derived
   * during OpenSecureChannel handshakes.
   *
   * @return an {@link Optional} containing the {@link SecurityKeysListener}, if configured.
   */
  default Optional<SecurityKeysListener> getSecurityKeysListener() {
    return Optional.empty();
  }

  /**
   * Get the overrides applied to the OperationLimits the server advertises.
   *
   * <p>The function is called once per {@link OperationLimit} each time the client reads the
   * server's limits, which happens on first use after each Session activation. For each limit:
   *
   * <ul>
   *   <li>if the function returns empty or 0, the server's value is used unchanged;
   *   <li>if the server does not advertise the limit, or advertises 0 ("no limit"), the override is
   *       used;
   *   <li>otherwise the smaller of the two is used.
   * </ul>
   *
   * <p>Use overrides for servers that omit OperationLimits, so the client can send more than one
   * operation per request, or that advertise a higher limit than they enforce. The effective limits
   * are reported by {@link OpcUaClient#getOperationLimits()}.
   *
   * @return an {@link Optional} containing the override function, if configured.
   * @see OpcUaClientConfigBuilder#setOperationLimitOverrides(java.util.Map)
   */
  default Optional<Function<OperationLimit, Optional<UInteger>>> getOperationLimitOverrides() {
    return Optional.empty();
  }

  /**
   * Get the diagnostics the client asks servers to return with each request it creates.
   *
   * <p>{@link OpcUaClient#newRequestHeader()} puts this in the {@code returnDiagnostics} of every
   * request header. A request built with a header of its own keeps that header's mask.
   *
   * @return the {@link ReturnDiagnostics}; {@link ReturnDiagnostics#NONE} unless configured.
   * @see OpcUaClientConfigBuilder#setReturnDiagnostics(ReturnDiagnostics)
   */
  default ReturnDiagnostics getReturnDiagnostics() {
    return ReturnDiagnostics.NONE;
  }

  /**
   * Get the policy that decides whether the client tries again after an attempt to establish or
   * recover its Session failed.
   *
   * <p>When the policy declines, the client disconnects instead of retrying.
   *
   * @return the {@link SessionRetryPolicy}; {@link SessionRetryPolicy#ALWAYS} unless configured.
   * @see OpcUaClientConfigBuilder#setSessionRetryPolicy(SessionRetryPolicy)
   */
  default SessionRetryPolicy getSessionRetryPolicy() {
    return SessionRetryPolicy.ALWAYS;
  }

  /**
   * @return a new {@link OpcUaClientConfigBuilder}.
   */
  static OpcUaClientConfigBuilder builder() {
    return new OpcUaClientConfigBuilder();
  }

  /**
   * Copy the values from an existing {@link OpcUaClientConfig} into a new {@link
   * OpcUaClientConfigBuilder}. This builder can be used to make any desired modifications before
   * invoking {@link OpcUaClientConfigBuilder#build()} to produce a new config.
   *
   * @param config the {@link OpcUaClientConfig} to copy from.
   * @return a {@link OpcUaClientConfigBuilder} pre-populated with values from {@code config}.
   */
  static OpcUaClientConfigBuilder copy(OpcUaClientConfig config) {
    OpcUaClientConfigBuilder builder = new OpcUaClientConfigBuilder();

    builder.setEndpoint(config.getEndpoint());
    builder.setDiscoveryEndpoints(new ArrayList<>(config.getDiscoveryEndpoints()));
    config.getEndpointResolver().ifPresent(builder::setEndpointResolver);
    config.getCertificateGroup().ifPresent(builder::setCertificateGroup);
    builder.setCertificateIdentitySelector(config.getCertificateIdentitySelector());
    builder.setCertificateTypeId(config.getCertificateTypeId().orElse(null));
    builder.setCertificateValidator(config.getCertificateValidator());
    builder.setApplicationName(config.getApplicationName());
    config.getApplicationUri().ifPresent(builder::setApplicationUri);
    builder.setProductUri(config.getProductUri());
    builder.setSessionName(config.getSessionName());
    builder.setSessionTimeout(config.getSessionTimeout());
    builder.setRequestTimeout(config.getRequestTimeout());
    builder.setMaxResponseMessageSize(config.getMaxResponseMessageSize());
    builder.setMaxPendingPublishRequests(config.getMaxPendingPublishRequests());
    builder.setIdentityProvider(config.getIdentityProvider());
    builder.setKeepAliveFailuresAllowed(config.getKeepAliveFailuresAllowed());
    builder.setKeepAliveInterval(config.getKeepAliveInterval());
    builder.setKeepAliveTimeout(config.getKeepAliveTimeout());
    builder.setSessionLocaleIds(config.getSessionLocaleIds());
    builder.setSessionEndpointValidationEnabled(config.isSessionEndpointValidationEnabled());
    config.getSecurityKeysListener().ifPresent(builder::setSecurityKeysListener);
    config.getOperationLimitOverrides().ifPresent(builder::setOperationLimitOverrides);
    builder.setReturnDiagnostics(config.getReturnDiagnostics());
    builder.setSessionRetryPolicy(config.getSessionRetryPolicy());

    return builder;
  }

  /**
   * Copy the values from an existing {@link OpcUaClientConfig} into a new {@link
   * OpcUaClientConfigBuilder} and then submit the builder to the provided consumer for
   * modification.
   *
   * @param config the {@link OpcUaClientConfig} to copy from.
   * @param consumer a {@link Consumer} that may modify the builder.
   * @return a {@link OpcUaClientConfig} built from the builder provided to {@code consumer}.
   */
  static OpcUaClientConfig copy(
      OpcUaClientConfig config, Consumer<OpcUaClientConfigBuilder> consumer) {

    OpcUaClientConfigBuilder builder = copy(config);

    consumer.accept(builder);

    return builder.build();
  }
}
