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
 * Builds the server's DataType, ObjectType, VariableType and ReferenceType trees from the Nodes and
 * References its registered NodeManagers hold.
 *
 * <h2>Data flow</h2>
 *
 * <p>Each builder starts at its root type and follows HasSubtype References in both directions.
 * First, forward References from each supertype place every type they reach, breadth-first. A type
 * reachable from the root through forward HasSubtype References stays where that walk places it.
 * Then a type that no forward Reference reached is placed under the supertype named by its own
 * inverse HasSubtype Reference, the direction OPC 10000-3 requires of every subtype (§5.3.3.3,
 * §5.5.2, §5.6.5, §5.8.3). That second walk is breadth-first from the types the first one placed,
 * and it follows forward References again below each type it adds. Each type appears once, and a
 * Node of another NodeClass is left out.
 *
 * <p>The inverse References come from {@link
 * org.eclipse.milo.opcua.sdk.server.NodeManager#findReferences(java.util.function.Predicate)}. A
 * NodeManager that keeps that method's default contributes only the forward References it stores,
 * so a type it links to its supertype only by the inverse Reference is missing from the trees.
 *
 * <h2>Lifecycle</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.OpcUaServer} builds each tree on first use and keeps
 * it. A type added later appears after the matching {@code update...Tree()} call. Write rebuilds
 * the DataTypeTree by itself when a Variable's DataType is a DataType Node a NodeManager holds but
 * the tree does not. A written structure whose DataType the tree lacks is first checked by
 * following its inverse {@code HasSubtype} References to the expected DataType, which accepts it
 * without a rebuild; only when that check fails does Write rebuild the tree for a held DataType
 * Node.
 *
 * <p>A held DataType Node the builder cannot place, such as one whose supertype is served by an
 * AddressSpaceFragment or one held by a NodeManager that keeps the default {@code findReferences},
 * stays out of the rebuilt tree. Each Write to a Variable of that DataType therefore rebuilds the
 * tree again before failing with {@code Bad_TypeMismatch}, as does each Write of a structure of
 * that DataType that the inverse check does not accept.
 *
 * <h2>Runtime boundaries</h2>
 *
 * <p>The builders read only Nodes held by registered NodeManagers. Types served by another {@link
 * org.eclipse.milo.opcua.sdk.server.AddressSpace}, such as an {@link
 * org.eclipse.milo.opcua.sdk.server.AddressSpaceFragment}, are absent from the trees. Write checks
 * a structure value of such a DataType by reading its inverse HasSubtype References directly.
 */
package org.eclipse.milo.opcua.sdk.server.typetree;
