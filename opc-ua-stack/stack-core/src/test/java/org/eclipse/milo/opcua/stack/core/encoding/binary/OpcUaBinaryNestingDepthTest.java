/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.binary;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class OpcUaBinaryNestingDepthTest {

  private static final int MAX_DEPTH = EncodingLimits.DEFAULT_MAX_RECURSION_DEPTH;

  private static final DataTypeManager DATA_TYPE_MANAGER = dataTypeManagerWithLink();

  private static final EncodingContext DEFAULTS = context(MAX_DEPTH);
  private static final EncodingContext UNLIMITED = context(Integer.MAX_VALUE);

  // OPC 10000-6 5.1.8 and 5.1.9 require decoders to read at least 100 nesting levels and to refuse
  // more than they support. The binary decoder read structures until the stack ran out, about 1,500
  // levels, so MaxRecursionDepth structure levels must read and one more must not, and the encoder
  // must stop at the same level. The refusals run first on the same thread, so the round trip also
  // checks that a refusal leaves the thread's count where it was.
  @Test
  void structuresNestedToMaxRecursionDepthAreWrittenAndReadAndOneMoreIsNot() {
    Link tooDeep = chain(MAX_DEPTH + 1);
    assertLimitExceeded(() -> ExtensionObject.encode(DEFAULTS, tooDeep));

    ExtensionObject tooDeepEncoded = ExtensionObject.encode(UNLIMITED, tooDeep);
    assertLimitExceeded(() -> tooDeepEncoded.decode(DEFAULTS));

    Link deepest = chain(MAX_DEPTH);
    assertEquals(deepest, ExtensionObject.encode(DEFAULTS, deepest).decode(DEFAULTS));
  }

  // Each ExtensionObject body is encoded by a new encoder and decoded by a new decoder, so a count
  // kept in each encoder or decoder starts over at every body. Structures nested through
  // ExtensionObject fields that a codec decodes inline, as FieldUtil does for Structure-typed
  // fields, then recursed past any limit: 120 bodies of 120 levels overflowed the stack. Two bodies
  // of 70 levels are within the limit one at a time and must be refused together.
  @Test
  void structureCountSpansExtensionObjectBodies() {
    Link nested = chainOfBodies(2, 70);
    assertLimitExceeded(() -> ExtensionObject.encode(DEFAULTS, nested));

    ExtensionObject encoded = ExtensionObject.encode(UNLIMITED, nested);
    assertLimitExceeded(() -> encoded.decode(DEFAULTS));
  }

  // An encoder writes a structure held in a Variant as an ExtensionObject while the Variant is
  // still open, through a new encoder. With a Variant count in each encoder, 128 structures that
  // each held 128 nested Variants passed every limit and recursed about 16,000 levels, so encoders
  // count Variants per thread: two bodies of 70 Variants are refused together. Decoders keep a
  // count per decoder; they leave an ExtensionObject in a Variant undecoded.
  @Test
  void encodedVariantCountSpansExtensionObjectBodies() {
    Link nested = variantsInBodies(2, 70);
    assertLimitExceeded(() -> ExtensionObject.encode(DEFAULTS, nested));
  }

  private static void assertLimitExceeded(Executable executable) {
    UaSerializationException e = assertThrows(UaSerializationException.class, executable);

    assertEquals(StatusCodes.Bad_EncodingLimitsExceeded, e.getStatusCode().value());
  }

  /** {@code levels} Links, each the Next of the one before it. */
  private static Link chain(int levels) {
    return chainAround(levels, null);
  }

  /**
   * {@code bodies} chains of {@code levels} Links, each Wrapped in the innermost Link of the next.
   */
  private static Link chainOfBodies(int bodies, int levels) {
    Link link = null;
    for (int i = 0; i < bodies; i++) {
      link = chainAround(levels, link);
    }
    return link;
  }

  private static Link chainAround(int levels, @Nullable Link wrapped) {
    var link = new Link(null, wrapped, Variant.NULL_VALUE);
    for (int i = 1; i < levels; i++) {
      link = new Link(link, null, Variant.NULL_VALUE);
    }
    return link;
  }

  /**
   * {@code bodies} Links, each holding {@code levels} nested Variants around the Link before it.
   */
  private static Link variantsInBodies(int bodies, int levels) {
    Link link = null;
    for (int i = 0; i < bodies; i++) {
      Variant variant = link != null ? Variant.of(link) : Variant.ofInt32(1);
      for (int j = 1; j < levels; j++) {
        variant = Variant.of(new Variant[] {variant});
      }
      link = new Link(null, null, variant);
    }
    return link;
  }

  private static DataTypeManager dataTypeManagerWithLink() {
    DataTypeManager dataTypeManager =
        DefaultDataTypeManager.createAndInitialize(new NamespaceTable());
    dataTypeManager.registerType(
        Link.TYPE_ID, new LinkCodec(), Link.BINARY_ENCODING_ID, null, null);
    return dataTypeManager;
  }

  private static EncodingContext context(int maxRecursionDepth) {
    var encodingLimits =
        new EncodingLimits(
            EncodingLimits.DEFAULT_MAX_CHUNK_SIZE,
            EncodingLimits.DEFAULT_MAX_CHUNK_COUNT,
            EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE,
            maxRecursionDepth);

    return new DefaultEncodingContext() {
      @Override
      public DataTypeManager getDataTypeManager() {
        return DATA_TYPE_MANAGER;
      }

      @Override
      public EncodingLimits getEncodingLimits() {
        return encodingLimits;
      }
    };
  }

  /**
   * A structure that nests another through a field of its own type, through an ExtensionObject
   * field its codec decodes inline, or through a Variant.
   */
  private record Link(@Nullable Link next, @Nullable Link wrapped, Variant value)
      implements UaStructuredType {

    static final NodeId TYPE_ID = new NodeId(1, "Link");
    static final NodeId BINARY_ENCODING_ID = new NodeId(1, "Link.Binary");

    @Override
    public ExpandedNodeId getTypeId() {
      return TYPE_ID.expanded();
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return BINARY_ENCODING_ID.expanded();
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }
  }

  private static final class LinkCodec extends GenericDataTypeCodec<Link> {

    @Override
    public Class<Link> getType() {
      return Link.class;
    }

    @Override
    public Link decodeType(EncodingContext context, UaDecoder decoder) {
      Link next = null;
      if (decoder.decodeBoolean("HasNext")) {
        next = (Link) decoder.decodeStruct("Next", this);
      }

      ExtensionObject wrappedBody = decoder.decodeExtensionObject("Wrapped");
      Link wrapped = wrappedBody.isNull() ? null : (Link) wrappedBody.decode(context);

      Variant value = decoder.decodeVariant("Value");

      return new Link(next, wrapped, value);
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, Link value) {
      Link next = value.next();
      encoder.encodeBoolean("HasNext", next != null);
      if (next != null) {
        encoder.encodeStruct("Next", next, this);
      }

      Link wrapped = value.wrapped();
      ExtensionObject wrappedBody =
          wrapped != null ? ExtensionObject.encode(context, wrapped) : null;
      encoder.encodeExtensionObject("Wrapped", wrappedBody);

      encoder.encodeVariant("Value", value.value());
    }
  }
}
