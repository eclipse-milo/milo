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

import static org.eclipse.milo.opcua.stack.core.util.ArrayUtil.transformArray;

import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.NumericRange;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.core.nodes.Node;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableTypeNode;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaServerNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.Diagnostic;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaDefaultBinaryEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition;
import org.eclipse.milo.opcua.stack.core.util.ArrayUtil;
import org.jspecify.annotations.Nullable;

public class AttributeReader {

  private static final Consumer<Diagnostic> NOOP_DIAGNOSTIC = diagnostic -> {};

  public static DataValue readAttribute(
      AccessContext context,
      UaServerNode node,
      UInteger attributeId,
      @Nullable TimestampsToReturn timestamps,
      @Nullable String indexRange,
      @Nullable QualifiedName encodingName) {

    return readAttribute(
        context, node, attributeId, timestamps, indexRange, encodingName, NOOP_DIAGNOSTIC);
  }

  public static DataValue readAttribute(
      AccessContext context,
      UaServerNode node,
      AttributeId attributeId,
      @Nullable TimestampsToReturn timestamps,
      @Nullable String indexRange,
      @Nullable QualifiedName encodingName) {

    return readAttribute(
        context, node, attributeId, timestamps, indexRange, encodingName, NOOP_DIAGNOSTIC);
  }

  /**
   * Read an attribute, passing the {@link Diagnostic} of any exception that fails the read to
   * {@code diagnostics}.
   */
  static DataValue readAttribute(
      AccessContext context,
      UaServerNode node,
      UInteger attributeId,
      @Nullable TimestampsToReturn timestamps,
      @Nullable String indexRange,
      @Nullable QualifiedName encodingName,
      Consumer<Diagnostic> diagnostics) {

    AttributeId aid = AttributeId.fromOrNull(attributeId);
    if (aid != null) {
      return readAttribute(context, node, aid, timestamps, indexRange, encodingName, diagnostics);
    } else {
      return new DataValue(StatusCodes.Bad_AttributeIdInvalid);
    }
  }

