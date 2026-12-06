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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaDefaultBinaryEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Validates written structure and enumeration content on direct evidence from the server's
 * decoders, address space, or live enumeration metadata.
 *
 * <p>Structures are decoded through {@link OpcUaServer#getEncodingContext()} using the modeled
 * encoding Object's registered {@link DataTypeEncoding} or the container's standard encoding, via a
 * fresh {@link ExtensionObject} wrapper so recursion depth matches application decode without
 * filling the stored object's cache. The decoded {@link UaStructuredType#getTypeId()} must name a
 * concrete type matching or subtyping the Attribute's DataType (OPC 10000-4 §5.11.4.2; OPC 10000-3
 * §5.8.3), checking inverse {@code HasSubtype} ancestry when a modeled DataType is absent from the
 * forward-built {@link DataTypeTree}.
 *
 * <p>Opaque structures with no server decoder resolve their DataType from the encoding Object's
 * inverse {@code HasEncoding} reference (falling back to {@link AddressSpaceManager} {@code read}
 * and {@code browse} for nodes served by an {@link AddressSpaceFragment}), or from the DataType
 * node itself for non-Binary containers. OPC 10000-3 §5.8.3 states that "The DataTypeEncoding Node
 * shall provide the inverse HasEncoding Reference to its DataType", and OPC 10000-6 §5.1.8 defines
 * the ExtensionObject TypeId as "the NodeId for the DataTypeEncoding Object"; an opaque structure
 * known only by {@code StructureDefinition.defaultEncodingId} with no encoding Object and no codec
 * is therefore refused with {@code Bad_TypeMismatch}.
 *
 * <p>A structure that fails to decode is refused with {@code Bad_TypeMismatch}, except one that
 * exceeds an encoding limit, such as MaxRecursionDepth, which keeps the decoder's {@code
 * Bad_EncodingLimitsExceeded} so the client can tell a limit from a wrong type.
 *
 * <p>Enumerations are checked against live {@code EnumDefinition}, {@code EnumValues}, or {@code
 * EnumStrings} metadata resolved from managed nodes or registered {@link AddressSpaceFragment}s
 * with no cache, returning {@code Bad_OutOfRange} only when complete membership evidence excludes
 * the written value (OPC 10000-4 Table 55).
 */
@NullMarked
final class ValueContentValidator {

  private static final QualifiedName ENUM_VALUES_NAME = new QualifiedName(0, "EnumValues");
  private static final QualifiedName ENUM_STRINGS_NAME = new QualifiedName(0, "EnumStrings");
  private static final QualifiedName OPTION_SET_VALUES_NAME =
      new QualifiedName(0, "OptionSetValues");
  private static final ViewDescription EMPTY_VIEW =
      new ViewDescription(NodeId.NULL_VALUE, DateTime.MIN_VALUE, UInteger.MIN);

  private record NodeInfo(
      NodeClass nodeClass, @Nullable QualifiedName browseName, @Nullable Boolean isAbstract) {}

