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
import java.util.function.IntPredicate;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaDefaultBinaryEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Validates written structure and enumeration content on direct evidence from the server's
 * decoders, type tree, or live enumeration metadata.
 *
 * <p>Structures are decoded through the server's static and dynamic contexts using the modeled
 * encoding Object's registered {@link DataTypeEncoding} or the container's standard encoding, via a
 * fresh {@link ExtensionObject} wrapper so recursion depth matches application decode without
 * filling the stored object's cache. The decoded {@link UaStructuredType#getTypeId()} must name a
 * concrete type matching or subtyping the Attribute's DataType (OPC 10000-4 §5.11.4.2; OPC 10000-3
 * §5.8.3).
 *
 * <p>Opaque structures with no server decoder resolve their DataType from the encoding Object's
 * inverse {@code HasEncoding} reference, or from the {@link UaDataTypeNode} for non-Binary
 * containers. OPC 10000-3 §5.8.3 states that "The DataTypeEncoding Node shall provide the inverse
 * HasEncoding Reference to its DataType", and OPC 10000-6 §5.1.8 defines the ExtensionObject TypeId
 * as "the NodeId for the DataTypeEncoding Object"; an opaque structure known only by {@code
 * StructureDefinition.defaultEncodingId} with no encoding Object and no codec is therefore refused
 * with {@code Bad_TypeMismatch}.
 *
 * <p>Enumerations are checked against live {@code EnumDefinition}, {@code EnumValues}, or {@code
 * EnumStrings} metadata with no cache, returning {@code Bad_OutOfRange} for undefined values (OPC
 * 10000-4 Table 55).
 */
@NullMarked
final class ValueContentValidator {

  private static final QualifiedName ENUM_VALUES_NAME = new QualifiedName(0, "EnumValues");
  private static final QualifiedName ENUM_STRINGS_NAME = new QualifiedName(0, "EnumStrings");

  private ValueContentValidator() {}

  static void validate(OpcUaServer server, NodeId expectedDataTypeId, @Nullable Object supplied)
      throws UaException {

    Object elements = (supplied instanceof Matrix matrix) ? matrix.getElements() : supplied;
    if (elements == null) {
      return;
    }

    DataTypeTree tree = server.getDataTypeTree();
    if (expectedDataTypeId.equals(NodeIds.Structure) || tree.isStructType(expectedDataTypeId)) {
      validateStructures(server, expectedDataTypeId, elements);
    } else if (tree.isEnumType(expectedDataTypeId)) {
      boolean multiElement =
          !(elements instanceof Integer)
              && !(elements instanceof Integer[] a && a.length <= 1)
              && !(elements instanceof int[] a && a.length <= 1);
      IntPredicate defined =
          definedEnumValues(server, tree.getTreeNode(expectedDataTypeId), multiElement);
      checkEnumerationValues(defined, elements);
    }
  }

