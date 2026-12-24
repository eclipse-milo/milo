/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.encoding.json;

import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.jspecify.annotations.Nullable;

/** A structure that nests another of its own type through its Next field. */
record NestedStructure(@Nullable NestedStructure next) implements UaStructuredType {

  static final GenericDataTypeCodec<NestedStructure> CODEC = new Codec();

  /** {@code levels} structures, each the Next of the one before it. */
  static NestedStructure levels(int levels) {
    var structure = new NestedStructure(null);
    for (int i = 1; i < levels; i++) {
      structure = new NestedStructure(structure);
    }
    return structure;
  }

  @Override
  public ExpandedNodeId getTypeId() {
    return new NodeId(0, "NestedStructure").expanded();
  }

  @Override
  public ExpandedNodeId getBinaryEncodingId() {
    return ExpandedNodeId.NULL_VALUE;
  }

  @Override
  public ExpandedNodeId getXmlEncodingId() {
    return ExpandedNodeId.NULL_VALUE;
  }

  @Override
  public ExpandedNodeId getJsonEncodingId() {
    return ExpandedNodeId.NULL_VALUE;
  }

  private static final class Codec extends GenericDataTypeCodec<NestedStructure> {

    @Override
    public Class<NestedStructure> getType() {
      return NestedStructure.class;
    }

    @Override
    public NestedStructure decodeType(EncodingContext context, UaDecoder decoder) {
      NestedStructure next = null;
      if (decoder.decodeBoolean("HasNext")) {
        next = (NestedStructure) decoder.decodeStruct("Next", this);
      }
      return new NestedStructure(next);
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, NestedStructure value) {
      NestedStructure next = value.next();
      encoder.encodeBoolean("HasNext", next != null);
      if (next != null) {
        encoder.encodeStruct("Next", next, this);
      }
    }
  }
}
