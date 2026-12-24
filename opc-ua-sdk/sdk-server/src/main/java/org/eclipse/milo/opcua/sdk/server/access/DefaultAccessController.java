/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.access;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.server.AddressSpace;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.AttributeReader;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.PerformUpdateType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.eclipse.milo.opcua.stack.core.types.structured.AddNodesItem;
import org.eclipse.milo.opcua.stack.core.types.structured.AddReferencesItem;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteAtTimeDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteEventDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteNodesItem;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteRawModifiedDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteReferencesItem;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryUpdateDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.UpdateDataDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.UpdateEventDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.UpdateStructureDataDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DefaultAccessController implements AccessController {

  private static final Logger LOGGER = LoggerFactory.getLogger(DefaultAccessController.class);

  /** Every attribute a check can decide from, in {@link AccessControlAttributes} order. */
  private static final List<AttributeId> ACCESS_ATTRIBUTE_ORDER =
      List.of(
          AttributeId.NodeClass,
          AttributeId.AccessRestrictions,
          AttributeId.WriteMask,
          AttributeId.UserWriteMask,
          AttributeId.AccessLevel,
          AttributeId.UserAccessLevel,
          AttributeId.EventNotifier,
          AttributeId.Executable,
          AttributeId.UserExecutable,
          AttributeId.UserRolePermissions);

  /** The attributes the write, browse, and node management checks decide from. */
  private static final Set<AttributeId> ACCESS_ATTRIBUTES =
      EnumSet.of(
          AttributeId.NodeClass,
          AttributeId.AccessRestrictions,
          AttributeId.UserWriteMask,
          AttributeId.AccessLevel,
          AttributeId.UserAccessLevel,
          AttributeId.UserRolePermissions);

  /** The attributes a call check decides from. */
  private static final Set<AttributeId> CALL_ATTRIBUTES =
      EnumSet.of(
          AttributeId.NodeClass,
          AttributeId.AccessRestrictions,
          AttributeId.Executable,
          AttributeId.UserExecutable,
          AttributeId.UserRolePermissions);

  /** The attributes a history read or history update check decides from. */
  private static final Set<AttributeId> HISTORY_ATTRIBUTES =
      EnumSet.of(
          AttributeId.NodeClass,
          AttributeId.AccessRestrictions,
          AttributeId.AccessLevel,
          AttributeId.UserAccessLevel,
          AttributeId.EventNotifier,
          AttributeId.UserRolePermissions);

  /** The attributes the ReceiveEvents check decides from. */
  private static final Set<AttributeId> RECEIVE_EVENTS_ATTRIBUTES =
      EnumSet.of(AttributeId.UserRolePermissions);

  /** The HistoryRead bit of the EventNotifier attribute (Part 3 §8.59). */
  private static final int EVENT_NOTIFIER_HISTORY_READ = 0x04;

  /** The HistoryWrite bit of the EventNotifier attribute (Part 3 §8.59). */
  private static final int EVENT_NOTIFIER_HISTORY_WRITE = 0x08;

  /** The denial for a HistoryUpdateDetails subtype this controller does not know how to check. */
  private static final AccessResult DENIED_HISTORY_OPERATION_UNSUPPORTED =
      new AccessResult.Denied(StatusCodes.Bad_HistoryOperationUnsupported);

  /** The denial for a Call of a Method that nobody can execute (OPC 10000-4 §5.12.2.4). */
  private static final AccessResult DENIED_NOT_EXECUTABLE =
      new AccessResult.Denied(StatusCodes.Bad_NotExecutable);

  private final OpcUaServer server;

  public DefaultAccessController(OpcUaServer server) {
    this.server = server;
  }

  // region Read

  /**
   * {@inheritDoc}
   *
   * <p>A Value read needs CurrentRead in the Node's {@code AccessLevel}, or the check denies with
   * {@code Bad_NotReadable}, and then in the Session's {@code UserAccessLevel}, or it denies with
   * {@code Bad_UserAccessDenied}. When the Session has roles, a Variable also needs the Read
   * permission in its {@code UserRolePermissions}.
   *
   * <p>When the Session has roles, a read of any attribute other than Value, RolePermissions, and
   * UserRolePermissions needs the Browse permission, for every NodeClass (OPC 10000-3 §8.55), or it
   * denies with {@code Bad_UserAccessDenied}. That includes NodeId and NodeClass, and the
   * EventNotifier that an event MonitoredItem names.
   *
   * <p>A Node the AddressSpace does not know gets {@link AccessResult#NODE_UNKNOWN}, which is no
   * decision rather than a denial: Read proceeds and the AddressSpace answers {@code
   * Bad_NodeIdUnknown} as before, and a caller that re-checks items whose Node may since have been
   * removed leaves their last result in place. An invalid attribute id is still denied first.
   */
  @Override
  public Map<ReadValueId, AccessResult> checkReadAccess(
      Session session, List<ReadValueId> readValueIds) {
    var context = new DefaultAccessControlContext(server, session);

    return checkReadAccess(context, readValueIds);
  }

  static Map<ReadValueId, AccessResult> checkReadAccess(
      AccessControlContext context, List<ReadValueId> readValueIds) {

    // Every Read and every sampling cycle on the default policy runs this check, so it uses loops
    // rather than building a Stream pipeline per step.
    var pending = new ArrayList<PendingResult<ReadValueId>>(readValueIds.size());
    for (ReadValueId readValueId : readValueIds) {
      pending.add(new PendingResult<>(readValueId));
    }

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(readAccessAttributesByNode(context, readValueIds));

    for (PendingResult<ReadValueId> p : pending) {
      if (!AttributeId.isValid(p.value.getAttributeId())) {
        p.result = AccessResult.DENIED_ATTRIBUTE_ID_INVALID;
      } else if (attributes.get(p.value.getNodeId()).nodeUnknown()) {
        p.result = AccessResult.NODE_UNKNOWN;
      }
    }

    checkAccessRestrictions(context, pending, attributes, ReadValueId::getNodeId);

    for (PendingResult<ReadValueId> p : pending) {
      if (!p.result.isAllowed()) {
        continue;
      }

      NodeId nodeId = p.value.getNodeId();
      UInteger attributeId = p.value.getAttributeId();

      if (AttributeId.Value.uid().equals(attributeId)) {
        AccessControlAttributes nodeAttributes = attributes.get(nodeId);
        UByte accessLevel = nodeAttributes.accessLevel();
        UByte userAccessLevel = nodeAttributes.userAccessLevel();

        if (hasFailedVariableAccessLevelLookup(
            nodeAttributes, nodeAttributes.accessLevelStatus())) {
          p.result = failedLookupAccessResult(nodeAttributes.accessLevelStatus());
        } else if (accessLevel != null
            && !AccessLevel.isSet(accessLevel, AccessLevel.CurrentRead)) {
          p.result = AccessResult.DENIED_NOT_READABLE;
        } else if (hasFailedVariableAccessLevelLookup(
            nodeAttributes, nodeAttributes.userAccessLevelStatus())) {
          p.result = failedLookupAccessResult(nodeAttributes.userAccessLevelStatus());
        } else if (userAccessLevel != null
            && !AccessLevel.isSet(userAccessLevel, AccessLevel.CurrentRead)) {
          p.result = AccessResult.DENIED_USER_ACCESS;
        } else {
          p.result =
              checkVariablePermission(context, nodeAttributes, nodeId, PermissionType::getRead);
        }
      } else if (AttributeId.RolePermissions.uid().equals(attributeId)) {
        AccessControlAttributes nodeAttributes = attributes.get(nodeId);

        if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
          p.result = failedUserRolePermissionsAccessResult(nodeAttributes);
        } else {
          List<NodeId> roleIds = context.getRoleIds().orElse(null);

          // Enforce ReadRolePermissions against publicly exposed UserRolePermissions. When a node
          // omits RolePermissions and UserRolePermissions (Bad_AttributeIdInvalid), Read normally
          // reaches AttributeReader to answer Bad_AttributeIdInvalid, unless
          // WriteMask.RolePermissions is set (OPC 10000-3 §5.2.9 exposes an empty array, so any
          // fallback policy must still gate ReadRolePermissions). When no RoleMapper is configured,
          // nodes governed by a FallbackUserRolePermissionsFilter still enforce ReadRolePermissions
          // against the implicit Anonymous role (OPC 10000-3 §4.9.1, §5.2.9).
          RolePermissionType[] effectivePermissions = nodeAttributes.userRolePermissions();
          boolean hasFallbackPolicy = false;

          if (effectivePermissions == null) {
            if (hasFailedWriteMaskLookup(nodeAttributes)) {
              p.result = failedLookupAccessResult(nodeAttributes.writeMaskStatus());
              continue;
            } else if (isRolePermissionsWritable(nodeAttributes)) {
              effectivePermissions = context.getFallbackUserRolePermissions(nodeId);
              hasFallbackPolicy = effectivePermissions != null;
            }
          }

          if (effectivePermissions != null
              && (roleIds != null
                  || hasFallbackPolicy
                  || context.hasFallbackUserRolePermissionsFilter(nodeId)
                  || context.getFallbackUserRolePermissions(nodeId) != null)) {
            boolean hasAccess =
                hasPermission(
                    roleIds != null ? roleIds : List.of(),
                    effectivePermissions,
                    PermissionType::getReadRolePermissions);

            if (!hasAccess) {
              p.result = AccessResult.DENIED_USER_ACCESS;
            }
          }
        }
      } else if (readNeedsBrowse(attributeId)) {
        List<NodeId> roleIds = context.getRoleIds().orElse(null);

        if (roleIds != null) {
          p.result =
              checkPermission(
                  context, attributes.get(nodeId), nodeId, roleIds, PermissionType::getBrowse);
        }
      }
    }

    // Built the way Collectors.toMap(..., (a, b) -> b) built it: a default-capacity HashMap
    // filled with merge. Equal ReadValueIds share one entry holding the last result, and the
    // iteration order, which ReadAccessCache consumes, is unchanged.
    var results = new HashMap<ReadValueId, AccessResult>();
    for (PendingResult<ReadValueId> p : pending) {
      results.merge(p.value, p.result, (a, b) -> b);
    }
    return results;
  }

  /**
   * Whether a read of {@code attributeId} needs the Browse permission: every valid attribute other
   * than Value, RolePermissions, and UserRolePermissions (OPC 10000-3 §8.55). Value needs Read and
   * RolePermissions needs ReadRolePermissions instead, and UserRolePermissions lists only the
   * Session's own permissions.
   */
  private static boolean readNeedsBrowse(UInteger attributeId) {
    return AttributeId.isValid(attributeId)
        && !AttributeId.Value.uid().equals(attributeId)
        && !AttributeId.RolePermissions.uid().equals(attributeId)
        && !AttributeId.UserRolePermissions.uid().equals(attributeId);
  }

  /**
   * The attributes a read check decides from for each distinct Node in {@code readValueIds}:
   * AccessRestrictions always, AccessLevel and UserAccessLevel only for Nodes whose Value is being
   * read, plus UserRolePermissions when the Session has roles, WriteMask and UserRolePermissions
   * only for Nodes whose RolePermissions is being read, and UserRolePermissions for Nodes with an
   * attribute that needs Browse when the Session has roles. Requesting per-Node attributes avoids
   * reading UserRolePermissions on unrelated Nodes in mixed batches.
   */
  private static Map<NodeId, Set<AttributeId>> readAccessAttributesByNode(
      AccessControlContext context, List<ReadValueId> readValueIds) {

    var attributesByNode = new LinkedHashMap<NodeId, Set<AttributeId>>(readValueIds.size());

    for (ReadValueId readValueId : readValueIds) {
      Set<AttributeId> attributeIds =
          attributesByNode.computeIfAbsent(
              readValueId.getNodeId(), id -> EnumSet.of(AttributeId.AccessRestrictions));

      UInteger attributeId = readValueId.getAttributeId();

      if (AttributeId.Value.uid().equals(attributeId)) {
        attributeIds.add(AttributeId.AccessLevel);
        attributeIds.add(AttributeId.UserAccessLevel);

        if (context.getRoleIds().isPresent()) {
          attributeIds.add(AttributeId.UserRolePermissions);
        }
      } else if (AttributeId.RolePermissions.uid().equals(attributeId)) {
        attributeIds.add(AttributeId.WriteMask);
        attributeIds.add(AttributeId.UserRolePermissions);
      } else if (readNeedsBrowse(attributeId) && context.getRoleIds().isPresent()) {
        attributeIds.add(AttributeId.UserRolePermissions);
      }
    }

    return attributesByNode;
  }

  // endregion

  // region HistoryRead

  /**
   * {@inheritDoc}
   *
   * <p>What is checked depends on the Node's class. A Variable needs the HistoryRead bit in its
   * {@code AccessLevel}, or the check denies with {@code Bad_HistoryOperationUnsupported}, and then
   * in the Session's {@code UserAccessLevel}, or it denies with {@code Bad_UserAccessDenied}. An
   * Object or View needs the HistoryRead bit in its {@code EventNotifier}, or the check denies with
   * {@code Bad_HistoryOperationUnsupported}. When the Session has roles, a Node of any class also
   * needs the ReadHistory permission in its {@code UserRolePermissions}.
   *
   * <p>An {@code EventNotifier} the Node does not have decides nothing, and a Node the AddressSpace
   * does not know gets {@link AccessResult#NODE_UNKNOWN}.
   */
  @Override
  public Map<HistoryReadValueId, AccessResult> checkHistoryReadAccess(
      Session session, List<HistoryReadValueId> historyReadValueIds) {
    var context = new DefaultAccessControlContext(server, session);

    return checkHistoryReadAccess(context, historyReadValueIds);
  }

  static Map<HistoryReadValueId, AccessResult> checkHistoryReadAccess(
      AccessControlContext context, List<HistoryReadValueId> historyReadValueIds) {

    List<PendingResult<HistoryReadValueId>> pending =
        historyReadValueIds.stream().map(PendingResult::new).toList();

    List<NodeId> nodeIds = historyReadValueIds.stream().map(HistoryReadValueId::getNodeId).toList();

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(nodeIds, HISTORY_ATTRIBUTES);

    for (PendingResult<HistoryReadValueId> p : pending) {
      if (attributes.get(p.value.getNodeId()).nodeUnknown()) {
        p.result = AccessResult.NODE_UNKNOWN;
      }
    }

    checkAccessRestrictions(context, pending, attributes, HistoryReadValueId::getNodeId);

    List<NodeId> roleIds = context.getRoleIds().orElse(null);

    for (PendingResult<HistoryReadValueId> p : pending) {
      if (!p.result.isAllowed()) {
        continue;
      }

      AccessControlAttributes nodeAttributes = attributes.get(p.value.getNodeId());

      p.result = checkHistoryReadBits(nodeAttributes);

      if (p.result.isAllowed()) {
        if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
          p.result = failedUserRolePermissionsAccessResult(nodeAttributes);
        } else if (roleIds != null) {
          RolePermissionType[] userRolePermissions =
              effectiveUserRolePermissions(context, nodeAttributes, p.value.getNodeId());

          if (userRolePermissions != null) {
            boolean hasAccess =
                hasPermission(roleIds, userRolePermissions, PermissionType::getReadHistory);

            if (!hasAccess) {
              p.result = AccessResult.DENIED_USER_ACCESS;
            }
          }
        }
      }
    }

    // Keyed by identity: the caller looks results up with the same instances, and equal
    // HistoryReadValueIds, which differ at most in a continuation point, each get their own entry.
    var results = new IdentityHashMap<HistoryReadValueId, AccessResult>(pending.size());
    for (PendingResult<HistoryReadValueId> p : pending) {
      results.put(p.value, p.result);
    }
    return results;
  }

  /**
   * Decide from the attribute that says whether the Node's history is readable: AccessLevel and
   * UserAccessLevel for a Variable, EventNotifier for an Object or View. A Node whose NodeClass
   * could not be read may be any of these, so all three decide.
   */
  private static AccessResult checkHistoryReadBits(AccessControlAttributes attributes) {
    NodeClass nodeClass = attributes.nodeClass();

    if (nodeClass == NodeClass.Variable || nodeClass == null) {
      UByte accessLevel = attributes.accessLevel();
      UByte userAccessLevel = attributes.userAccessLevel();

      if (hasFailedVariableAccessLevelLookup(attributes, attributes.accessLevelStatus())) {
        return failedLookupAccessResult(attributes.accessLevelStatus());
      } else if (accessLevel != null && !AccessLevel.isSet(accessLevel, AccessLevel.HistoryRead)) {
        return AccessResult.DENIED_HISTORY_NOT_READABLE;
      } else if (hasFailedVariableAccessLevelLookup(
          attributes, attributes.userAccessLevelStatus())) {
        return failedLookupAccessResult(attributes.userAccessLevelStatus());
      } else if (userAccessLevel != null
          && !AccessLevel.isSet(userAccessLevel, AccessLevel.HistoryRead)) {
        return AccessResult.DENIED_USER_ACCESS;
      }
    }

    if (nodeClass == NodeClass.Object || nodeClass == NodeClass.View || nodeClass == null) {
      UByte eventNotifier = attributes.eventNotifier();

      if (hasFailedOptionalLookup(attributes, attributes.eventNotifierStatus())) {
        return failedLookupAccessResult(attributes.eventNotifierStatus());
      } else if (eventNotifier != null
          && (eventNotifier.intValue() & EVENT_NOTIFIER_HISTORY_READ) == 0) {
        return AccessResult.DENIED_HISTORY_NOT_READABLE;
      }
    }

    return AccessResult.ALLOWED;
  }

  // endregion

  // region Write

  /**
   * {@inheritDoc}
   *
   * <p>A Variable's Value write needs CurrentWrite in {@code AccessLevel} and {@code
   * UserAccessLevel}, and the Write permission when the Session has roles. A VariableType's Value
   * write is checked against ValueForVariableType in {@code WriteMask} and {@code UserWriteMask}
   * when those attributes are present (OPC 10000-3 §8.60). A Node-level denial returns {@code
   * Bad_NotWritable} and a Session-level denial returns {@code Bad_UserAccessDenied}.
   *
   * <p>Other attributes are checked against {@code UserWriteMask} and then against the permission
   * that governs them (OPC 10000-3 §8.55): WriteRolePermissions for {@code RolePermissions},
   * WriteHistorizing for {@code Historizing}, and, when the Session has roles, WriteAttribute for
   * every other attribute.
   *
   * <p>The returned Map compares WriteValues by identity, so look up each result with the same
   * WriteValue instance that was passed in. Equal WriteValues each get their own entry.
   */
  @Override
  public Map<WriteValue, AccessResult> checkWriteAccess(
      Session session, List<WriteValue> writeValues) {
    var context = new DefaultAccessControlContext(server, session);

    return checkWriteAccess(context, writeValues);
  }

  static Map<WriteValue, AccessResult> checkWriteAccess(
      AccessControlContext context, List<WriteValue> writeValues) {

    List<PendingResult<WriteValue>> pending = writeValues.stream().map(PendingResult::new).toList();

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(writeAccessAttributesByNode(writeValues));

    for (PendingResult<WriteValue> p : pending) {
      if (!AttributeId.isValid(p.value.getAttributeId())) {
        p.result = AccessResult.DENIED_ATTRIBUTE_ID_INVALID;
      }
    }

    checkAccessRestrictions(context, pending, attributes, WriteValue::getNodeId);

    for (PendingResult<WriteValue> p : pending) {
      if (p.result.isDenied()) {
        continue;
      }

      NodeId nodeId = p.value.getNodeId();
      UInteger attributeId = p.value.getAttributeId();
      AccessControlAttributes nodeAttributes = attributes.get(nodeId);

      if (AttributeId.Value.uid().equals(attributeId)) {
        if (nodeAttributes.nodeClass() == NodeClass.VariableType) {
          p.result = checkVariableTypeValueWriteAccess(nodeAttributes);
          continue;
        }

        UByte accessLevel = nodeAttributes.accessLevel();
        UByte userAccessLevel = nodeAttributes.userAccessLevel();

        if (hasFailedVariableAccessLevelLookup(
            nodeAttributes, nodeAttributes.accessLevelStatus())) {
          p.result = failedLookupAccessResult(nodeAttributes.accessLevelStatus());
        } else if (accessLevel != null
            && !AccessLevel.isSet(accessLevel, AccessLevel.CurrentWrite)) {
          p.result = AccessResult.DENIED_NOT_WRITABLE;
        } else if (hasFailedVariableAccessLevelLookup(
            nodeAttributes, nodeAttributes.userAccessLevelStatus())) {
          p.result = failedLookupAccessResult(nodeAttributes.userAccessLevelStatus());
        } else if (userAccessLevel != null
            && !AccessLevel.isSet(userAccessLevel, AccessLevel.CurrentWrite)) {
          p.result = AccessResult.DENIED_USER_ACCESS;
        } else {
          p.result =
              checkVariablePermission(context, nodeAttributes, nodeId, PermissionType::getWrite);
        }
      } else {
        if (hasFailedOptionalLookup(nodeAttributes, nodeAttributes.userWriteMaskStatus())) {
          p.result = failedLookupAccessResult(nodeAttributes.userWriteMaskStatus());
        } else {
          UInteger userWriteMask = nodeAttributes.userWriteMask();
          if (userWriteMask != null) {
            // The permission that governs the attribute is checked below, whatever UserWriteMask
            // says about it.
            AttributeId aid = AttributeId.fromOrNull(attributeId);
            boolean hasAccess =
                aid != null
                    && aid != AttributeId.UserRolePermissions
                    && WriteMask.isSet(userWriteMask, WriteMask.forAttribute(aid));

            if (!hasAccess) {
              p.result = AccessResult.DENIED_USER_ACCESS;
            }
          }
        }

        if (p.result.isDenied()) {
          continue;
        }

        if (AttributeId.RolePermissions.uid().equals(attributeId)) {
          checkAttributeWriteRolePermission(
              context, p, attributes.get(nodeId), nodeId, PermissionType::getWriteRolePermissions);
        } else if (AttributeId.Historizing.uid().equals(attributeId)) {
          checkAttributeWriteRolePermission(
              context, p, attributes.get(nodeId), nodeId, PermissionType::getWriteHistorizing);
        } else {
          List<NodeId> roleIds = context.getRoleIds().orElse(null);

          if (roleIds != null) {
            p.result =
                checkPermission(
                    context, nodeAttributes, nodeId, roleIds, PermissionType::getWriteAttribute);
          }
        }
      }
    }

    // Keyed by identity: WriteValue.hashCode hashes the whole value being written, which for an
    // array is every element, and the caller looks results up with the same instances.
    var results = new IdentityHashMap<WriteValue, AccessResult>(pending.size());
    for (PendingResult<WriteValue> p : pending) {
      results.put(p.value, p.result);
    }
    return results;
  }

  private static Map<NodeId, Set<AttributeId>> writeAccessAttributesByNode(
      List<WriteValue> writeValues) {

    Set<AttributeId> valueWriteAttributes = EnumSet.copyOf(ACCESS_ATTRIBUTES);
    valueWriteAttributes.add(AttributeId.WriteMask);

    var attributesByNode = new LinkedHashMap<NodeId, Set<AttributeId>>(writeValues.size());
    for (WriteValue writeValue : writeValues) {
      NodeId nodeId = writeValue.getNodeId();

      // NodeClass is part of the same read, so request WriteMask for each Value write target.
      if (AttributeId.Value.uid().equals(writeValue.getAttributeId())) {
        attributesByNode.put(nodeId, valueWriteAttributes);
      } else {
        attributesByNode.putIfAbsent(nodeId, ACCESS_ATTRIBUTES);
      }
    }
    return attributesByNode;
  }

  private static AccessResult checkVariableTypeValueWriteAccess(
      AccessControlAttributes attributes) {
    UInteger writeMask = attributes.writeMask();
    UInteger userWriteMask = attributes.userWriteMask();

    if (hasFailedWriteMaskLookup(attributes)) {
      return failedLookupAccessResult(attributes.writeMaskStatus());
    } else if (writeMask != null && !WriteMask.isSet(writeMask, WriteMask.ValueForVariableType)) {
      return AccessResult.DENIED_NOT_WRITABLE;
    } else if (hasFailedOptionalLookup(attributes, attributes.userWriteMaskStatus())) {
      return failedLookupAccessResult(attributes.userWriteMaskStatus());
    } else if (userWriteMask != null
        && !WriteMask.isSet(userWriteMask, WriteMask.ValueForVariableType)) {
      return AccessResult.DENIED_USER_ACCESS;
    }

    return AccessResult.ALLOWED;
  }

  private static void checkAttributeWriteRolePermission(
      AccessControlContext context,
      PendingResult<WriteValue> pendingResult,
      AccessControlAttributes nodeAttributes,
      NodeId nodeId,
      Predicate<PermissionType> permission) {

    if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
      pendingResult.result = failedUserRolePermissionsAccessResult(nodeAttributes);
      return;
    }

    List<NodeId> roleIds = context.getRoleIds().orElse(null);

    if (roleIds != null) {
      RolePermissionType[] userRolePermissions =
          effectiveUserRolePermissions(context, nodeAttributes, nodeId);

      if (userRolePermissions != null && !hasPermission(roleIds, userRolePermissions, permission)) {
        pendingResult.result = AccessResult.DENIED_USER_ACCESS;
      }
    } else {
      // Without a RoleMapper, ordinary nodes without a FallbackUserRolePermissionsFilter keep
      // their existing behavior, while nodes governed by a FallbackUserRolePermissionsFilter
      // (including namespace-0 nodes carrying
      // RolePermissionsSupport.derivedUserRolePermissionsFilter)
      // enforce WriteRolePermissions and WriteHistorizing against explicit UserRolePermissions
      // (including an explicit empty array) or any fallback policy using the implicit Anonymous
      // role (OPC 10000-3 §4.9.1).
      RolePermissionType[] effectivePermissions = null;
      if (nodeAttributes.userRolePermissions() != null) {
        if (context.hasFallbackUserRolePermissionsFilter(nodeId)
            || context.getFallbackUserRolePermissions(nodeId) != null) {
          effectivePermissions = nodeAttributes.userRolePermissions();
        }
      } else {
        effectivePermissions = context.getFallbackUserRolePermissions(nodeId);
      }

      if (effectivePermissions != null
          && !hasPermission(List.of(), effectivePermissions, permission)) {
        pendingResult.result = AccessResult.DENIED_USER_ACCESS;
      }
    }
  }

  // endregion

  // region HistoryUpdate

  /**
   * {@inheritDoc}
   *
   * <p>Each entry is checked against the Node it names:
   *
   * <ul>
   *   <li>the Node's {@code AccessRestrictions};
   *   <li>for a Variable, the HistoryWrite bit of {@code AccessLevel}, which denies with {@code
   *       Bad_NotWritable}, and then of {@code UserAccessLevel}, which denies with {@code
   *       Bad_UserAccessDenied};
   *   <li>for an Object or View, the HistoryWrite bit of {@code EventNotifier}, which denies with
   *       {@code Bad_NotWritable};
   *   <li>when the Session has roles and the Node has {@code UserRolePermissions}, the permissions
   *       the entry needs, which deny with {@code Bad_UserAccessDenied}.
   * </ul>
   *
   * <p>The permissions an entry needs follow from what it does:
   *
   * <table>
   *   <caption>Permissions needed by a history update</caption>
   *   <tr><th>Entry</th><th>Permissions</th></tr>
   *   <tr><td>Update*Details, Insert</td><td>InsertHistory</td></tr>
   *   <tr><td>Update*Details, Replace</td><td>ModifyHistory</td></tr>
   *   <tr><td>Update*Details, Update</td><td>InsertHistory and ModifyHistory</td></tr>
   *   <tr><td>Update*Details, Remove</td><td>DeleteHistory</td></tr>
   *   <tr><td>Delete*Details</td><td>DeleteHistory</td></tr>
   * </table>
   *
   * <p>An Update entry inserts or replaces depending on whether a value already exists, so it needs
   * both permissions. An entry whose update type did not decode needs all three.
   *
   * <p>A Node the AddressSpace does not know gets {@link AccessResult#NODE_UNKNOWN}, so the
   * AddressSpace answers for it. A {@link HistoryUpdateDetails} subtype other than the six the
   * specification defines is denied with {@code Bad_HistoryOperationUnsupported}.
   *
   * <p>The returned Map compares entries by identity, so look up each result with the same instance
   * that was passed in. Equal entries each get their own result.
   */
  @Override
  public Map<HistoryUpdateDetails, AccessResult> checkHistoryUpdateAccess(
      Session session, List<HistoryUpdateDetails> historyUpdateDetails) {
    var context = new DefaultAccessControlContext(server, session);

    return checkHistoryUpdateAccess(context, historyUpdateDetails);
  }

  static Map<HistoryUpdateDetails, AccessResult> checkHistoryUpdateAccess(
      AccessControlContext context, List<HistoryUpdateDetails> historyUpdateDetails) {

    var pending = new ArrayList<PendingResult<HistoryUpdateDetails>>(historyUpdateDetails.size());
    var nodeIds = new ArrayList<NodeId>(historyUpdateDetails.size());

    for (HistoryUpdateDetails details : historyUpdateDetails) {
      var p = new PendingResult<>(details);
      NodeId nodeId = historyUpdateNodeId(details);

      if (nodeId != null) {
        nodeIds.add(nodeId);
      } else {
        p.result = DENIED_HISTORY_OPERATION_UNSUPPORTED;
      }

      pending.add(p);
    }

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(nodeIds, HISTORY_ATTRIBUTES);

    for (PendingResult<HistoryUpdateDetails> p : pending) {
      NodeId nodeId = historyUpdateNodeId(p.value);

      if (nodeId != null && attributes.get(nodeId).nodeUnknown()) {
        p.result = AccessResult.NODE_UNKNOWN;
      }
    }

    checkAccessRestrictions(
        context, pending, attributes, DefaultAccessController::historyUpdateNodeId);

    List<NodeId> roleIds = context.getRoleIds().orElse(null);

    for (PendingResult<HistoryUpdateDetails> p : pending) {
      if (!p.result.isAllowed()) {
        continue;
      }

      NodeId nodeId = historyUpdateNodeId(p.value);
      AccessControlAttributes nodeAttributes = attributes.get(nodeId);

      p.result = checkHistoryWriteBits(nodeAttributes);

      if (p.result.isAllowed()) {
        if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
          p.result = failedUserRolePermissionsAccessResult(nodeAttributes);
        } else if (roleIds != null) {
          RolePermissionType[] userRolePermissions =
              effectiveUserRolePermissions(context, nodeAttributes, nodeId);

          if (userRolePermissions != null) {
            boolean hasAccess =
                historyUpdatePermissions(p.value).stream()
                    .allMatch(
                        permission -> hasPermission(roleIds, userRolePermissions, permission));

            if (!hasAccess) {
              p.result = AccessResult.DENIED_USER_ACCESS;
            }
          }
        }
      }
    }

    // Keyed by identity: an entry's hashCode hashes every value it carries, and the caller looks
    // results up with the same instances.
    var results = new IdentityHashMap<HistoryUpdateDetails, AccessResult>(pending.size());
    for (PendingResult<HistoryUpdateDetails> p : pending) {
      results.put(p.value, p.result);
    }
    return results;
  }

  /**
   * Check the HistoryWrite bit of the attributes that carry one for the Node's class: AccessLevel
   * and UserAccessLevel for a Variable, EventNotifier for an Object or View. A Node whose NodeClass
   * could not be read may be any of these, so all three decide.
   */
  private static AccessResult checkHistoryWriteBits(AccessControlAttributes attributes) {
    NodeClass nodeClass = attributes.nodeClass();

    if (nodeClass == NodeClass.Variable || nodeClass == null) {
      UByte accessLevel = attributes.accessLevel();
      UByte userAccessLevel = attributes.userAccessLevel();

      if (hasFailedVariableAccessLevelLookup(attributes, attributes.accessLevelStatus())) {
        return failedLookupAccessResult(attributes.accessLevelStatus());
      } else if (accessLevel != null && !AccessLevel.isSet(accessLevel, AccessLevel.HistoryWrite)) {
        return AccessResult.DENIED_NOT_WRITABLE;
      } else if (hasFailedVariableAccessLevelLookup(
          attributes, attributes.userAccessLevelStatus())) {
        return failedLookupAccessResult(attributes.userAccessLevelStatus());
      } else if (userAccessLevel != null
          && !AccessLevel.isSet(userAccessLevel, AccessLevel.HistoryWrite)) {
        return AccessResult.DENIED_USER_ACCESS;
      }
    }

    if (nodeClass == NodeClass.Object || nodeClass == NodeClass.View || nodeClass == null) {
      UByte eventNotifier = attributes.eventNotifier();

      if (hasFailedOptionalLookup(attributes, attributes.eventNotifierStatus())) {
        return failedLookupAccessResult(attributes.eventNotifierStatus());
      } else if (eventNotifier != null
          && (eventNotifier.intValue() & EVENT_NOTIFIER_HISTORY_WRITE) == 0) {
        return AccessResult.DENIED_NOT_WRITABLE;
      }
    }

    return AccessResult.ALLOWED;
  }

  /**
   * The Node whose history {@code details} changes, or {@code null} if {@code details} is not one
   * of the subtypes the specification defines.
   */
  private static @Nullable NodeId historyUpdateNodeId(HistoryUpdateDetails details) {
    if (details instanceof UpdateDataDetails d) {
      return d.getNodeId();
    } else if (details instanceof UpdateStructureDataDetails d) {
      return d.getNodeId();
    } else if (details instanceof UpdateEventDetails d) {
      return d.getNodeId();
    } else if (details instanceof DeleteRawModifiedDetails d) {
      return d.getNodeId();
    } else if (details instanceof DeleteAtTimeDetails d) {
      return d.getNodeId();
    } else if (details instanceof DeleteEventDetails d) {
      return d.getNodeId();
    } else {
      return null;
    }
  }

  /** The permissions {@code details} needs, all of which the Session must hold. */
  private static List<Predicate<PermissionType>> historyUpdatePermissions(
      HistoryUpdateDetails details) {

    if (details instanceof UpdateDataDetails d) {
      return historyUpdatePermissions(d.getPerformInsertReplace());
    } else if (details instanceof UpdateStructureDataDetails d) {
      return historyUpdatePermissions(d.getPerformInsertReplace());
    } else if (details instanceof UpdateEventDetails d) {
      return historyUpdatePermissions(d.getPerformInsertReplace());
    } else {
      return List.of(PermissionType::getDeleteHistory);
    }
  }

  private static List<Predicate<PermissionType>> historyUpdatePermissions(
      @Nullable PerformUpdateType updateType) {

    if (updateType == null) {
      // The update type did not decode, so there is no telling what the AddressSpace would do.
      return List.of(
          PermissionType::getInsertHistory,
          PermissionType::getModifyHistory,
          PermissionType::getDeleteHistory);
    }

    return switch (updateType) {
      case Insert -> List.of(PermissionType::getInsertHistory);
      case Replace -> List.of(PermissionType::getModifyHistory);
      case Update -> List.of(PermissionType::getInsertHistory, PermissionType::getModifyHistory);
      case Remove -> List.of(PermissionType::getDeleteHistory);
    };
  }

  // endregion

  // region Browse

  @Override
  public Map<NodeId, AccessResult> checkBrowseAccess(Session session, List<NodeId> nodeIds) {
    var context = new DefaultAccessControlContext(server, session);

    return checkBrowseAccess(context, nodeIds);
  }

  static Map<NodeId, AccessResult> checkBrowseAccess(
      AccessControlContext context, List<NodeId> nodeIds) {
    List<PendingResult<NodeId>> pending = nodeIds.stream().map(PendingResult::new).toList();

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(nodeIds, ACCESS_ATTRIBUTES);

    checkBrowseAccessRestrictions(context, pending, attributes, Function.identity());

    for (PendingResult<NodeId> p : pending) {
      if (p.result.isDenied()) {
        continue;
      }

      NodeId nodeId = p.value;
      AccessControlAttributes nodeAttributes = attributes.get(nodeId);

      if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
        p.result = failedUserRolePermissionsAccessResult(nodeAttributes);
        continue;
      }

      List<NodeId> roleIds = context.getRoleIds().orElse(null);

      if (roleIds != null) {
        RolePermissionType[] userRolePermissions =
            effectiveUserRolePermissions(context, nodeAttributes, nodeId);

        if (userRolePermissions != null) {
          boolean hasAccess =
              hasPermission(roleIds, userRolePermissions, PermissionType::getBrowse);

          if (!hasAccess) {
            p.result = AccessResult.DENIED_USER_ACCESS;
          }
        }
      }
    }

    return pending.stream().collect(Collectors.toMap(p -> p.value, p -> p.result, (a, b) -> b));
  }

  // endregion

  // region Call

  /**
   * Find the Method that {@code request} invokes. A failure of the application code the lookup can
   * reach, such as an attribute filter, denies this Call only, not the others in the same request.
   */
  private static PendingResult<NodeId> resolveMethod(
      AccessControlContext context, CallMethodRequest request) {

    NodeId objectId = request.getObjectId();
    NodeId methodId = request.getMethodId();

    try {
      return new PendingResult<>(context.resolveMethodId(objectId, methodId));
    } catch (RuntimeException e) {
      LOGGER.error("Error finding Method {} of Object {}", methodId, objectId, e);

      var failed = new PendingResult<>(methodId);
      failed.result = new AccessResult.Denied(StatusCodes.Bad_InternalError);

      return failed;
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>A MethodId may name the Method on the Object's type rather than the Object's own Method. The
   * Method checked is the one the Call invokes: the target of the HasComponent Reference from the
   * Object, whichever of the two the request names (OPC 10000-4 §5.12.2.2). Its AccessRestrictions,
   * Executable, UserExecutable, and UserRolePermissions decide, and those of the type's Method do
   * not.
   *
   * <p>A Session with the Permissions to call the Method is still denied with {@code
   * Bad_NotExecutable} if its Executable is false, and with {@code Bad_UserAccessDenied} if its
   * UserExecutable is.
   *
   * <p>A Method the SDK finds no such Node for is checked by the MethodId as requested: one of an
   * Object no NodeManager holds, or one a Condition shares with its type.
   */
  @Override
  public Map<CallMethodRequest, AccessResult> checkCallAccess(
      Session session, List<CallMethodRequest> requests) {
    var context = new DefaultAccessControlContext(server, session);

    return checkCallAccess(context, requests);
  }

  static Map<CallMethodRequest, AccessResult> checkCallAccess(
      AccessControlContext context, List<CallMethodRequest> requests) {
    // The Object and the Method of each request, in that order.
    var pending = new ArrayList<PendingResult<NodeId>>(requests.size() * 2);

    for (CallMethodRequest request : requests) {
      pending.add(new PendingResult<>(request.getObjectId()));
      pending.add(resolveMethod(context, request));
    }

    // A Method that could not be found is denied already. What failed can fail this read too.
    List<NodeId> nodeIds =
        pending.stream().filter(p -> !p.result.isDenied()).map(p -> p.value).toList();

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(nodeIds, CALL_ATTRIBUTES);

    checkAccessRestrictions(context, pending, attributes, Function.identity());

    for (int i = 0; i < pending.size(); i += 2) {
      PendingResult<NodeId> p0 = pending.get(i);
      PendingResult<NodeId> p1 = pending.get(i + 1);

      if (p0.result.isDenied() || p1.result.isDenied()) {
        continue;
      }

      AccessControlAttributes objectAttributes = attributes.get(p0.value);
      AccessControlAttributes methodAttributes = attributes.get(p1.value);

      if (hasFailedUserRolePermissionsLookup(objectAttributes)) {
        p0.result = failedUserRolePermissionsAccessResult(objectAttributes);
        continue;
      } else if (hasFailedUserRolePermissionsLookup(methodAttributes)) {
        p1.result = failedUserRolePermissionsAccessResult(methodAttributes);
        continue;
      }

      List<NodeId> roleIds = context.getRoleIds().orElse(null);

      if (roleIds != null) {
        RolePermissionType[] objectPermissions =
            effectiveUserRolePermissions(context, objectAttributes, p0.value);
        RolePermissionType[] methodPermissions =
            effectiveUserRolePermissions(context, methodAttributes, p1.value);

        boolean objectPermission =
            objectPermissions == null
                || hasPermission(roleIds, objectPermissions, PermissionType::getCall);

        boolean methodPermission =
            methodPermissions == null
                || hasPermission(roleIds, methodPermissions, PermissionType::getCall);

        if (!objectPermission || !methodPermission) {
          p0.result = AccessResult.DENIED_USER_ACCESS;
          p1.result = AccessResult.DENIED_USER_ACCESS;
          continue;
        }
      }

      p1.result = checkExecutable(methodAttributes);
    }

    var results = new HashMap<CallMethodRequest, AccessResult>();

    for (int i = 0; i < pending.size(); i += 2) {
      CallMethodRequest request = requests.get(i / 2);
      PendingResult<NodeId> p0 = pending.get(i);
      PendingResult<NodeId> p1 = pending.get(i + 1);

      AccessResult result;
      if (p0.result.isDenied()) {
        result = p0.result;
      } else if (p1.result.isDenied()) {
        result = p1.result;
      } else {
        result = AccessResult.ALLOWED;
      }

      results.put(request, result);
    }

    return results;
  }

  /**
   * Decide from the attributes that say whether a Method can be called: Executable, which is the
   * same for everyone (OPC 10000-3 §5.7.1), and then UserExecutable, which is the Session's.
   */
  private static AccessResult checkExecutable(AccessControlAttributes attributes) {
    if (hasFailedOptionalLookup(attributes, attributes.executableStatus())) {
      return failedLookupAccessResult(attributes.executableStatus());
    } else if (Boolean.FALSE.equals(attributes.executable())) {
      return DENIED_NOT_EXECUTABLE;
    } else if (hasFailedOptionalLookup(attributes, attributes.userExecutableStatus())) {
      return failedLookupAccessResult(attributes.userExecutableStatus());
    } else if (Boolean.FALSE.equals(attributes.userExecutable())) {
      return AccessResult.DENIED_USER_ACCESS;
    }

    return AccessResult.ALLOWED;
  }

  // endregion

  // region AddNodes

  /**
   * {@inheritDoc}
   *
   * <p>Adding a Node adds a Reference from its parent, so each item is checked the way an added
   * Reference is, with the parent as the source: the parent's {@code AccessRestrictions}, and then
   * the AddReference permission in its {@code UserRolePermissions} when the Session has roles.
   *
   * <p>An item whose parent is null, on another server, in an unregistered namespace, or unknown to
   * the AddressSpace is allowed, and the AddressSpace answers for the parent as it would have
   * anyway. The AddNode permission of the new Node's namespace is not checked.
   *
   * <p>The returned Map compares AddNodesItems by identity, so look up each result with the same
   * AddNodesItem instance that was passed in. Equal AddNodesItems each get their own entry.
   */
  @Override
  public Map<AddNodesItem, AccessResult> checkAddNodesAccess(
      Session session, List<AddNodesItem> nodesToAdd) {
    var context = new DefaultAccessControlContext(server, session);

    return checkAddNodesAccess(context, nodesToAdd);
  }

  static Map<AddNodesItem, AccessResult> checkAddNodesAccess(
      AccessControlContext context, List<AddNodesItem> nodesToAdd) {

    // Keyed by identity: AddNodesItem.hashCode hashes the encoded attributes of the new Node,
    // initial value included, and the caller looks results up with the same instances.
    var results = new IdentityHashMap<AddNodesItem, AccessResult>(nodesToAdd.size());

    var pending = new ArrayList<PendingResult<ParentedItem>>(nodesToAdd.size());
    var parentNodeIds = new ArrayList<NodeId>(nodesToAdd.size());

    NamespaceTable namespaceTable = context.getNamespaceTable();

    for (AddNodesItem item : nodesToAdd) {
      @Nullable NodeId parentNodeId =
          Optional.ofNullable(item.getParentNodeId())
              .flatMap(id -> id.toNodeId(namespaceTable))
              .filter(NodeId::isNotNull)
              .orElse(null);

      if (parentNodeId != null) {
        pending.add(new PendingResult<>(new ParentedItem(item, parentNodeId)));
        parentNodeIds.add(parentNodeId);
      } else {
        // There is no local parent to decide from.
        results.put(item, AccessResult.ALLOWED);
      }
    }

    if (pending.isEmpty()) {
      return results;
    }

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(parentNodeIds, ACCESS_ATTRIBUTES);

    checkAccessRestrictions(context, pending, attributes, ParentedItem::parentNodeId);

    for (PendingResult<ParentedItem> p : pending) {
      if (!p.result.isDenied()) {
        NodeId parentNodeId = p.value.parentNodeId();
        AccessControlAttributes parentAttributes = attributes.get(parentNodeId);

        if (hasFailedUserRolePermissionsLookup(parentAttributes)) {
          p.result = failedUserRolePermissionsAccessResult(parentAttributes);
        } else {
          List<NodeId> roleIds = context.getRoleIds().orElse(null);

          if (roleIds != null) {
            RolePermissionType[] userRolePermissions =
                effectiveUserRolePermissions(context, parentAttributes, parentNodeId);

            if (userRolePermissions != null) {
              boolean hasAccess =
                  hasPermission(roleIds, userRolePermissions, PermissionType::getAddReference);

              if (!hasAccess) {
                p.result = AccessResult.DENIED_USER_ACCESS;
              }
            }
          }
        }
      }

      results.put(p.value.item(), p.result);
    }

    return results;
  }

  /** An {@link AddNodesItem} and the local NodeId of the parent it names. */
  private record ParentedItem(AddNodesItem item, NodeId parentNodeId) {}

  // endregion

  // region AddReferences

  @Override
  public Map<AddReferencesItem, AccessResult> checkAddReferencesAccess(
      Session session, List<AddReferencesItem> referencesToAdd) {
    var context = new DefaultAccessControlContext(server, session);

    return checkAddReferencesAccess(context, referencesToAdd);
  }

  static Map<AddReferencesItem, AccessResult> checkAddReferencesAccess(
      AccessControlContext context, List<AddReferencesItem> referencesToAdd) {

    List<PendingResult<AddReferencesItem>> pending =
        referencesToAdd.stream().map(PendingResult::new).toList();

    List<NodeId> nodeIds =
        referencesToAdd.stream().map(AddReferencesItem::getSourceNodeId).toList();

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(nodeIds, ACCESS_ATTRIBUTES);

    checkAccessRestrictions(context, pending, attributes, AddReferencesItem::getSourceNodeId);

    for (PendingResult<AddReferencesItem> p : pending) {
      if (p.result.isDenied()) {
        continue;
      }

      NodeId nodeId = p.value.getSourceNodeId();
      AccessControlAttributes nodeAttributes = attributes.get(nodeId);

      if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
        p.result = failedUserRolePermissionsAccessResult(nodeAttributes);
        continue;
      }

      List<NodeId> roleIds = context.getRoleIds().orElse(null);

      if (roleIds != null) {
        RolePermissionType[] userRolePermissions =
            effectiveUserRolePermissions(context, nodeAttributes, nodeId);

        if (userRolePermissions != null) {
          boolean hasAccess =
              hasPermission(roleIds, userRolePermissions, PermissionType::getAddReference);

          if (!hasAccess) {
            p.result = AccessResult.DENIED_USER_ACCESS;
          }
        }
      }
    }

    return pending.stream().collect(Collectors.toMap(p -> p.value, p -> p.result, (a, b) -> b));
  }

  // endregion

  // region DeleteNodes

  @Override
  public Map<DeleteNodesItem, AccessResult> checkDeleteNodesAccess(
      Session session, List<DeleteNodesItem> nodesToDelete) {
    var context = new DefaultAccessControlContext(server, session);

    return checkDeleteNodesAccess(context, nodesToDelete);
  }

  static Map<DeleteNodesItem, AccessResult> checkDeleteNodesAccess(
      AccessControlContext context, List<DeleteNodesItem> nodesToDelete) {
    List<PendingResult<DeleteNodesItem>> pending =
        nodesToDelete.stream().map(PendingResult::new).toList();

    List<NodeId> nodeIds = nodesToDelete.stream().map(DeleteNodesItem::getNodeId).toList();

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(nodeIds, ACCESS_ATTRIBUTES);

    checkAccessRestrictions(context, pending, attributes, DeleteNodesItem::getNodeId);

    for (PendingResult<DeleteNodesItem> p : pending) {
      if (p.result.isDenied()) {
        continue;
      }

      NodeId nodeId = p.value.getNodeId();
      AccessControlAttributes nodeAttributes = attributes.get(nodeId);

      if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
        p.result = failedUserRolePermissionsAccessResult(nodeAttributes);
        continue;
      }

      List<NodeId> roleIds = context.getRoleIds().orElse(null);

      if (roleIds != null) {
        RolePermissionType[] userRolePermissions =
            effectiveUserRolePermissions(context, nodeAttributes, nodeId);

        if (userRolePermissions != null) {
          boolean hasAccess =
              hasPermission(roleIds, userRolePermissions, PermissionType::getDeleteNode);

          if (!hasAccess) {
            p.result = AccessResult.DENIED_USER_ACCESS;
          }
        }
      }
    }

    return pending.stream().collect(Collectors.toMap(p -> p.value, p -> p.result, (a, b) -> b));
  }

  // endregion DeleteNodes

  // region DeleteReferences

  @Override
  public Map<DeleteReferencesItem, AccessResult> checkDeleteReferencesAccess(
      Session session, List<DeleteReferencesItem> referencesToDelete) {

    var context = new DefaultAccessControlContext(server, session);

    return checkDeleteReferencesAccess(context, referencesToDelete);
  }

  static Map<DeleteReferencesItem, AccessResult> checkDeleteReferencesAccess(
      AccessControlContext context, List<DeleteReferencesItem> referencesToDelete) {

    List<PendingResult<DeleteReferencesItem>> pending =
        referencesToDelete.stream().map(PendingResult::new).toList();

    List<NodeId> nodeIds =
        referencesToDelete.stream().map(DeleteReferencesItem::getSourceNodeId).toList();

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(nodeIds, ACCESS_ATTRIBUTES);

    checkAccessRestrictions(context, pending, attributes, DeleteReferencesItem::getSourceNodeId);

    for (PendingResult<DeleteReferencesItem> p : pending) {
      if (p.result.isDenied()) {
        continue;
      }

      NodeId nodeId = p.value.getSourceNodeId();
      AccessControlAttributes nodeAttributes = attributes.get(nodeId);

      if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
        p.result = failedUserRolePermissionsAccessResult(nodeAttributes);
        continue;
      }

      List<NodeId> roleIds = context.getRoleIds().orElse(null);

      if (roleIds != null) {
        RolePermissionType[] userRolePermissions =
            effectiveUserRolePermissions(context, nodeAttributes, nodeId);

        if (userRolePermissions != null) {
          boolean hasAccess =
              hasPermission(roleIds, userRolePermissions, PermissionType::getRemoveReference);

          if (!hasAccess) {
            p.result = AccessResult.DENIED_USER_ACCESS;
          }
        }
      }
    }

    return pending.stream().collect(Collectors.toMap(p -> p.value, p -> p.result, (a, b) -> b));
  }

  // endregion

  // region ReceiveEvents

  /**
   * {@inheritDoc}
   *
   * <p>When the Session has roles, the Event needs the ReceiveEvents permission in the {@code
   * UserRolePermissions} of its EventType Node and of its SourceNode, or the check denies with
   * {@code Bad_UserAccessDenied}. A Node restricts Events only when it has {@code RolePermissions}
   * or {@code UserRolePermissions}, or a {@link FallbackUserRolePermissionsFilter} supplies
   * permissions for it. A null NodeId or a Node the AddressSpace does not know restricts nothing. A
   * Session without roles receives every Event.
   *
   * <p>The check resolves the Session's roles and the Nodes' {@code RolePermissions} afresh, even
   * when it runs inside a Read that has memoized them: an Event can fire from within a Read, and
   * its answer is cached beyond that Read.
   */
  @Override
  public AccessResult checkReceiveEventsAccess(
      Session session, @Nullable NodeId eventType, @Nullable NodeId sourceNode) {

    try (RolePermissionsReadScope scope = RolePermissionsReadScope.open(session)) {
      var context = new DefaultAccessControlContext(server, session);
      AccessResult result = checkReceiveEventsAccess(context, eventType, sourceNode);

      // A failed RolePermissions read yields empty UserRolePermissions. Preserve the failure
      // so a timeout cannot become a cached Bad_UserAccessDenied.
      var failure = scope.rolePermissionsFailure();
      return failure != null ? new AccessResult.Denied(failure.getStatusCode()) : result;
    }
  }

  static AccessResult checkReceiveEventsAccess(
      AccessControlContext context, @Nullable NodeId eventType, @Nullable NodeId sourceNode) {

    List<NodeId> roleIds = context.getRoleIds().orElse(null);

    if (roleIds == null) {
      return AccessResult.ALLOWED;
    }

    List<NodeId> nodeIds =
        Stream.of(eventType, sourceNode)
            .filter(nodeId -> nodeId != null && nodeId.isNotNull())
            .distinct()
            .toList();

    Map<NodeId, AccessControlAttributes> attributes =
        context.readAccessControlAttributes(nodeIds, RECEIVE_EVENTS_ATTRIBUTES);

    for (NodeId nodeId : nodeIds) {
      AccessResult result =
          checkPermission(
              context, attributes.get(nodeId), nodeId, roleIds, PermissionType::getReceiveEvents);

      if (result.isDenied()) {
        return result;
      }
    }

    return AccessResult.ALLOWED;
  }

  /**
   * {@inheritDoc}
   *
   * <p>A field is checked as {@link #checkReadAccess} checks a Read of the same attribute, from the
   * attributes the Node itself answers.
   */
  @Override
  public AccessResult checkEventFieldAccess(Session session, UaNode node, AttributeId attributeId) {

    var context = new NodeAccessControlContext(server, session, node);
    var readValueId = new ReadValueId(node.getNodeId(), attributeId.uid(), null, null);

    return checkReadAccess(context, List.of(readValueId)).get(readValueId);
  }

  // endregion

  /**
   * Check Read or Write of the Value, permissions that apply only to Variables (OPC 10000-3 §8.55),
   * when the Session has roles.
   */
  private static AccessResult checkVariablePermission(
      AccessControlContext context,
      AccessControlAttributes nodeAttributes,
      NodeId nodeId,
      Predicate<PermissionType> permission) {

    List<NodeId> roleIds = context.getRoleIds().orElse(null);
    NodeClass nodeClass = nodeAttributes.nodeClass();

    // A NodeClass that could not be read is checked as a Variable rather than let through.
    if (roleIds == null || (nodeClass != null && nodeClass != NodeClass.Variable)) {
      return AccessResult.ALLOWED;
    }

    return checkPermission(context, nodeAttributes, nodeId, roleIds, permission);
  }

  /** Check {@code permission} against the Node's effective {@code UserRolePermissions}. */
  private static AccessResult checkPermission(
      AccessControlContext context,
      AccessControlAttributes nodeAttributes,
      NodeId nodeId,
      List<NodeId> roleIds,
      Predicate<PermissionType> permission) {

    if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
      return failedUserRolePermissionsAccessResult(nodeAttributes);
    }

    RolePermissionType[] userRolePermissions =
        effectiveUserRolePermissions(context, nodeAttributes, nodeId);

    if (userRolePermissions != null && !hasPermission(roleIds, userRolePermissions, permission)) {
      return AccessResult.DENIED_USER_ACCESS;
    }

    return AccessResult.ALLOWED;
  }

  private static RolePermissionType @Nullable [] effectiveUserRolePermissions(
      AccessControlContext context, AccessControlAttributes nodeAttributes, NodeId nodeId) {

    if (hasFailedUserRolePermissionsLookup(nodeAttributes)) {
      // A failed UserRolePermissions lookup must fail closed rather than falling back or treating
      // the attribute as omitted.
      return new RolePermissionType[0];
    }

    RolePermissionType[] userRolePermissions = nodeAttributes.userRolePermissions();
    if (userRolePermissions != null) {
      return userRolePermissions;
    }

    return context.getFallbackUserRolePermissions(nodeId);
  }

  private static boolean isRolePermissionsWritable(AccessControlAttributes attributes) {
    UInteger writeMask = attributes.writeMask();
    return writeMask != null && WriteMask.isSet(writeMask, WriteMask.RolePermissions);
  }

  private static boolean hasFailedOptionalLookup(
      AccessControlAttributes attributes, @Nullable StatusCode status) {

    if (attributes.nodeUnknown()) {
      return false;
    }

    return status != null
        && !status.isGood()
        && status.getValue() != StatusCodes.Bad_AttributeIdInvalid;
  }

  private static boolean hasFailedVariableAccessLevelLookup(
      AccessControlAttributes attributes, @Nullable StatusCode status) {

    if (attributes.nodeUnknown() || status == null || status.isGood()) {
      return false;
    }

    // OPC 10000-3 §5.6.2: AccessLevel and UserAccessLevel are mandatory on Variable nodes, so
    // Bad_AttributeIdInvalid on a Variable is a failed lookup rather than an omitted optional
    // attribute (whereas VariableType and non-Variable nodes legitimately omit them).
    return attributes.nodeClass() == NodeClass.Variable
        || status.getValue() != StatusCodes.Bad_AttributeIdInvalid;
  }

  private static boolean hasFailedWriteMaskLookup(AccessControlAttributes attributes) {
    return hasFailedOptionalLookup(attributes, attributes.writeMaskStatus());
  }

  private static boolean hasFailedUserRolePermissionsLookup(AccessControlAttributes attributes) {
    return hasFailedOptionalLookup(attributes, attributes.userRolePermissionsStatus());
  }

  private static AccessResult failedUserRolePermissionsAccessResult(
      AccessControlAttributes attributes) {

    return failedLookupAccessResult(attributes.userRolePermissionsStatus());
  }

  private static AccessResult failedLookupAccessResult(@Nullable StatusCode status) {
    if (status != null && status.getValue() == StatusCodes.Bad_UserAccessDenied) {
      return AccessResult.DENIED_USER_ACCESS;
    } else if (status != null && status.getValue() == StatusCodes.Bad_SecurityModeInsufficient) {
      return AccessResult.DENIED_SECURITY_MODE;
    } else if (status != null && status.isBad()) {
      return new AccessResult.Denied(status);
    } else {
      return AccessResult.DENIED_USER_ACCESS;
    }
  }

  private static boolean hasPermission(
      List<NodeId> roleIds,
      RolePermissionType[] userRolePermissions,
      Predicate<PermissionType> permission) {

    // OPC 10000-3 §4.9.1 assigns WellKnownRole_Anonymous to every Session, even when a RoleMapper
    // returns only explicit non-anonymous roles.
    return Stream.of(userRolePermissions)
        .anyMatch(rp ->
            RolePermissionsSupport.isValidRolePermission(rp)
                && (NodeIds.WellKnownRole_Anonymous.equals(rp.getRoleId())
                    || roleIds.contains(rp.getRoleId()))
                && permission.test(rp.getPermissions()));
  }

  private static <T> void checkAccessRestrictions(
      AccessControlContext context,
      List<PendingResult<T>> pending,
      Map<NodeId, AccessControlAttributes> attributes,
      Function<T, NodeId> getNodeId) {

    checkAccessRestrictions(context, pending, attributes, getNodeId, false);
  }

  private static <T> void checkBrowseAccessRestrictions(
      AccessControlContext context,
      List<PendingResult<T>> pending,
      Map<NodeId, AccessControlAttributes> attributes,
      Function<T, NodeId> getNodeId) {

    checkAccessRestrictions(context, pending, attributes, getNodeId, true);
  }

  private static <T> void checkAccessRestrictions(
      AccessControlContext context,
      List<PendingResult<T>> pending,
      Map<NodeId, AccessControlAttributes> attributes,
      Function<T, NodeId> getNodeId,
      boolean browsing) {

    MessageSecurityMode securityMode = context.getSecurityMode();

    for (PendingResult<T> p : pending) {
      if (p.result.isDenied()) {
        continue;
      }

      AccessControlAttributes nodeAttributes = attributes.get(getNodeId.apply(p.value));
      AccessRestrictionType accessRestrictions = nodeAttributes.accessRestrictions();

      if (hasFailedOptionalLookup(nodeAttributes, nodeAttributes.accessRestrictionsStatus())) {
        // A signed and encrypted channel meets every restriction the Node could have.
        if (securityMode != MessageSecurityMode.SignAndEncrypt) {
          p.result = failedLookupAccessResult(nodeAttributes.accessRestrictionsStatus());
        }
      } else if (accessRestrictions != null) {
        if (browsing && !accessRestrictions.getApplyRestrictionsToBrowse()) {
          continue;
        }

        if (accessRestrictions.getEncryptionRequired()) {
          if (securityMode != MessageSecurityMode.SignAndEncrypt) {
            p.result = AccessResult.DENIED_SECURITY_MODE;
          }
        } else if (accessRestrictions.getSigningRequired()) {
          if (securityMode != MessageSecurityMode.Sign
              && securityMode != MessageSecurityMode.SignAndEncrypt) {

            p.result = AccessResult.DENIED_SECURITY_MODE;
          }
        }
      }
    }
  }

  private static class PendingResult<T> {
    private AccessResult result = AccessResult.ALLOWED;
    private final T value;

    private PendingResult(T value) {
      this.value = value;
    }
  }

  interface AccessControlContext {

    Optional<List<NodeId>> getRoleIds();

    MessageSecurityMode getSecurityMode();

    NamespaceTable getNamespaceTable();

    /**
     * Read {@code attributeIds} of each of {@code nodeIds}. NodeClass is always read, since it is
     * how a Node the AddressSpace does not know is told apart; an attribute not read is null.
     */
    Map<NodeId, AccessControlAttributes> readAccessControlAttributes(
        List<NodeId> nodeIds, Set<AttributeId> attributeIds);

    /**
     * Read each Node's requested attributes. NodeClass is always read, since it is how a Node the
     * AddressSpace does not know is told apart; an attribute not read for a Node is null.
     */
    default Map<NodeId, AccessControlAttributes> readAccessControlAttributes(
        Map<NodeId, Set<AttributeId>> attributesByNode) {

      var nodeIds = new ArrayList<NodeId>(attributesByNode.keySet());
      Set<AttributeId> union = EnumSet.noneOf(AttributeId.class);
      for (Set<AttributeId> attributeIds : attributesByNode.values()) {
        union.addAll(attributeIds);
      }
      return readAccessControlAttributes(nodeIds, union);
    }

    /**
     * Get the NodeId of the Method a Call of {@code methodId} on {@code objectId} invokes, or
     * {@code methodId} if there is no other Node to check in its place.
     */
    default NodeId resolveMethodId(NodeId objectId, NodeId methodId) {
      return methodId;
    }

    /**
     * Resolve internal fallback {@code UserRolePermissions} for {@code nodeId} when the node omits
     * public {@code RolePermissions} / {@code UserRolePermissions} attributes, or {@code null} when
     * no fallback policy applies.
     */
    default RolePermissionType @Nullable [] getFallbackUserRolePermissions(NodeId nodeId) {
      return null;
    }

    /**
     * Returns {@code true} when {@code nodeId} is governed by a {@link
     * FallbackUserRolePermissionsFilter} (including standard namespace-0 nodes carrying {@link
     * RolePermissionsSupport#derivedUserRolePermissionsFilter()}).
     */
    default boolean hasFallbackUserRolePermissionsFilter(NodeId nodeId) {
      return getFallbackUserRolePermissions(nodeId) != null;
    }
  }

  /**
   * The attributes an access decision is made from, as the AddressSpace answered them.
   *
   * <p>An attribute has the {@link StatusCode} it was answered with beside it, or {@code
   * Bad_TypeMismatch} if the answer was Good but not of the attribute's type. The status is {@code
   * null} if the attribute was not read.
   *
   * @param userRolePermissionsStatus the {@link StatusCode} returned when reading {@code
   *     UserRolePermissions}, or {@code null} when {@code UserRolePermissions} was not read.
   * @param nodeUnknown {@code true} if the AddressSpace answered {@code Bad_NodeIdUnknown} for the
   *     Node, so that none of the other attributes could be read.
   */
  record AccessControlAttributes(
      @Nullable NodeClass nodeClass,
      @Nullable AccessRestrictionType accessRestrictions,
      @Nullable StatusCode accessRestrictionsStatus,
      @Nullable UInteger writeMask,
      @Nullable StatusCode writeMaskStatus,
      @Nullable UInteger userWriteMask,
      @Nullable StatusCode userWriteMaskStatus,
      @Nullable UByte accessLevel,
      @Nullable StatusCode accessLevelStatus,
      @Nullable UByte userAccessLevel,
      @Nullable StatusCode userAccessLevelStatus,
      @Nullable UByte eventNotifier,
      @Nullable StatusCode eventNotifierStatus,
      @Nullable Boolean executable,
      @Nullable StatusCode executableStatus,
      @Nullable Boolean userExecutable,
      @Nullable StatusCode userExecutableStatus,
      RolePermissionType @Nullable [] userRolePermissions,
      @Nullable StatusCode userRolePermissionsStatus,
      boolean nodeUnknown) {

    /** Attributes of a Node with the statuses of WriteMask and UserRolePermissions only. */
    AccessControlAttributes(
        @Nullable NodeClass nodeClass,
        @Nullable AccessRestrictionType accessRestrictions,
        @Nullable UInteger writeMask,
        @Nullable StatusCode writeMaskStatus,
        @Nullable UInteger userWriteMask,
        @Nullable UByte accessLevel,
        @Nullable UByte userAccessLevel,
        @Nullable UByte eventNotifier,
        @Nullable Boolean userExecutable,
        RolePermissionType @Nullable [] userRolePermissions,
        @Nullable StatusCode userRolePermissionsStatus,
        boolean nodeUnknown) {

      this(
          nodeClass,
          accessRestrictions,
          null,
          writeMask,
          writeMaskStatus,
          userWriteMask,
          null,
          accessLevel,
          null,
          userAccessLevel,
          null,
          eventNotifier,
          null,
          null,
          null,
          userExecutable,
          null,
          userRolePermissions,
          userRolePermissionsStatus,
          nodeUnknown);
    }

    /** Attributes of a Node without a recorded WriteMask lookup status. */
    AccessControlAttributes(
        @Nullable NodeClass nodeClass,
        @Nullable AccessRestrictionType accessRestrictions,
        @Nullable UInteger writeMask,
        @Nullable UInteger userWriteMask,
        @Nullable UByte accessLevel,
        @Nullable UByte userAccessLevel,
        @Nullable UByte eventNotifier,
        @Nullable Boolean userExecutable,
        RolePermissionType @Nullable [] userRolePermissions,
        @Nullable StatusCode userRolePermissionsStatus,
        boolean nodeUnknown) {

      this(
          nodeClass,
          accessRestrictions,
          null,
          writeMask,
          null,
          userWriteMask,
          null,
          accessLevel,
          null,
          userAccessLevel,
          null,
          eventNotifier,
          null,
          null,
          null,
          userExecutable,
          null,
          userRolePermissions,
          userRolePermissionsStatus,
          nodeUnknown);
    }

    /** Attributes of a Node without a recorded WriteMask. */
    AccessControlAttributes(
        @Nullable NodeClass nodeClass,
        @Nullable AccessRestrictionType accessRestrictions,
        @Nullable UInteger userWriteMask,
        @Nullable UByte accessLevel,
        @Nullable UByte userAccessLevel,
        @Nullable UByte eventNotifier,
        @Nullable Boolean userExecutable,
        RolePermissionType @Nullable [] userRolePermissions,
        @Nullable StatusCode userRolePermissionsStatus,
        boolean nodeUnknown) {

      this(
          nodeClass,
          accessRestrictions,
          null,
          null,
          null,
          userWriteMask,
          null,
          accessLevel,
          null,
          userAccessLevel,
          null,
          eventNotifier,
          null,
          null,
          null,
          userExecutable,
          null,
          userRolePermissions,
          userRolePermissionsStatus,
          nodeUnknown);
    }

    /** Attributes of a Node without a recorded WriteMask or UserRolePermissions lookup status. */
    AccessControlAttributes(
        @Nullable NodeClass nodeClass,
        @Nullable AccessRestrictionType accessRestrictions,
        @Nullable UInteger userWriteMask,
        @Nullable UByte accessLevel,
        @Nullable UByte userAccessLevel,
        @Nullable UByte eventNotifier,
        @Nullable Boolean userExecutable,
        RolePermissionType @Nullable [] userRolePermissions,
        boolean nodeUnknown) {

      this(
          nodeClass,
          accessRestrictions,
          null,
          null,
          null,
          userWriteMask,
          null,
          accessLevel,
          null,
          userAccessLevel,
          null,
          eventNotifier,
          null,
          null,
          null,
          userExecutable,
          null,
          userRolePermissions,
          null,
          nodeUnknown);
    }

    /** Attributes of a Node the AddressSpace knows, without an EventNotifier. */
    AccessControlAttributes(
        @Nullable NodeClass nodeClass,
        @Nullable AccessRestrictionType accessRestrictions,
        @Nullable UInteger userWriteMask,
        @Nullable UByte accessLevel,
        @Nullable UByte userAccessLevel,
        @Nullable Boolean userExecutable,
        RolePermissionType @Nullable [] userRolePermissions) {

      this(
          nodeClass,
          accessRestrictions,
          null,
          null,
          null,
          userWriteMask,
          null,
          accessLevel,
          null,
          userAccessLevel,
          null,
          null,
          null,
          null,
          null,
          userExecutable,
          null,
          userRolePermissions,
          null,
          false);
    }
  }

  static class DefaultAccessControlContext implements AccessControlContext {

    private final OpcUaServer server;
    private final Session session;
    private @Nullable Optional<List<NodeId>> cachedRoleIds;

    public DefaultAccessControlContext(OpcUaServer server, Session session) {
      this.server = server;
      this.session = session;
    }

    @Override
    public Optional<List<NodeId>> getRoleIds() {
      Optional<List<NodeId>> roleIds = cachedRoleIds;
      if (roleIds == null) {
        roleIds = RolePermissionsReadScope.getRoleIds(session);
        cachedRoleIds = roleIds;
      }
      return roleIds;
    }

    @Override
    public MessageSecurityMode getSecurityMode() {
      return session.getEndpoint().getSecurityMode();
    }

    @Override
    public NamespaceTable getNamespaceTable() {
      return server.getNamespaceTable();
    }

    @Override
    public Map<NodeId, AccessControlAttributes> readAccessControlAttributes(
        List<NodeId> nodeIds, Set<AttributeId> attributeIds) {

      var attributesByNode = new LinkedHashMap<NodeId, Set<AttributeId>>(nodeIds.size());
      for (NodeId id : nodeIds) {
        attributesByNode.putIfAbsent(id, attributeIds);
      }

      return readAccessControlAttributes(attributesByNode);
    }

    @Override
    public Map<NodeId, AccessControlAttributes> readAccessControlAttributes(
        Map<NodeId, Set<AttributeId>> attributesByNode) {

      if (attributesByNode.isEmpty()) {
        return Map.of();
      }

      var distinctNodeIds = new ArrayList<NodeId>(attributesByNode.size());
      var attrsPerNode = new ArrayList<List<AttributeId>>(attributesByNode.size());
      var readValueIds = new ArrayList<ReadValueId>(attributesByNode.size() * 3);

      // Consecutive nodes in a batch usually request the same access attributes.
      Set<AttributeId> previous = null;
      List<AttributeId> ordered = List.of();

      for (Map.Entry<NodeId, Set<AttributeId>> entry : attributesByNode.entrySet()) {
        NodeId id = entry.getKey();
        Set<AttributeId> requested = entry.getValue();

        if (!requested.equals(previous)) {
          ordered = orderedAttributes(requested);
          previous = requested;
        }

        for (AttributeId attrId : ordered) {
          readValueIds.add(new ReadValueId(id, attrId.uid(), null, null));
        }

        distinctNodeIds.add(id);
        attrsPerNode.add(ordered);
      }

      List<DataValue> values = read(new AddressSpace.ReadContext(server, session), readValueIds);

      var attributesMap = new HashMap<NodeId, AccessControlAttributes>(distinctNodeIds.size());

      int offset = 0;
      for (int i = 0; i < distinctNodeIds.size(); i++) {
        List<AttributeId> toRead = attrsPerNode.get(i);
        attributesMap.put(distinctNodeIds.get(i), attributes(server, toRead, values, offset));
        offset += toRead.size();
      }

      return attributesMap;
    }

    /** Read the attributes an access decision is made from. */
    List<DataValue> read(AddressSpace.ReadContext context, List<ReadValueId> readValueIds) {
      return server
          .getAddressSpaceManager()
          .read(context, 0.0, TimestampsToReturn.Neither, readValueIds);
    }

    // The same lookups, in the same order, that ManagedAddressSpace finds the Method to invoke
    // with.
    @Override
    public NodeId resolveMethodId(NodeId objectId, NodeId methodId) {
      AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
      if (addressSpaceManager == null) {
        return methodId;
      }

      UaNode node = addressSpaceManager.getManagedNode(objectId).orElse(null);
      if (!(node instanceof UaObjectNode objectNode)) {
        // An ObjectType's Method is its own, so methodId already names it.
        return methodId;
      }

      UaMethodNode methodNode = objectNode.findMethodNode(methodId);

      if (methodNode == null) {
        // A Condition can expose the Methods of a nested state machine.
        methodNode = server.getConditionManager().findMethodNode(objectId, methodId).orElse(null);
      }

      return methodNode != null ? methodNode.getNodeId() : methodId;
    }

    private static List<AttributeId> orderedAttributes(Set<AttributeId> requested) {
      var ordered = new ArrayList<AttributeId>(ACCESS_ATTRIBUTE_ORDER.size());
      for (AttributeId attrId : ACCESS_ATTRIBUTE_ORDER) {
        if (attrId == AttributeId.NodeClass || requested.contains(attrId)) {
          ordered.add(attrId);
        }
      }
      return ordered;
    }

    @Override
    public RolePermissionType @Nullable [] getFallbackUserRolePermissions(NodeId nodeId) {
      AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
      if (addressSpaceManager == null) {
        return null;
      }

      UaNode node = addressSpaceManager.getManagedNode(nodeId).orElse(null);
      if (node == null) {
        return null;
      }

      return node.getFilterChain().getFallbackUserRolePermissions(session, node);
    }

    @Override
    public boolean hasFallbackUserRolePermissionsFilter(NodeId nodeId) {
      AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
      if (addressSpaceManager == null) {
        return false;
      }

      UaNode node = addressSpaceManager.getManagedNode(nodeId).orElse(null);
      if (node == null) {
        return false;
      }

      return node.getFilterChain().hasFallbackUserRolePermissionsFilter(null);
    }

    /**
     * The attributes in {@code values} from {@code offset} on, which answer {@code attributeIds} in
     * order.
     */
    private static AccessControlAttributes attributes(
        OpcUaServer server, List<AttributeId> attributeIds, List<DataValue> values, int offset) {

      NodeClass nodeClass = null;
      AccessRestrictionType accessRestrictions = null;
      StatusCode accessRestrictionsStatus = null;
      UInteger writeMask = null;
      StatusCode writeMaskStatus = null;
      UInteger userWriteMask = null;
      StatusCode userWriteMaskStatus = null;
      UByte accessLevel = null;
      StatusCode accessLevelStatus = null;
      UByte userAccessLevel = null;
      StatusCode userAccessLevelStatus = null;
      UByte eventNotifier = null;
      StatusCode eventNotifierStatus = null;
      Boolean executable = null;
      StatusCode executableStatus = null;
      Boolean userExecutable = null;
      StatusCode userExecutableStatus = null;
      RolePermissionType[] userRolePermissions = null;
      StatusCode userRolePermissionsStatus = null;
      boolean nodeUnknown = false;

      for (int j = 0; j < attributeIds.size(); j++) {
        DataValue value = values.get(offset + j);
        Object v = value.value().value();

        switch (attributeIds.get(j)) {
          case NodeClass -> {
            if (value.statusCode().isGood()) {
              if (v instanceof NodeClass nc) {
                nodeClass = nc;
              } else if (v instanceof Integer i) {
                nodeClass = NodeClass.from(i);
              }
            }
            // NodeClass is mandatory on every Node, so Bad_NodeIdUnknown here means the
            // AddressSpace does not know the Node at all.
            nodeUnknown = value.statusCode().getValue() == StatusCodes.Bad_NodeIdUnknown;
          }
          case AccessRestrictions -> {
            accessRestrictionsStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof AccessRestrictionType art) {
                accessRestrictions = art;
              } else if (v instanceof UShort bits) {
                // The type AccessRestrictionType is encoded as, which is what an AddressSpace that
                // forwards another server's answer has.
                accessRestrictions = new AccessRestrictionType(bits);
              } else if (v != null) {
                accessRestrictionsStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          case WriteMask -> {
            writeMaskStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof UInteger wm) {
                writeMask = wm;
              } else {
                // WriteMask is a non-nullable UInt32 when Good; null or wrong-type payloads must
                // fail closed rather than looking like an absent optional attribute.
                writeMaskStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          case UserWriteMask -> {
            userWriteMaskStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof UInteger um) {
                userWriteMask = um;
              } else {
                userWriteMaskStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          case AccessLevel -> {
            accessLevelStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof UByte al) {
                accessLevel = al;
              } else {
                accessLevelStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          case UserAccessLevel -> {
            userAccessLevelStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof UByte ual) {
                userAccessLevel = ual;
              } else {
                userAccessLevelStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          case EventNotifier -> {
            eventNotifierStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof UByte en) {
                eventNotifier = en;
              } else if (v != null) {
                eventNotifierStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          case Executable -> {
            executableStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof Boolean b) {
                executable = b;
              } else if (v != null) {
                executableStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          case UserExecutable -> {
            userExecutableStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof Boolean b) {
                userExecutable = b;
              } else if (v != null) {
                userExecutableStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          case UserRolePermissions -> {
            userRolePermissionsStatus = value.statusCode();
            if (value.statusCode().isGood()) {
              if (v instanceof RolePermissionType[] rpt) {
                userRolePermissions = rpt;
              } else if (v instanceof ExtensionObject[] extensionObjects) {
                RolePermissionType[] decoded = decodeRolePermissions(server, extensionObjects);
                if (decoded != null) {
                  userRolePermissions = decoded;
                } else {
                  userRolePermissionsStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
                }
              } else if (v != null) {
                // Malformed non-RolePermissionType[] metadata must fail closed uniformly for both
                // mapped and unmapped sessions rather than keeping a Good lookup status.
                userRolePermissionsStatus = new StatusCode(StatusCodes.Bad_TypeMismatch);
              }
            }
          }
          default -> {}
        }
      }

      return new AccessControlAttributes(
          nodeClass,
          accessRestrictions,
          accessRestrictionsStatus,
          writeMask,
          writeMaskStatus,
          userWriteMask,
          userWriteMaskStatus,
          accessLevel,
          accessLevelStatus,
          userAccessLevel,
          userAccessLevelStatus,
          eventNotifier,
          eventNotifierStatus,
          executable,
          executableStatus,
          userExecutable,
          userExecutableStatus,
          userRolePermissions,
          userRolePermissionsStatus,
          nodeUnknown);
    }

    private static RolePermissionType @Nullable [] decodeRolePermissions(
        OpcUaServer server, ExtensionObject[] extensionObjects) {

      if (extensionObjects.length == 0) {
        return new RolePermissionType[0];
      }

      EncodingContext encodingContext = server.getStaticEncodingContext();
      if (encodingContext == null) {
        return null;
      }

      var rolePermissions = new RolePermissionType[extensionObjects.length];
      for (int i = 0; i < extensionObjects.length; i++) {
        ExtensionObject xo = extensionObjects[i];
        if (xo == null || xo.isNull()) {
          return null;
        }
        try {
          UaStructuredType decoded = xo.decode(encodingContext);
          if (decoded instanceof RolePermissionType rp) {
            rolePermissions[i] = rp;
          } else {
            return null;
          }
        } catch (UaSerializationException e) {
          return null;
        }
      }

      return rolePermissions;
    }
  }

  /**
   * The context of a check on one {@link UaNode} in hand, which no AddressSpace need answer for.
   */
  private static final class NodeAccessControlContext extends DefaultAccessControlContext {

    private final Session session;
    private final UaNode node;

    private NodeAccessControlContext(OpcUaServer server, Session session, UaNode node) {
      super(server, session);

      this.session = session;
      this.node = node;
    }

    @Override
    List<DataValue> read(AddressSpace.ReadContext context, List<ReadValueId> readValueIds) {
      return readValueIds.stream()
          .map(readValueId ->
              AttributeReader.readAttribute(
                  context,
                  node,
                  readValueId.getAttributeId(),
                  TimestampsToReturn.Neither,
                  null,
                  null))
          .toList();
    }

    @Override
    public RolePermissionType @Nullable [] getFallbackUserRolePermissions(NodeId nodeId) {
      return node.getFilterChain().getFallbackUserRolePermissions(session, node);
    }

    @Override
    public boolean hasFallbackUserRolePermissionsFilter(NodeId nodeId) {
      return node.getFilterChain().hasFallbackUserRolePermissionsFilter(null);
    }
  }
}
