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
 * Default handlers for OPC UA Service Sets. For a batch of attribute operations, {@link
 * org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultAttributeServiceSet} checks access for
 * the requesting Session, sends permitted operations to the AddressSpace, and returns results in
 * request order alongside any denials.
 *
 * <p>The Write service uses those per-operation results to tell the {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessControlManager} which Nodes had access attributes
 * written successfully. It invalidates cached decisions across all Sessions before returning the
 * response. Changes made directly in the AddressSpace bypass this step.
 */
package org.eclipse.milo.opcua.sdk.server.servicesets.impl;
