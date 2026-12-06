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
 * Discovers server type metadata and makes it available to client codecs and address-space APIs.
 *
 * <p>Type-tree factories select eager discovery or lazy resolution. Builders read definitions and
 * browse inheritance and encoding references within a session, honoring operation limits and
 * following continuation points until the server returns a null or empty token. A Bad BrowseNext
 * result fails the build instead of leaving a node with only its earlier pages. Lazy trees resolve
 * types on demand and discard stale work when their session or cache generation changes. Lazy trees
 * and managers cache failed resolutions until cleared, except when an attempt is aborted by thread
 * interruption.
 *
 * <p>Eager builders browse forward HasSubtype References from the root type, so they find only the
 * types reachable that way. A server may link a subtype to its supertype only by the subtype's
 * inverse HasSubtype Reference (OPC 10000-3 §5.5.2, §5.6.5, §5.8.3), and a client cannot list such
 * types without something that names them, such as a Variable's DataType Attribute. The lazy
 * DataType tree starts from the type in hand and browses inverse HasSubtype References toward a
 * known supertype, so it finds them. ObjectType and VariableType trees are eager only.
 *
 * <p>DataType managers start with built-in codecs and register dynamic codecs from the resolved
 * metadata. With the standard lazy tree, a codec lookup for a NodeId absent from the tree browses
 * inverse HasEncoding first. If that browse finds no DataType, the manager tries the supplied
 * NodeId as a DataType. A structure's DefaultEncodingId supplies its binary encoding ID when the
 * server omits HasEncoding references. The effective ID belongs to the metadata as well as the
 * registration, allowing decoded dynamic values to be encoded again. Definitions and codec
 * registrations must describe the same type-tree generation.
 */
package org.eclipse.milo.opcua.sdk.client.typetree;
