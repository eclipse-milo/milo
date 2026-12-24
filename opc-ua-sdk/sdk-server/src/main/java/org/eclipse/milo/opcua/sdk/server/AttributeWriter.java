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
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableTypeNode;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaServerNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableTypeNode;
import org.eclipse.milo.opcua.stack.core.*;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelExType;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.eclipse.milo.opcua.stack.core.types.structured.DataTypeDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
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
    Object rangeCurrentValue = null;

    if (hasIndexRange) {
      try {
        NumericRange range = NumericRange.parse(indexRange);

        Object currentValue = readCurrentValue(node, attributeId);
        rangeCurrentValue = currentValue;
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
    UShort sourcePicoseconds = value.sourcePicoseconds();
    DateTime serverTime = value.serverTime();
    UShort serverPicoseconds = value.serverPicoseconds();
    boolean missingSource = sourceTime == null || sourceTime.isNull();
    boolean missingServer = serverTime == null || serverTime.isNull();
    DateTime now = (missingSource || missingServer) ? DateTime.now() : null;

    value =
        new DataValue(
            updateVariant,
            value.statusCode(),
            missingSource ? now : sourceTime,
            missingSource ? null : sourcePicoseconds,
            missingServer ? now : serverTime,
            missingServer ? null : serverPicoseconds);

    if (attributeId == AttributeId.Value) {
      try {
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

        Object raw = value.value().value();
        OpcUaDataType builtin = dataTypeId != null ? OpcUaDataType.fromNodeId(dataTypeId) : null;
        // Fast path for non-Structure, non-Variant built-in types: skip DataTypeTree and content
        // checks when the backing class matches directly.
        boolean directBuiltin =
            raw != null
                && builtin != null
                && builtin != OpcUaDataType.ExtensionObject
                && builtin != OpcUaDataType.Variant
                && elementClassOf(raw) == builtin.getBackingClass();

        OpcUaServer server = null;
        boolean allowNulls = false;
        if (dataTypeId != null && !directBuiltin) {
          if (!hasIndexRange
              && node instanceof UaVariableNode variableNode
              && (raw == null || (raw instanceof ExtensionObject xo && xo.isNull()))) {
            Boolean b = variableNode.getAllowNulls();
            allowNulls = b != null && b;
          }

          server = node.getNodeContext().getServer();
          value = validateDataType(server, dataTypeId, value, allowNulls);
        }

        value = validateArrayType(valueRank, arrayDimensions, value);

        if (dataTypeId != null && !directBuiltin) {
          if (!hasIndexRange && raw instanceof ExtensionObject xo && xo.isNull() && !allowNulls) {
            throw new UaException(StatusCodes.Bad_TypeMismatch);
          }

          // For indexed writes, validate only the elements supplied by the write (Part 4
          // §5.11.4.2).
          ValueContentValidator.validate(
              server, dataTypeId, hasIndexRange ? suppliedContent : value.value().value());

          if (isOptionSet(server, dataTypeId)) {
            // OPC 10000-3 §8.40: an OptionSet Write changes only the bits its ValidBits select.
            Object current =
                hasIndexRange ? rangeCurrentValue : readCurrentValue(node, attributeId);
            Object merged =
                OptionSetMerger.merge(server, dataTypeId, value.value().value(), current);

            value =
                new DataValue(
                    new Variant(merged),
                    value.statusCode(),
                    value.sourceTime(),
                    value.sourcePicoseconds(),
                    value.serverTime(),
                    value.serverPicoseconds());
          }
        }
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

  private static @Nullable Object readCurrentValue(UaServerNode node, AttributeId attributeId) {
    Object currentValue = node.getAttribute(AccessContext.INTERNAL, attributeId);

    return currentValue instanceof DataValue dataValue ? dataValue.value().value() : currentValue;
  }

  private static boolean isOptionSet(OpcUaServer server, NodeId dataTypeId) {
    return dataTypeId.equals(NodeIds.OptionSet)
        || server.getDataTypeTree().isSubtypeOf(dataTypeId, NodeIds.OptionSet);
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

  private static boolean isManagedDataTypeNode(OpcUaServer server, NodeId dataTypeId) {
    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();

    return addressSpaceManager != null
        && addressSpaceManager.getManagedNode(dataTypeId).orElse(null) instanceof UaDataTypeNode;
  }

  private static DataValue validateDataType(
      OpcUaServer server, NodeId dataType, DataValue value, boolean allowNulls) throws UaException {

    Variant variant = value.value();

    Object o = variant.value();
    if (o == null) {
      if (allowNulls) {
        return value;
      } else {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
    }

    Class<?> valueClass = elementClassOf(o);

    DataTypeTree dataTypeTree = server.getDataTypeTree();

    if (!dataTypeTree.containsType(dataType)) {
      // A rebuilt tree can only gain a DataType Node that a NodeManager holds.
      if (isManagedDataTypeNode(server, dataType)) {
        dataTypeTree = server.updateDataTypeTree();
      }

      if (!dataTypeTree.containsType(dataType)) {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
    }

    Class<?> expectedClass = dataTypeTree.getBackingClass(dataType);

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
            value.sourcePicoseconds(),
            value.serverTime(),
            value.serverPicoseconds());
      } else if (expectedClass == Variant.class) {
        // Allow writing anything to a Variant
        return value;
      } else {
        throw new UaException(StatusCodes.Bad_TypeMismatch);
      }
    }

    return value;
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
                value.sourcePicoseconds(),
                value.serverTime(),
                value.serverPicoseconds());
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
