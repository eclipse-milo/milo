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
 * Helpers that implement the View Service Set operations behind {@link
 * org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultViewServiceSet}.
 *
 * <h2>Responsibilities</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers.BrowseHelper} validates
 * starting Nodes and filters, queries {@link
 * org.eclipse.milo.opcua.sdk.server.AddressSpaceManager}, enforces browse access on starting Nodes
 * and targets through the {@link org.eclipse.milo.opcua.sdk.server.access.AccessController}, and
 * paginates results into per- {@link org.eclipse.milo.opcua.sdk.server.Session} browse continuation
 * points. {@link org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers.BrowsePathsHelper}
 * translates relative paths under the same access-control rules. {@link
 * org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers.BrowseUtil} normalizes target {@link
 * org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId}s to relative form for local Nodes
 * and absolute URI form for remote Nodes.
 *
 * <h2>Continuation point ownership</h2>
 *
 * <p>Browse uses the smaller of the nonzero client and server limits on references per node.
 * BrowseNext keeps the page size recorded in the continuation point for that Browse operation.
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers.BrowseHelper} commits all
 * continuation points required by a single Browse request to the {@link
 * org.eclipse.milo.opcua.sdk.server.Session} in one atomic call so prior-request reclamation,
 * single-request {@code Bad_NoContinuationPoints} enforcement, and concurrent {@code BrowseNext}
 * slot reuse share one lock. Browse reads the Session's access epoch before checking the starting
 * Nodes. If the identity or endpoint changes before allocation, the Session has already cleared its
 * old points and Browse cannot install more from those checks.
 *
 * <h2>Symmetric References</h2>
 *
 * <p>OPC 10000-3 §5.3.2 makes both directions of a symmetric Reference forward, but a Node can
 * store one as inverse: the target of an added Reference gets an inverse copy. Browse and
 * TranslateBrowsePathsToNodeIds therefore pass a Node's References through {@link
 * org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers.BrowseUtil} before filtering them. It
 * makes each symmetric Reference forward, by the Reference's own ReferenceType, and lists a
 * Reference stored as both forward and inverse once, comparing targets as resolved for Browse
 * results. So Browse reports it with {@code isForward} TRUE and never for INVERSE, and a
 * RelativePath element follows it only when {@code isInverse} is FALSE.
 *
 * <h2>Remote and unreadable targets</h2>
 *
 * <p>Browse resolves and normalizes each reference target once against the server's {@link
 * org.eclipse.milo.opcua.stack.core.ServerTable} and {@link
 * org.eclipse.milo.opcua.stack.core.NamespaceTable} before reading attributes, applying {@code
 * nodeClassMask}, or checking browse access. A target addressed by this server's own URI (index
 * {@code 0}) is normalized to local form and subjected to the same local reads, filters, and {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessController#checkBrowseAccess} checks as {@code
 * serverIndex == 0}. Unrepresentable targets (unregistered remote server URIs or server indices,
 * remote targets with unmapped numeric namespace indices, or local targets with unregistered
 * namespace URIs or unregistered numeric namespace indices) are logged and skipped rather than
 * emitting malformed {@code ReferenceDescription}s or aborting binary encoding. Valid remote
 * targets skip local reads and local browse-access checks and fall back to {@code
 * QualifiedName.NULL_VALUE}, {@code LocalizedText.NULL_VALUE}, and {@code NodeClass.Unspecified}.
 * Per OPC 10000-4 §5.9.2.2 Table 34, a zero {@code nodeClassMask} returns all targets, whereas a
 * non-zero mask ignores unknown {@code NodeClass} for remote targets only and excludes local
 * targets whose {@code NodeClass} is unknown.
 *
 * <p>When the result mask requests {@code TypeDefinition}, Browse checks local type Nodes in the
 * same batch as local targets. A target without Browse permission is omitted. If only its type
 * lacks permission, Browse keeps the Reference and returns a null {@code typeDefinition}. These
 * checks happen before Browse splits the results into pages.
 *
 * <p>TranslateBrowsePathsToNodeIds resolves the targets it follows the same way, so a target
 * addressed by this server's own URI gets the same browse access check and BrowseName read as any
 * local target.
 */
package org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers;
