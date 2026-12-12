/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Decodes ExtensionObject bodies for an encoder that writes the value again, in another format or
 * JSON mode.
 *
 * <p>A value decoded this way exists only to be encoded again, so the decode runs with {@link
 * #isActive()} true on the current thread. Codecs that decode the ExtensionObjects in their fields
 * eagerly, such as the dynamic codecs in sdk-core, keep them as read while it is true. The encoder
 * then writes each nested ExtensionObject by its own rules, as it writes those a generated
 * structure holds. A nested body decoded only to be written again could lose its content: the XML
 * decoder gives an element it can't find its default value instead of failing.
 *
 * <p>Encoders that transcode with their own decoder run the decode through {@link #decode}:
 *
 * <pre>{@code
 * UaStructuredType value = Transcoding.decode(() -> decoder.decodeStruct(null, codec));
 * }</pre>
 */
@NullMarked
public final class Transcoding {

  private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();

  private Transcoding() {}

  /**
   * Check whether the current thread is decoding a value only to encode it again.
   *
   * <p>While this returns {@code true}, a codec that decodes the ExtensionObjects in its fields
   * keeps them as read, and its encode accepts them back.
   *
   * @return {@code true} if the current thread is transcoding.
   */
  public static boolean isActive() {
    return ACTIVE.get() == Boolean.TRUE;
  }

  /**
   * Run a decode whose value is only encoded again, with {@link #isActive()} true on the current
   * thread until it returns.
   *
   * @param decode the decode to run.
   * @return the decoded value.
   */
  public static <T> T decode(Supplier<T> decode) {
    Boolean previous = ACTIVE.get();
    ACTIVE.set(Boolean.TRUE);
    try {
      return decode.get();
    } finally {
      if (previous == null) {
        ACTIVE.remove();
      } else {
        ACTIVE.set(previous);
      }
    }
  }

  /**
   * Decode a Binary body to write its value again, if the body is exactly what a decoder would read
   * back.
   *
   * <p>The body's id must be its DataType's Default Binary encoding id, which a decoder of another
   * format would give it back. Its codec must read every byte: bytes it leaves would be lost.
   *
   * @param context the {@link EncodingContext} whose codecs and limits apply.
   * @param value the Binary ExtensionObject to decode.
   * @return the decoded value, or {@code null} if the body is null, its id isn't its DataType's
   *     Default Binary encoding id, no codec is registered for it, its codec fails or leaves bytes
   *     unread, or it exceeds the context's limits.
   */
  public static @Nullable UaStructuredType decodeBinaryBody(
      EncodingContext context, ExtensionObject.Binary value) {

    DataTypeManager manager = context.getDataTypeManager();
    NodeId encodingId = value.getEncodingOrTypeId();
    NodeId dataTypeId = manager.getDataTypeId(encodingId);
    DataTypeCodec codec = manager.getCodec(encodingId);

    if (value.isNull()
        || dataTypeId == null
        || codec == null
        || !encodingId.equals(manager.getBinaryEncodingId(dataTypeId))) {
      return null;
    }

    ByteBuf buffer = Unpooled.wrappedBuffer(value.getBody().bytesOrEmpty());
    var decoder = new OpcUaBinaryDecoder(context).setBuffer(buffer);

    try {
      UaStructuredType decoded = decode(() -> decoder.decodeStruct(null, codec));

      return buffer.isReadable() ? null : decoded;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Decode a JSON body with the context's JSON encoding to write its value again.
   *
   * <p>A JSON body is held in COMPACT form, which {@link ExtensionObject#decode} reads. Unlike
   * {@code decode}, this never returns a value decoded earlier.
   *
   * @param context the {@link EncodingContext} whose codecs and limits apply.
   * @param value the JSON ExtensionObject to decode.
   * @return the decoded value.
   * @throws UaSerializationException if no JSON encoding is registered or the body doesn't decode.
   */
  public static UaStructuredType decodeJsonBody(EncodingContext context, ExtensionObject.Json value)
      throws UaSerializationException {

    DataTypeEncoding json =
        context.getEncodingManager().getEncoding(DataTypeEncoding.JSON_ENCODING_NAME);

    if (json == null) {
      throw new UaSerializationException(
          StatusCodes.Bad_DecodingError,
          "encoding not registered: " + DataTypeEncoding.JSON_ENCODING_NAME);
    }

    return decode(() -> json.decode(context, value));
  }
}
