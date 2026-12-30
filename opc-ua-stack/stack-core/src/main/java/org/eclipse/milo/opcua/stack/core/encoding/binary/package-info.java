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
 * Encodes and decodes OPC UA Binary values in caller-supplied Netty buffers.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder} and {@link
 * org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder} read and write built-in
 * values and delegate structure fields to codecs registered in the {@link
 * org.eclipse.milo.opcua.stack.core.encoding.EncodingContext}. Callers set the buffer before use
 * and remain responsible for releasing it. Java null and {@link
 * org.eclipse.milo.opcua.stack.core.types.builtin.Matrix#ofNull()} both encode as a null Matrix, an
 * array length of -1, as do null arrays.
 *
 * <p>Variants carry structures as ExtensionObjects, including elements of typed structure arrays
 * and Matrices. Non-null structures use their registered binary encoding; null structure elements
 * use a null ExtensionObject with no encoded body, as defined by OPC 10000-6, 5.2.2.15. Decoding a
 * Variant returns those ExtensionObjects; callers use the encoding context to decode non-null
 * bodies into structures. {@link
 * org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaDefaultBinaryEncoding} supplies this
 * structure-to-body conversion and resolves codecs by their encoding NodeIds. It rejects a codec
 * that declares it cannot write Default Binary, including when another format requests a Binary
 * body for an ExtensionObject.
 *
 * <p>The decoder never sizes an allocation from a decoded length alone. A length must fit the
 * {@link org.eclipse.milo.opcua.stack.core.channel.EncodingLimits} and, where each element has a
 * known minimum size, the bytes left in the buffer. Arrays grow as their elements are decoded
 * rather than being allocated at their declared length, so memory use follows the data actually
 * present. Structure arrays skip the remaining-bytes check, because a structure with no fields
 * encodes as zero bytes; decoded elements that consume no input are bounded instead by a
 * per-message element budget shared across nested structures and ExtensionObject bodies.
 *
 * <p>The encoder applies the decoder's limits to what it writes. A String, ByteString, XmlElement,
 * or array longer than MaxMessageSize, and a value nested deeper than MaxRecursionDepth, fail with
 * Bad_EncodingLimitsExceeded. Both count a nesting level for each structure, Variant, and
 * DiagnosticInfo, so a value the encoder writes is one a decoder with the same limits reads.
 * Structure levels add up across ExtensionObject bodies, as described in the {@code encoding}
 * package. A caller can then replace the one value that failed, with a status for example, rather
 * than send a message its peer refuses whole.
 */
package org.eclipse.milo.opcua.stack.core.encoding.binary;
