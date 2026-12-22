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
 * Adds Bouncy Castle to Milo.
 *
 * <p>{@code milo-stack-core} runs on the JDK's own providers and does not bring Bouncy Castle with
 * it. An application needs this module, {@code org.eclipse.milo:milo-bouncycastle}, for one of
 * these:
 *
 * <ul>
 *   <li>The security policies with Brainpool curves, and certificates with such keys. The JDK has
 *       no support for them. It is enough that this module is a dependency: stack-core finds the
 *       Bouncy Castle provider by itself.
 *   <li>Self-signed certificates with other extensions than Milo's, or with an unusual signature
 *       algorithm. See {@link
 *       org.eclipse.milo.opcua.stack.bouncycastle.BouncyCastleCertificateGenerator}.
 *   <li>Bouncy Castle as the first choice for all ECC and RSA_DH policies. See {@link
 *       org.eclipse.milo.opcua.stack.core.Stack.SecurityProviders#PREFER_BOUNCY_CASTLE}.
 * </ul>
 */
@NullMarked
package org.eclipse.milo.opcua.stack.bouncycastle;

import org.jspecify.annotations.NullMarked;
