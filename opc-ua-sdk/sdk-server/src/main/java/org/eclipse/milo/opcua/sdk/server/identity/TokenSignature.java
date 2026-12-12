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

import org.eclipse.milo.opcua.stack.core.types.structured.SignatureData;

/**
 * Carries the channel through existing four-argument validator overrides, including calls to {@code
 * super}. Calling a new overload directly on the built-in validators would bypass subclasses that
 * override those checks. The signature belongs to this one validation, unlike the Session.
 */
final class TokenSignature extends SignatureData {

  final SignatureData original;
  final IdentityTokenChannel channel;

  TokenSignature(SignatureData signature, IdentityTokenChannel channel) {
    super(signature.getAlgorithm(), signature.getSignature());

    this.original = signature;
    this.channel = channel;
  }
}
