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

import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.bitString;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.explicit;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.implicit;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.integer;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.namedBits;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.nullValue;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.objectIdentifier;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.octetString;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.printableString;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.sequence;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.set;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.time;
import static org.eclipse.milo.opcua.stack.core.util.internal.DerWriter.utf8String;

import io.netty.util.NetUtil;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.jspecify.annotations.NullMarked;

/**
 * Builds and signs X.509 v3 certificates (RFC 5280) that certify the key they are signed with.
 *
 * <p>A certificate consists of parts that the other methods return, each already encoded in DER.
 */
@NullMarked
public final class X509Encoder {

  /** The purpose of a certificate that identifies a TLS server, for {@link #extendedKeyUsage}. */
  public static final String SERVER_AUTH = "1.3.6.1.5.5.7.3.1";

  /** The purpose of a certificate that identifies a TLS client, for {@link #extendedKeyUsage}. */
  public static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";

  /**
   * AlgorithmIdentifiers by the upper case name of the signature algorithm. Those of RSA have
   * parameters, which are NULL (RFC 4055). The others must not have any (RFC 5758, RFC 8410).
   */
  private static final Map<String, byte[]> SIGNATURE_ALGORITHMS =
      Map.of(
          "SHA1WITHRSA", sequence(objectIdentifier("1.2.840.113549.1.1.5"), nullValue()),
          "SHA256WITHRSA", sequence(objectIdentifier("1.2.840.113549.1.1.11"), nullValue()),
          "SHA384WITHRSA", sequence(objectIdentifier("1.2.840.113549.1.1.12"), nullValue()),
          "SHA512WITHRSA", sequence(objectIdentifier("1.2.840.113549.1.1.13"), nullValue()),
          "SHA256WITHECDSA", sequence(objectIdentifier("1.2.840.10045.4.3.2")),
          "SHA384WITHECDSA", sequence(objectIdentifier("1.2.840.10045.4.3.3")),
          "SHA512WITHECDSA", sequence(objectIdentifier("1.2.840.10045.4.3.4")),
          "ED25519", sequence(objectIdentifier("1.3.101.112")),
          "ED448", sequence(objectIdentifier("1.3.101.113")));

  private X509Encoder() {}

  /** An attribute of a distinguished name. */
  public enum NameAttribute {
    COMMON_NAME("2.5.4.3"),
    COUNTRY("2.5.4.6"),
    LOCALITY("2.5.4.7"),
    STATE("2.5.4.8"),
    ORGANIZATION("2.5.4.10"),
    ORGANIZATIONAL_UNIT("2.5.4.11");

    private final String oid;

    NameAttribute(String oid) {
      this.oid = oid;
    }
  }

  /**
   * A bit of the KeyUsage extension.
   *
   * <p>The order matters: the ordinal is the number of the bit in RFC 5280, section 4.2.1.3.
   */
  public enum KeyUsage {
    DIGITAL_SIGNATURE,
    NON_REPUDIATION,
    KEY_ENCIPHERMENT,
    DATA_ENCIPHERMENT,
    KEY_AGREEMENT,
    KEY_CERT_SIGN,
    CRL_SIGN,
    ENCIPHER_ONLY,
    DECIPHER_ONLY
  }

  /**
   * Returns whether {@link #selfSignedCertificate} can sign with {@code signatureAlgorithm}.
   *
   * @param signatureAlgorithm the JCA name of the algorithm, in any case.
   * @return {@code true} if the algorithm is supported.
   */
  public static boolean supportsSignatureAlgorithm(String signatureAlgorithm) {
    return SIGNATURE_ALGORITHMS.containsKey(signatureAlgorithm.toUpperCase(Locale.ROOT));
  }

  /**
   * Encodes a distinguished name.
   *
   * @param attributes the attributes and their values. The name has them in iteration order.
   * @return the encoded Name.
   * @throws IllegalArgumentException if the common name has more than 64 characters or the country
   *     is not a code of two characters. RFC 5280, appendix A.1, limits the other attributes too,
   *     but Milo has never enforced that.
   */
  public static byte[] name(Map<NameAttribute, String> attributes) {
    return sequence(
        attributes.entrySet().stream()
            .map(e -> set(attribute(e.getKey(), e.getValue())))
            .toArray(byte[][]::new));
  }

