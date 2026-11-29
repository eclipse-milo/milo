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

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.structured.DataTypeDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;
import org.eclipse.milo.opcua.stack.core.util.Lazy;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Per-{@link DataTypeTree} lookup cache used by {@link AttributeWriter} to validate structured,
 * enumerated, and OptionSet values without repeatedly walking the type tree or decoding properties.
 */
@NullMarked
final class DataTypeValidationCache {

  private static final QualifiedName ENUM_VALUES_NAME = new QualifiedName(0, "EnumValues");
  private static final QualifiedName ENUM_STRINGS_NAME = new QualifiedName(0, "EnumStrings");
  private static final QualifiedName OPTION_SET_VALUES_NAME =
      new QualifiedName(0, "OptionSetValues");

  final DataTypeTree dataTypeTree;

  private final Lazy<EncodingMaps> encodingMaps = new Lazy<>();
  private final ConcurrentHashMap<NodeId, CachedIntValues> enumValueCache =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<NodeId, CachedIntValues> optionSetBitCache =
      new ConcurrentHashMap<>();

  DataTypeValidationCache(DataTypeTree dataTypeTree) {
    this.dataTypeTree = dataTypeTree;
  }

  /**
   * Resolve the structured {@link DataType} identified by {@code extensionObject}'s encoding or
   * type NodeId, or {@code null} if unknown or not a structured DataType.
   *
   * @param extensionObject the non-null {@link ExtensionObject} to resolve.
   * @return the matching {@link DataType}, or {@code null} if none matches.
   */
  @Nullable DataType resolveExtensionObjectDataType(ExtensionObject extensionObject) {
    NodeId id = extensionObject.getEncodingOrTypeId();
    if (id.isNull()) {
      return null;
    }

    EncodingMaps maps = encodingMaps.get(() -> EncodingMaps.build(dataTypeTree));

    if (extensionObject instanceof ExtensionObject.Binary) {
      return maps.byBinaryEncodingId.get(id);
    } else if (extensionObject instanceof ExtensionObject.Xml) {
      DataType dataType = maps.byXmlEncodingId.get(id);
      if (dataType == null) {
        // OPC 10000-6 §5.3.1.16: XML-encoded ExtensionObjects may use the DataType NodeId.
        DataType candidate = dataTypeTree.getDataType(id);
        if (candidate != null && dataTypeTree.isStructType(candidate.getNodeId())) {
          dataType = candidate;
        }
      }
      return dataType;
    } else if (extensionObject instanceof ExtensionObject.Json) {
      // OPC 10000-6 §5.4.2.16: JSON ExtensionObjects carry the DataType NodeId (or JSON encoding
      // NodeId).
      DataType candidate = dataTypeTree.getDataType(id);
      if (candidate != null && dataTypeTree.isStructType(candidate.getNodeId())) {
        return candidate;
      }
      return maps.byJsonEncodingId.get(id);
    }

    return null;
  }

  /**
   * Return the defined Int32 values for an enumeration DataType, or {@code null} if neither the
   * DataType nor any ancestor subtype of {@link NodeIds#Enumeration} defines values.
   *
   * @param server the {@link OpcUaServer} used to inspect DataType properties when needed.
   * @param dataTypeId the {@link NodeId} of the enumeration DataType.
   * @return the defined values, or {@code null} if unconstrained.
   */
  @Nullable IntValueSet getEnumValues(OpcUaServer server, NodeId dataTypeId) {
    Tree<DataType> treeNode = dataTypeTree.getTreeNode(dataTypeId);

    while (treeNode != null) {
      DataType dataType = treeNode.getValue();
      NodeId currentId = dataType.getNodeId();
      if (NodeIds.Enumeration.equals(currentId)) {
        return null;
      }

      IntValueSet values = resolveDirectEnumValues(server, dataType);
      if (values != null) {
        return values;
      }

      treeNode = treeNode.getParent();
    }

    return null;
  }

