/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import java.util.function.Function;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.types.DataTypeDictionary;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * A read-only view of two {@link DataTypeManager}s that answers each lookup from the first, then
 * the second.
 *
 * <p>{@link OpcUaServer#getEncodingContext()} uses one over the server's static and dynamic
 * managers, so a codec registered with either is found, for a value and for each structure nested
 * in it. Codecs are registered with the two managers themselves; registering through the view
 * throws {@link UnsupportedOperationException}.
 */
@NullMarked
final class CompositeDataTypeManager implements DataTypeManager {

  private final DataTypeManager first;
  private final DataTypeManager second;

  CompositeDataTypeManager(DataTypeManager first, DataTypeManager second) {
    this.first = first;
    this.second = second;
  }

  @Override
  public @Nullable DataTypeCodec getCodec(NodeId id) {
    return lookup(manager -> manager.getCodec(id));
  }

  @Override
  public @Nullable NodeId getDataTypeId(NodeId id) {
    NodeId dataTypeId = lookup(manager -> manager.getDataTypeId(id));

    // An encoding id is current only if the view maps its DataType forward to it again. One
    // manager can know an id that the other's mapping for the same DataType hides; translating an
    // opaque body by that id would relabel it with the other id.
    if (dataTypeId == null
        || id.equals(dataTypeId)
        || id.equals(getBinaryEncodingId(dataTypeId))
        || id.equals(getXmlEncodingId(dataTypeId))
        || id.equals(getJsonEncodingId(dataTypeId))) {

      return dataTypeId;
    } else {
      return null;
    }
  }

  @Override
  public @Nullable NodeId getBinaryEncodingId(NodeId dataTypeId) {
    return lookup(manager -> manager.getBinaryEncodingId(dataTypeId));
  }

  @Override
  public @Nullable NodeId getXmlEncodingId(NodeId dataTypeId) {
    return lookup(manager -> manager.getXmlEncodingId(dataTypeId));
  }

  @Override
  public @Nullable NodeId getJsonEncodingId(NodeId dataTypeId) {
    return lookup(manager -> manager.getJsonEncodingId(dataTypeId));
  }

  @Override
  public @Nullable DataTypeDictionary getTypeDictionary(String namespaceUri) {
    return lookup(manager -> manager.getTypeDictionary(namespaceUri));
  }

  @Override
  public void registerType(
      NodeId dataTypeId,
      DataTypeCodec codec,
      @Nullable NodeId binaryEncodingId,
      @Nullable NodeId xmlEncodingId,
      @Nullable NodeId jsonEncodingId) {

    throw readOnly();
  }

  @Override
  public RegistrationHandle acquireType(
      NodeId dataTypeId,
      DataTypeCodec codec,
      @Nullable NodeId binaryEncodingId,
      @Nullable NodeId xmlEncodingId,
      @Nullable NodeId jsonEncodingId) {

    throw readOnly();
  }

  @Override
  public void registerTypeDictionary(DataTypeDictionary dictionary) {
    throw readOnly();
  }

  private <T> @Nullable T lookup(Function<DataTypeManager, @Nullable T> query) {
    T result = query.apply(first);

    return result != null ? result : query.apply(second);
  }

  private static UnsupportedOperationException readOnly() {
    return new UnsupportedOperationException(
        "read-only; register with getStaticDataTypeManager() or getDynamicDataTypeManager()");
  }
}
