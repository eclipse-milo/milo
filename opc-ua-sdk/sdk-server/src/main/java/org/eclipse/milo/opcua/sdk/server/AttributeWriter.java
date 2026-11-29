/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import java.lang.reflect.Array;
import java.util.Optional;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.NumericRange;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableTypeNode;
import org.eclipse.milo.opcua.sdk.core.types.DynamicOptionSetType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaServerNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableTypeNode;
import org.eclipse.milo.opcua.stack.core.*;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaDefaultBinaryEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelExType;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.eclipse.milo.opcua.stack.core.types.structured.DataTypeDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.OptionSet;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition;
import org.eclipse.milo.opcua.stack.core.util.ArrayUtil;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AttributeWriter {

  private static final Logger LOGGER = LoggerFactory.getLogger(AttributeWriter.class);
  private static final Consumer<Diagnostic> NOOP_DIAGNOSTIC = diagnostic -> {};

  public static StatusCode writeAttribute(
      AccessContext context,
      UaServerNode node,
      UInteger attributeId,
      DataValue value,
      @Nullable String indexRange) {

    return writeAttribute(context, node, attributeId, value, indexRange, NOOP_DIAGNOSTIC);
  }

  public static StatusCode writeAttribute(
      AccessContext context,
      UaServerNode node,
      AttributeId attributeId,
      DataValue value,
      @Nullable String indexRange) {

    return writeAttribute(context, node, attributeId, value, indexRange, NOOP_DIAGNOSTIC);
  }

  /**
   * Write an attribute, passing the {@link Diagnostic} of any exception that fails the write to
   * {@code diagnostics}.
   */
  static StatusCode writeAttribute(
      AccessContext context,
      UaServerNode node,
      UInteger attributeId,
      DataValue value,
      @Nullable String indexRange,
      Consumer<Diagnostic> diagnostics) {

    AttributeId aid = AttributeId.fromOrNull(attributeId);

    if (aid != null) {
      return writeAttribute(context, node, aid, value, indexRange, diagnostics);
    } else {
      return new StatusCode(StatusCodes.Bad_AttributeIdInvalid);
    }
  }

  /**
   * Write an attribute, passing the {@link Diagnostic} of any exception that fails the write to
   * {@code diagnostics}.
   */
  static StatusCode writeAttribute(
      AccessContext context,
      UaServerNode node,
      AttributeId attributeId,
      DataValue value,
      @Nullable String indexRange,
      Consumer<Diagnostic> diagnostics) {

    if (!AttributeId.isValidForNodeClass(node.getNodeClass(), attributeId)) {
      return new StatusCode(StatusCodes.Bad_AttributeIdInvalid);
    }

    if (attributeId == AttributeId.UserRolePermissions) {
      // Part 3, section 5.2.10
      // https://reference.opcfoundation.org/v104/Core/docs/Part3/5.2.10/
      // The value of this Attribute is derived from the rules used by the Server to
      // map Sessions to Roles. This mapping may be vendor-specific, or it may use the
      // standard Role model defined in 4.8.
      //
      // This Attribute shall not be writeable.
      return new StatusCode(StatusCodes.Bad_NotWritable);
    } else if (attributeId == AttributeId.Value) {
      if (node instanceof UaVariableNode variableNode) {
        AccessLevelExType accessLevelEx = variableNode.getAccessLevelEx();

        if (accessLevelEx != null) {
          if (!accessLevelEx.getCurrentWrite()) {
            return new StatusCode(StatusCodes.Bad_NotWritable);
          }
        } else {
          if (!AccessLevel.isSet(variableNode.getAccessLevel(), AccessLevel.CurrentWrite)) {
            return new StatusCode(StatusCodes.Bad_NotWritable);
          }
        }
      } else if (node instanceof UaVariableTypeNode variableTypeNode) {
        UInteger rawWriteMask = variableTypeNode.getWriteMask();
        if (rawWriteMask == null
            || !WriteMask.isSet(rawWriteMask, WriteMask.ValueForVariableType)) {
          return new StatusCode(StatusCodes.Bad_NotWritable);
        }
      } else {
        return new StatusCode(StatusCodes.Bad_AttributeIdInvalid);
      }
    } else if (attributeId == AttributeId.RolePermissions) {
      try {
        if (!WriteMask.isSet(readWriteMask(context, node), WriteMask.RolePermissions)) {
          return new StatusCode(StatusCodes.Bad_NotWritable);
        }
      } catch (UaException e) {
        e.getDiagnostic().ifPresent(diagnostics);
        return e.getStatusCode();
      }
    } else {
      // attributeId != AttributeId.Value && attributeId != AttributeId.UserRolePermissions
      // && attributeId != AttributeId.RolePermissions
      WriteMask writeMask = WriteMask.forAttribute(attributeId);

      UInteger rawWriteMask = node.getWriteMask();
      if (rawWriteMask == null || !WriteMask.isSet(rawWriteMask, writeMask)) {
        return new StatusCode(StatusCodes.Bad_NotWritable);
      }
    }

    Variant updateVariant = value.value();

    if (updateVariant.value() instanceof Matrix matrix && matrix.isNull()) {
      // A null Matrix is just a null value; check and store it as one.
      updateVariant = Variant.NULL_VALUE;
    }

    Object suppliedContent = updateVariant.value();
    boolean hasIndexRange = indexRange != null && !indexRange.isEmpty();

    if (hasIndexRange) {
      try {
        NumericRange range = NumericRange.parse(indexRange);

        Object currentValue = node.getAttribute(AccessContext.INTERNAL, attributeId);
        if (currentValue instanceof DataValue dataValue) {
          currentValue = dataValue.value().value();
        }
        if (currentValue instanceof Matrix matrix) {
          currentValue = matrix.isNull() ? null : matrix.nestedArrayValue();
        }

        Object updateValue = updateVariant.value();
        if (updateValue instanceof Matrix matrix) {
          updateValue = matrix.nestedArrayValue();
        }

        Object valueAtRange = NumericRange.writeToValueAtRange(currentValue, updateValue, range);

        if (ArrayUtil.getValueRank(valueAtRange) > 1) {
          valueAtRange = new Matrix(valueAtRange);
        }

        updateVariant = new Variant(valueAtRange);
      } catch (UaException e) {
        e.getDiagnostic().ifPresent(diagnostics);
        return e.getStatusCode();
      }
    }

    DateTime sourceTime = value.sourceTime();
    DateTime serverTime = value.serverTime();
    boolean missingSource = sourceTime == null || sourceTime.isNull();
    boolean missingServer = serverTime == null || serverTime.isNull();
    DateTime now = (missingSource || missingServer) ? DateTime.now() : null;

    value =
        new DataValue(
            updateVariant,
            value.statusCode(),
            missingSource ? now : sourceTime,
            missingServer ? now : serverTime);

    if (attributeId == AttributeId.Value) {
      try {
        value = validateValue(node, value, hasIndexRange ? suppliedContent : null);
      } catch (UaException e) {
        e.getDiagnostic().ifPresent(diagnostics);
        return e.getStatusCode();
      }
    }

    Object attributeValue = value;
    if (attributeId != AttributeId.Value) {
      try {
        attributeValue =
            convertAttributeValue(node.getNodeContext(), attributeId, value.value().value());
      } catch (UaException e) {
        e.getDiagnostic().ifPresent(diagnostics);
        return e.getStatusCode();
      }
    }

    try {
      node.writeAttribute(context, attributeId, attributeValue);
      return StatusCode.GOOD;
    } catch (UaException e) {
      e.getDiagnostic().ifPresent(diagnostics);
      return e.getStatusCode();
    } catch (UaRuntimeException e) {
      e.getDiagnostic().ifPresent(diagnostics);
      return e.getStatusCode();
    } catch (ClassCastException e) {
      return new StatusCode(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static UInteger readWriteMask(AccessContext context, UaServerNode node)
      throws UaException {

    Object writeMask;
    try {
      writeMask = node.readAttribute(context, AttributeId.WriteMask);
    } catch (UaException e) {
      if (e.getStatusCode().getValue() == StatusCodes.Bad_AttributeIdInvalid) {
        return UInteger.MIN;
      }
      throw e;
    }

    if (writeMask == null) {
      return UInteger.MIN;
    } else if (writeMask instanceof UInteger mask) {
      return mask;
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static @Nullable Object convertAttributeValue(
      UaNodeContext nodeContext, AttributeId attributeId, @Nullable Object value)
      throws UaException {
    if (value == null) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    return switch (attributeId) {
      case NodeClass -> convertNodeClass(value);
      case AccessRestrictions -> convertAccessRestrictions(value);
      case AccessLevelEx -> convertAccessLevelEx(value);
      case DataTypeDefinition -> convertDataTypeDefinition(nodeContext, value);
      case RolePermissions, UserRolePermissions -> convertRolePermissions(nodeContext, value);
      default -> validateAttributeValue(attributeId, value);
    };
  }

  private static Object validateAttributeValue(AttributeId attributeId, Object value)
      throws UaException {

    Class<?> valueType = getAttributeValueType(attributeId);
    if (valueType.isInstance(value)) {
      return value;
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static Class<?> getAttributeValueType(AttributeId attributeId) {
    return switch (attributeId) {
      case NodeId, DataType -> NodeId.class;
      case NodeClass -> NodeClass.class;
      case BrowseName -> QualifiedName.class;
      case DisplayName, Description, InverseName -> LocalizedText.class;
      case WriteMask, UserWriteMask -> UInteger.class;
      case IsAbstract, Symmetric, ContainsNoLoops, Historizing, Executable, UserExecutable ->
          Boolean.class;
      case EventNotifier, AccessLevel, UserAccessLevel -> UByte.class;
      case Value -> DataValue.class;
      case ValueRank -> Integer.class;
      case ArrayDimensions -> UInteger[].class;
      case MinimumSamplingInterval -> Double.class;
      case DataTypeDefinition -> DataTypeDefinition.class;
      case RolePermissions, UserRolePermissions -> RolePermissionType[].class;
      case AccessRestrictions -> AccessRestrictionType.class;
      case AccessLevelEx -> AccessLevelExType.class;
    };
  }

  private static NodeClass convertNodeClass(Object value) throws UaException {
    if (value instanceof NodeClass nodeClass) {
      return nodeClass;
    } else if (value instanceof Integer i) {
      NodeClass nodeClass = NodeClass.from(i);
      if (nodeClass != null) {
        return nodeClass;
      }
      // OPC 10000-4 Table 55: an Int32 not in the NodeClass enumeration is Bad_OutOfRange.
      throw new UaException(StatusCodes.Bad_OutOfRange);
    }

    throw new UaException(StatusCodes.Bad_TypeMismatch);
  }

  private static AccessRestrictionType convertAccessRestrictions(Object value) throws UaException {
    if (value instanceof AccessRestrictionType accessRestrictionType) {
      return accessRestrictionType;
    } else if (value instanceof UShort uShort) {
      return new AccessRestrictionType(uShort);
    }

    throw new UaException(StatusCodes.Bad_TypeMismatch);
  }

  private static AccessLevelExType convertAccessLevelEx(Object value) throws UaException {
    if (value instanceof AccessLevelExType accessLevelExType) {
      return accessLevelExType;
    } else if (value instanceof UInteger uInteger) {
      return new AccessLevelExType(uInteger);
    }

    throw new UaException(StatusCodes.Bad_TypeMismatch);
  }

  private static DataTypeDefinition convertDataTypeDefinition(
      UaNodeContext nodeContext, Object value) throws UaException {

    if (value instanceof DataTypeDefinition dataTypeDefinition) {
      return dataTypeDefinition;
    } else if (value instanceof ExtensionObject extensionObject) {
      UaStructuredType decoded = decodeExtensionObject(nodeContext, extensionObject);
      if (decoded instanceof DataTypeDefinition dataTypeDefinition) {
        return dataTypeDefinition;
      }
    }

    throw new UaException(StatusCodes.Bad_TypeMismatch);
  }

  private static RolePermissionType @Nullable [] convertRolePermissions(
      UaNodeContext nodeContext, Object value) throws UaException {

    RolePermissionType[] rolePermissions;
    if (value instanceof RolePermissionType[] rpt) {
      rolePermissions = rpt;
    } else if (value instanceof ExtensionObject[] extensionObjects) {
      rolePermissions = new RolePermissionType[extensionObjects.length];

      for (int i = 0; i < extensionObjects.length; i++) {
        UaStructuredType decoded = decodeExtensionObject(nodeContext, extensionObjects[i]);
        if (decoded instanceof RolePermissionType rolePermission) {
          rolePermissions[i] = rolePermission;
        } else {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }
      }
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    // OPC 10000-3 §5.2.9: writing an empty RolePermissions array removes the Node's override so
    // it reverts to inherited or default permissions.
    return rolePermissions.length == 0 ? null : rolePermissions;
  }

  private static UaStructuredType decodeExtensionObject(
      UaNodeContext nodeContext, @Nullable ExtensionObject extensionObject) throws UaException {

    if (extensionObject == null || extensionObject.isNull()) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    try {
      return extensionObject.decode(nodeContext.getServer().getStaticEncodingContext());
    } catch (UaSerializationException e) {
      throw new UaException(StatusCodes.Bad_TypeMismatch, e);
    }
  }

  private static DataValue validateValue(
      UaServerNode node, DataValue value, @Nullable Object indexedWriteContent) throws UaException {
    NodeId dataTypeId;
    Integer valueRank;
    UInteger[] arrayDimensions;
    if (node instanceof VariableNode variableNode) {
      dataTypeId = variableNode.getDataType();
      valueRank = variableNode.getValueRank();
      arrayDimensions = variableNode.getArrayDimensions();
    } else if (node instanceof VariableTypeNode variableTypeNode) {
      dataTypeId = variableTypeNode.getDataType();
      valueRank = variableTypeNode.getValueRank();
      arrayDimensions = variableTypeNode.getArrayDimensions();
    } else {
      dataTypeId = null;
      valueRank = ValueRanks.Any;
      arrayDimensions = null;
    }

    if (dataTypeId == null) {
      return validateArrayType(valueRank, arrayDimensions, value);
    }

    Object raw = value.value().value();
    boolean allowNulls = false;
    if (node instanceof UaVariableNode variableNode
        && indexedWriteContent == null
        && (raw == null || (raw instanceof ExtensionObject xo && xo.isNull()))) {
      Boolean b = variableNode.getAllowNulls();
      allowNulls = b != null && b;
    }

    if (raw == null) {
      if (allowNulls) {
        return value;
      } else {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
    }

    // Fast path for non-Structure, non-Variant builtin DataTypes (e.g. Int32, Double, String):
    // when the backing class matches directly, skip DataTypeTree lookups and content checks.
    OpcUaDataType builtin = OpcUaDataType.fromNodeId(dataTypeId);
    if (builtin != null
        && builtin != OpcUaDataType.ExtensionObject
        && builtin != OpcUaDataType.Variant) {
      Class<?> valueClass = elementClassOf(raw);
      if (valueClass == builtin.getBackingClass()) {
        return validateArrayType(valueRank, arrayDimensions, value);
      }
    }

    OpcUaServer server = node.getNodeContext().getServer();
    DataTypeValidationCache cache = getValidationCache(server);
    DataTypeTree dataTypeTree = cache.dataTypeTree;
    boolean refreshedTree = false;

    if (!dataTypeTree.containsType(dataTypeId)) {
      cache = refreshValidationCache(server);
      dataTypeTree = cache.dataTypeTree;
      refreshedTree = true;

      if (!dataTypeTree.containsType(dataTypeId)) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
    }

    Class<?> expectedClass = dataTypeTree.getBackingClass(dataTypeId);

    value = validateDataType(dataTypeTree, dataTypeId, expectedClass, value);
    value = validateArrayType(valueRank, arrayDimensions, value);

    // For indexed writes, shape checks apply to the merged array/Matrix while content checks apply
    // only to the elements supplied by the write (OPC 10000-4 §5.11.4.2).
    Object contentToValidate =
        indexedWriteContent != null ? indexedWriteContent : value.value().value();

    if (expectedClass == ExtensionObject.class) {
      validateStructureContent(
          server, cache, refreshedTree, dataTypeId, contentToValidate, allowNulls);
    } else if (expectedClass == Integer.class && dataTypeTree.isEnumType(dataTypeId)) {
      validateEnumerationContent(server, cache, dataTypeId, contentToValidate);
    }

    return value;
  }

  private static Class<?> elementClassOf(Object o) {
    Object elements = (o instanceof Matrix matrix) ? matrix.getElements() : o;
    Class<?> rawClass = elements.getClass();
    if (rawClass.isArray()) {
      Class<?> component = rawClass.getComponentType();
      // A primitive array such as int[] holds the same builtin type as its boxed form, and the
      // DataTypeTree only knows the boxed backing classes.
      return (!component.isArray() && !component.isPrimitive())
          ? component
          : ArrayUtil.getBoxedType(elements);
    }
    return rawClass;
  }

  private static DataValue validateDataType(
      DataTypeTree dataTypeTree, NodeId dataType, Class<?> expectedClass, DataValue value)
      throws UaException {

    Variant variant = value.value();

    Object o = variant.value();
    if (o == null) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    Class<?> valueClass = elementClassOf(o);

    // Fast path for exact match on a builtin backing class (e.g. Int32 -> Integer / Integer[]),
    // skipping Optional<OpcUaDataType> boxing and duplicate backing-class resolution.
    if (valueClass == expectedClass
        && expectedClass != Object.class
        && expectedClass != Variant.class
        && OpcUaDataType.fromBackingClass(valueClass) != null) {
      if (LOGGER.isDebugEnabled()) {
        LOGGER.debug(
            "dataTypeId={}, valueClass={}, expectedClass={}, assignable=true",
            dataType,
            valueClass.getSimpleName(),
            expectedClass.getSimpleName());
      }
      return value;
    }

    Optional<OpcUaDataType> valueDataType = variant.getDataType();

    // Part 4, 5.11.4.2: a written value must be the same type or a subtype of the
    // Attribute's DataType; for Value, that DataType is defined by the DataType Attribute.
    if (valueDataType.isEmpty() && expectedClass != Variant.class) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    if (expectedClass == Object.class && !dataType.equals(NodeIds.BaseDataType)) {
      NodeId valueDataTypeId = valueDataType.map(OpcUaDataType::getNodeId).orElse(null);

      if (!valueDataTypeId.equals(dataType)
          && !dataTypeTree.isSubtypeOf(valueDataTypeId, dataType)) {

        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
    }

    boolean assignable = dataTypeTree.isAssignable(dataType, valueClass);

    if (LOGGER.isDebugEnabled()) {
      LOGGER.debug(
          "dataTypeId={}, valueClass={}, expectedClass={}, assignable={}",
          dataType,
          valueClass.getSimpleName(),
          expectedClass.getSimpleName(),
          assignable);
    }

    if (!assignable) {
      // Part 4, 5.11.4.2 and Part 6, 5.1.5: ByteString is structurally equivalent
      // to a one-dimensional Byte array and must be accepted when Byte[] is expected.
      if (o instanceof ByteString byteString && expectedClass == UByte.class) {
        return new DataValue(
            new Variant(byteString.uBytes()),
            value.statusCode(),
            value.sourceTime(),
            value.serverTime());
      } else if (expectedClass == Variant.class) {
        // Allow writing anything to a Variant
        return value;
      } else {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
    }

    return value;
  }

  private static void validateStructureContent(
      OpcUaServer server,
      DataTypeValidationCache cache,
      boolean refreshedTree,
      NodeId expectedDataTypeId,
      @Nullable Object value,
      boolean allowNulls)
      throws UaException {

    if (value == null) {
      return;
    }

    if (value instanceof ExtensionObject xo) {
      validateExtensionObject(
          server, cache, refreshedTree, expectedDataTypeId, xo, true, allowNulls, null);
      return;
    }

    Object elements = (value instanceof Matrix matrix) ? matrix.getElements() : value;
    if (elements == null) {
      return;
    }

    var state = new StructureValidationState(cache, refreshedTree);
    validateExtensionObjectArray(server, state, expectedDataTypeId, elements);
  }

  private static void validateExtensionObjectArray(
      OpcUaServer server, StructureValidationState state, NodeId expectedDataTypeId, Object array)
      throws UaException {

    if (array instanceof ExtensionObject[] xos) {
      for (ExtensionObject xo : xos) {
        validateExtensionObject(
            server, state.cache, state.refreshedTree, expectedDataTypeId, xo, false, false, state);
      }
    } else if (array instanceof Object[] objects) {
      for (Object element : objects) {
        if (element == null) {
          continue;
        } else if (element instanceof ExtensionObject xo) {
          validateExtensionObject(
              server,
              state.cache,
              state.refreshedTree,
              expectedDataTypeId,
              xo,
              false,
              false,
              state);
        } else if (element.getClass().isArray()) {
          validateExtensionObjectArray(server, state, expectedDataTypeId, element);
        } else {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }
      }
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static void validateExtensionObject(
      OpcUaServer server,
      DataTypeValidationCache cache,
      boolean refreshedTree,
      NodeId expectedDataTypeId,
      @Nullable ExtensionObject xo,
      boolean scalar,
      boolean allowNulls,
      @Nullable StructureValidationState state)
      throws UaException {

    if (xo == null) {
      if (scalar && !allowNulls) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
      return;
    }

    if (xo.isNull()) {
      // OPC 10000-6 §5.2.2.15: a null ExtensionObject has TypeId i=0 and Encoding 0.
      if (!xo.getEncodingOrTypeId().isNull()) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
      if (scalar && !allowNulls) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
      return;
    }

    DataTypeValidationCache activeCache = state != null ? state.cache : cache;
    DataType valueDataType = activeCache.resolveExtensionObjectDataType(xo);

    if (valueDataType == null) {
      StructureValidationState missState =
          state != null ? state : new StructureValidationState(activeCache, refreshedTree);
      valueDataType = resolveStructureDataTypeOnMiss(server, missState, expectedDataTypeId, xo);
      activeCache = missState.cache;
    }

    // OPC 10000-3 §5.8.3: concrete values can never be of an abstract DataType.
    if (valueDataType == null || Boolean.TRUE.equals(valueDataType.isAbstract())) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    // OPC 10000-4 §5.11.4.2: the written value's DataType must be the same type or a subtype of
    // the Attribute's DataType.
    DataTypeTree tree = activeCache.dataTypeTree;
    NodeId valueDataTypeId = valueDataType.getNodeId();
    if (!valueDataTypeId.equals(expectedDataTypeId)
        && !tree.isSubtypeOf(valueDataTypeId, expectedDataTypeId)) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    UaStructuredType decoded = decodeExtensionObjectIfSupported(server, xo);

    if (decoded != null && tree.isSubtypeOf(valueDataTypeId, NodeIds.OptionSet)) {
      validateOptionSet(server, activeCache, valueDataTypeId, decoded);
    }
  }

  /**
   * Resolve a structure {@link DataType} when {@link DataTypeValidationCache}'s default encoding
   * maps miss: consults format-specific registered mappings in the server's DataTypeManagers, live
   * {@link StructureDefinition#getDefaultEncodingId()}, and AddressSpace encoding Objects
   * (including alternate encodings with custom BrowseNames) or late-registered DataType nodes.
   */
  private static @Nullable DataType resolveStructureDataTypeOnMiss(
      OpcUaServer server,
      StructureValidationState state,
      NodeId expectedDataTypeId,
      ExtensionObject xo) {

    NodeId managerDataTypeId = resolveDataTypeIdFromManagers(server, xo);
    if (managerDataTypeId != null) {
      DataType candidate = lookupStructureDataType(server, state, managerDataTypeId);
      if (candidate != null) {
        return candidate;
      }
    }

    if (xo instanceof ExtensionObject.Binary) {
      DataType expected = state.cache.dataTypeTree.getDataType(expectedDataTypeId);
      if (expected != null
          && expected.getDataTypeDefinition() instanceof StructureDefinition sd
          && xo.getEncodingOrTypeId().equals(sd.getDefaultEncodingId())) {
        return expected;
      }
    }

    return resolveFromAddressSpace(server, state, xo);
  }

  private static @Nullable NodeId resolveDataTypeIdFromManagers(
      OpcUaServer server, ExtensionObject xo) {

    NodeId id = resolveDataTypeIdFromManager(server.getStaticDataTypeManager(), xo);
    if (id != null) {
      return id;
    }
    return resolveDataTypeIdFromManager(server.getDynamicDataTypeManager(), xo);
  }

  private static @Nullable NodeId resolveDataTypeIdFromManager(
      @Nullable DataTypeManager manager, ExtensionObject xo) {

    if (manager == null) {
      return null;
    }

    NodeId id = xo.getEncodingOrTypeId();
    NodeId dataTypeId = manager.getDataTypeId(id);
    if (dataTypeId == null) {
      return null;
    }

    if (xo instanceof ExtensionObject.Binary) {
      return id.equals(manager.getBinaryEncodingId(dataTypeId)) ? dataTypeId : null;
    } else if (xo instanceof ExtensionObject.Xml) {
      return (id.equals(manager.getXmlEncodingId(dataTypeId)) || id.equals(dataTypeId))
          ? dataTypeId
          : null;
    } else if (xo instanceof ExtensionObject.Json) {
      return (id.equals(manager.getJsonEncodingId(dataTypeId)) || id.equals(dataTypeId))
          ? dataTypeId
          : null;
    }

    return null;
  }

  private static boolean isRegisteredForDifferentFormat(OpcUaServer server, ExtensionObject xo) {
    return isRegisteredForDifferentFormat(server.getStaticDataTypeManager(), xo)
        || isRegisteredForDifferentFormat(server.getDynamicDataTypeManager(), xo);
  }

  private static boolean isRegisteredForDifferentFormat(
      @Nullable DataTypeManager manager, ExtensionObject xo) {

    if (manager == null) {
      return false;
    }

    NodeId id = xo.getEncodingOrTypeId();
    NodeId dataTypeId = manager.getDataTypeId(id);
    if (dataTypeId == null) {
      return false;
    }

    if (xo instanceof ExtensionObject.Binary) {
      return !id.equals(manager.getBinaryEncodingId(dataTypeId));
    } else if (xo instanceof ExtensionObject.Xml) {
      return !id.equals(manager.getXmlEncodingId(dataTypeId)) && !id.equals(dataTypeId);
    } else if (xo instanceof ExtensionObject.Json) {
      return !id.equals(manager.getJsonEncodingId(dataTypeId)) && !id.equals(dataTypeId);
    }

    return false;
  }

  private static @Nullable DataType resolveFromAddressSpace(
      OpcUaServer server, StructureValidationState state, ExtensionObject xo) {

    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
    if (addressSpaceManager == null) {
      return null;
    }

    NodeId id = xo.getEncodingOrTypeId();
    UaNode node = addressSpaceManager.getManagedNode(id).orElse(null);
    if (node == null) {
      return null;
    }

    if (node instanceof UaDataTypeNode) {
      if (xo instanceof ExtensionObject.Binary) {
        return null;
      }
      return lookupStructureDataType(server, state, id);
    }

    if (node.getNodeClass() != NodeClass.Object) {
      return null;
    }

    if (isWrongStandardEncodingName(node.getBrowseName(), xo)
        || isRegisteredForDifferentFormat(server, xo)) {
      return null;
    }

    for (Reference reference :
        addressSpaceManager.getManagedReferences(
            id, r -> r.isInverse() && NodeIds.HasEncoding.equals(r.getReferenceTypeId()))) {
      NodeId targetDataTypeId =
          reference.getTargetNodeId().toNodeId(server.getNamespaceTable()).orElse(null);
      if (targetDataTypeId == null) {
        continue;
      }

      DataType candidate = lookupStructureDataType(server, state, targetDataTypeId);
      if (candidate != null) {
        return candidate;
      }
    }

    return null;
  }

  private static boolean isWrongStandardEncodingName(QualifiedName browseName, ExtensionObject xo) {
    if (xo instanceof ExtensionObject.Binary) {
      return DataTypeEncoding.XML_ENCODING_NAME.equals(browseName)
          || DataTypeEncoding.JSON_ENCODING_NAME.equals(browseName);
    } else if (xo instanceof ExtensionObject.Xml) {
      return DataTypeEncoding.BINARY_ENCODING_NAME.equals(browseName)
          || DataTypeEncoding.JSON_ENCODING_NAME.equals(browseName);
    } else if (xo instanceof ExtensionObject.Json) {
      return DataTypeEncoding.BINARY_ENCODING_NAME.equals(browseName)
          || DataTypeEncoding.XML_ENCODING_NAME.equals(browseName);
    }
    return false;
  }

  private static @Nullable DataType lookupStructureDataType(
      OpcUaServer server, StructureValidationState state, NodeId dataTypeId) {

    DataTypeTree tree = state.cache.dataTypeTree;
    DataType candidate = tree.getDataType(dataTypeId);

    if (candidate == null && !state.refreshedTree) {
      AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
      if (addressSpaceManager != null
          && addressSpaceManager.getManagedNode(dataTypeId).orElse(null)
              instanceof UaDataTypeNode) {
        state.cache = refreshValidationCache(server);
        state.refreshedTree = true;
        tree = state.cache.dataTypeTree;
        candidate = tree.getDataType(dataTypeId);
      }
    }

    return (candidate != null && tree.isStructType(candidate.getNodeId())) ? candidate : null;
  }

  private static @Nullable UaStructuredType decodeExtensionObjectIfSupported(
      OpcUaServer server, ExtensionObject xo) throws UaException {

    DataTypeEncoding encoding;
    if (xo instanceof ExtensionObject.Binary) {
      encoding = OpcUaDefaultBinaryEncoding.getInstance();
    } else if (xo instanceof ExtensionObject.Xml) {
      EncodingManager encodingManager = server.getEncodingManager();
      encoding =
          encodingManager != null
              ? encodingManager.getEncoding(DataTypeEncoding.XML_ENCODING_NAME)
              : null;
      if (encoding == null) {
        throw new UaException(StatusCodes.Bad_DataEncodingUnsupported);
      }
    } else if (xo instanceof ExtensionObject.Json) {
      EncodingManager encodingManager = server.getEncodingManager();
      encoding =
          encodingManager != null
              ? encodingManager.getEncoding(DataTypeEncoding.JSON_ENCODING_NAME)
              : null;
      if (encoding == null) {
        throw new UaException(StatusCodes.Bad_DataEncodingUnsupported);
      }
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    EncodingContext encodingContext = findEncodingContext(server, xo.getEncodingOrTypeId());
    if (encodingContext == null) {
      return null;
    }

    try {
      // Decode through DataTypeEncoding directly instead of ExtensionObject.decode(...) so
      // validation does not populate ExtensionObject's context-independent decoded cache with a
      // Java representation from a different DataTypeManager than application code will later use.
      UaStructuredType decoded = encoding.decode(encodingContext, xo);
      if (decoded == null) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
      return decoded;
    } catch (UaSerializationException e) {
      throw new UaException(StatusCodes.Bad_TypeMismatch, e);
    }
  }

  private static @Nullable EncodingContext findEncodingContext(OpcUaServer server, NodeId id) {
    DataTypeManager staticManager = server.getStaticDataTypeManager();
    if (staticManager != null && staticManager.getCodec(id) != null) {
      return server.getStaticEncodingContext();
    }

    DataTypeManager dynamicManager = server.getDynamicDataTypeManager();
    if (dynamicManager != null && dynamicManager.getCodec(id) != null) {
      return server.getDynamicEncodingContext();
    }

    return null;
  }

  /**
   * Validate a decoded structured {@link OptionSet} value against OPC 10000-3 §8.40 Table 32:
   * {@code ValidBits} must match the length of {@code Value}, and any bit set to 1 in {@code
   * ValidBits} must be defined on the OptionSet DataType.
   */
  private static void validateOptionSet(
      OpcUaServer server,
      DataTypeValidationCache cache,
      NodeId optionSetDataTypeId,
      UaStructuredType decoded)
      throws UaException {

    ByteString optionValue;
    ByteString validBits;
    if (decoded instanceof DynamicOptionSetType dynamicOptionSet) {
      optionValue = dynamicOptionSet.getValue();
      validBits = dynamicOptionSet.getValidBits();
    } else if (decoded instanceof OptionSet optionSet) {
      optionValue = optionSet.getValue();
      validBits = optionSet.getValidBits();
    } else {
      return;
    }

    int valueLength = optionValue != null ? optionValue.length() : 0;
    int validBitsLength = validBits != null ? validBits.length() : 0;
    if (valueLength != validBitsLength) {
      throw new UaException(StatusCodes.Bad_OutOfRange);
    }

    if (validBits == null || validBits.isNullOrEmpty()) {
      return;
    }

    if (!cache.areValidOptionSetBits(server, optionSetDataTypeId, validBits.bytesOrEmpty())) {
      throw new UaException(StatusCodes.Bad_OutOfRange);
    }
  }

  private static void validateEnumerationContent(
      OpcUaServer server,
      DataTypeValidationCache cache,
      NodeId expectedDataTypeId,
      @Nullable Object value)
      throws UaException {

    if (value == null) {
      return;
    }

    if (value instanceof Integer i) {
      if (!cache.isValidEnumValue(server, expectedDataTypeId, i)) {
        throw new UaException(StatusCodes.Bad_OutOfRange);
      }
      return;
    }

    Object elements = (value instanceof Matrix matrix) ? matrix.getElements() : value;
    if (elements == null) {
      return;
    }

    if (elements instanceof Integer[] ints && ints.length == 1) {
      Integer single = ints[0];
      if (single == null) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
      if (!cache.isValidEnumValue(server, expectedDataTypeId, single)) {
        throw new UaException(StatusCodes.Bad_OutOfRange);
      }
      return;
    } else if (elements instanceof int[] ints && ints.length == 1) {
      if (!cache.isValidEnumValue(server, expectedDataTypeId, ints[0])) {
        throw new UaException(StatusCodes.Bad_OutOfRange);
      }
      return;
    }

    DataTypeValidationCache.IntValueSet validValues =
        cache.getEnumValues(server, expectedDataTypeId);
    if (validValues == null) {
      return;
    }

    validateEnumerationArray(validValues, elements);
  }

  private static void validateEnumerationArray(
      DataTypeValidationCache.IntValueSet validValues, Object array) throws UaException {

    if (array instanceof Integer[] ints) {
      for (Integer i : ints) {
        if (i == null) {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }
        if (!validValues.contains(i)) {
          throw new UaException(StatusCodes.Bad_OutOfRange);
        }
      }
    } else if (array instanceof int[] ints) {
      for (int i : ints) {
        if (!validValues.contains(i)) {
          throw new UaException(StatusCodes.Bad_OutOfRange);
        }
      }
    } else if (array instanceof Object[] objects) {
      for (Object element : objects) {
        if (element == null) {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        } else if (element instanceof Integer i) {
          if (!validValues.contains(i)) {
            throw new UaException(StatusCodes.Bad_OutOfRange);
          }
        } else if (element.getClass().isArray()) {
          validateEnumerationArray(validValues, element);
        } else {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }
      }
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static DataTypeValidationCache getValidationCache(OpcUaServer server) {
    DataTypeValidationCache cache = server.getDataTypeValidationCache();
    return cache != null ? cache : new DataTypeValidationCache(server.getDataTypeTree());
  }

  private static DataTypeValidationCache refreshValidationCache(OpcUaServer server) {
    DataTypeTree refreshed = server.updateDataTypeTree();
    DataTypeValidationCache cache = server.getDataTypeValidationCache();
    return (cache != null && cache.dataTypeTree == refreshed)
        ? cache
        : new DataTypeValidationCache(refreshed);
  }

  private static final class StructureValidationState {
    DataTypeValidationCache cache;
    boolean refreshedTree;

    StructureValidationState(DataTypeValidationCache cache, boolean refreshedTree) {
      this.cache = cache;
      this.refreshedTree = refreshedTree;
    }
  }

  /**
   * Check a written value against the declared ValueRank and ArrayDimensions of a Variable or
   * VariableType.
   *
   * @param valueRank the declared ValueRank.
   * @param arrayDimensions the declared ArrayDimensions, which are maxima.
   * @param value the value to check.
   * @return {@code value}, or the equivalent value to store in its place.
   * @throws UaException if the value does not match the declared shape.
   */
  private static DataValue validateArrayType(
      Integer valueRank, UInteger[] arrayDimensions, DataValue value) throws UaException {

    Variant variant = value.value();

    Object o = variant.value();
    if (o == null) return value;

    if (o instanceof Matrix matrix) {
      o = matrix.nestedArrayValue();
    }

    boolean valueIsArray = o.getClass().isArray();

    switch (valueRank) {
      case ValueRanks.ScalarOrOneDimension:
        if (valueIsArray) {
          int[] valueDimensions = ArrayUtil.getDimensions(o);

          if (valueDimensions.length > 1) {
            throw new UaException(StatusCodes.Bad_TypeMismatch);
          }
        }
        break;

      case ValueRanks.Any:
        break;

      case ValueRanks.Scalar:
        if (valueIsArray) {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }
        break;

      case ValueRanks.OneOrMoreDimensions:
        if (!valueIsArray) {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }
        break;

      case ValueRanks.OneDimension:
      default:
        // Part 3 defines no ValueRank below -3, so no value matches one.
        if (valueRank < 1 || !valueIsArray) {
          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }

        if (valueRank == ValueRanks.OneDimension && !o.getClass().getComponentType().isArray()) {
          if (arrayDimensions != null && arrayDimensions.length > 0) {
            if (arrayDimensions.length != 1) {
              throw new UaException(StatusCodes.Bad_TypeMismatch);
            }
            int maxDim = arrayDimensions[0].intValue();
            if (maxDim > 0 && Array.getLength(o) > maxDim) {
              throw new UaException(StatusCodes.Bad_TypeMismatch);
            }
          }
          break;
        }

        int[] valueDimensions = ArrayUtil.getDimensions(o);

        if (valueDimensions.length != valueRank) {
          // OPC 10000-6, 5.2.2.16 and 5.3.1.17 carry an empty Matrix as an empty array with no
          // ArrayDimensions, so an empty value arrives with no rank of its own. Accept it and
          // store the Matrix the declared rank calls for, with a zero length in every dimension.
          // The declared maxima are not checked: an empty value has no element to exceed them.
          if (valueDimensions.length == 1 && valueDimensions[0] == 0) {
            return new DataValue(
                new Variant(new Matrix(o, new int[valueRank])),
                value.statusCode(),
                value.sourceTime(),
                value.serverTime());
          }

          throw new UaException(StatusCodes.Bad_TypeMismatch);
        }

        if (arrayDimensions != null && arrayDimensions.length > 0) {
          if (arrayDimensions.length != valueDimensions.length) {
            throw new UaException(StatusCodes.Bad_TypeMismatch);
          }

          for (int i = 0; i < arrayDimensions.length; i++) {
            int maxDim = arrayDimensions[i].intValue();
            if (maxDim > 0 && valueDimensions[i] > maxDim) {
              throw new UaException(StatusCodes.Bad_TypeMismatch);
            }
          }
        }
        break;
    }

    return value;
  }
}