  /**
   * Read an attribute, passing the {@link Diagnostic} of any exception that fails the read to
   * {@code diagnostics}.
   */
  static DataValue readAttribute(
      AccessContext context,
      UaServerNode node,
      AttributeId attributeId,
      @Nullable TimestampsToReturn timestamps,
      @Nullable String indexRange,
      @Nullable QualifiedName encodingName,
      Consumer<Diagnostic> diagnostics) {

    if (!AttributeId.isValidForNodeClass(node.getNodeClass(), attributeId)) {
      return new DataValue(StatusCodes.Bad_AttributeIdInvalid);
    }

    Object value;
    try {
      value = node.readAttribute(context, attributeId);
    } catch (UaException e) {
      e.getDiagnostic().ifPresent(diagnostics);
      return new DataValue(e.getStatusCode());
    }

    if (attributeId == AttributeId.Value) {
      DataValue dv = (DataValue) value;
      boolean hasEncoding =
          encodingName != null && encodingName.isNotNull() && dv.value().isNotNull();
      boolean hasRange = indexRange != null && !indexRange.isEmpty();

      if (!hasEncoding && !hasRange) {
        return applyValueTimestamps(dv, timestamps);
      }

      DataValue.Builder dvb = dv.copy();

      if (hasEncoding) {
        final Object valueObject = dvb.value.value();

        Class<?> valueClazz = valueObject.getClass();

        if (valueClazz.isArray() && ArrayUtil.getType(valueObject) == ExtensionObject.class) {
          Object newValue =
              transformArray(
                  valueObject,
                  (ExtensionObject xo) -> transcode(node, xo, encodingName),
                  ExtensionObject.class);

          dvb.setValue(new Variant(newValue));
        } else if (ExtensionObject.class.isAssignableFrom(valueClazz)) {
          ExtensionObject xo = (ExtensionObject) valueObject;

          Object newValue = transcode(node, xo, encodingName);

          dvb.setValue(new Variant(newValue));
        }
      }

      if (hasRange) {
        try {
          NumericRange range = NumericRange.parse(indexRange);

          Object valueAtRange;
          if (dv.value().value() instanceof Matrix matrix) {
            // A null Matrix holds no data, like any other null value.
            Object array = matrix.isNull() ? null : matrix.nestedArrayValue();
            valueAtRange = NumericRange.readFromValueAtRange(array, range);
            if (ArrayUtil.getValueRank(valueAtRange) > 1) {
              valueAtRange = new Matrix(valueAtRange);
            }
          } else {
            valueAtRange = NumericRange.readFromValueAtRange(dv.value(), range);
          }

          return dvb.setValue(Variant.of(valueAtRange))
              .applyTimestamps(attributeId, timestamps)
              .build();
        } catch (UaException e) {
          e.getDiagnostic().ifPresent(diagnostics);
          return new DataValue(e.getStatusCode());
        }
      } else {
        return dvb.applyTimestamps(attributeId, timestamps).build();
      }
    } else {
      // These attributes are either structures/primitive types, and should not expose a
      // null value to clients, or they are optional attributes.
      // In either case a null value means that they are not implemented/supported for the
      // node, and we need to return Bad_AttributeIdInvalid.

      switch (attributeId) {
        case DataTypeDefinition:
          {
            if (value instanceof StructureDefinition definition) {
              NodeId defaultEncodingId = definition.getDefaultEncodingId();

              if (defaultEncodingId.isNull()) {
                DataType dataType =
                    node.getNodeContext()
                        .getServer()
                        .getDataTypeTree()
                        .getDataType(node.getNodeId());

                if (dataType != null && dataType.getBinaryEncodingId() != null) {
                  // Some day this should look up the encoding based on the
                  // session/transport, but right now we only support the default
                  // binary encoding.
                  value =
                      new StructureDefinition(
                          dataType.getBinaryEncodingId(),
                          definition.getBaseDataType(),
                          definition.getStructureType(),
                          definition.getFields());
                }
              }
            }
            if (value == null) {
              return new DataValue(StatusCodes.Bad_AttributeIdInvalid);
            }
            break;
          }

        case RolePermissions:
          if (value == null) {
            if (context.getSession().isPresent() && node instanceof UaNode) {
              // UaNode.readAttribute already evaluated the session-scoped WriteMask (returning an
              // empty RolePermissionType[0] array when writable or throwing on denial/failure), so
              // null here means RolePermissions is unsupported for this Session.
              return new DataValue(StatusCodes.Bad_AttributeIdInvalid);
            }

            try {
              if (isRolePermissionsWritable(context, node)) {
                // OPC 10000-3 §5.2.9: a Node that supports RolePermissions overrides exposes an
                // empty array when no override is configured rather than Bad_AttributeIdInvalid.
                value = new RolePermissionType[0];
              } else {
                return new DataValue(StatusCodes.Bad_AttributeIdInvalid);
              }
            } catch (UaException e) {
              e.getDiagnostic().ifPresent(diagnostics);
              return new DataValue(e.getStatusCode());
            }
          }
          // UaNode.readAttribute already sanitizes and authorizes Session-scoped reads of
          // RolePermissions and UserRolePermissions once; only sanitize here for sessionless or
          // custom UaServerNode implementations so wire encoding never dereferences malformed
          // entries.
          if ((context.getSession().isEmpty() || !(node instanceof UaNode))
              && value instanceof RolePermissionType[] rolePermissions) {
            value = sanitizeRolePermissions(rolePermissions);
          }
          break;

        case UserRolePermissions:
          if (value == null) {
            return new DataValue(StatusCodes.Bad_AttributeIdInvalid);
          }
          if ((context.getSession().isEmpty() || !(node instanceof UaNode))
              && value instanceof RolePermissionType[] rolePermissions) {
            value = sanitizeRolePermissions(rolePermissions);
          }
          break;

        case AccessRestrictions:
        case AccessLevelEx:
        case InverseName:
        case WriteMask:
        case UserWriteMask:
          if (value == null) {
            return new DataValue(StatusCodes.Bad_AttributeIdInvalid);
          }
          break;
      }

      if (indexRange != null && !indexRange.isEmpty()) {
        try {
          NumericRange range = NumericRange.parse(indexRange);

          value = NumericRange.readFromValueAtRange(value, range);
        } catch (UaException e) {
          e.getDiagnostic().ifPresent(diagnostics);
          return new DataValue(e.getStatusCode());
        }
      }

      boolean includeServer =
          timestamps == TimestampsToReturn.Server || timestamps == TimestampsToReturn.Both;

      return new DataValue(
          Variant.of(value),
          StatusCode.GOOD,
          null,
          null,
          includeServer ? DateTime.now() : null,
          null);
    }
  }

