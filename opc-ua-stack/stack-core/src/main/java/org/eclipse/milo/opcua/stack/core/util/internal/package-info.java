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
 * <p>Bouncy Castle is optional: an application gets it with the module {@code milo-bouncycastle}.
 * {@link org.eclipse.milo.opcua.stack.core.util.internal.BouncyCastle} is the only class in
 * stack-core that refers to Bouncy Castle's classes. The security policies, self-signed
 * certificates and certificate validation all take the provider from there, and each decides what
 * to do if there is none. Do the same. A reference anywhere else can keep a class from loading in
 * an application without the module.
 *
 * <p>The JDK has no Brainpool curves, so certificate validation needs Bouncy Castle to check a
 * signature made with such a key. {@link
 * org.eclipse.milo.opcua.stack.core.util.internal.BrainpoolCurves} recognizes these keys, whichever
 * provider made them.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.internal.X509Encoder} builds and signs Milo's
 * self-signed certificates and its signing requests, because the JDK can parse and check
 * certificates but has no public API to make either. It stands on {@code DerWriter}, which knows
 * only the ASN.1 types that the two need. Bouncy Castle still signs if the JDK cannot use the key.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.internal.X509ExtensionReader} is the counterpart
 * for certificates that come from elsewhere. It reads their alternative names and key identifiers,
 * for which the JDK's API is not enough, and leaves everything else in a certificate to the JDK. It
 * stands on {@code DerReader}, which splits DER into elements. Those two classes read input from
 * peers: keep the checks of {@code DerReader} in place and do not let its exceptions out.
 */
@NullMarked
package org.eclipse.milo.opcua.stack.core.util.internal;

import org.jspecify.annotations.NullMarked;
