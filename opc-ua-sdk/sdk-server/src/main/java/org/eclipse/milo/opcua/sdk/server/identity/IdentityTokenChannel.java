/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.identity;

import org.eclipse.milo.opcua.sdk.server.SecurityConfiguration;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;

/**
 * The channel carrying an ActivateSession request, which may differ from the Session's current one.
 *
 * @param endpoint the endpoint to which the client presented its identity token.
 * @param securityConfiguration the security configuration of the carrying SecureChannel.
 */
public record IdentityTokenChannel(
    EndpointDescription endpoint, SecurityConfiguration securityConfiguration) {}
