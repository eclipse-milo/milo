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
 * Standard OPC UA structures and their codecs, generated from the namespace zero model.
 *
 * <p>Each structure's codec knows the declared type of each field. For an enumeration, the codec
 * keeps the number received from the peer even if the local model has no constant for it. The typed
 * getter returns {@code null} in that case. For example, if {@link
 * org.eclipse.milo.opcua.stack.core.types.structured.RedundantServerDataType#getServerState()}
 * returns {@code null}, {@code getServerStateValue()} gives the number. A named constant such as
 * {@code ServerState.Unknown} still represents its own defined value.
 *
 * <p>For arrays, the numeric getter retains the position of each unrecognized number. Replacing an
 * entry in the typed array with a known constant changes the number used for that position.
 * Re-encode the decoded structure itself to retain unknown values. Constructing a new structure
 * from the typed getters alone cannot recover the numbers behind nulls.
 *
 * <p>A generated subtype in another package can retain a number that the base constructor cannot
 * accept as a Java enum. Protected {@code opcUaEnum...} methods let the base codec read that value
 * from the subtype. Applications can use the public numeric getters.
 *
 * <p>Binary and JSON can encode the numbers directly. XML enumeration fields require a symbolic
 * name, so encoding a field without a known name fails with {@code Bad_EncodingError}.
 */
package org.eclipse.milo.opcua.stack.core.types.structured;