  private static byte[] attribute(NameAttribute attribute, String value) {
    if (attribute == NameAttribute.COMMON_NAME && value.length() > 64) {
      throw new IllegalArgumentException("common name has more than 64 characters: " + value);
    }
    if (attribute == NameAttribute.COUNTRY && value.length() != 2) {
      throw new IllegalArgumentException("country is not a code of two characters: " + value);
    }

    byte[] encodedValue =
        attribute == NameAttribute.COUNTRY ? printableString(value) : utf8String(value);

    return sequence(objectIdentifier(attribute.oid), encodedValue);
  }

  /** Encodes the AuthorityKeyIdentifier extension for a certificate signed with this key's pair. */
  public static byte[] authorityKeyIdentifier(PublicKey publicKey) throws NoSuchAlgorithmException {
    return extension("2.5.29.35", sequence(implicit(0, keyIdentifier(publicKey))));
  }

  /** Encodes the SubjectKeyIdentifier extension for a certificate of this key. */
  public static byte[] subjectKeyIdentifier(PublicKey publicKey) throws NoSuchAlgorithmException {
    return extension("2.5.29.14", octetString(keyIdentifier(publicKey)));
  }

  /** Encodes a BasicConstraints extension that says the subject is not a CA. */
  public static byte[] basicConstraintsNotCa() {
    // FALSE is the default of "cA", and DER leaves out a default value.
    return extension("2.5.29.19", sequence());
  }

  /** Encodes the KeyUsage extension. */
  public static byte[] keyUsage(Set<KeyUsage> usages) {
    var bits = new BitSet();
    usages.forEach(usage -> bits.set(usage.ordinal()));

    return extension("2.5.29.15", namedBits(bits));
  }

  /**
   * Encodes the ExtendedKeyUsage extension.
   *
   * @param purposes the object identifiers of the purposes, such as {@link #SERVER_AUTH}.
   * @return the encoded Extension.
   */
  public static byte[] extendedKeyUsage(List<String> purposes) {
    return extension(
        "2.5.29.37",
        sequence(purposes.stream().map(DerWriter::objectIdentifier).toArray(byte[][]::new)));
  }

  /**
   * Encodes the SubjectAltName extension.
   *
   * @param names what {@link #uri}, {@link #dnsName} and {@link #ipAddress} returned.
   * @return the encoded Extension.
   */
  public static byte[] subjectAltName(List<byte[]> names) {
    return extension("2.5.29.17", sequence(names.toArray(byte[][]::new)));
  }

  /** Encodes a URI for {@link #subjectAltName}. */
  public static byte[] uri(String uri) {
    return implicit(6, ia5(uri));
  }

  /** Encodes a DNS name for {@link #subjectAltName}. */
  public static byte[] dnsName(String dnsName) {
    return implicit(2, ia5(dnsName));
  }

  /**
   * Encodes an IP address for {@link #subjectAltName}.
   *
   * @param ipAddress an IPv4 or IPv6 address, without a zone.
   * @return the encoded GeneralName.
   * @throws IllegalArgumentException if {@code ipAddress} is not an address.
   */
  public static byte[] ipAddress(String ipAddress) {
    if (NetUtil.isValidIpV4Address(ipAddress)) {
      return implicit(7, NetUtil.createByteArrayFromIpAddressString(ipAddress));
    } else {
      return implicit(7, parseIpv6Address(ipAddress));
    }
  }

  /**
   * Parses an IPv6 address with {@link InetAddress}, because {@link NetUtil} misreads one that ends
   * with an IPv4 address, such as {@code 64:ff9b::192.0.2.1}.
   */
  private static byte[] parseIpv6Address(String ipAddress) {
    // InetAddress looks up the name of a host, but never one that has these characters.
    if (!ipAddress.matches("[0-9A-Fa-f:][0-9A-Fa-f:.]*") || !ipAddress.contains(":")) {
      throw new IllegalArgumentException("not an IP address: " + ipAddress);
    }

    byte[] bytes;
    try {
      bytes = InetAddress.getByName(ipAddress).getAddress();
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("not an IP address: " + ipAddress, e);
    }

    if (bytes.length == 16) {
      return bytes;
    }

    // InetAddress returns ::ffff:192.0.2.1 as the IPv4 address that it stands for.
    return ByteBuffer.allocate(16).putShort(10, (short) 0xFFFF).put(12, bytes).array();
  }

