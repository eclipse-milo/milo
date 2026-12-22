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
 * Server-side SDK entry points and configuration for hosting OPC UA services.
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.OpcUaServer} owns the server lifecycle. It binds
 * configured {@link org.eclipse.milo.opcua.sdk.server.EndpointConfig endpoints} to transport
 * implementations, exposes the service sets used by clients, and provides the transport layer with
 * access to encoding, certificate, session, and namespace state through its application context.
 *
 * <h2>Endpoint advertisement</h2>
 *
 * <p>Endpoint advertisement starts from the {@link
 * org.eclipse.milo.opcua.sdk.server.EndpointConfig} instances in {@link
 * org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig}. The application registers its {@link
 * org.eclipse.milo.opcua.stack.core.security.CertificateGroup}s under {@code CertificateGroupType}
 * NodeIds in the configured {@link org.eclipse.milo.opcua.stack.core.security.CertificateManager},
 * and endpoints reference registered groups by those ids. A secure endpoint may advertise a fixed
 * certificate supplied directly on the endpoint config, use {@link
 * org.eclipse.milo.opcua.sdk.server.EndpointCertificateConfig} to name the group and certificate
 * type to select a compatible local identity from, or, with neither configured, select from the
 * group registered as the DefaultApplicationGroup. An endpoint that names a group the manager does
 * not have is omitted. A SecurityPolicy.None endpoint whose UserName or IssuedToken policies
 * encrypt secrets with a legacy RSA policy selects a certificate the same way, against the token
 * policies' profiles. An implicit selection failure keeps the None endpoint advertised without a
 * certificate, while an unsatisfied explicit certificate request omits it. Other endpoints whose
 * security policy or certificate request cannot be served by the current runtime are omitted from
 * discovery advertisements.
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultDiscoveryServiceSet} and
 * {@link org.eclipse.milo.opcua.sdk.server.SessionManager} share the same request-host filtering
 * rule through {@link org.eclipse.milo.opcua.sdk.server.util.EndpointFilter}. Both services return
 * the resolved endpoints whose host matches the client's request URL; when no advertised host
 * matches, both fall back to one default HostName per transport profile — the first resolved
 * endpoint's non-null host for that profile, preserving configured endpoint order — and discovery
 * responses filter {@code ApplicationDescription.discoveryUrls} to match. This keeps {@code
 * GetEndpoints} and {@code CreateSession} endpoint lists aligned for clients that perform Part 4
 * §5.5.1 session endpoint validation.
 *
 * <h2>Lifecycle extensions</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.OpcUaServer#addLifecycleParticipant(
 * org.eclipse.milo.opcua.sdk.server.Lifecycle)} transfers lifecycle ownership of an application
 * component to the server before startup. The server starts these participants in registration
 * order after its standard namespaces and event facilities are available, then binds its endpoints.
 * Startup rollback and terminal shutdown stop only successfully started participants, in reverse
 * order. On normal shutdown, transports and sessions are quiesced first; participant shutdown
 * therefore runs without external server visibility but before the standard address space and event
 * facilities are torn down. Shutdown waits for the actual startup work, even if an application
 * cancels or completes the public startup result.
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.LifecycleManager} applies the same ownership rule
 * within composite components: failed child startup unwinds successfully started children in
 * reverse order. A managed namespace therefore releases its base address-space registrations when a
 * later child fails. Each failing child cleans up its own partial startup before propagating the
 * failure.
 *
 * <p>Normal lifecycle-manager shutdown attempts every child in the configured order, then rethrows
 * the first failure with additional failures suppressed. Managed namespaces use reverse order so
 * subclass cleanup precedes base namespace and node-manager unregistration, even when a subclass
 * fails to shut down. Shutdown remains terminal; subsequent calls do not repeat cleanup.
 *
 * <h2>Node storage</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.NodeManager} owns node identity and reference
 * storage. The built-in manager serializes mutations, batch commits, and identity-conditional
 * cleanup on its monitor. It resolves node attributes and invokes reference filters outside that
 * monitor because attribute observers may call back into the manager while holding a node's
 * monitor. Application managers that use the default batch and cleanup primitives need a single
 * writer.
 *
 * <h2>Subscription and data item listeners</h2>
 *
 * <p>Register {@link org.eclipse.milo.opcua.sdk.server.SubscriptionListener}s and {@link
 * org.eclipse.milo.opcua.sdk.server.DataItemListener}s on the server. A Subscription can move
 * between Sessions or outlive its Session. Each Session's manager and the transfer service share
 * the server's dispatchers, so adding or removing a listener also affects existing Sessions.
 *
 * <h2>Monitored-item sampling</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.ManagedAddressSpace} revises sampling intervals for
 * each monitored Node and Attribute through one hook shared by creation and modification. The
 * default revision matches its sampling manager's periodic intervals. A custom implementation may
 * select other intervals per item, but must also route those items to the component that delivers
 * values at the reported interval. In particular, report-by-exception items with a revised interval
 * of zero belong to a push implementation outside the sampling manager. That component also owns
 * keeping their read-access results current.
 *
 * <h2>Session response preparation</h2>
 *
 * <p>A Session owns a timeout as soon as it is constructed. Failed CreateSession preparation must
 * close that provisional Session before returning an error. ActivateSession prepares its response
 * additional header before committing identity, nonce, locale, or channel changes. A failed
 * negotiation therefore leaves an existing Session usable on its previous channel and leaves an
 * initial Session unactivated. Enhanced username-token keys consumed during validation remain
 * single-use even if later response preparation fails. The validator receives the requesting
 * endpoint and channel in an {@link
 * org.eclipse.milo.opcua.sdk.server.identity.IdentityTokenChannel}. The Session exposes them only
 * when activation commits.
 *
 * <p>Session timeout checks move from the scheduler to the configured server executor. Closing a
 * Session cancels its timer and prevents queued checks from replacing it. Only expiration that wins
 * closure increments the timeout diagnostic; subscription cleanup and lifecycle notification run
 * once, outside the lock coordinating closure and timer replacement.
 *
 * <p>Each Session also owns its active browse {@link
 * org.eclipse.milo.opcua.sdk.server.ContinuationPoint}s in insertion order behind a single monitor.
 * When a positive {@code MaxBrowseContinuationPoints} limit is configured, a new Browse request
 * reclaims the oldest continuation points from prior requests as needed while never evicting
 * entries allocated for earlier operations of the same request; a limit of zero imposes no cap.
 * BrowseNext updates multi-page continuation points in place under the same monitor so concurrent
 * Browse calls cannot claim a slot mid-page. Changing the Session's identity or endpoint clears the
 * points and advances the access epoch under that monitor. Browse can only store points for the
 * epoch it checked, so BrowseNext never resumes a previous user's Browse. Closing a Session clears
 * any remaining points and prevents further allocations.
 *
 * <h2>Diagnostics returned to clients</h2>
 *
 * <p>A client asks for diagnostics with the {@code returnDiagnostics} mask of each request header.
 * The server explains a status with a resolved {@link org.eclipse.milo.opcua.stack.core.Diagnostic}
 * and never handles string-table indexes itself. Diagnostics reach the response in three ways:
 *
 * <ul>
 *   <li>Code throws a {@link org.eclipse.milo.opcua.stack.core.UaException} that carries one. The
 *       SDK records it when an attribute filter, value delegate or node fails a Read or Write in a
 *       {@link org.eclipse.milo.opcua.sdk.server.ManagedAddressSpace}, when an {@code
 *       AbstractMethodInvocationHandler} or the Method lookup fails a Call, and when a service set
 *       fails a whole request, where it becomes the ServiceFault's service diagnostic. A {@code
 *       UaException} from the client SDK carries the diagnostic of the server that sent it, so an
 *       address space that rethrows one forwards that diagnostic.
 *   <li>An {@link org.eclipse.milo.opcua.sdk.server.AddressSpace} that builds its own results
 *       reports through the {@link org.eclipse.milo.opcua.sdk.server.OperationDiagnostics} of its
 *       operation context. Composites pass the parent context's collector to every child, so all
 *       layers report into the one collector of the request. Operations are identified by the
 *       identity of the request item each address space received.
 *   <li>Call and HistoryUpdate also collect per-argument and per-value diagnostics through {@link
 *       org.eclipse.milo.opcua.sdk.server.CallOperationDiagnostics} and {@link
 *       org.eclipse.milo.opcua.sdk.server.HistoryUpdateOperationDiagnostics}.
 * </ul>
 *
 * <p>After the results are collated, on the request thread, each service set passes every collected
 * diagnostic through the configured {@link org.eclipse.milo.opcua.sdk.server.DiagnosticsPolicy} and
 * encodes the response's lists and string table with one {@link
 * org.eclipse.milo.opcua.stack.core.DiagnosticEncoder}. A request that asks for no operation-level
 * fields gets {@link org.eclipse.milo.opcua.sdk.server.OperationDiagnostics#none()} collectors and
 * a response without diagnostics or string table. Diagnostics are never sent inside notifications,
 * because after a Republish it is unclear which string table their indexes refer to.
 *
 * <p>The word "diagnostics" also names the Part 5 diagnostics model in the {@code diagnostics}
 * subpackage: Session and server counters exposed as nodes. That model is unrelated to the
 * diagnostics returned in responses.
 *
 * <h2>Reference storage</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.AddressSpaceManager} aggregates references from every
 * registered NodeManager. Reference ownership is independent of node ownership: either endpoint's
 * manager, or another registered manager, can store an association. Removing an association through
 * the address-space manager removes both directions from all registered stores, matching the scope
 * used for discovery.
 *
 * <h2>Runtime boundaries</h2>
 *
 * <p>The SDK server package coordinates high-level server configuration and lifecycle. Certificate
 * storage and trust decisions remain owned by the stack security APIs, transport binding remains
 * owned by the transport package, and request handling is delegated to service-set implementations.
 * Code added to this package should preserve those boundaries and keep endpoint validation aligned
 * with the certificates and security policies that the transport layer can actually serve.
 *
 * <p>The server answers every request whose service set fails. A {@link
 * org.eclipse.milo.opcua.stack.core.UaException}, or any other failure that carries a Bad
 * StatusCode, becomes a ServiceFault with that StatusCode. Any other exception or error, whether
 * thrown or completing the service set's future, is a bug in the service set or the address space
 * beneath it: the server logs it and answers with {@code Bad_InternalError}, so the client does not
 * wait for its request to time out. That includes a failure whose StatusCode is Good or Uncertain,
 * because a failed service must return a Bad service result.
 *
 * <p>Sessions retain the server certificate and key pair they were created with, separately from
 * the current channel configuration, whether captured from a secured creating channel or resolved
 * for a certificate advertised on a {@code SecurityPolicy.None} endpoint. When a retained Session
 * moves to a replacement SecureChannel, application signatures and encrypted token decryption still
 * use that original certificate. Enhanced signatures also include the replacement channel's
 * certificate and thumbprint. A certificate rotation can remove old-thumbprint lookup without
 * rewriting the security information of retained Sessions.
 *
 * <p>A secured SecureChannel stays bound to the certificate it was opened with, so Sessions created
 * on it use the endpoint the transport selected for it. A {@code SecurityPolicy.None} channel is
 * bound to no certificate, so Sessions created on it take their endpoint, and the certificate
 * CreateSession returns, from the current endpoint descriptions. A None channel opened before an
 * in-place renewal therefore gives new Sessions the renewed certificate.
 */
package org.eclipse.milo.opcua.sdk.server;
