/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util.internal;

import static org.eclipse.milo.opcua.stack.core.util.CertificateUtil.SUBJECT_ALT_NAME_URI;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerReader.OCTET_STRING;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerReader.SEQUENCE;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import javax.security.auth.x500.X500Principal;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the certificate extensions for which the JDK's own API is not enough.
 *
 * <p>The JDK hands out a key identifier only as the undecoded extension. It does decode the
 * alternative names, but a single URI it cannot parse, such as an application URI with a space,
 * makes every name of the certificate unavailable. Certificates of OPC UA products have such URIs,
 * so this class reads each name on its own.
 *
 * <p>No method throws because of what a certificate contains.
 */
@NullMarked
public final class X509ExtensionReader {

  private static final Logger LOGGER = LoggerFactory.getLogger(X509ExtensionReader.class);

  private static final String SUBJECT_KEY_IDENTIFIER = "2.5.29.14";
  private static final String SUBJECT_ALT_NAME = "2.5.29.17";
  private static final String AUTHORITY_KEY_IDENTIFIER = "2.5.29.35";

  private X509ExtensionReader() {}

  /**
   * Returns the names in {@code certificate}'s SubjectAltName extension, in order and not yet
   * decoded.
   *
   * @param certificate the certificate to read.
   * @return the names, or an empty list if the extension is absent or cannot be split into names.
   */
  public static List<GeneralName> subjectAltNames(X509Certificate certificate) {
    List<GeneralName> names =
        read(certificate, SUBJECT_ALT_NAME, X509ExtensionReader::splitIntoNames);

    return names != null ? names : List.of();
  }

  /**
   * Returns whether {@code certificate}'s SubjectAltName extension has a URI, valid or not. An
   * extension that cannot be split into names counts too, because one of them could be a URI.
   *
   * @param certificate the certificate to read.
   * @return {@code false} only if the certificate certainly has no URI.
   */
  public static boolean mayHaveUri(X509Certificate certificate) {
    try {
      byte[] extension = certificate.getExtensionValue(SUBJECT_ALT_NAME);
      if (extension == null) {
        return false;
      }

      return splitIntoNames(DerReader.content(extension, OCTET_STRING)).stream()
          .anyMatch(name -> name.isKind(SUBJECT_ALT_NAME_URI));
    } catch (IllegalArgumentException e) {
      return true;
    }
  }

  private static List<GeneralName> splitIntoNames(byte[] value) {
    var reader = new DerReader(DerReader.content(value, SEQUENCE));

    var names = new ArrayList<GeneralName>();
    while (reader.hasNext()) {
      DerReader.Element name = reader.next();
      names.add(new GeneralName(name.tag(), name.content()));
    }

    return names;
  }

  /**
   * Returns the key identifier in {@code certificate}'s AuthorityKeyIdentifier extension. The other
   * fields of the extension are not checked.
   *
   * @param certificate the certificate to read.
   * @return the key identifier, or {@code null} if the extension or its key identifier is absent or
   *     cannot be read.
   */
  public static byte @Nullable [] authorityKeyIdentifier(X509Certificate certificate) {
    return read(certificate, AUTHORITY_KEY_IDENTIFIER, X509ExtensionReader::findKeyIdentifier);
  }

  private static byte @Nullable [] findKeyIdentifier(byte[] value) {
    var reader = new DerReader(DerReader.content(value, SEQUENCE));

    while (reader.hasNext()) {
      DerReader.Element field = reader.next();

      // The other two fields, [1] and [2], name the issuer's certificate instead of its key.
      if (field.tag() == 0x80) {
        return field.content();
      }
    }

    return null;
  }

  /**
   * Returns the key identifier in {@code certificate}'s SubjectKeyIdentifier extension.
   *
   * @param certificate the certificate to read.
   * @return the key identifier, or {@code null} if the extension is absent or cannot be read.
   */
  public static byte @Nullable [] subjectKeyIdentifier(X509Certificate certificate) {
    return read(
        certificate, SUBJECT_KEY_IDENTIFIER, value -> DerReader.content(value, OCTET_STRING));
  }

  /**
   * Decodes the value of an extension with {@code decoder}.
   *
   * @return what the decoder returns, or {@code null} if the extension is absent or malformed.
   */
  private static <T> @Nullable T read(
      X509Certificate certificate, String oid, Function<byte[], @Nullable T> decoder) {

    try {
      byte[] extension = certificate.getExtensionValue(oid);

      return extension != null ? decoder.apply(DerReader.content(extension, OCTET_STRING)) : null;
    } catch (IllegalArgumentException e) {
      LOGGER.debug("Failed to read certificate extension {}", oid, e);
      return null;
    }
  }

  /** A GeneralName (RFC 5280, 4.2.1.6) that has been separated from its neighbors. */
  public static final class GeneralName {

    private final int tag;
    private final byte[] content;

    private GeneralName(int tag, byte[] content) {
      this.tag = tag;
      this.content = content;
    }

    /** Returns whether this is the kind of name with context tag {@code [number]}. */
    public boolean isKind(int number) {
      return (tag & 0xC0) == 0x80 && (tag & 0x1F) == number;
    }

    /**
     * Decodes this name.
     *
     * @return a {@link String}, or {@code null} if the name is malformed. An otherName, x400Address
     *     or ediPartyName is returned unchecked, as the {@code byte[]} encoding of a SEQUENCE.
     */
    public @Nullable Object value() {
      try {
        return switch (tag) {
          // rfc822Name, dNSName
          case 0x81, 0x82 -> asciiOrNull();
          // uniformResourceIdentifier
          case 0x86 -> {
            String uri = asciiOrNull();
            yield uri != null && !uri.isBlank() ? uri : null;
          }
          // directoryName
          case 0xA4 -> new X500Principal(content).getName(X500Principal.RFC2253);
          // iPAddress
          case 0x87 -> {
            boolean isAddress = content.length == 4 || content.length == 16;
            yield isAddress ? InetAddress.getByAddress(content).getHostAddress() : null;
          }
          // registeredID
          case 0x88 -> DerReader.objectIdentifier(content);
          // otherName, x400Address, ediPartyName: each is a SEQUENCE under a tag of its own
          case 0xA0, 0xA3, 0xA5 -> DerWriter.sequence(content);
          default -> null;
        };
      } catch (IllegalArgumentException | IOException e) {
        LOGGER.debug(
            "Skipping malformed SubjectAlternativeName entry with tag 0x{}",
            Integer.toHexString(tag),
            e);
        return null;
      }
    }

    /** Returns the DER encoding of a name whose kind is a primitive type. */
    public byte[] encoded() {
      return DerWriter.implicit(tag & 0x1F, content);
    }

    /** Decodes an IA5String, which is limited to ASCII. */
    private @Nullable String asciiOrNull() {
      for (byte b : content) {
        if (b < 0) {
          return null;
        }
      }

      return new String(content, StandardCharsets.US_ASCII);
    }
  }
}
