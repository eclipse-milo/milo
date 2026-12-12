/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

/**
 * Reads Binary Schema dictionaries and supplies codecs for their structures. Dictionary codecs
 * operate on Binary encoders and decoders, even when they wrap a general-purpose codec. An encoder
 * that can carry a Binary ExtensionObject body can use these codecs without interpreting the
 * dictionary itself.
 */
@Deprecated(forRemoval = true, since = "1.0.0")
package org.eclipse.milo.opcua.sdk.core.dtd;
