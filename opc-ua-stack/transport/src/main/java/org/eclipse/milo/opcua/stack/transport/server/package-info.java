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
 * Server-side transport SPI: the boundary between transport implementations and the server
 * application that consumes their service requests.
 *
 * <p>A transport implementation ({@link
 * org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport}, created by {@link
 * org.eclipse.milo.opcua.stack.transport.server.OpcServerTransportFactory}) accepts connections and
 * delivers each decoded request to the application through {@link
 * org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext#handleServiceRequest}. The
 * application supplies everything security-relevant the transport needs: the advertised {@link
 * org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription}s, the {@link
 * org.eclipse.milo.opcua.stack.core.security.CertificateManager} in which the application's
 * certificate groups are registered under their {@code CertificateGroupType} NodeIds and through
 * which the transport resolves local key material by certificate thumbprint, and the encoding
 * context.
 *
 * <h2>Endpoint selection and propagation</h2>
 *
 * <p>OPC UA does not transmit an EndpointDescription identifier during OpenSecureChannel, so the
 * endpoint a SecureChannel belongs to must be derived from wire-observable inputs, captured by
 * {@link org.eclipse.milo.opcua.stack.transport.server.EndpointSelectionKey}. During the initial
 * OpenSecureChannel the transport resolves its key through {@link
 * org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext#selectEndpoint}, which
 * yields exactly one endpoint or none -- never an ordering-dependent choice among several. The
 * selected endpoint then accompanies every inbound request via {@link
 * org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext#getEndpoint}, so the
 * application layers (Session creation and activation in particular) consume the channel's
 * selection instead of re-deriving it. A SecurityPolicy.None channel is the exception: no
 * certificate binds it to the endpoint it selected, so the endpoint it carries keeps advertising
 * the certificate that was current when it opened, and the application may resolve the same key
 * against its current endpoints instead.
 *
 * <p>An unsecured (SecurityPolicy.None) channel that matches no explicit None endpoint carries no
 * endpoint selection at all: it is a discovery-only channel, on which the application may still
 * choose to serve Discovery services but must not create Sessions.
 *
 * <h2>Response size limits</h2>
 *
 * <p>A client limits the responses it receives in two places: the MaxMessageSize of the channel,
 * from its Hello, and the MaxResponseMessageSize of its Session, from CreateSession. The transport
 * knows the channel but not the Session, so once a response is ready it asks the application for
 * the Session's limit through {@link
 * org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext#getMaxResponseBodySize}.
 * It measures the response while encoding it and sends a Bad_ResponseTooLarge ServiceFault in place
 * of one over either limit, keeping the channel open.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.transport.server.ServiceRequest} is the concrete carrier
 * of a request and its transport details; {@link
 * org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext} is the read-only view handed
 * to the application.
 */
package org.eclipse.milo.opcua.stack.transport.server;