  private static DataValue applyValueTimestamps(
      DataValue dv, @Nullable TimestampsToReturn timestamps) {

    boolean includeSource =
        timestamps == TimestampsToReturn.Source || timestamps == TimestampsToReturn.Both;
    boolean includeServer =
        timestamps == TimestampsToReturn.Server || timestamps == TimestampsToReturn.Both;

    DateTime sourceTime = includeSource ? dv.sourceTime() : null;
    UShort sourcePicoseconds = includeSource ? dv.sourcePicoseconds() : null;

    DateTime serverTime;
    UShort serverPicoseconds;
    if (!includeServer) {
      serverTime = null;
      serverPicoseconds = null;
    } else if (dv.serverTime() == null) {
      serverTime = DateTime.now();
      serverPicoseconds = null;
    } else {
      serverTime = dv.serverTime();
      serverPicoseconds = dv.serverPicoseconds();
    }

    if (sourceTime == dv.sourceTime()
        && sourcePicoseconds == dv.sourcePicoseconds()
        && serverTime == dv.serverTime()
        && serverPicoseconds == dv.serverPicoseconds()) {
      return dv;
    }

    return new DataValue(
        dv.value(), dv.statusCode(), sourceTime, sourcePicoseconds, serverTime, serverPicoseconds);
  }

  private static boolean isRolePermissionsWritable(AccessContext context, UaServerNode node)
      throws UaException {

    Object writeMask;
    try {
      writeMask = node.readAttribute(context, AttributeId.WriteMask);
    } catch (UaException e) {
      if (e.getStatusCode().getValue() == StatusCodes.Bad_AttributeIdInvalid) {
        return false;
      }
      throw e;
    }

    if (writeMask == null) {
      return false;
    } else if (writeMask instanceof UInteger mask) {
      return WriteMask.isSet(mask, WriteMask.RolePermissions);
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private static RolePermissionType[] sanitizeRolePermissions(
      RolePermissionType[] rolePermissions) {

    return Stream.of(rolePermissions)
        .filter(AttributeReader::isValidRolePermission)
        .toArray(RolePermissionType[]::new);
  }

  private static boolean isValidRolePermission(@Nullable RolePermissionType rolePermission) {
    return rolePermission != null
        && rolePermission.getRoleId() != null
        && rolePermission.getPermissions() != null
        && rolePermission.getPermissions().getValue() != null;
  }

  private static ExtensionObject transcode(
      UaServerNode node, ExtensionObject xo, QualifiedName encodingName) {

    if (xo == null || xo.isNull()) {
      return xo;
    }

    if (encodingName == null || encodingName.isNull()) {
      // TODO default encoding should be derived from session/transport
      encodingName = OpcUaDefaultBinaryEncoding.ENCODING_NAME;
    }

    DataTypeEncoding newEncoding;
    if (OpcUaDefaultBinaryEncoding.ENCODING_NAME.equals(encodingName)) {
      newEncoding = OpcUaDefaultBinaryEncoding.getInstance();
    } else {
      newEncoding =
          node.getNodeContext().getServer().getEncodingManager().getEncoding(encodingName);
    }

    NodeId newEncodingId = getEncodingId(node, encodingName);

    if (newEncodingId != null) {
      return xo.transcode(
          node.getNodeContext().getServer().getStaticEncodingContext(), newEncodingId, newEncoding);
    } else {
      return xo;
    }
  }

  private static @Nullable NodeId getEncodingId(UaServerNode node, QualifiedName encodingName) {
    // TODO avoid dynamic lookup by registering codecs with their associated DataType and Encoding
    // name
    NodeId dataTypeId;
    if (node instanceof VariableNode) {
      dataTypeId = ((VariableNode) node).getDataType();
    } else if (node instanceof VariableTypeNode) {
      dataTypeId = ((VariableTypeNode) node).getDataType();
    } else {
      return null;
    }

    AddressSpaceManager addressSpaceManager =
        node.getNodeContext().getServer().getAddressSpaceManager();

    UaNode dataTypeNode = addressSpaceManager.getManagedNode(dataTypeId).orElse(null);

    if (dataTypeNode != null) {
      return dataTypeNode.getReferences().stream()
          .filter(r -> r.isForward() && NodeIds.HasEncoding.equals(r.getReferenceTypeId()))
          .flatMap(r -> addressSpaceManager.getManagedNode(r.getTargetNodeId()).stream())
          .filter(n -> encodingName.equals(n.getBrowseName()))
          .map(Node::getNodeId)
          .findFirst()
          .orElse(null);
    } else {
      return null;
    }
  }
}