  private @Nullable IntValueSet resolveDirectEnumValues(OpcUaServer server, DataType dataType) {
    NodeId dataTypeId = dataType.getNodeId();
    CachedIntValues cached = enumValueCache.get(dataTypeId);

    DataTypeDefinition definition = dataType.getDataTypeDefinition();
    if (definition instanceof EnumDefinition enumDefinition) {
      if (cached != null && cached.sourceRef == enumDefinition) {
        if (cached.values != null) {
          return cached.values;
        }
      } else {
        EnumField[] fields = enumDefinition.getFields();
        if (fields != null && fields.length > 0) {
          IntValueSet values = IntValueSet.fromEnumValues(fields);
          enumValueCache.put(dataTypeId, new CachedIntValues(enumDefinition, values));
          return values;
        }
      }
    }

    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
    if (addressSpaceManager == null) {
      return null;
    }

    UaNode managedNode = addressSpaceManager.getManagedNode(dataTypeId).orElse(null);
    if (!(managedNode instanceof UaDataTypeNode dataTypeNode)) {
      return null;
    }

    Object rawEnumValues = dataTypeNode.getProperty(ENUM_VALUES_NAME).orElse(null);
    if (rawEnumValues != null) {
      if (cached != null && cached.sourceRef == rawEnumValues) {
        if (cached.values != null) {
          return cached.values;
        }
      } else {
        EnumValueType[] enumValues = dataTypeNode.getEnumValues();
        if (enumValues != null && enumValues.length > 0) {
          IntValueSet values = IntValueSet.fromEnumValues(enumValues);
          enumValueCache.put(dataTypeId, new CachedIntValues(rawEnumValues, values));
          return values;
        }
      }
    }

    Object rawEnumStrings = dataTypeNode.getProperty(ENUM_STRINGS_NAME).orElse(null);
    if (rawEnumStrings instanceof LocalizedText[] enumStrings && enumStrings.length > 0) {
      if (cached != null && cached.sourceRef == rawEnumStrings && cached.values != null) {
        return cached.values;
      }
      IntValueSet values = IntValueSet.range(0, enumStrings.length - 1);
      enumValueCache.put(dataTypeId, new CachedIntValues(rawEnumStrings, values));
      return values;
    }

    return null;
  }

  /**
   * Return the defined bit indices for a structured {@link NodeIds#OptionSet} subtype, or {@code
   * null} if neither the DataType nor any ancestor subtype of {@link NodeIds#OptionSet} defines
   * bits.
   *
   * @param server the {@link OpcUaServer} used to inspect DataType properties when needed.
   * @param dataTypeId the {@link NodeId} of the OptionSet subtype.
   * @return the defined bit indices, or {@code null} if unconstrained.
   */
  @Nullable IntValueSet getOptionSetBits(OpcUaServer server, NodeId dataTypeId) {
    Tree<DataType> treeNode = dataTypeTree.getTreeNode(dataTypeId);

    while (treeNode != null) {
      DataType dataType = treeNode.getValue();
      NodeId currentId = dataType.getNodeId();
      if (NodeIds.OptionSet.equals(currentId)) {
        return null;
      }

      IntValueSet bits = resolveDirectOptionSetBits(server, dataType);
      if (bits != null) {
        return bits;
      }

      treeNode = treeNode.getParent();
    }

    return null;
  }

  private @Nullable IntValueSet resolveDirectOptionSetBits(OpcUaServer server, DataType dataType) {
    NodeId dataTypeId = dataType.getNodeId();
    CachedIntValues cached = optionSetBitCache.get(dataTypeId);

    DataTypeDefinition definition = dataType.getDataTypeDefinition();
    if (definition instanceof EnumDefinition enumDefinition) {
      if (cached != null && cached.sourceRef == enumDefinition) {
        if (cached.values != null) {
          return cached.values;
        }
      } else {
        EnumField[] fields = enumDefinition.getFields();
        if (fields != null && fields.length > 0) {
          IntValueSet bits = IntValueSet.fromBitIndices(fields);
          optionSetBitCache.put(dataTypeId, new CachedIntValues(enumDefinition, bits));
          return bits;
        }
      }
    }

    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
    if (addressSpaceManager == null) {
      return null;
    }

    UaNode managedNode = addressSpaceManager.getManagedNode(dataTypeId).orElse(null);
    if (!(managedNode instanceof UaDataTypeNode dataTypeNode)) {
      return null;
    }

    Object rawOptionSetValues = dataTypeNode.getProperty(OPTION_SET_VALUES_NAME).orElse(null);
    if (rawOptionSetValues instanceof LocalizedText[] optionSetValues
        && optionSetValues.length > 0) {
      if (cached != null && cached.sourceRef == rawOptionSetValues && cached.values != null) {
        return cached.values;
      }
      IntValueSet bits = IntValueSet.fromOptionSetValues(optionSetValues);
      optionSetBitCache.put(dataTypeId, new CachedIntValues(rawOptionSetValues, bits));
      return bits;
    }

    return null;
  }

