/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.access;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaReferenceTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaViewNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterChain;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.jspecify.annotations.Nullable;

/**
 * Shared helpers for resolving {@code RolePermissions}, deriving session-filtered {@code
 * UserRolePermissions}, and reflecting the Session's Permissions in the user access attributes of
 * every {@link UaNode} and in diagnostics filters.
 */
public final class RolePermissionsSupport {

  private static final ThreadLocal<@Nullable Set<ResolutionKey>> RESOLVING_ROLE_PERMISSIONS =
      new ThreadLocal<>();

  private static final ThreadLocal<@Nullable Set<ResolutionKey>> RESOLVING_USER_PERMISSIONS =
      new ThreadLocal<>();

  /** The attributes the derived filter answers for a Session. */
  private static final Set<AttributeId> DERIVED_ATTRIBUTES =
      EnumSet.of(
          AttributeId.UserRolePermissions,
          AttributeId.UserAccessLevel,
          AttributeId.UserWriteMask,
          AttributeId.UserExecutable);

  /** The UserWriteMask bits that the WriteAttribute Permission governs (OPC 10000-3 §8.55). */
  private static final int WRITE_ATTRIBUTE_BITS =
      ~(WriteMask.Historizing.getValue()
          | WriteMask.RolePermissions.getValue()
          | WriteMask.ValueForVariableType.getValue());

  /**
   * Stateless filter at the front of every {@link UaNode}'s filter chain. For a Session it derives
   * session-filtered {@code UserRolePermissions} from {@code RolePermissions} (unless an explicit
   * {@code UserRolePermissions} value or downstream filter supplies one), and clears the bits of
   * {@code UserAccessLevel}, {@code UserWriteMask}, and {@code UserExecutable} that the Session's
   * Permissions withhold, so those attributes agree with {@link DefaultAccessController}. Nodes
   * without {@code RolePermissions} or {@code UserRolePermissions} pass through unchanged, keeping
   * {@code UserRolePermissions} at {@code Bad_AttributeIdInvalid}.
   */
  private static final AttributeFilter DERIVED_USER_ROLE_PERMISSIONS_FILTER =
      new FallbackUserRolePermissionsFilter() {
        @Override
        public @Nullable Object getAttribute(AttributeFilterContext ctx, AttributeId attributeId) {
          if (isDerived(ctx, attributeId, this)) {
            return derive(ctx, attributeId, ctx.getAttribute(attributeId));
          }

          return ctx.getAttribute(attributeId);
        }

        @Override
        public @Nullable Object readAttribute(AttributeFilterContext ctx, AttributeId attributeId)
            throws UaException {
          if (isDerived(ctx, attributeId, this)) {
            return derive(ctx, attributeId, ctx.readAttribute(attributeId));
          }

          return ctx.readAttribute(attributeId);
        }

        @Override
        public void writeAttribute(
            AttributeFilterContext ctx, AttributeId attributeId, @Nullable Object value)
            throws UaException {
          ctx.writeAttribute(attributeId, value);
        }

        @Override
        public RolePermissionType @Nullable [] getFallbackUserRolePermissions(
            Session session, UaNode node) {
          if (hasOtherFallbackUserRolePermissionsFilter(node, this)) {
            return null;
          }

          return deriveExplicitUserRolePermissions(session, node, null);
        }
      };

  private static final class ResolutionKey {
    private final UaNode node;
    private final @Nullable Session session;