  private record DecodeAttempt(
      boolean attempted,
      @Nullable UaStructuredType decoded,
      @Nullable UaSerializationException failure) {}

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
      IntPredicate defined = definedEnumValues(server, tree.getTreeNode(expectedDataTypeId));
      checkEnumerationValues(defined, elements);
    }
  }

  private static void validateStructures(OpcUaServer server, NodeId expectedTypeId, Object value)
      throws UaException {

    if (value instanceof ExtensionObject xo) {
      checkStructure(server, expectedTypeId, xo);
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

  private static void checkStructure(OpcUaServer server, NodeId expectedTypeId, ExtensionObject xo)
      throws UaException {

    if (xo.isNull()) {
      // OPC 10000-6 §5.2.2.15: a null ExtensionObject has TypeId i=0 and Encoding 0.
      if (!xo.getEncodingOrTypeId().isNull()) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
      return;
    }

    NodeId id = xo.getEncodingOrTypeId();
    NodeInfo node = id.isNull() ? null : lookupNode(server, id);
    if (id.isNull() || containerMismatch(server.getDataTypeTree(), node, xo)) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    DataTypeEncoding customProvider = findCustomProvider(server, node);
    DataTypeEncoding format =
        customProvider != null ? customProvider : standardEncoding(server, xo);

    DecodeAttempt attempt = tryDecode(server, xo, customProvider, format);
    if (attempt.decoded() != null) {
      requireFits(server, typeIdOf(server, attempt.decoded()), expectedTypeId);
      return;
    }
    if (attempt.attempted()) {
      UaSerializationException failure = attempt.failure();
      if (failure != null
          && failure.getStatusCode().value() == StatusCodes.Bad_EncodingLimitsExceeded) {
        throw new UaException(StatusCodes.Bad_EncodingLimitsExceeded, failure);
      }
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    NodeId dataTypeId =
        (node != null && node.nodeClass() == NodeClass.DataType)
            ? id
            : inverseHasEncoding(server, node, id);
    if (dataTypeId == null) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
    requireFits(server, dataTypeId, expectedTypeId);
  }

  private static DecodeAttempt tryDecode(
      OpcUaServer server,
      ExtensionObject xo,
      @Nullable DataTypeEncoding customProvider,
      DataTypeEncoding format) {

    EncodingContext context = server.getEncodingContext();

    if (customProvider == null
        && context.getDataTypeManager().getCodec(xo.getEncodingOrTypeId()) == null) {
      return new DecodeAttempt(false, null, null);
    }

    try {
      return new DecodeAttempt(true, freshCopy(xo).decode(context, format), null);
    } catch (UaSerializationException e) {
      return new DecodeAttempt(true, null, e);
    }
  }

  private static @Nullable UaStructuredType decodeStructured(
      OpcUaServer server, ExtensionObject xo) {

    if (xo.isNull()) {
      return null;
    }
    NodeId id = xo.getEncodingOrTypeId();
    if (id.isNull()) {
      return null;
    }

    DataTypeEncoding customProvider = findCustomProvider(server, lookupNode(server, id));
    DataTypeEncoding format;
    try {
      format = customProvider != null ? customProvider : standardEncoding(server, xo);
    } catch (UaException e) {
      return null;
    }

    return tryDecode(server, xo, customProvider, format).decoded();
  }

  private static void requireFits(
      OpcUaServer server, @Nullable NodeId valueTypeId, NodeId expectedTypeId) throws UaException {

    if (valueTypeId == null || valueTypeId.isNull()) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    DataTypeTree tree = server.getDataTypeTree();
    DataType type = tree.getDataType(valueTypeId);
    if (type != null) {
      if (!fitsInTree(tree, type, expectedTypeId)) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
      return;
    }

    NodeInfo info = lookupNode(server, valueTypeId);
    if (info == null
        || info.nodeClass() != NodeClass.DataType
        || Boolean.TRUE.equals(info.isAbstract())) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
    if (isInverseSubtypeOf(server, tree, valueTypeId, expectedTypeId)) {
      return;
    }

    if (managedNode(server, valueTypeId) instanceof UaDataTypeNode) {
      tree = server.updateDataTypeTree();
      type = tree.getDataType(valueTypeId);
      if (type != null && fitsInTree(tree, type, expectedTypeId)) {
        return;
      }
    }

    throw new UaException(StatusCodes.Bad_TypeMismatch);
  }

  private static boolean fitsInTree(DataTypeTree tree, DataType type, NodeId expectedTypeId) {
    NodeId id = type.getNodeId();
    return !Boolean.TRUE.equals(type.isAbstract())
        && (id.equals(expectedTypeId) || tree.isSubtypeOf(id, expectedTypeId));
  }

  private static boolean isInverseSubtypeOf(
      OpcUaServer server, DataTypeTree tree, NodeId valueTypeId, NodeId expectedTypeId) {

    if (valueTypeId.equals(expectedTypeId)) {
      return true;
    }

    Set<NodeId> visited = new HashSet<>();
    Deque<NodeId> queue = new ArrayDeque<>();
    visited.add(valueTypeId);
    queue.add(valueTypeId);

    while (!queue.isEmpty()) {
      for (NodeId parent : referenceTargets(server, queue.poll(), NodeIds.HasSubtype, false)) {
        if (!visited.add(parent)) {
          continue;
        }
        if (parent.equals(expectedTypeId) || tree.isSubtypeOf(parent, expectedTypeId)) {
          return true;
        }
        if (!tree.containsType(parent)) {
          queue.add(parent);
        }
      }
    }
    return false;
  }

  private static boolean containerMismatch(
      DataTypeTree tree, @Nullable NodeInfo node, ExtensionObject xo) {

    // OPC 10000-6 §5.2.2.15: Binary ExtensionObjects carry an encoding NodeId, not a DataType id.
    if (xo instanceof ExtensionObject.Binary
        && ((node != null && node.nodeClass() == NodeClass.DataType)
            || tree.containsType(xo.getEncodingOrTypeId()))) {
      return true;
    }
    if (node == null || node.nodeClass() != NodeClass.Object) {
      return false;
    }

    QualifiedName name = node.browseName();
    return (DataTypeEncoding.BINARY_ENCODING_NAME.equals(name)
            && !(xo instanceof ExtensionObject.Binary))
        || (DataTypeEncoding.XML_ENCODING_NAME.equals(name) && !(xo instanceof ExtensionObject.Xml))
        || (DataTypeEncoding.JSON_ENCODING_NAME.equals(name)
            && !(xo instanceof ExtensionObject.Json));
  }

  private static @Nullable DataTypeEncoding findCustomProvider(
      OpcUaServer server, @Nullable NodeInfo node) {

    if (node == null || node.nodeClass() != NodeClass.Object) {
      return null;
    }
    QualifiedName name = node.browseName();
    if (name == null
        || DataTypeEncoding.BINARY_ENCODING_NAME.equals(name)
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
      OpcUaServer server, @Nullable NodeInfo node, NodeId encodingId) {

    if (node == null || node.nodeClass() != NodeClass.Object) {
      return null;
    }
    List<NodeId> targets = referenceTargets(server, encodingId, NodeIds.HasEncoding, false);
    return targets.isEmpty() ? null : targets.get(0);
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
      OpcUaServer server, @Nullable Tree<DataType> start) {

    for (Tree<DataType> node = start; node != null; node = node.getParent()) {
      DataType dataType = node.getValue();
      NodeId currentId = dataType.getNodeId();
      if (NodeIds.Enumeration.equals(currentId)) {
        return null;
      }

      EnumDefinition enumDefinition = readEnumDefinition(server, dataType, currentId);
      if (enumDefinition != null) {
        EnumField[] fields = enumDefinition.getFields();
        if (fields != null && fields.length > 0) {
          return enumValuesPredicate(server, fields);
        }
      }

      @Nullable NodeId[] properties =
          findProperties(server, currentId, ENUM_VALUES_NAME, ENUM_STRINGS_NAME);
      if (properties[0] != null) {
        Object rawValues = readNodeValue(server, properties[0]);
        if (rawValues instanceof Object[] entries && entries.length > 0) {
          return enumValuesPredicate(server, entries);
        }
      }
      if (properties[1] != null) {
        Object rawStrings = readNodeValue(server, properties[1]);
        if (rawStrings instanceof LocalizedText[] strings && strings.length > 0) {
          int length = strings.length;
          return v -> v >= 0 && v < length;
        }
      }
    }
    return null;
  }

  /**
   * Get the bits an OptionSet DataType defines, below {@code bitCount}, from the nearest {@code
   * EnumDefinition} or {@code OptionSetValues} Property at or above {@code dataTypeId} (OPC 10000-3
   * §5.8.3, §8.40). An {@code EnumField} value is a bit index, and an {@code OptionSetValues} entry
   * defines its bit unless its text is null or empty. A DataType missing from the {@link
   * DataTypeTree}, such as one an {@link AddressSpaceFragment} serves, is read live and its
   * supertype found through its inverse {@code HasSubtype} Reference.
   *
   * @return the defined bits, or {@code null} if no definition was found.
   */
  static @Nullable BitSet definedOptionSetBits(
      OpcUaServer server, NodeId dataTypeId, int bitCount) {

    DataTypeTree tree = server.getDataTypeTree();
    Set<NodeId> visited = new HashSet<>();

    for (NodeId currentId = dataTypeId;
        currentId != null && !NodeIds.OptionSet.equals(currentId) && visited.add(currentId);
        currentId = supertypeOf(server, tree, currentId)) {

      DataType dataType = tree.getDataType(currentId);
      EnumDefinition enumDefinition = readEnumDefinition(server, dataType, currentId);
      EnumField[] fields = enumDefinition != null ? enumDefinition.getFields() : null;
      if (fields != null && fields.length > 0) {
        var bits = new BitSet();
        for (EnumField field : fields) {
          Long bit = field.getValue();
          if (bit != null && bit >= 0 && bit < bitCount) {
            bits.set(bit.intValue());
          }
        }
        return bits;
      }

      NodeId property = findProperties(server, currentId, OPTION_SET_VALUES_NAME)[0];
      if (property != null
          && readNodeValue(server, property) instanceof LocalizedText[] names
          && names.length > 0) {
        var bits = new BitSet();
        for (int bit = 0; bit < Math.min(names.length, bitCount); bit++) {
          LocalizedText name = names[bit];
          if (name != null && name.text() != null && !name.text().isEmpty()) {
            bits.set(bit);
          }
        }
        return bits;
      }
    }
    return null;
  }

  private static @Nullable NodeId supertypeOf(OpcUaServer server, DataTypeTree tree, NodeId id) {
    Tree<DataType> node = tree.getTreeNode(id);
    if (node != null) {
      Tree<DataType> parent = node.getParent();
      return parent != null ? parent.getValue().getNodeId() : null;
    }

    List<NodeId> supertypes = referenceTargets(server, id, NodeIds.HasSubtype, false);
    return supertypes.isEmpty() ? null : supertypes.get(0);
  }

  /**
   * Get the DataType a structure value is encoded as: the DataType its TypeId names, the DataType
   * of the encoding Object it names, or the DataType a registered codec maps it to.
   *
   * @return the DataType's NodeId, or {@code null} if none was found.
   */
  static @Nullable NodeId dataTypeOf(OpcUaServer server, ExtensionObject xo) {
    NodeId id = xo.getEncodingOrTypeId();
    NodeInfo node = lookupNode(server, id);
    if (node != null && node.nodeClass() == NodeClass.DataType) {
      return id;
    }

    NodeId dataTypeId = inverseHasEncoding(server, node, id);
    if (dataTypeId != null) {
      return dataTypeId;
    }
    return server.getEncodingContext().getDataTypeManager().getDataTypeId(id);
  }

  /**
   * Get the {@link DataTypeEncoding} that reads {@code xo}: a registered provider its encoding
   * Object names, or the standard encoding for its container.
   *
   * @throws UaException with {@code Bad_DataEncodingUnsupported} if the server has no encoding for
   *     the container.
   */
  static DataTypeEncoding encodingOf(OpcUaServer server, ExtensionObject xo) throws UaException {
    DataTypeEncoding customProvider =
        findCustomProvider(server, lookupNode(server, xo.getEncodingOrTypeId()));

    return customProvider != null ? customProvider : standardEncoding(server, xo);
  }

  private static @Nullable EnumDefinition readEnumDefinition(
      OpcUaServer server, @Nullable DataType dataType, NodeId nodeId) {

    if (dataType != null) {
      if (dataType.getDataTypeDefinition() instanceof EnumDefinition enumDefinition) {
        return enumDefinition;
      }
      if (managedNode(server, nodeId) != null) {
        return null;
      }
    }
    Object raw = goodValue(readAttributes(server, nodeId, AttributeId.DataTypeDefinition), 0);
    if (raw instanceof EnumDefinition enumDefinition) {
      return enumDefinition;
    }
    if (raw instanceof ExtensionObject xo
        && decodeStructured(server, xo) instanceof EnumDefinition enumDefinition) {
      return enumDefinition;
    }
    return null;
  }

  private static @Nullable NodeId[] findProperties(
      OpcUaServer server, NodeId dataTypeId, QualifiedName... names) {

    @Nullable NodeId[] found = new NodeId[names.length];
    List<NodeId> managed = collectTargets(server, dataTypeId, NodeIds.HasProperty, true, false);
    scanProperties(server, managed, Set.of(), names, found);
    if (Arrays.stream(found).allMatch(id -> id == null)) {
      List<NodeId> browsed = collectTargets(server, dataTypeId, NodeIds.HasProperty, true, true);
      scanProperties(server, browsed, Set.copyOf(managed), names, found);
    }
    return found;
  }

  private static void scanProperties(
      OpcUaServer server,
      List<NodeId> targets,
      Set<NodeId> seen,
      QualifiedName[] names,
      @Nullable NodeId[] found) {

    for (NodeId targetId : targets) {
      if (seen.contains(targetId)) {
        continue;
      }
      NodeInfo info = lookupNode(server, targetId);
      if (info == null || info.nodeClass() != NodeClass.Variable) {
        continue;
      }
      for (int i = 0; i < names.length; i++) {
        if (names[i].equals(info.browseName()) && found[i] == null) {
          found[i] = targetId;
        }
      }
    }
  }

  private static @Nullable IntPredicate enumValuesPredicate(OpcUaServer server, Object[] entries) {
    long[] values = new long[entries.length];
    for (int i = 0; i < entries.length; i++) {
      Object entry = entries[i];
      EnumValueType value;
      if (entry instanceof EnumValueType enumValue) {
        value = enumValue;
      } else if (entry instanceof ExtensionObject xo
          && decodeStructured(server, xo) instanceof EnumValueType enumValue) {
        value = enumValue;
      } else {
        return null;
      }
      if (value.getValue() == null) {
        return null;
      }
      values[i] = value.getValue();
    }

    Arrays.sort(values);
    return v -> Arrays.binarySearch(values, v) >= 0;
  }

  private static @Nullable UaNode managedNode(OpcUaServer server, NodeId nodeId) {
    AddressSpaceManager asm = server.getAddressSpaceManager();
    return asm != null ? asm.getManagedNode(nodeId).orElse(null) : null;
  }

  private static @Nullable NodeInfo lookupNode(OpcUaServer server, NodeId nodeId) {
    UaNode managed = managedNode(server, nodeId);
    if (managed != null) {
      Boolean isAbstract = managed instanceof UaDataTypeNode dt ? dt.getIsAbstract() : null;
      return new NodeInfo(managed.getNodeClass(), managed.getBrowseName(), isAbstract);
    }

    List<DataValue> values =
        readAttributes(
            server, nodeId, AttributeId.NodeClass, AttributeId.BrowseName, AttributeId.IsAbstract);
    Object rawClass = goodValue(values, 0);
    NodeClass nodeClass =
        rawClass instanceof NodeClass nc
            ? nc
            : rawClass instanceof Integer i ? NodeClass.from(i) : null;
    if (nodeClass == null) {
      return null;
    }
    QualifiedName browseName = goodValue(values, 1) instanceof QualifiedName qn ? qn : null;
    Boolean isAbstract = goodValue(values, 2) instanceof Boolean b ? b : null;
    return new NodeInfo(nodeClass, browseName, isAbstract);
  }

  private static @Nullable Object readNodeValue(OpcUaServer server, NodeId nodeId) {
    if (managedNode(server, nodeId) instanceof VariableNode variable) {
      return goodValue(variable.getValue());
    }
    return goodValue(readAttributes(server, nodeId, AttributeId.Value), 0);
  }

  private static List<DataValue> readAttributes(
      OpcUaServer server, NodeId nodeId, AttributeId... attributeIds) {

    AddressSpaceManager asm = server.getAddressSpaceManager();
    if (asm == null) {
      return List.of();
    }
    List<ReadValueId> ids = new ArrayList<>(attributeIds.length);
    for (AttributeId aid : attributeIds) {
      ids.add(new ReadValueId(nodeId, aid.uid(), null, QualifiedName.NULL_VALUE));
    }
    List<DataValue> values =
        asm.read(new AddressSpace.ReadContext(server, null), 0.0, TimestampsToReturn.Neither, ids);
    return values != null ? values : List.of();
  }

  private static @Nullable Object goodValue(List<DataValue> values, int index) {
    return index < values.size() ? goodValue(values.get(index)) : null;
  }

  private static @Nullable Object goodValue(@Nullable DataValue dv) {
    StatusCode status = dv != null ? dv.statusCode() : null;
    return status != null && status.isGood() ? dv.value().value() : null;
  }

  private static List<NodeId> referenceTargets(
      OpcUaServer server, NodeId sourceId, NodeId referenceTypeId, boolean forward) {

    List<NodeId> managed = collectTargets(server, sourceId, referenceTypeId, forward, false);
    return !managed.isEmpty()
        ? managed
        : collectTargets(server, sourceId, referenceTypeId, forward, true);
  }

  private static List<NodeId> collectTargets(
      OpcUaServer server,
      NodeId sourceId,
      NodeId referenceTypeId,
      boolean forward,
      boolean browse) {

    AddressSpaceManager asm = server.getAddressSpaceManager();
    NamespaceTable nsTable = server.getNamespaceTable();
    if (asm == null || nsTable == null) {
      return List.of();
    }

    Predicate<Reference> filter =
        r -> r.isForward() == forward && referenceTypeId.equals(r.getReferenceTypeId());
    List<Reference> refs;
    if (!browse) {
      refs = asm.getManagedReferences(sourceId, filter);
    } else {
      List<AddressSpace.ReferenceResult> results =
          asm.browse(new AddressSpace.BrowseContext(server, null), EMPTY_VIEW, List.of(sourceId));
      refs =
          (results != null
                  && !results.isEmpty()
                  && results.get(0) instanceof AddressSpace.ReferenceResult.ReferenceList list)
              ? list.references()
              : null;
    }

    if (refs == null || refs.isEmpty()) {
      return List.of();
    }
    List<NodeId> targets = new ArrayList<>();
    for (Reference ref : refs) {
      if (filter.test(ref)) {
        ref.getTargetNodeId().toNodeId(nsTable).ifPresent(targets::add);
      }
    }
    return targets;
  }
}
