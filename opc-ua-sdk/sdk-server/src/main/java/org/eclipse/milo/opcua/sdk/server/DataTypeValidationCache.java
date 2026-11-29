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
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaDefaultBinaryEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.structured.DataTypeDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition;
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
  private final ConcurrentHashMap<NodeId, CachedDecodedEnumValues> decodedEnumValueCache =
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
   * Check whether a single Int32 value is defined on the enumeration DataType (or any ancestor
   * subtype of {@link NodeIds#Enumeration}). Returns {@code true} if no ancestor defines values.
   */
  boolean isValidEnumValue(OpcUaServer server, NodeId dataTypeId, int value) {
    Tree<DataType> treeNode = dataTypeTree.getTreeNode(dataTypeId);

    while (treeNode != null) {
      DataType dataType = treeNode.getValue();
      NodeId currentId = dataType.getNodeId();
      if (NodeIds.Enumeration.equals(currentId)) {
        return true;
      }

      DataTypeDefinition definition = dataType.getDataTypeDefinition();
      if (definition instanceof EnumDefinition enumDefinition) {
        EnumField[] fields = enumDefinition.getFields();
        if (fields != null && fields.length > 0) {
          return containsEnumValue(fields, value);
        }
      }

      UaDataTypeNode dataTypeNode = findManagedDataTypeNode(server, currentId);
      if (dataTypeNode != null) {
        DataValue enumValuesDv = readPropertyValue(dataTypeNode, ENUM_VALUES_NAME);
        if (enumValuesDv != null) {
          Object raw = enumValuesDv.value().value();
          if (raw instanceof EnumValueType[] enumValues && enumValues.length > 0) {
            return containsEnumValue(enumValues, value);
          } else if (raw instanceof ExtensionObject[] xos && xos.length > 0) {
            IntValueSet decoded = getDecodedEnumValues(server, currentId, enumValuesDv, xos);
            if (decoded != null) {
              return decoded.contains(value);
            }
          }
        }

        DataValue enumStringsDv = readPropertyValue(dataTypeNode, ENUM_STRINGS_NAME);
        if (enumStringsDv != null
            && enumStringsDv.value().value() instanceof LocalizedText[] enumStrings
            && enumStrings.length > 0) {
          return value >= 0 && value < enumStrings.length;
        }
      }

      treeNode = treeNode.getParent();
    }

    return true;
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

      DataTypeDefinition definition = dataType.getDataTypeDefinition();
      if (definition instanceof EnumDefinition enumDefinition) {
        EnumField[] fields = enumDefinition.getFields();
        if (fields != null && fields.length > 0) {
          return IntValueSet.fromEnumValues(fields);
        }
      }

      UaDataTypeNode dataTypeNode = findManagedDataTypeNode(server, currentId);
      if (dataTypeNode != null) {
        DataValue enumValuesDv = readPropertyValue(dataTypeNode, ENUM_VALUES_NAME);
        if (enumValuesDv != null) {
          Object raw = enumValuesDv.value().value();
          if (raw instanceof EnumValueType[] enumValues && enumValues.length > 0) {
            return IntValueSet.fromEnumValues(enumValues);
          } else if (raw instanceof ExtensionObject[] xos && xos.length > 0) {
            IntValueSet decoded = getDecodedEnumValues(server, currentId, enumValuesDv, xos);
            if (decoded != null) {
              return decoded;
            }
          }
        }

        DataValue enumStringsDv = readPropertyValue(dataTypeNode, ENUM_STRINGS_NAME);
        if (enumStringsDv != null
            && enumStringsDv.value().value() instanceof LocalizedText[] enumStrings
            && enumStrings.length > 0) {
          return IntValueSet.range(0, enumStrings.length - 1);
        }
      }

      treeNode = treeNode.getParent();
    }

    return null;
  }

  /**
   * Check whether every bit set to 1 in {@code validBitsBytes} is defined on the structured {@link
   * NodeIds#OptionSet} subtype (or any ancestor subtype of {@link NodeIds#OptionSet}). Returns
   * {@code true} if no ancestor defines bit indices.
   */
  boolean areValidOptionSetBits(OpcUaServer server, NodeId dataTypeId, byte[] validBitsBytes) {
    Tree<DataType> treeNode = dataTypeTree.getTreeNode(dataTypeId);

    while (treeNode != null) {
      DataType dataType = treeNode.getValue();
      NodeId currentId = dataType.getNodeId();
      if (NodeIds.OptionSet.equals(currentId)) {
        return true;
      }

      DataTypeDefinition definition = dataType.getDataTypeDefinition();
      if (definition instanceof EnumDefinition enumDefinition) {
        EnumField[] fields = enumDefinition.getFields();
        if (fields != null && fields.length > 0) {
          return allSetBitsDefinedInFields(validBitsBytes, fields);
        }
      }

      UaDataTypeNode dataTypeNode = findManagedDataTypeNode(server, currentId);
      if (dataTypeNode != null) {
        DataValue optionSetDv = readPropertyValue(dataTypeNode, OPTION_SET_VALUES_NAME);
        if (optionSetDv != null
            && optionSetDv.value().value() instanceof LocalizedText[] optionSetValues
            && optionSetValues.length > 0) {
          return allSetBitsDefinedInLabels(validBitsBytes, optionSetValues);
        }
      }

      treeNode = treeNode.getParent();
    }

    return true;
  }

  private @Nullable IntValueSet getDecodedEnumValues(
      OpcUaServer server, NodeId dataTypeId, DataValue dataValue, ExtensionObject[] xos) {

    CachedDecodedEnumValues cached = decodedEnumValueCache.get(dataTypeId);
    if (cached != null && cached.matches(dataValue, xos)) {
      return cached.values;
    }

    ExtensionObject[] snapshot = xos.clone();
    EnumValueType[] decoded = new EnumValueType[snapshot.length];
    int count = 0;

    for (ExtensionObject xo : snapshot) {
      if (xo == null || xo.isNull()) {
        continue;
      }
      UaStructuredType struct = decodePropertyExtensionObject(server, xo);
      if (struct instanceof EnumValueType enumValue) {
        decoded[count++] = enumValue;
      }
    }

    if (count == 0) {
      return null;
    }

    IntValueSet values =
        IntValueSet.fromEnumValues(
            count == decoded.length ? decoded : Arrays.copyOf(decoded, count));
    decodedEnumValueCache.put(dataTypeId, new CachedDecodedEnumValues(dataValue, snapshot, values));
    return values;
  }

  private static @Nullable UaStructuredType decodePropertyExtensionObject(
      OpcUaServer server, ExtensionObject xo) {

    EncodingContext context = server.getStaticEncodingContext();
    if (context == null) {
      return null;
    }

    DataTypeEncoding encoding;
    if (xo instanceof ExtensionObject.Binary) {
      encoding = OpcUaDefaultBinaryEncoding.getInstance();
    } else if (xo instanceof ExtensionObject.Xml) {
      EncodingManager encodingManager = server.getEncodingManager();
      encoding =
          encodingManager != null
              ? encodingManager.getEncoding(DataTypeEncoding.XML_ENCODING_NAME)
              : null;
    } else if (xo instanceof ExtensionObject.Json) {
      EncodingManager encodingManager = server.getEncodingManager();
      encoding =
          encodingManager != null
              ? encodingManager.getEncoding(DataTypeEncoding.JSON_ENCODING_NAME)
              : null;
    } else {
      encoding = null;
    }

    if (encoding == null) {
      return null;
    }

    try {
      return encoding.decode(context, xo);
    } catch (UaSerializationException e) {
      return null;
    }
  }

  private static @Nullable UaDataTypeNode findManagedDataTypeNode(
      OpcUaServer server, NodeId dataTypeId) {

    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
    if (addressSpaceManager == null) {
      return null;
    }

    UaNode managedNode = addressSpaceManager.getManagedNode(dataTypeId).orElse(null);
    return (managedNode instanceof UaDataTypeNode dataTypeNode) ? dataTypeNode : null;
  }

  private static @Nullable DataValue readPropertyValue(
      UaDataTypeNode dataTypeNode, QualifiedName propertyName) {

    VariableNode propertyNode = dataTypeNode.getPropertyNode(propertyName).orElse(null);
    return propertyNode != null ? propertyNode.getValue() : null;
  }

  private static boolean containsEnumValue(EnumValueType[] entries, int value) {
    for (EnumValueType entry : entries) {
      if (entry != null && entry.getValue() != null && entry.getValue() == value) {
        return true;
      }
    }
    return false;
  }

  private static boolean allSetBitsDefinedInFields(byte[] validBitsBytes, EnumField[] fields) {
    for (int byteIndex = 0; byteIndex < validBitsBytes.length; byteIndex++) {
      int b = validBitsBytes[byteIndex] & 0xFF;
      while (b != 0) {
        int bitInByte = Integer.numberOfTrailingZeros(b);
        int bitIndex = byteIndex * 8 + bitInByte;
        if (!containsBitIndex(fields, bitIndex)) {
          return false;
        }
        b &= b - 1;
      }
    }
    return true;
  }

  private static boolean containsBitIndex(EnumField[] fields, int bitIndex) {
    for (EnumField field : fields) {
      if (field != null && field.getValue() != null && field.getValue() == bitIndex) {
        return true;
      }
    }
    return false;
  }

  private static boolean allSetBitsDefinedInLabels(
      byte[] validBitsBytes, LocalizedText[] optionSetValues) {

    for (int byteIndex = 0; byteIndex < validBitsBytes.length; byteIndex++) {
      int b = validBitsBytes[byteIndex] & 0xFF;
      while (b != 0) {
        int bitInByte = Integer.numberOfTrailingZeros(b);
        int bitIndex = byteIndex * 8 + bitInByte;
        if (bitIndex >= optionSetValues.length) {
          return false;
        }
        LocalizedText label = optionSetValues[bitIndex];
        if (label == null || label.isNull()) {
          return false;
        }
        b &= b - 1;
      }
    }
    return true;
  }

  private static final class CachedDecodedEnumValues {
    final DataValue dataValue;
    final ExtensionObject[] snapshot;
    final IntValueSet values;

    CachedDecodedEnumValues(DataValue dataValue, ExtensionObject[] snapshot, IntValueSet values) {
      this.dataValue = dataValue;
      this.snapshot = snapshot;
      this.values = values;
    }

    boolean matches(DataValue dv, ExtensionObject[] current) {
      if (this.dataValue != dv || snapshot.length != current.length) {
        return false;
      }
      for (int i = 0; i < snapshot.length; i++) {
        if (snapshot[i] != current[i]) {
          return false;
        }
      }
      return true;
    }
  }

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

              // OPC 10000-3 §8.48 Table 33: StructureDefinition.defaultEncodingId identifies the
              // default binary encoding even when no managed encoding Object is exposed.
              if (dataType.getDataTypeDefinition() instanceof StructureDefinition sd) {
                NodeId defaultEncodingId = sd.getDefaultEncodingId();
                if (defaultEncodingId != null && defaultEncodingId.isNotNull()) {
                  byBinary.putIfAbsent(defaultEncodingId, dataType);
                }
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
