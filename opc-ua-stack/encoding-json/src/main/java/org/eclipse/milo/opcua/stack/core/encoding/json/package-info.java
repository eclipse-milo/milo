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
 * Converts OPC UA values between JSON and the stack's Java value types.
 *
 * <p>Encoders and decoders use an encoding context to resolve namespaces and structured-type
 * codecs. The encoder supports compact and verbose output; the decoder reads each value from its
 * current input position. Callers supply the context and manage the encoder's output lifecycle.
 *
 * <p>Structure codecs control optional field presence by invoking encoders only for present fields.
 * Null array fields are omitted in COMPACT and emitted as named JSON {@code null} in VERBOSE. Empty
 * arrays remain {@code []} in both modes. Outside a structure, null arrays are emitted as JSON
 * {@code null}, preserving positions in enclosing arrays. Array decoders accept both omitted fields
 * and explicit JSON {@code null} as null arrays, while preserving empty arrays. ExtensionObject and
 * DiagnosticInfo arrays preserve null elements as JSON {@code null} in both modes, including
 * Variant arrays and Matrices. Scalar empty-object defaults apply outside these array elements.
 * DiagnosticInfo fields omit their built-in defaults in both modes; VERBOSE structure-field rules
 * do not apply inside DiagnosticInfo.
 *
 * <p>COMPACT is the default mode for both directions. For VERBOSE, configure the encoder and
 * decoder with {@code OpcUaJsonEncoder.Encoding.VERBOSE}. Structure codecs must use the semantic
 * mask and selector operations: VERBOSE omits those headers and reconstructs them from field names
 * supplied by the codec, while COMPACT retains numeric headers. Enum fields use numeric values in
 * COMPACT and strings containing the numeric value in VERBOSE. Legacy codecs that read and write
 * headers as ordinary UInt32 fields must migrate before using VERBOSE. RawData type inference is
 * not supported; these modes do not infer missing runtime type identifiers.
 *
 * <p>For structures, {@link org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonDecoder}
 * buffers the current object and lets its codec select members by name. Each nested structure has
 * its own lookup scope, and the outer reader is restored when decoding succeeds or fails. Missing
 * members retain their type's default value; unread members are errors. Reset discards the previous
 * input and lookup state.
 *
 * <p>ExtensionObjects use the OPC UA 1.05 Compact/Verbose mapping. Native structure fields share an
 * object with {@code UaTypeId}. The encoder writes a Binary body this way, in its own mode, when
 * its id is the DataType's Default Binary encoding id, the context's codec reads every byte of it,
 * and the codec writes it as JSON without a field named like an envelope header. XML bodies, which
 * the XML decoder would fill with defaults rather than reject when they don't match, and other
 * Binary bodies use {@code UaEncoding} and a base64 {@code UaBody}. XML bytes are UTF-8. For those
 * bodies the type manager translates between the envelope's data type id and the Binary/XML
 * wrapper's encoding id without decoding the body. Unresolved Binary/XML identities are errors;
 * unknown native types retain their JSON body for later decoding. Messages use this same envelope.
 * Legacy nested native envelopes are not unwrapped, and legacy header aliases are not recognized. A
 * native field named {@code UaBody} remains a structure field and is never unwrapped.
 *
 * <p>A native body is held in COMPACT form, which {@code ExtensionObject.decode} reads. A VERBOSE
 * decoder rewrites a native body whose codec is registered in COMPACT form, and {@code getBody()}
 * returns that form; a VERBOSE encoder writes such a body again in VERBOSE. A body of an unknown
 * type is held and written as it was read. Decoding a body only to write it again runs as a {@link
 * org.eclipse.milo.opcua.stack.core.encoding.Transcoding} decode, so the ExtensionObjects nested in
 * it keep their bodies: an XML body stays in {@code UaEncoding} and {@code UaBody} at any depth.
 *
 * <p>Buffered structures, ExtensionObject envelopes, and Variant bodies preserve numeric tokens and
 * reject duplicate names before a JSON tree could discard them. Built-in value decoders retain
 * their own unknown-field policies. Limits come from the encoding context: input is bounded in
 * characters, structures, Variants, and DiagnosticInfos nest at most MaxRecursionDepth levels,
 * counted as the binary decoder counts them, and buffered values nest at most four JSON objects and
 * arrays per level. A buffered value includes the bodies of the ExtensionObjects in its Variants,
 * whose levels are counted only when those bodies are decoded, so a value nested very deeply
 * through them can reach the container bound first. Size or depth violations report {@code
 * Bad_EncodingLimitsExceeded}, while malformed values report {@code Bad_DecodingError}. The encoder
 * counts levels the same way and refuses a value nested deeper than the decoder accepts, also with
 * {@code Bad_EncodingLimitsExceeded}.
 *
 * <p>A DataValue writes its Variant's {@code UaType}, {@code Value}, and {@code Dimensions} fields
 * beside its status and timestamp fields in one object, and the decoder accepts them in any order.
 * An all-default DataValue is null. Array elements are JSON {@code null} in both modes. Otherwise,
 * COMPACT omits it from a structure and writes JSON {@code null} elsewhere, while VERBOSE writes
 * {@code {}}. The decoder returns an all-default DataValue for JSON {@code null} and omitted
 * fields.
 *
 * <p>Variants carry structures as ExtensionObjects. A structure whose codec writes JSON becomes a
 * native body; any other structure keeps its Default Binary body. Null elements of typed structure
 * arrays and Matrices are JSON {@code null} in both modes, as required for array elements by OPC UA
 * Part 6, 5.4.5, and so is a null body under a null id in an ExtensionObject array. Decoding
 * returns ExtensionObject arrays with those null positions preserved; callers decode non-null
 * bodies using the context.
 */
package org.eclipse.milo.opcua.stack.core.encoding.json;
