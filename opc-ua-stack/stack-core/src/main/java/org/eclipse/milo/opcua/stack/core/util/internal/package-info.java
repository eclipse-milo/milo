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
 * Building blocks for keys and certificates that several stack-core packages share. None of this is
 * API: the package is not exported from the OSGi bundle, and its types can change in any release.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.internal.BouncyCastle} is the only class in
 * stack-core that creates a Bouncy Castle provider. The security policies, self-signed certificates
 * and certificate validation all take the provider from there. Do the same instead of creating
 * another one.
 *
 * <p>The JDK has no Brainpool curves, so certificate validation needs Bouncy Castle to check a
 * signature made with such a key. {@link
 * org.eclipse.milo.opcua.stack.core.util.internal.BrainpoolCurves} recognizes these keys, whichever
 * provider made them.
 */
@NullMarked
package org.eclipse.milo.opcua.stack.core.util.internal;

import org.jspecify.annotations.NullMarked;