  private record CachedIntValues(Object sourceRef, @Nullable IntValueSet values) {}

  private static final class EncodingMaps {
    final Map<NodeId, DataType> byBinaryEncodingId;
    final Map<NodeId, DataType> byXmlEncodingId;
    final Map<NodeId, DataType> byJsonEncodingId;

    private EncodingMaps(
        Map<NodeId, DataType> byBinaryEncodingId,
        Map<NodeId, DataType> byXmlEncodingId,
        Map<NodeId, DataType> byJsonEncodingId) {
      this.byBinaryEncodingId = byBinaryEncodingId;
      this.byXmlEncodingId = byXmlEncodingId;
      this.byJsonEncodingId = byJsonEncodingId;
    }

    static EncodingMaps build(DataTypeTree dataTypeTree) {
      Map<NodeId, DataType> byBinary = new HashMap<>();
      Map<NodeId, DataType> byXml = new HashMap<>();
      Map<NodeId, DataType> byJson = new HashMap<>();

      Tree<DataType> structureRoot = dataTypeTree.getTreeNode(NodeIds.Structure);
      if (structureRoot != null) {
        structureRoot.traverse(
            dataType -> {
              if (NodeIds.Structure.equals(dataType.getNodeId())) {
                return;
              }

              NodeId binaryId = dataType.getBinaryEncodingId();
              if (binaryId != null && binaryId.isNotNull()) {
                byBinary.put(binaryId, dataType);
              }

              NodeId xmlId = dataType.getXmlEncodingId();
              if (xmlId != null && xmlId.isNotNull()) {
                byXml.put(xmlId, dataType);
              }

              NodeId jsonId = dataType.getJsonEncodingId();
              if (jsonId != null && jsonId.isNotNull()) {
                byJson.put(jsonId, dataType);
              }
            });
      }

      return new EncodingMaps(byBinary, byXml, byJson);
    }
  }

  static final class IntValueSet {
    static final IntValueSet EMPTY = new IntValueSet(true, 1, 0, new int[0]);

    private final boolean contiguous;
    private final int min;
    private final int max;
    private final int[] sortedValues;

    private IntValueSet(boolean contiguous, int min, int max, int[] sortedValues) {
      this.contiguous = contiguous;
      this.min = min;
      this.max = max;
      this.sortedValues = sortedValues;
    }

    boolean contains(int value) {
      if (contiguous) {
        return value >= min && value <= max;
      }
      return Arrays.binarySearch(sortedValues, value) >= 0;
    }

    static IntValueSet range(int min, int max) {
      return new IntValueSet(true, min, max, new int[0]);
    }

    static IntValueSet fromEnumValues(EnumValueType[] entries) {
      int[] values = new int[entries.length];
      int count = 0;

      for (EnumValueType entry : entries) {
        if (entry != null && entry.getValue() != null) {
          long v = entry.getValue();
          if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
            values[count++] = (int) v;
          }
        }
      }

      return fromUnsorted(values, count);
    }

    static IntValueSet fromBitIndices(EnumField[] fields) {
      int[] bits = new int[fields.length];
      int count = 0;

      for (EnumField field : fields) {
        if (field != null && field.getValue() != null) {
          long bit = field.getValue();
          if (bit >= 0 && bit <= Integer.MAX_VALUE) {
            bits[count++] = (int) bit;
          }
        }
      }

      return fromUnsorted(bits, count);
    }

    static IntValueSet fromOptionSetValues(LocalizedText[] optionSetValues) {
      int[] bits = new int[optionSetValues.length];
      int count = 0;

      for (int i = 0; i < optionSetValues.length; i++) {
        LocalizedText label = optionSetValues[i];
        if (label != null && label.isNotNull()) {
          bits[count++] = i;
        }
      }

      return fromUnsorted(bits, count);
    }

    private static IntValueSet fromUnsorted(int[] values, int count) {
      if (count == 0) {
        return EMPTY;
      }

      Arrays.sort(values, 0, count);

      int unique = 0;
      for (int i = 0; i < count; i++) {
        if (i == 0 || values[i] != values[i - 1]) {
          values[unique++] = values[i];
        }
      }

      int min = values[0];
      int max = values[unique - 1];
      if ((long) max - (long) min == (long) unique - 1L) {
        return range(min, max);
      }

      int[] trimmed = unique == values.length ? values : Arrays.copyOf(values, unique);
      return new IntValueSet(false, min, max, trimmed);
    }
  }
}
