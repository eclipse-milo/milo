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
import java.util.ArrayDeque;
import java.util.Arrays;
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
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;
import org.eclipse.milo.opcua.stack.core.types.structured.OptionSet;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition;
import org.eclipse.milo.opcua.stack.core.util.ArrayUtil;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AttributeWriter {

  private static final Logger LOGGER = LoggerFactory.getLogger(AttributeWriter.class);
  private static final Consumer<Diagnostic> NOOP_DIAGNOSTIC = diagnostic -> {};
  private static final QualifiedName ENUM_VALUES_NAME = new QualifiedName(0, "EnumValues");
  private static final QualifiedName ENUM_STRINGS_NAME = new QualifiedName(0, "EnumStrings");
  private static final QualifiedName OPTION_SET_VALUES_NAME =
      new QualifiedName(0, "OptionSetValues");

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
    DataTypeTree dataTypeTree = server.getDataTypeTree();
    boolean refreshedTree = false;

    if (!dataTypeTree.containsType(dataTypeId)) {
      dataTypeTree = server.updateDataTypeTree();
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
          server, dataTypeTree, refreshedTree, dataTypeId, contentToValidate, allowNulls);
    } else if (expectedClass == Integer.class && dataTypeTree.isEnumType(dataTypeId)) {
      validateEnumerationContent(server, dataTypeTree, dataTypeId, contentToValidate);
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
      DataTypeTree dataTypeTree,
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
          server, dataTypeTree, refreshedTree, expectedDataTypeId, xo, true, allowNulls, null);
      return;
    }

    Object elements = (value instanceof Matrix matrix) ? matrix.getElements() : value;
    if (elements == null) {
      return;
    }

    var state = new StructureValidationState(dataTypeTree, refreshedTree);
    validateExtensionObjectArray(server, state, expectedDataTypeId, elements);
  }

  private static void validateExtensionObjectArray(
      OpcUaServer server, StructureValidationState state, NodeId expectedDataTypeId, Object array)
      throws UaException {

    if (array instanceof ExtensionObject[] xos) {
      for (ExtensionObject xo : xos) {
        validateExtensionObject(
            server,
            state.dataTypeTree,
            state.refreshedTree,
            expectedDataTypeId,
            xo,
            false,
            false,
            state);
      }
    } else if (array instanceof Object[] objects) {
      for (Object element : objects) {
        if (element == null) {
          continue;
        } else if (element instanceof ExtensionObject xo) {
          validateExtensionObject(
              server,
              state.dataTypeTree,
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
      DataTypeTree dataTypeTree,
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

    NodeId id = xo.getEncodingOrTypeId();
    if (id.isNull()) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    StructureValidationState activeState =
        state != null ? state : new StructureValidationState(dataTypeTree, refreshedTree);

    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
    UaNode encodingOrTypeNode =
        addressSpaceManager != null ? addressSpaceManager.getManagedNode(id).orElse(null) : null;

    DataTypeEncoding customProvider = findCustomEncodingProvider(server, encodingOrTypeNode);

    if (isWrongContainerFormat(
        server, activeState.dataTypeTree, encodingOrTypeNode, xo, customProvider != null)) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    DataTypeEncoding encoding =
        customProvider != null ? customProvider : resolveStandardEncoding(server, xo);

    EncodingContext encodingContext =
        findEncodingContext(server, id, encodingOrTypeNode, customProvider != null);

    UaStructuredType decoded = null;
    DataType valueDataType;

    if (encodingContext != null) {
      // Decode a fresh wrapper through ExtensionObject's guarded decode path so recursion depth
      // limits match application decode while leaving the stored ExtensionObject's cache untouched.
      try {
        decoded = copyForValidation(xo).decode(encodingContext, encoding);
      } catch (UaSerializationException e) {
        throw new UaException(StatusCodes.Bad_TypeMismatch, e);
      }

      if (decoded == null) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }

      NodeId decodedTypeId = toNodeIdOrNull(decoded.getTypeId(), server.getNamespaceTable());
      if (decodedTypeId == null
          || (customProvider == null && isWrongDecodedFormat(server, decoded, decodedTypeId, xo))) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }

      valueDataType = lookupStructureDataType(server, activeState, decodedTypeId);
    } else {
      valueDataType =
          resolveOpaqueStructureDataType(
              server, activeState, expectedDataTypeId, encodingOrTypeNode, xo);
    }

    // OPC 10000-3 §5.8.3: concrete values can never be of an abstract DataType.
    if (valueDataType == null || Boolean.TRUE.equals(valueDataType.isAbstract())) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    // OPC 10000-4 §5.11.4.2: the written value's DataType must be the same type or a subtype of
    // the Attribute's DataType.
    DataTypeTree tree = activeState.dataTypeTree;
    NodeId valueDataTypeId = valueDataType.getNodeId();
    if (!valueDataTypeId.equals(expectedDataTypeId)
        && !tree.isSubtypeOf(valueDataTypeId, expectedDataTypeId)) {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }

    if (decoded != null && tree.isSubtypeOf(valueDataTypeId, NodeIds.OptionSet)) {
      validateOptionSet(server, tree, valueDataTypeId, decoded);
    }
  }

  private static @Nullable DataTypeEncoding findCustomEncodingProvider(
      OpcUaServer server, @Nullable UaNode encodingOrTypeNode) {

    if (encodingOrTypeNode == null || encodingOrTypeNode.getNodeClass() != NodeClass.Object) {
      return null;
    }

    QualifiedName browseName = encodingOrTypeNode.getBrowseName();
    if (DataTypeEncoding.BINARY_ENCODING_NAME.equals(browseName)
        || DataTypeEncoding.XML_ENCODING_NAME.equals(browseName)
        || DataTypeEncoding.JSON_ENCODING_NAME.equals(browseName)) {
      return null;
    }

    EncodingManager encodingManager = server.getEncodingManager();
    return encodingManager != null ? encodingManager.getEncoding(browseName) : null;
  }

  private static boolean isWrongContainerFormat(
      OpcUaServer server,
      DataTypeTree tree,
      @Nullable UaNode encodingOrTypeNode,
      ExtensionObject xo,
      boolean hasCustomProvider) {

    NodeId id = xo.getEncodingOrTypeId();

    // OPC 10000-6 §5.2.2.15: Binary ExtensionObjects carry an encoding NodeId, not a DataType id.
    if (xo instanceof ExtensionObject.Binary
        && (encodingOrTypeNode instanceof UaDataTypeNode || tree.containsType(id))) {
      return true;
    }

    if (encodingOrTypeNode != null && encodingOrTypeNode.getNodeClass() == NodeClass.Object) {
      QualifiedName browseName = encodingOrTypeNode.getBrowseName();
      if (DataTypeEncoding.BINARY_ENCODING_NAME.equals(browseName)) {
        return !(xo instanceof ExtensionObject.Binary);
      } else if (DataTypeEncoding.XML_ENCODING_NAME.equals(browseName)) {
        return !(xo instanceof ExtensionObject.Xml);
      } else if (DataTypeEncoding.JSON_ENCODING_NAME.equals(browseName)) {
        return !(xo instanceof ExtensionObject.Json);
      }
    }

    return !hasCustomProvider && isRegisteredForDifferentFormat(server, xo);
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

  private static boolean isWrongDecodedFormat(
      OpcUaServer server, UaStructuredType decoded, NodeId decodedTypeId, ExtensionObject xo) {

    NodeId id = xo.getEncodingOrTypeId();
    NamespaceTable namespaceTable = server.getNamespaceTable();

    if (xo instanceof ExtensionObject.Binary) {
      NodeId binaryId = toNodeIdOrNull(decoded.getBinaryEncodingId(), namespaceTable);
      if (id.equals(binaryId)) {
        return false;
      }
      NodeId xmlId = toNodeIdOrNull(decoded.getXmlEncodingId(), namespaceTable);
      NodeId jsonId = toNodeIdOrNull(decoded.getJsonEncodingId(), namespaceTable);
      return id.equals(decodedTypeId) || id.equals(xmlId) || id.equals(jsonId);
    } else if (xo instanceof ExtensionObject.Xml) {
      NodeId xmlId = toNodeIdOrNull(decoded.getXmlEncodingId(), namespaceTable);
      if (id.equals(xmlId) || id.equals(decodedTypeId)) {
        return false;
      }
      NodeId binaryId = toNodeIdOrNull(decoded.getBinaryEncodingId(), namespaceTable);
      NodeId jsonId = toNodeIdOrNull(decoded.getJsonEncodingId(), namespaceTable);
      return id.equals(binaryId) || id.equals(jsonId);
    } else if (xo instanceof ExtensionObject.Json) {
      NodeId jsonId = toNodeIdOrNull(decoded.getJsonEncodingId(), namespaceTable);
      if (id.equals(jsonId) || id.equals(decodedTypeId)) {
        return false;
      }
      NodeId binaryId = toNodeIdOrNull(decoded.getBinaryEncodingId(), namespaceTable);
      NodeId xmlId = toNodeIdOrNull(decoded.getXmlEncodingId(), namespaceTable);
      return id.equals(binaryId) || id.equals(xmlId);
    }

    return true;
  }

  private static DataTypeEncoding resolveStandardEncoding(OpcUaServer server, ExtensionObject xo)
      throws UaException {

    if (xo instanceof ExtensionObject.Binary) {
      return OpcUaDefaultBinaryEncoding.getInstance();
    } else if (xo instanceof ExtensionObject.Xml) {
      EncodingManager encodingManager = server.getEncodingManager();
      DataTypeEncoding encoding =
          encodingManager != null
              ? encodingManager.getEncoding(DataTypeEncoding.XML_ENCODING_NAME)
              : null;
      if (encoding == null) {
        throw new UaException(StatusCodes.Bad_DataEncodingUnsupported);
      }
      return encoding;
    } else if (xo instanceof ExtensionObject.Json) {
      EncodingManager encodingManager = server.getEncodingManager();
      DataTypeEncoding encoding =
          encodingManager != null
              ? encodingManager.getEncoding(DataTypeEncoding.JSON_ENCODING_NAME)
              : null;
      if (encoding == null) {
        throw new UaException(StatusCodes.Bad_DataEncodingUnsupported);
      }
      return encoding;
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static @Nullable EncodingContext findEncodingContext(
      OpcUaServer server,
      NodeId id,
      @Nullable UaNode encodingOrTypeNode,
      boolean hasCustomProvider) {

    DataTypeManager staticManager = server.getStaticDataTypeManager();
    if (staticManager != null && staticManager.getCodec(id) != null) {
      return server.getStaticEncodingContext();
    }

    DataTypeManager dynamicManager = server.getDynamicDataTypeManager();
    if (dynamicManager != null && dynamicManager.getCodec(id) != null) {
      return server.getDynamicEncodingContext();
    }

    if (!hasCustomProvider) {
      return null;
    }

    // A custom DataTypeEncoding provider may look up codecs by DataType NodeId or decode directly.
    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
    if (addressSpaceManager != null && encodingOrTypeNode != null) {
      for (Reference reference :
          addressSpaceManager.getManagedReferences(
              id, r -> r.isInverse() && NodeIds.HasEncoding.equals(r.getReferenceTypeId()))) {
        NodeId targetDataTypeId =
            toNodeIdOrNull(reference.getTargetNodeId(), server.getNamespaceTable());
        if (targetDataTypeId != null) {
          if (staticManager != null && staticManager.getCodec(targetDataTypeId) != null) {
            return server.getStaticEncodingContext();
          }
          if (dynamicManager != null && dynamicManager.getCodec(targetDataTypeId) != null) {
            return server.getDynamicEncodingContext();
          }
        }
      }
    }

    return server.getStaticEncodingContext();
  }

  private static @Nullable DataType resolveOpaqueStructureDataType(
      OpcUaServer server,
      StructureValidationState state,
      NodeId expectedDataTypeId,
      @Nullable UaNode encodingOrTypeNode,
      ExtensionObject xo) {

    NodeId id = xo.getEncodingOrTypeId();

    if (encodingOrTypeNode instanceof UaDataTypeNode) {
      return lookupStructureDataType(server, state, id);
    }

    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
    if (addressSpaceManager != null
        && encodingOrTypeNode != null
        && encodingOrTypeNode.getNodeClass() == NodeClass.Object) {
      for (Reference reference :
          addressSpaceManager.getManagedReferences(
              id, r -> r.isInverse() && NodeIds.HasEncoding.equals(r.getReferenceTypeId()))) {
        NodeId targetDataTypeId =
            toNodeIdOrNull(reference.getTargetNodeId(), server.getNamespaceTable());
        if (targetDataTypeId == null) {
          continue;
        }

        DataType candidate = lookupStructureDataType(server, state, targetDataTypeId);
        if (candidate != null) {
          return candidate;
        }
      }
    }

    // OPC 10000-3 §8.48 Table 33: for opaque Binary structures without a managed encoding Object,
    // check live StructureDefinition.defaultEncodingId across expectedDataTypeId and its subtypes.
    if (xo instanceof ExtensionObject.Binary) {
      return findByLiveStructureDefinitionEncodingId(state.dataTypeTree, expectedDataTypeId, id);
    }

    return null;
  }

  private static @Nullable DataType findByLiveStructureDefinitionEncodingId(
      DataTypeTree tree, NodeId expectedDataTypeId, NodeId encodingId) {

    Tree<DataType> root = tree.getTreeNode(expectedDataTypeId);
    if (root == null) {
      return null;
    }

    var stack = new ArrayDeque<Tree<DataType>>();
    stack.push(root);

    while (!stack.isEmpty()) {
      Tree<DataType> current = stack.pop();
      DataType dataType = current.getValue();
      if (!NodeIds.Structure.equals(dataType.getNodeId())
          && dataType.getDataTypeDefinition() instanceof StructureDefinition sd
          && encodingId.equals(sd.getDefaultEncodingId())) {
        return dataType;
      }
      for (Tree<DataType> child : current.getChildren()) {
        stack.push(child);
      }
    }

    return null;
  }

  private static @Nullable DataType lookupStructureDataType(
      OpcUaServer server, StructureValidationState state, NodeId dataTypeId) {

    DataTypeTree tree = state.dataTypeTree;
    DataType candidate = tree.getDataType(dataTypeId);

    if (candidate == null && !state.refreshedTree) {
      AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
      if (addressSpaceManager != null
          && addressSpaceManager.getManagedNode(dataTypeId).orElse(null)
              instanceof UaDataTypeNode) {
        tree = server.updateDataTypeTree();
        state.dataTypeTree = tree;
        state.refreshedTree = true;
        candidate = tree.getDataType(dataTypeId);
      }
    }

    return (candidate != null && tree.isStructType(candidate.getNodeId())) ? candidate : null;
  }

  private static ExtensionObject copyForValidation(ExtensionObject xo) {
    if (xo instanceof ExtensionObject.Binary binary) {
      return ExtensionObject.of(binary.getBody(), binary.getEncodingOrTypeId());
    } else if (xo instanceof ExtensionObject.Xml xml) {
      return ExtensionObject.of(xml.getBody(), xml.getEncodingOrTypeId());
    } else if (xo instanceof ExtensionObject.Json json) {
      return ExtensionObject.of(json.getBody(), json.getEncodingOrTypeId());
    } else {
      throw new IllegalStateException("unexpected ExtensionObject: " + xo.getClass().getName());
    }
  }

  private static @Nullable NodeId toNodeIdOrNull(
      @Nullable ExpandedNodeId expandedNodeId, @Nullable NamespaceTable namespaceTable) {

    if (expandedNodeId == null || expandedNodeId.isNull() || namespaceTable == null) {
      return null;
    }
    return expandedNodeId.toNodeId(namespaceTable).orElse(null);
  }

  /**
   * Validate a decoded structured {@link OptionSet} value against OPC 10000-3 §8.40 Table 32:
   * {@code ValidBits} must match the length of {@code Value}, and any bit set to 1 in {@code
   * ValidBits} must be defined on the OptionSet DataType.
   */
  private static void validateOptionSet(
      OpcUaServer server,
      DataTypeTree dataTypeTree,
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

    if (!areValidOptionSetBits(
        server, dataTypeTree, optionSetDataTypeId, validBits.bytesOrEmpty())) {
      throw new UaException(StatusCodes.Bad_OutOfRange);
    }
  }

  private static boolean areValidOptionSetBits(
      OpcUaServer server,
      DataTypeTree dataTypeTree,
      NodeId optionSetDataTypeId,
      byte[] validBitsBytes) {

    Tree<DataType> treeNode = dataTypeTree.getTreeNode(optionSetDataTypeId);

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

  private static void validateEnumerationContent(
      OpcUaServer server,
      DataTypeTree dataTypeTree,
      NodeId expectedDataTypeId,
      @Nullable Object value)
      throws UaException {

    if (value == null) {
      return;
    }

    if (value instanceof Integer i) {
      if (!isValidEnumValue(server, dataTypeTree, expectedDataTypeId, i)) {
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
      if (!isValidEnumValue(server, dataTypeTree, expectedDataTypeId, single)) {
        throw new UaException(StatusCodes.Bad_OutOfRange);
      }
      return;
    } else if (elements instanceof int[] ints && ints.length == 1) {
      if (!isValidEnumValue(server, dataTypeTree, expectedDataTypeId, ints[0])) {
        throw new UaException(StatusCodes.Bad_OutOfRange);
      }
      return;
    }

    IntValueSet validValues = resolveEnumValues(server, dataTypeTree, expectedDataTypeId);
    if (validValues == null) {
      return;
    }

    validateEnumerationArray(validValues, elements);
  }

  private static boolean isValidEnumValue(
      OpcUaServer server, DataTypeTree dataTypeTree, NodeId dataTypeId, int value) {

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
            boolean anyDecoded = false;
            for (ExtensionObject xo : xos) {
              if (xo == null || xo.isNull()) {
                continue;
              }
              UaStructuredType struct = decodePropertyExtensionObject(server, xo);
              if (struct instanceof EnumValueType enumValue) {
                anyDecoded = true;
                if (enumValue.getValue() != null && enumValue.getValue() == value) {
                  return true;
                }
              }
            }
            if (anyDecoded) {
              return false;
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

  private static @Nullable IntValueSet resolveEnumValues(
      OpcUaServer server, DataTypeTree dataTypeTree, NodeId dataTypeId) {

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
            EnumValueType[] decoded = new EnumValueType[xos.length];
            int count = 0;
            for (ExtensionObject xo : xos) {
              if (xo == null || xo.isNull()) {
                continue;
              }
              UaStructuredType struct = decodePropertyExtensionObject(server, xo);
              if (struct instanceof EnumValueType enumValue) {
                decoded[count++] = enumValue;
              }
            }
            if (count > 0) {
              return IntValueSet.fromEnumValues(
                  count == decoded.length ? decoded : Arrays.copyOf(decoded, count));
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
      return copyForValidation(xo).decode(context, encoding);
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

  private static void validateEnumerationArray(IntValueSet validValues, Object array)
      throws UaException {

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

  private static final class StructureValidationState {
    DataTypeTree dataTypeTree;
    boolean refreshedTree;

    StructureValidationState(DataTypeTree dataTypeTree, boolean refreshedTree) {
      this.dataTypeTree = dataTypeTree;
      this.refreshedTree = refreshedTree;
    }
  }

  private static final class IntValueSet {
    private static final IntValueSet EMPTY = new IntValueSet(true, 1, 0, new int[0]);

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