  /**
   * Builds a certificate for the public key of {@code keyPair} and signs it with the private key.
   *
   * @param name the subject, which is also the issuer.
   * @param serialNumber the serial number.
   * @param notBefore when the certificate becomes valid.
   * @param notAfter when the certificate expires.
   * @param extensions the encoded extensions, at least one, in the order they appear in.
   * @param keyPair the key pair.
   * @param signatureAlgorithm the JCA name of an algorithm that {@link #supportsSignatureAlgorithm}
   *     accepts.
   * @return the encoded Certificate.
   * @throws GeneralSecurityException if no provider can sign with this key and algorithm.
   */
  public static byte[] selfSignedCertificate(
      byte[] name,
      BigInteger serialNumber,
      Instant notBefore,
      Instant notAfter,
      List<byte[]> extensions,
      KeyPair keyPair,
      String signatureAlgorithm)
      throws GeneralSecurityException {

    byte[] algorithmIdentifier =
        SIGNATURE_ALGORITHMS.get(signatureAlgorithm.toUpperCase(Locale.ROOT));

    if (algorithmIdentifier == null) {
      throw new NoSuchAlgorithmException(signatureAlgorithm);
    }

    byte[] version3 = integer(BigInteger.TWO);

    byte[] tbsCertificate =
        sequence(
            explicit(0, version3),
            integer(serialNumber),
            algorithmIdentifier,
            name,
            sequence(time(notBefore), time(notAfter)),
            name,
            keyPair.getPublic().getEncoded(),
            explicit(3, sequence(extensions.toArray(byte[][]::new))));

    byte[] signature = sign(tbsCertificate, keyPair.getPrivate(), signatureAlgorithm);

    return sequence(tbsCertificate, algorithmIdentifier, bitString(signature));
  }

  private static byte[] sign(byte[] content, PrivateKey privateKey, String signatureAlgorithm)
      throws GeneralSecurityException {

    try {
      return sign(content, privateKey, Signature.getInstance(signatureAlgorithm));
    } catch (GeneralSecurityException | RuntimeException e) {
      // The JDK cannot sign with every key, for example not with one on a Brainpool curve.
      try {
        Signature signature = Signature.getInstance(signatureAlgorithm, BouncyCastle.provider());

        return sign(content, privateKey, signature);
      } catch (GeneralSecurityException | RuntimeException bouncyCastleFailure) {
        e.addSuppressed(bouncyCastleFailure);
        throw e;
      }
    }
  }

  private static byte[] sign(byte[] content, PrivateKey privateKey, Signature signature)
      throws GeneralSecurityException {

    signature.initSign(privateKey);
    signature.update(content);

    return signature.sign();
  }

  /** Encodes an extension that is not critical. */
  private static byte[] extension(String oid, byte[] value) {
    return sequence(objectIdentifier(oid), octetString(value));
  }

  /** Returns the SHA-1 hash of the public key without its algorithm (RFC 5280, 4.2.1.2). */
  private static byte[] keyIdentifier(PublicKey publicKey) throws NoSuchAlgorithmException {
    byte[] subjectPublicKey =
        SubjectPublicKeyInfo.getInstance(publicKey.getEncoded()).getPublicKeyData().getBytes();

    return MessageDigest.getInstance("SHA-1").digest(subjectPublicKey);
  }

  /**
   * Returns the content of an IA5String, which is meant to be ASCII. Other characters that fit into
   * a byte are kept, as in the certificates that Milo has always made.
   */
  private static byte[] ia5(String value) {
    return DerWriter.encode(value, StandardCharsets.ISO_8859_1);
  }
}
