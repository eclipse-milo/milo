/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding;

import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;

public interface DataTypeCodec {

  /**
   * @return the {@link Class} of the DataType this codec encodes.
   */
  Class<?> getType();

  /**
   * Reports whether this codec can write the named encoding. The default accepts all encodings
   * because most codecs write fields through the common {@link UaEncoder} interface.
   *
   * <p>Override this method if the codec requires a particular encoder. For example, a Binary-only
   * codec should accept only {@link DataTypeEncoding#BINARY_ENCODING_NAME}. A wrapper should also
   * respect its delegate's restrictions.
   *
   * @param encodingName the name returned by {@link DataTypeEncoding#getEncodingName()}.
   * @return true if the codec supports writing this encoding.
   */
  default boolean supportsEncoding(QualifiedName encodingName) {
    return true;
  }

  /**
   * Decode an Object using the provided {@link UaDecoder}.
   *
   * @param context the {@link EncodingContext}.
   * @param decoder the {@link UaDecoder} to decode from.
   * @return a decoded {@link UaStructuredType}.
   */
  UaStructuredType decode(EncodingContext context, UaDecoder decoder)
      throws UaSerializationException;

  /**
   * Encode an Object using the provided {@link UaEncoder}.
   *
   * @param context the {@link EncodingContext}.
   * @param encoder the {@link UaEncoder} to encode to.
   * @param value the {@link UaStructuredType} to encode.
   */
  void encode(EncodingContext context, UaEncoder encoder, UaStructuredType value)
      throws UaSerializationException;
}
