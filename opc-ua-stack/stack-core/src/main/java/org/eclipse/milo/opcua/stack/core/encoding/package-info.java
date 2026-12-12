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
 * Connects data type codecs to wire encoders and decoders through an {@link
 * org.eclipse.milo.opcua.stack.core.encoding.EncodingContext}.
 *
 * <p>The context supplies codec and encoding registries, resource limits, and the namespace and
 * server tables used to resolve identifiers. Codecs read and write fields through {@link
 * org.eclipse.milo.opcua.stack.core.encoding.UaEncoder} and {@link
 * org.eclipse.milo.opcua.stack.core.encoding.UaDecoder}; concrete encoders own the wire format.
 * Default encoding managers have independent registries seeded with Binary and any optional XML and
 * JSON encodings visible to the manager's class loader at first initialization.
 *
 * <p>Codecs use {@code encodeEncodingMask}/{@code decodeEncodingMask} for optional structures and
 * {@code encodeSwitchField}/{@code decodeSwitchField} for unions. Decoders receive optional-field
 * or union-member names in definition order. Binary and XML use numeric headers; other encodings
 * may derive presence and selection from member names. The names also bound the mask: a bit past
 * the last optional field fails the decode in Binary and compact JSON, and XML ignores it. Codecs
 * reject union selectors outside their definition. Codecs own which members are present and must
 * encode present null/default values. Ordinary UInt32 fields always use the primitive methods, even
 * when named {@code EncodingMask} or {@code SwitchField}.
 *
 * <p>A field whose DataType is abstract, such as Structure, carries its value as an
 * ExtensionObject. Codecs that hold such a value decoded wrap it with {@code wrapStructure}, so the
 * encoder chooses the body format: Binary by default, an XML body in XML, and a native body in
 * JSON.
 *
 * <p>An encoder writes an ExtensionObject whose body its format can't carry by decoding the body
 * and encoding the value again: Binary and XML write a JSON body as a Binary or XML body, and JSON
 * writes a Binary body natively when it can. {@link
 * org.eclipse.milo.opcua.stack.core.encoding.Transcoding} runs those decodes. While one runs,
 * codecs that decode the ExtensionObjects in their fields eagerly keep them as read, so the encoder
 * writes each nested body by its own rules and a lenient decoder never rewrites one.
 *
 * <p>XML element namespaces are separate from NodeId namespaces. Applications and model libraries
 * supply authoritative model-to-schema mappings using {@code EncodingContext.withXmlNamespaceUris}.
 * The returned view owns an immutable snapshot of the mappings and delegates the other services to
 * the original context. Pass that view throughout the encoding operation, including ExtensionObject
 * encoding, so internally created encoders see the same metadata. Missing mappings retain the model
 * URI for compatibility; they do not establish schema validity. Conflicting mappings must be
 * resolved by the caller before constructing a view. No model loading or schema discovery occurs
 * during encoding.
 *
 * <p>Encoders and decoders refuse a value nested deeper than the context's MaxRecursionDepth with
 * {@code Bad_EncodingLimitsExceeded}. Each structure is a level, including the top-level structure
 * of every ExtensionObject body, and so is each Variant and DiagnosticInfo. Structure levels are
 * counted per thread by {@link org.eclipse.milo.opcua.stack.core.encoding.NestingLevels}, because a
 * new encoder or decoder handles each ExtensionObject body. Decoders count Variants and
 * DiagnosticInfos per decoder, since they leave the ExtensionObjects in a Variant undecoded.
 * Encoders count them per thread, since they write a structure in a Variant as an ExtensionObject
 * before the Variant is done; an encoder therefore refuses Variant nesting that spans
 * ExtensionObject bodies past MaxRecursionDepth in total, which a decoder would read. Codecs nest
 * structures through {@code decodeStruct} and {@code encodeStruct}; a codec that calls another
 * codec's {@code decode} or {@code encode} directly is not counted.
 */
package org.eclipse.milo.opcua.stack.core.encoding;