  private static void validateStructures(OpcUaServer server, NodeId expectedTypeId, Object value)
      throws UaException {

    if (value instanceof ExtensionObject xo) {
      checkStructure(server, expectedTypeId, xo);
    } else if (value instanceof ExtensionObject[] xos) {
      for (ExtensionObject xo : xos) {
        checkStructure(server, expectedTypeId, xo);
      }
    } else if (value instanceof Object[] objects) {
      for (Object element : objects) {
        if (element != null) {
          validateStructures(server, expectedTypeId, element);
        }
      }
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static void checkStructure(
      OpcUaServer server, NodeId expectedTypeId, @Nullable ExtensionObject xo) throws UaException {

    if (xo == null) {
      return;
    }
    if (xo.isNull()) {
      // OPC 10000-6 §5.2.2.15: a null ExtensionObject has TypeId i=0 and Encoding 0.
      if (!xo.getEncodingOrTypeId().isNull()) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
      return;
    }

    NodeId id = xo.getEncodingOrTypeId();
    UaNode node = id.isNull() ? null : managedNode(server, id);
    if (id.isNull() || containerMismatch(server.getDataTypeTree(), node, xo)) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    DataTypeEncoding customProvider = findCustomProvider(server, node);
    DataTypeEncoding format =
        customProvider != null ? customProvider : standardEncoding(server, xo);

    boolean hasDecoder = false;
    EncodingContext[] contexts = {
      server.getStaticEncodingContext(), server.getDynamicEncodingContext()
    };

    for (EncodingContext ctx : contexts) {
      if (ctx == null) {
        continue;
      }
      if (customProvider == null) {
        DataTypeManager manager = ctx.getDataTypeManager();
        if (manager == null || manager.getCodec(id) == null) {
          continue;
        }
      }

      hasDecoder = true;
      UaStructuredType decoded;
      try {
        decoded = freshCopy(xo).decode(ctx, format);
      } catch (UaSerializationException e) {
        continue;
      }
      if (decoded != null) {
        requireFits(server, typeIdOf(server, decoded), expectedTypeId);
        return;
      }
    }

    if (hasDecoder) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    NodeId dataTypeId =
        (node instanceof UaDataTypeNode) ? id : inverseHasEncoding(server, node, id);
    if (dataTypeId == null) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
    requireFits(server, dataTypeId, expectedTypeId);
  }

  private static void requireFits(
      OpcUaServer server, @Nullable NodeId valueTypeId, NodeId expectedTypeId) throws UaException {

    if (valueTypeId == null || valueTypeId.isNull()) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    DataTypeTree tree = server.getDataTypeTree();
    if (!tree.containsType(valueTypeId)
        && managedNode(server, valueTypeId) instanceof UaDataTypeNode) {
      tree = server.updateDataTypeTree();
    }

    DataType type = tree.getDataType(valueTypeId);
    if (type == null
        || Boolean.TRUE.equals(type.isAbstract())
        || !(valueTypeId.equals(expectedTypeId) || tree.isSubtypeOf(valueTypeId, expectedTypeId))) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static boolean containerMismatch(
      DataTypeTree tree, @Nullable UaNode node, ExtensionObject xo) {

    // OPC 10000-6 §5.2.2.15: Binary ExtensionObjects carry an encoding NodeId, not a DataType id.
    if (xo instanceof ExtensionObject.Binary
        && (node instanceof UaDataTypeNode || tree.containsType(xo.getEncodingOrTypeId()))) {
      return true;
    }
    if (node == null || node.getNodeClass() != NodeClass.Object) {
      return false;
    }

    QualifiedName name = node.getBrowseName();
    return (DataTypeEncoding.BINARY_ENCODING_NAME.equals(name)
            && !(xo instanceof ExtensionObject.Binary))
        || (DataTypeEncoding.XML_ENCODING_NAME.equals(name) && !(xo instanceof ExtensionObject.Xml))
        || (DataTypeEncoding.JSON_ENCODING_NAME.equals(name)
            && !(xo instanceof ExtensionObject.Json));
  }

  private static @Nullable DataTypeEncoding findCustomProvider(
      OpcUaServer server, @Nullable UaNode node) {

    if (node == null || node.getNodeClass() != NodeClass.Object) {
      return null;
    }
    QualifiedName name = node.getBrowseName();
    if (DataTypeEncoding.BINARY_ENCODING_NAME.equals(name)
        || DataTypeEncoding.XML_ENCODING_NAME.equals(name)
        || DataTypeEncoding.JSON_ENCODING_NAME.equals(name)) {
      return null;
    }
    EncodingManager manager = server.getEncodingManager();
    return manager != null ? manager.getEncoding(name) : null;
  }

  private static DataTypeEncoding standardEncoding(OpcUaServer server, ExtensionObject xo)
      throws UaException {

    if (xo instanceof ExtensionObject.Binary) {
      return OpcUaDefaultBinaryEncoding.getInstance();
    }
    QualifiedName name;
    if (xo instanceof ExtensionObject.Xml) {
      name = DataTypeEncoding.XML_ENCODING_NAME;
    } else if (xo instanceof ExtensionObject.Json) {
      name = DataTypeEncoding.JSON_ENCODING_NAME;
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    EncodingManager manager = server.getEncodingManager();
    DataTypeEncoding encoding = manager != null ? manager.getEncoding(name) : null;
    if (encoding == null) {
      throw new UaException(StatusCodes.Bad_DataEncodingUnsupported);
    }
    return encoding;
  }

  private static @Nullable NodeId inverseHasEncoding(
      OpcUaServer server, @Nullable UaNode node, NodeId encodingId) {

    AddressSpaceManager asm = server.getAddressSpaceManager();
    NamespaceTable nsTable = server.getNamespaceTable();
    if (node == null || node.getNodeClass() != NodeClass.Object || asm == null || nsTable == null) {
      return null;
    }

    for (Reference ref :
        asm.getManagedReferences(
            encodingId, r -> r.isInverse() && NodeIds.HasEncoding.equals(r.getReferenceTypeId()))) {
      NodeId target = ref.getTargetNodeId().toNodeId(nsTable).orElse(null);
      if (target != null) {
        return target;
      }
    }
    return null;
  }

  private static @Nullable NodeId typeIdOf(OpcUaServer server, UaStructuredType decoded) {
    ExpandedNodeId typeId = decoded.getTypeId();
    NamespaceTable nsTable = server.getNamespaceTable();
    return (typeId != null && typeId.isNotNull() && nsTable != null)
        ? typeId.toNodeId(nsTable).orElse(null)
        : null;
  }

  private static ExtensionObject freshCopy(ExtensionObject xo) {
    if (xo instanceof ExtensionObject.Binary b) {
      return ExtensionObject.of(b.getBody(), b.getEncodingOrTypeId());
    } else if (xo instanceof ExtensionObject.Xml x) {
      return ExtensionObject.of(x.getBody(), x.getEncodingOrTypeId());
    } else if (xo instanceof ExtensionObject.Json j) {
      return ExtensionObject.of(j.getBody(), j.getEncodingOrTypeId());
    }
    throw new IllegalStateException("unexpected ExtensionObject: " + xo.getClass().getName());
  }

  private static void checkEnumerationValues(@Nullable IntPredicate defined, Object value)
      throws UaException {

    if (value instanceof Integer i) {
      if (defined != null && !defined.test(i)) {
        throw new UaException(StatusCodes.Bad_OutOfRange);
      }
    } else if (value instanceof Integer[] ints) {
      for (Integer i : ints) {
        if (i == null) {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }
        if (defined != null && !defined.test(i)) {
          throw new UaException(StatusCodes.Bad_OutOfRange);
        }
      }
    } else if (value instanceof int[] ints) {
      if (defined != null) {
        for (int i : ints) {
          if (!defined.test(i)) {
            throw new UaException(StatusCodes.Bad_OutOfRange);
          }
        }
      }
    } else if (value instanceof Object[] objects) {
      for (Object element : objects) {
        if (element == null) {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }
        checkEnumerationValues(defined, element);
      }
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static @Nullable IntPredicate definedEnumValues(
      OpcUaServer server, @Nullable Tree<DataType> start, boolean multiElement) {

    for (Tree<DataType> node = start; node != null; node = node.getParent()) {
      DataType dataType = node.getValue();
      NodeId currentId = dataType.getNodeId();
      if (NodeIds.Enumeration.equals(currentId)) {
        return null;
      }

      if (dataType.getDataTypeDefinition() instanceof EnumDefinition enumDefinition) {
        EnumField[] fields = enumDefinition.getFields();
        if (fields != null && fields.length > 0) {
          return enumValuesPredicate(fields, multiElement);
        }
      }

      if (managedNode(server, currentId) instanceof UaDataTypeNode dataTypeNode) {
        Object rawValues = readPropertyValue(dataTypeNode, ENUM_VALUES_NAME);
        if (rawValues instanceof EnumValueType[] values && values.length > 0) {
          return enumValuesPredicate(values, multiElement);
        } else if (rawValues instanceof ExtensionObject[] xos && xos.length > 0) {
          EnumValueType[] decoded = decodeEnumValues(server, xos);
          if (decoded != null) {
            return enumValuesPredicate(decoded, multiElement);
          }
        }

        Object rawStrings = readPropertyValue(dataTypeNode, ENUM_STRINGS_NAME);
        if (rawStrings instanceof LocalizedText[] strings && strings.length > 0) {
          int length = strings.length;
          return v -> v >= 0 && v < length;
        }
      }
    }
    return null;
  }

  private static IntPredicate enumValuesPredicate(EnumValueType[] entries, boolean multiElement) {
    if (!multiElement) {
      return v -> {
        for (EnumValueType entry : entries) {
          if (entry != null && entry.getValue() != null && entry.getValue() == v) {
            return true;
          }
        }
        return false;
      };
    }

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

    int[] sorted = count == values.length ? values : Arrays.copyOf(values, count);
    Arrays.sort(sorted);
    return v -> Arrays.binarySearch(sorted, v) >= 0;
  }

  private static EnumValueType @Nullable [] decodeEnumValues(
      OpcUaServer server, ExtensionObject[] xos) {

    EncodingContext context = server.getStaticEncodingContext();
    if (context == null) {
      return null;
    }

    EnumValueType[] decoded = new EnumValueType[xos.length];
    int count = 0;
    for (ExtensionObject xo : xos) {
      if (xo == null || xo.isNull()) {
        continue;
      }
      try {
        DataTypeEncoding encoding = standardEncoding(server, xo);
        if (freshCopy(xo).decode(context, encoding) instanceof EnumValueType enumValue) {
          decoded[count++] = enumValue;
        }
      } catch (UaException | UaSerializationException ignored) {
        // Skip entries that cannot be decoded.
      }
    }

    return count == 0 ? null : (count == decoded.length ? decoded : Arrays.copyOf(decoded, count));
  }

  private static @Nullable UaNode managedNode(OpcUaServer server, NodeId nodeId) {
    AddressSpaceManager asm = server.getAddressSpaceManager();
    return asm != null ? asm.getManagedNode(nodeId).orElse(null) : null;
  }

  private static @Nullable Object readPropertyValue(
      UaDataTypeNode dataTypeNode, QualifiedName propertyName) {

    VariableNode propertyNode = dataTypeNode.getPropertyNode(propertyName).orElse(null);
    DataValue dv = propertyNode != null ? propertyNode.getValue() : null;
    return dv != null ? dv.value().value() : null;
  }
}
