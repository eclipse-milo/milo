/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

/**
 * Owns the application-facing client, Session lifecycle, and subscription recovery across
 * successive protocol connections. The configured endpoint is the one the client connects to; an
 * optional {@link org.eclipse.milo.opcua.sdk.client.EndpointResolver} lets the client refresh that
 * endpoint's description after SecureChannel establishment fails on a secured endpoint, as can
 * happen when the server's application certificate is replaced.
 *
 * <p>The resolver returns one {@link org.eclipse.milo.opcua.sdk.client.EndpointConfiguration}
 * containing the selected endpoint and the unmodified discovery list. Selection can apply an
 * advertised-host override, while Session endpoint validation still compares the original
 * advertised list against CreateSession and rejects mismatches with {@link
 * org.eclipse.milo.opcua.sdk.client.SessionEndpointMismatchException}. A refresh must preserve the
 * selected URL, server application URI, transport, security policy, mode and user token policies,
 * since discovery is unauthenticated and the token policies decide how credentials are protected.
 * User identity and certificate validation remain client configuration.
 *
 * <p>Refresh sits beside the transport's reconnect loop rather than inside it. Transports that
 * implement {@code ChannelStateObservable} report each failed attempt; the client classifies the
 * SecureChannel handshake phase independently of the status code, runs at most one resolution at a
 * time within the resolver's cooldown and timeout, and swaps in the result. The transport's next
 * attempt reads the refreshed endpoint. Outstanding resolutions are cancelled on disconnect and
 * late results are discarded. Applications implementing a resolver must release its resources when
 * its future is cancelled.
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.client.OpcUaClient#getEndpoint()} exposes the endpoint the
 * client currently connects with: the adopted refreshed endpoint after a refresh, or the immutable
 * {@link org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig#getEndpoint()} before. Applications
 * can register an {@link org.eclipse.milo.opcua.sdk.client.EndpointRefreshListener} on {@link
 * org.eclipse.milo.opcua.sdk.client.OpcUaClient} to observe adopted endpoint changes and refresh
 * failures (resolver errors, timeouts normalized to {@code Bad_Timeout}, and equivalence rejections
 * with {@code Bad_ConfigurationError}). Listener callbacks run sequentially on the transport's
 * executor outside refresh locks, with per-listener error isolation, and are suppressed if the
 * client disconnects before a refresh completes.
 *
 * <p>Connection metadata is separate from established security bindings. SecureChannels retain
 * their original certificates for their whole lifetime. Sessions retain their creation endpoint,
 * client certificate and server certificate. Reactivation uses those Session inputs together with
 * the new channel's certificate and thumbprint; failed reactivation follows normal Session and
 * subscription recovery. Neither discovery nor a server error grants trust in a new certificate.
 *
 * <p>Each time a secured channel opens, the configured certificate validator checks the server's
 * certificate chain together with the ApplicationUri and host name of the configured endpoint. A
 * channel whose certificate it refuses is never used, so a Session is not reactivated with a
 * replacement certificate that belongs to another server. The validator decides which of these
 * checks are optional. CreateSession makes them again for the certificate in its response.
 *
 * <p>Operation limits flow through one cache per Session. {@link
 * org.eclipse.milo.opcua.sdk.client.OpcUaClient#getOperationLimits()} reads the server's
 * OperationLimits on first use after each Session activation, applies any overrides from {@link
 * org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig#getOperationLimitOverrides()}, and caches the
 * result. SDK code that splits large requests into partitions, such as the type tree builders and
 * subscription monitored-item batching, reads its limits from this cache, so an override reaches
 * every such consumer. The bulk service methods on {@code OpcUaClient} send requests as given and
 * do not partition them.
 */
package org.eclipse.milo.opcua.sdk.client;