    private ResolutionKey(UaNode node, @Nullable Session session) {
      this.node = node;
      this.session = session;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof ResolutionKey other)) {
        return false;
      }
      return node == other.node && session == other.session;
    }

    @Override
    public int hashCode() {
      return 31 * System.identityHashCode(node) + System.identityHashCode(session);
    }
  }

  private RolePermissionsSupport() {}

  /**
   * Returns the shared stateless {@link AttributeFilter} that every {@link UaNode} starts with at
   * the front of its filter chain.
   *
   * <p>For a Session, the filter answers {@code UserRolePermissions} with the entries of the Node's
   * {@code RolePermissions} that apply to the Session, unless an explicit {@code
   * UserRolePermissions} value or a filter further down the chain supplies one. It then removes
   * from the user access attributes what the Session's Permissions withhold (OPC 10000-3 §8.55):
   *
   * <ul>
   *   <li>{@code UserAccessLevel}: CurrentRead without Read, CurrentWrite without Write,
   *       HistoryRead without ReadHistory, and HistoryWrite without any of InsertHistory,
   *       ModifyHistory, and DeleteHistory;
   *   <li>{@code UserWriteMask}: the Historizing bit without WriteHistorizing, the RolePermissions
   *       bit without WriteRolePermissions, and the bits of other attributes without
   *       WriteAttribute;
   *   <li>{@code UserExecutable}: true becomes false without Call.
   * </ul>
   *
   * <p>Permissions only remove bits from the value the rest of the chain answers; they never add
   * any. Apart from the RolePermissions and Historizing bits, which {@link DefaultAccessController}
   * checks against the implicit {@code Anonymous} Role, nothing is removed unless the server has a
   * {@code RoleMapper}. The filter leaves a Node alone when a dedicated {@link
   * FallbackUserRolePermissionsFilter} governs it, and a filter placed ahead of it still decides
   * what a client reads, though not what the controller allows.
   *
   * @return the shared derived {@code UserRolePermissions} filter.
   */
  public static AttributeFilter derivedUserRolePermissionsFilter() {
    return DERIVED_USER_ROLE_PERMISSIONS_FILTER;
  }

  /**
   * Reads an attribute through the built-in filter alone. Use the node's filter chain for ordinary
   * reads so application filters also participate.
   */
  public static @Nullable Object getDefaultAttribute(
      AttributeFilterChain chain, Session session, UaNode node, AttributeId attributeId) {
    if (!DERIVED_ATTRIBUTES.contains(attributeId)
        || (node.getFilterChain() != chain
            && hasOtherFallbackUserRolePermissionsFilter(
                node, DERIVED_USER_ROLE_PERMISSIONS_FILTER))) {
      return node.getAttribute(attributeId);
    }

    return derive(session, node, null, attributeId, node.getAttribute(attributeId));
  }

  // A subclass may override getAttribute() to compute a policy or call back into the chain.
  // Only these SDK implementations can read both policies without a recursion guard.
  private static boolean usesStoredPermissions(UaNode node) {
    Class<?> type = node.getClass();
    return type == UaVariableNode.class
        || type == UaMethodNode.class
        || type == UaObjectNode.class
        || type == UaVariableTypeNode.class
        || type == UaObjectTypeNode.class
        || type == UaReferenceTypeNode.class
        || type == UaDataTypeNode.class
        || type == UaViewNode.class;
  }

  /**
   * Read {@link AttributeId#RolePermissions} through {@code node}'s full filter chain with a
   * per-{@code (node, session)} recursion guard and {@link RolePermissionsReadScope} memoization.
   *
   * <p>Returns {@code null} when no explicit {@code RolePermissions} are configured, and fails
   * closed with an empty {@code RolePermissionType[0]} array on cycles or {@link UaException}
   * failures.
   *
   * @param session the requesting {@link Session}, or {@code null} for internal reads.
   * @param node the target {@link UaNode}.
   * @param ctx optional active {@link AttributeFilterContext} used when {@code node} has no filter
   *     chain.
   * @return the raw resolved {@code RolePermissions} value, or {@code null} when absent.
   */
  public static @Nullable Object readNodeRolePermissions(
      @Nullable Session session, UaNode node, @Nullable AttributeFilterContext ctx) {

    Set<ResolutionKey> active = RESOLVING_ROLE_PERMISSIONS.get();
    if (active != null && active.contains(new ResolutionKey(node, session))) {
      // Fail closed on a resolution cycle for the same (node, session).
      return new RolePermissionType[0];
    }

    AttributeFilterChain filterChain = node.getFilterChain();
    if (session != null && filterChain != null) {
      RolePermissionsReadScope.RolePermissionsResult cached =
          RolePermissionsReadScope.getRolePermissions(session, node);
      if (cached != null) {
        if (cached instanceof RolePermissionsReadScope.RolePermissionsResult.Value v) {
          return v.value();
        } else {
          // Fail closed if a filter rejected reading RolePermissions.
          return new RolePermissionType[0];
        }
      }

      if (active == null && filterChain.hasDefaultFilters() && usesStoredPermissions(node)) {
        Object value = node.getAttribute(AttributeId.RolePermissions);
        RolePermissionsReadScope.putRolePermissionsValue(session, node, value);
        return value;
      }
    }

    var key = new ResolutionKey(node, session);
    boolean created = false;
    if (active == null) {
      active = new HashSet<>(2);
      RESOLVING_ROLE_PERMISSIONS.set(active);
      created = true;
    }

    active.add(key);
    try {
      if (filterChain != null) {
        try {
          Object value = filterChain.readAttribute(session, node, AttributeId.RolePermissions);
          if (session != null) {
            RolePermissionsReadScope.putRolePermissionsValue(session, node, value);
          }
          return value;
        } catch (UaException e) {
          if (session != null) {
            RolePermissionsReadScope.putRolePermissionsFailure(session, node, e);
          }
          // Fail closed if a filter rejects reading RolePermissions.
          return new RolePermissionType[0];
        }
      } else if (ctx != null) {
        try {
          return ctx.readAttribute(AttributeId.RolePermissions);
        } catch (UaException e) {
          return new RolePermissionType[0];
        }
      } else {
        return node.getAttribute(AttributeId.RolePermissions);
      }
    } finally {
      active.remove(key);
      if (created) {
        RESOLVING_ROLE_PERMISSIONS.remove();
      }
    }
  }

  /**
   * Filter {@code rolePermissions} to valid entries matching {@code session}'s assigned roles plus
   * the implicit {@link NodeIds#WellKnownRole_Anonymous} role (OPC 10000-3 §4.9.1).
   *
   * @param session the requesting {@link Session}, or {@code null}.
   * @param rolePermissions the candidate role permissions.
   * @return the filtered valid {@link RolePermissionType} entries.
   */
  public static RolePermissionType[] filterForSession(
      @Nullable Session session, Stream<RolePermissionType> rolePermissions) {

    // OPC 10000-3 §4.9.1 assigns the Anonymous Role to every Session, including authenticated
    // Sessions.
    Set<NodeId> roleIds = new HashSet<>();
    roleIds.add(NodeIds.WellKnownRole_Anonymous);
    if (session != null) {
      RolePermissionsReadScope.getRoleIds(session).ifPresent(roleIds::addAll);
    }

    return rolePermissions
        .filter(rolePermission ->
            isValidRolePermission(rolePermission) && roleIds.contains(rolePermission.getRoleId()))
        .toArray(RolePermissionType[]::new);
  }

  /**
   * Strip malformed entries from a raw {@code RolePermissions} attribute value, failing closed with
   * an empty array when the value is not a {@code RolePermissionType[]}.
   *
   * @param value the raw attribute value.
   * @return a sanitized {@link RolePermissionType} array.
   */
  public static RolePermissionType[] sanitizeRolePermissions(Object value) {
    if (value instanceof RolePermissionType[] rolePermissions) {
      return Stream.of(rolePermissions)
          .filter(RolePermissionsSupport::isValidRolePermission)
          .toArray(RolePermissionType[]::new);
    } else {
      // Malformed role metadata must fail closed rather than falling back to defaults.
      return new RolePermissionType[0];
    }
  }

  /**
   * Returns {@code true} when {@code rolePermission} has a {@code RoleId} that names a Role, {@code
   * Permissions}, and a permission mask value. A null NodeId names no Role, so an entry with one
   * grants nothing, even to a Session whose {@code RoleMapper} returned a null NodeId.
   *
   * @param rolePermission the entry to validate.
   * @return {@code true} if valid.
   */
  public static boolean isValidRolePermission(@Nullable RolePermissionType rolePermission) {
    return rolePermission != null
        && rolePermission.getRoleId() != null
        && rolePermission.getRoleId().isNotNull()
        && rolePermission.getPermissions() != null
        && rolePermission.getPermissions().getValue() != null;
  }

  private static RolePermissionType @Nullable [] deriveExplicitUserRolePermissions(
      Session session, UaNode node, @Nullable AttributeFilterContext ctx) {

    Object value = readNodeRolePermissions(session, node, ctx);
    if (value == null) {
      return null;
    } else if (value instanceof RolePermissionType[] rolePermissions) {
      return filterForSession(session, Stream.of(rolePermissions));
    } else {
      // Malformed role metadata must not grant access.
      return new RolePermissionType[0];
    }
  }

  private static boolean isDerived(
      AttributeFilterContext ctx, AttributeId attributeId, AttributeFilter self) {

    return DERIVED_ATTRIBUTES.contains(attributeId)
        && ctx.getSession().isPresent()
        && !hasOtherFallbackUserRolePermissionsFilter(ctx.getNode(), self);
  }

  private static @Nullable Object derive(
      AttributeFilterContext ctx, AttributeId attributeId, @Nullable Object value) {
    return derive(ctx.getSession().orElseThrow(), ctx.getNode(), ctx, attributeId, value);
  }

  /** Derive {@code attributeId} for the Session from {@code value}, what the chain answered. */
  private static @Nullable Object derive(
      Session session,
      UaNode node,
      @Nullable AttributeFilterContext ctx,
      AttributeId attributeId,
      @Nullable Object value) {

    return switch (attributeId) {
      case UserRolePermissions ->
          value != null ? value : deriveExplicitUserRolePermissions(session, node, ctx);
      case UserAccessLevel ->
          value instanceof UByte userAccessLevel
              ? deriveUserAccessLevel(session, node, userAccessLevel)
              : value;
      case UserWriteMask ->
          value instanceof UInteger userWriteMask
              ? deriveUserWriteMask(session, node, userWriteMask)
              : value;
      case UserExecutable ->
          Boolean.TRUE.equals(value) ? deriveUserExecutable(session, node) : value;
      default -> value;
    };
  }

  private static UByte deriveUserAccessLevel(Session session, UaNode node, UByte userAccessLevel) {
    UserPermissions permissions = userPermissions(session, node);
    if (permissions == null || !permissions.hasRoleMapper()) {
      return userAccessLevel;
    }

    int bits = userAccessLevel.intValue();

    if (!permissions.has(PermissionType::getRead)) {
      bits &= ~AccessLevel.CurrentRead.getValue();
    }
    if (!permissions.has(PermissionType::getWrite)) {
      bits &= ~AccessLevel.CurrentWrite.getValue();
    }
    if (!permissions.has(PermissionType::getReadHistory)) {
      bits &= ~AccessLevel.HistoryRead.getValue();
    }
    if (!permissions.has(PermissionType::getInsertHistory)
        && !permissions.has(PermissionType::getModifyHistory)
        && !permissions.has(PermissionType::getDeleteHistory)) {
      bits &= ~AccessLevel.HistoryWrite.getValue();
    }

    return ubyte(bits);
  }

  private static UInteger deriveUserWriteMask(
      Session session, UaNode node, UInteger userWriteMask) {
    UserPermissions permissions = userPermissions(session, node);
    if (permissions == null) {
      return userWriteMask;
    }

    int bits = userWriteMask.intValue();

    // DefaultAccessController checks these two against the implicit Anonymous Role even without a
    // RoleMapper, so they are derived without one too.
    if (!permissions.has(PermissionType::getWriteRolePermissions)) {
      bits &= ~WriteMask.RolePermissions.getValue();
    }
    if (!permissions.has(PermissionType::getWriteHistorizing)) {
      bits &= ~WriteMask.Historizing.getValue();
    }

    if (permissions.hasRoleMapper() && !permissions.has(PermissionType::getWriteAttribute)) {
      bits &= ~WRITE_ATTRIBUTE_BITS;
    }

    return uint(bits);
  }

  private static Boolean deriveUserExecutable(Session session, UaNode node) {
    UserPermissions permissions = userPermissions(session, node);
    if (permissions == null || !permissions.hasRoleMapper()) {
      return true;
    }

    return permissions.has(PermissionType::getCall);
  }

  /**
   * The Session's Permissions on the Node, from its {@code UserRolePermissions} as the whole filter
   * chain answers them, the way {@link DefaultAccessController} reads them, or {@code null} when
   * the Node has none.
   */
  private static @Nullable UserPermissions userPermissions(Session session, UaNode node) {
    RolePermissionType[] userRolePermissions = readUserRolePermissions(session, node);
    if (userRolePermissions == null) {
      return null;
    }

    List<NodeId> roleIds = RolePermissionsReadScope.getRoleIds(session).orElse(null);

    return new UserPermissions(userRolePermissions, roleIds);
  }

  // A cached failure or explicit policy still governs this Read even if the node now has none.
  private static boolean hasNoRolePermissions(Session session, UaNode node) {
    RolePermissionsReadScope.RolePermissionsResult cached =
        RolePermissionsReadScope.getRolePermissions(session, node);
    if (cached != null) {
      return cached instanceof RolePermissionsReadScope.RolePermissionsResult.Value v
          && v.value() == null;
    }

    if (node.getAttribute(AttributeId.RolePermissions) != null) {
      return false;
    }

    RolePermissionsReadScope.putRolePermissionsValue(session, node, null);
    return true;
  }

  private static RolePermissionType @Nullable [] readUserRolePermissions(
      Session session, UaNode node) {

    Set<ResolutionKey> active = RESOLVING_USER_PERMISSIONS.get();

    // A filter can remove itself during resolution. Even a default chain may then be reentering
    // the same lookup, which must fail closed instead of treating null fields as no policy.
    if (active == null
        && RESOLVING_ROLE_PERMISSIONS.get() == null
        && usesStoredPermissions(node)
        && node.getFilterChain().hasDefaultFilters()
        && node.getAttribute(AttributeId.UserRolePermissions) == null
        && hasNoRolePermissions(session, node)) {
      return null;
    }

    var key = new ResolutionKey(node, session);
    if (active != null && active.contains(key)) {
      // Fail closed on a cycle between a user access attribute and UserRolePermissions.
      return new RolePermissionType[0];
    }

    boolean created = false;
    if (active == null) {
      active = new HashSet<>(2);
      RESOLVING_USER_PERMISSIONS.set(active);
      created = true;
    }

    active.add(key);
    try {
      Object value =
          node.getFilterChain().readAttribute(session, node, AttributeId.UserRolePermissions);

      if (value == null) {
        return null;
      } else if (value instanceof RolePermissionType[] userRolePermissions) {
        return userRolePermissions;
      } else {
        // Malformed role metadata must not grant access.
        return new RolePermissionType[0];
      }
    } catch (UaException e) {
      if (e.getStatusCode().getValue() == StatusCodes.Bad_AttributeIdInvalid) {
        return null;
      }
      // Fail closed if a filter rejects reading UserRolePermissions.
      return new RolePermissionType[0];
    } finally {
      active.remove(key);
      if (created) {
        RESOLVING_USER_PERMISSIONS.remove();
      }
    }
  }

  /**
   * A Session's {@code UserRolePermissions} on a Node, and the Roles its {@code RoleMapper}
   * assigned, or {@code null} roleIds when the server has no {@code RoleMapper}.
   */
  private record UserPermissions(
      RolePermissionType[] userRolePermissions, @Nullable List<NodeId> roleIds) {

    boolean hasRoleMapper() {
      return roleIds != null;
    }

    /**
     * Whether an entry for one of the Session's Roles, including the implicit {@code Anonymous}
     * Role (OPC 10000-3 §4.9.1), grants {@code permission}.
     */
    boolean has(Predicate<PermissionType> permission) {
      List<NodeId> mappedRoleIds = roleIds != null ? roleIds : List.of();

      for (RolePermissionType rolePermission : userRolePermissions) {
        if (isValidRolePermission(rolePermission)
            && (NodeIds.WellKnownRole_Anonymous.equals(rolePermission.getRoleId())
                || mappedRoleIds.contains(rolePermission.getRoleId()))
            && permission.test(rolePermission.getPermissions())) {
          return true;
        }
      }

      return false;
    }
  }

  private static boolean hasOtherFallbackUserRolePermissionsFilter(
      UaNode node, AttributeFilter self) {

    AttributeFilterChain filterChain = node.getFilterChain();
    return filterChain != null && filterChain.hasFallbackUserRolePermissionsFilter(self);
  }
}
