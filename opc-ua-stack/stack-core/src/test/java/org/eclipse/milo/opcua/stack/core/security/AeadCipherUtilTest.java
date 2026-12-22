/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Cipher;
import org.eclipse.milo.opcua.stack.core.security.SecurityProviderResolver.ProviderProfile;
import org.junit.jupiter.api.Test;

class AeadCipherUtilTest {

  // Cipher.updateAAD(ByteBuffer) looks like the natural way to pass the associated data, but the
  // JDK's ChaCha20-Poly1305 mishandles this buffer. Java 17 computes a wrong tag (JDK-8297972), and
  // Java 21 and 25 throw an exception (JDK-8366833). The expected value was computed with OpenSSL.
  @Test
  void jdkChaCha20Poly1305MatchesOpenSslForHeapBufferWithArrayOffset() throws Exception {
    byte[] key = sequence(32);
    byte[] nonce = sequence(12);
    ByteBuffer aad = ByteBuffer.allocate(27).position(3).slice().put(sequence(24)).flip();

    Cipher cipher =
        AeadCipherUtil.initChaCha20Poly1305(
            ProviderProfile.JDK, Cipher.ENCRYPT_MODE, key, nonce, aad);

    byte[] encrypted = cipher.doFinal("OPC UA".getBytes(StandardCharsets.US_ASCII));

    assertEquals(
        "c6ab4b207c560b6b6d4cbae7bc23db6cf4667b3caef5", HexFormat.of().formatHex(encrypted));
  }

  private static byte[] sequence(int length) {
    byte[] bytes = new byte[length];

    for (int i = 0; i < length; i++) {
      bytes[i] = (byte) i;
    }

    return bytes;
  }
}
