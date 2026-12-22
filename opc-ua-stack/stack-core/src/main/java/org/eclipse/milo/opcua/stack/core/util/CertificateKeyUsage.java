/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

/**
 * What the key of a certificate may be used for: a bit of the KeyUsage extension.
 *
 * <p>The constants are in the order of RFC 5280, section 4.2.1.3, so the ordinal of a constant is
 * the number of its bit. It is also the index into {@link
 * java.security.cert.X509Certificate#getKeyUsage()}.
 */
public enum CertificateKeyUsage {
  /** Signing anything but certificates and CRLs, for example an OpenSecureChannel request. */
  DIGITAL_SIGNATURE,

  /** Signing data so that the signer cannot deny it later. Also called contentCommitment. */
  NON_REPUDIATION,

  /** Encrypting other keys. */
  KEY_ENCIPHERMENT,

  /** Encrypting data directly. */
  DATA_ENCIPHERMENT,

  /** Agreeing on a key with a peer. */
  KEY_AGREEMENT,

  /** Signing certificates, which includes a self-signed certificate. */
  KEY_CERT_SIGN,

  /** Signing certificate revocation lists. */
  CRL_SIGN,

  /** With {@link #KEY_AGREEMENT}, using the agreed key only to encrypt. */
  ENCIPHER_ONLY,

  /** With {@link #KEY_AGREEMENT}, using the agreed key only to decrypt. */
  DECIPHER_ONLY
}
