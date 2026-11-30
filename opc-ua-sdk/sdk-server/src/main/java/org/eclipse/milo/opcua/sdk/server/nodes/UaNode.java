/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.nodes;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.QualifiedProperty;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.core.nodes.Node;
import org.eclipse.milo.opcua.sdk.core.nodes.ObjectNode;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.server.AccessContext;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.NodeManager;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.FallbackUserRolePermissionsFilter;
import org.eclipse.milo.opcua.sdk.server.access.RolePermissionsReadScope;
import org.eclipse.milo.opcua.sdk.server.access.RolePermissionsSupport;
import org.eclipse.milo.opcua.sdk.server.model.variables.PropertyTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterChain;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaRuntimeException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.jspecify.annotations.Nullable;

public abstract class UaNode implements UaServerNode {

  private List<AttributeObserver> observers;

  /**
   * Starts with {@link RolePermissionsSupport#derivedUserRolePermissionsFilter()}, so the Node's
   * {@code RolePermissions} shape what a Session reads of its user access attributes.
   */
  final AttributeFilterChain filterChain =
      new AttributeFilterChain(RolePermissionsSupport.derivedUserRolePermissionsFilter());

  private final UaNodeContext context;

  private volatile NodeId nodeId;
  private volatile NodeClass nodeClass;
  private volatile QualifiedName browseName;
  private volatile LocalizedText displayName;
  private volatile LocalizedText description;
  private volatile UInteger writeMask;
  private volatile UInteger userWriteMask;
  private volatile RolePermissionType[] rolePermissions;
  private volatile RolePermissionType[] userRolePermissions;
  private volatile AccessRestrictionType accessRestrictions;

  protected UaNode(
      UaNodeContext context,
      NodeId nodeId,
      NodeClass nodeClass,
      QualifiedName browseName,
      LocalizedText displayName,
      LocalizedText description,
      UInteger writeMask,
      UInteger userWriteMask) {

    this(
        context,
        nodeId,
        nodeClass,
        browseName,
        displayName,
        description,
        writeMask,
        userWriteMask,
        null,
        null,
        null);
  }

  protected UaNode(
      UaNodeContext context,
      NodeId nodeId,
      NodeClass nodeClass,
      QualifiedName browseName,
      LocalizedText displayName,
      LocalizedText description,
      UInteger writeMask,
      UInteger userWriteMask,
      RolePermissionType[] rolePermissions,
      RolePermissionType[] userRolePermissions,
      AccessRestrictionType accessRestrictions) {

    this.context = context;

    this.nodeId = nodeId;
    this.nodeClass = nodeClass;
    this.browseName = browseName;
    this.displayName = displayName;
    this.description = description;
    this.writeMask = writeMask;
    this.userWriteMask = userWriteMask;
    this.rolePermissions = rolePermissions;
    this.userRolePermissions = userRolePermissions;
    this.accessRestrictions = accessRestrictions;
  }

  @Override
  public NodeId getNodeId() {
    return (NodeId) filterChain.getAttribute(this, AttributeId.NodeId);
  }

  @Override
  public NodeClass getNodeClass() {
    return (NodeClass) filterChain.getAttribute(this, AttributeId.NodeClass);
  }

  @Override
  public QualifiedName getBrowseName() {
    return (QualifiedName) filterChain.getAttribute(this, AttributeId.BrowseName);
  }

  @Override
  public LocalizedText getDisplayName() {
    return (LocalizedText) filterChain.getAttribute(this, AttributeId.DisplayName);
  }

  @Override
  public LocalizedText getDescription() {
    return (LocalizedText) filterChain.getAttribute(this, AttributeId.Description);
  }

  @Override
  public UInteger getWriteMask() {
    return (UInteger) filterChain.getAttribute(this, AttributeId.WriteMask);
  }

  @Override
  public UInteger getUserWriteMask() {
    return (UInteger) filterChain.getAttribute(this, AttributeId.UserWriteMask);
  }

  @Override
  public RolePermissionType[] getRolePermissions() {
    return (RolePermissionType[]) filterChain.getAttribute(this, AttributeId.RolePermissions);
  }

  @Override
  public RolePermissionType[] getUserRolePermissions() {
    return (RolePermissionType[]) filterChain.getAttribute(this, AttributeId.UserRolePermissions);
  }

  @Override
  public AccessRestrictionType getAccessRestrictions() {
    return (AccessRestrictionType) filterChain.getAttribute(this, AttributeId.AccessRestrictions);
  }

  @Override
  public void setNodeId(NodeId nodeId) {
    filterChain.setAttribute(this, AttributeId.NodeId, nodeId);
  }

  @Override
  public void setNodeClass(NodeClass nodeClass) {
    filterChain.setAttribute(this, AttributeId.NodeClass, nodeClass);
  }

  @Override
  public void setBrowseName(QualifiedName browseName) {
    filterChain.setAttribute(this, AttributeId.BrowseName, browseName);
  }

  @Override
  public void setDisplayName(LocalizedText displayName) {
    filterChain.setAttribute(this, AttributeId.DisplayName, displayName);
  }

  @Override
  public void setDescription(LocalizedText description) {
    filterChain.setAttribute(this, AttributeId.Description, description);
  }

  @Override
  public void setWriteMask(UInteger writeMask) {
    filterChain.setAttribute(this, AttributeId.WriteMask, writeMask);
  }

  @Override
  public void setUserWriteMask(UInteger userWriteMask) {
    filterChain.setAttribute(this, AttributeId.UserWriteMask, userWriteMask);
  }

  @Override
  public void setRolePermissions(RolePermissionType[] rolePermissions) {
    filterChain.setAttribute(this, AttributeId.RolePermissions, rolePermissions);
  }

  @Override
  public void setUserRolePermissions(RolePermissionType[] userRolePermissions) {
    filterChain.setAttribute(this, AttributeId.UserRolePermissions, userRolePermissions);
  }

  @Override
  public void setAccessRestrictions(AccessRestrictionType accessRestrictions) {
    filterChain.setAttribute(this, AttributeId.AccessRestrictions, accessRestrictions);
  }

  /**
   * Direct read access to the field for {@code attributeId}, bypassing the {@link
   * AttributeFilterChain}.
   *
   * <p>Reads do not take this Node's monitor, so they never wait for a concurrent {@link
   * #setAttribute} or the {@link AttributeObserver}s it notifies. Each call returns the value most
   * recently set for that Attribute; separate calls are not a consistent snapshot of the Node.
   *
   * @param attributeId the {@link AttributeId} to get the value for.
   * @return the value for {@code attributeId}.
   */
  public Object getAttribute(AttributeId attributeId) {
    return switch (attributeId) {
      case NodeId -> nodeId;
      case NodeClass -> nodeClass;
      case BrowseName -> browseName;
      case DisplayName -> displayName;
      case Description -> description;
      case WriteMask -> writeMask;
      case UserWriteMask -> userWriteMask;
      case RolePermissions -> rolePermissions;
      case UserRolePermissions -> userRolePermissions;
      case AccessRestrictions -> accessRestrictions;
      default ->
          throw new UaRuntimeException(
              StatusCodes.Bad_AttributeIdInvalid, "AttributeId: " + attributeId);
    };
  }

  /**
   * Direct write access to the field for {@code attributeId}, bypassing the {@link
   * AttributeFilterChain}.
   *
   * <p>Setting an attribute value invokes {@link #fireAttributeChanged(AttributeId, Object)},
   * notifying any registered {@link AttributeObserver}s of the change. Writes hold this Node's
   * monitor while the observers run, so writes from different threads and their notifications do
   * not interleave. An observer that itself writes to this Node is notified of that write before
   * the remaining observers hear of the first one. A concurrent {@link #getAttribute} can return
   * the new value before the observers have run.
   *
   * @param attributeId the {@link AttributeId} to set the value for.
   * @param value the value to set.
   */
  public synchronized void setAttribute(AttributeId attributeId, Object value) {
    switch (attributeId) {
      case NodeId:
        nodeId = (NodeId) value;
        break;

      case NodeClass:
        nodeClass = (NodeClass) value;
        break;

      case BrowseName:
        browseName = (QualifiedName) value;
        break;

      case DisplayName:
        displayName = (LocalizedText) value;
        break;

      case Description:
        description = (LocalizedText) value;
        break;

      case WriteMask:
        writeMask = (UInteger) value;
        break;

      case UserWriteMask:
        userWriteMask = (UInteger) value;
        break;

      case RolePermissions:
        rolePermissions = (RolePermissionType[]) value;
        break;

      case UserRolePermissions:
        userRolePermissions = (RolePermissionType[]) value;
        break;

      case AccessRestrictions:
        accessRestrictions = (AccessRestrictionType) value;
        break;

      default:
        throw new UaRuntimeException(
            StatusCodes.Bad_AttributeIdInvalid, "AttributeId: " + attributeId);
    }

    fireAttributeChanged(attributeId, value);
  }

  /**
   * Delete this Node, its References, and all its child Nodes and their References, recursively.
   */
  public final void delete() {
    NodeManager<UaNode> nodeManager = context.getNodeManager();
    ReferenceTypeTree referenceTypeTree = context.getServer().getReferenceTypeTree();

    nodeManager.removeNode(getNodeId());

    for (Reference reference : nodeManager.getReferences(getNodeId())) {
      if (reference.isForward()
          && referenceTypeTree.isSubtypeOf(reference.getReferenceTypeId(), NodeIds.HasChild)) {

        Optional<UaNode> targetNode =
            nodeManager.getNode(
                reference.getTargetNodeId(), getNodeContext().getServer().getNamespaceTable());

        targetNode.ifPresent(UaNode::delete);
      }

      nodeManager.removeReferences(reference, context.getNamespaceTable());
    }
  }

  @Override
  public final UaNodeContext getNodeContext() {
    return context;
  }

  public final NodeManager<UaNode> getNodeManager() {
    return context.getNodeManager();
  }

  protected Optional<UaNode> getManagedNode(NodeId nodeId) {
    // This Node's own NodeManager is consulted first so that resolution works even when the
    // NodeManager is not registered with the AddressSpaceManager, e.g. a private ConditionRefresh
    // snapshot tree.
    Optional<UaNode> node = context.getNodeManager().getNode(nodeId);

    return node.isPresent()
        ? node
        : context.getServer().getAddressSpaceManager().getManagedNode(nodeId);
  }

  protected Optional<UaNode> getManagedNode(ExpandedNodeId nodeId) {
    return nodeId.toNodeId(context.getNamespaceTable()).flatMap(this::getManagedNode);
  }

  @Override
  public List<Reference> getReferences() {
    AddressSpaceManager addressSpaceManager = context.getServer().getAddressSpaceManager();

    // A Node whose NodeManager is registered is part of the server address space, and the managed
    // References aggregated across every registered NodeManager are authoritative: an inverse
    // Reference is stored in the manager that added it, not necessarily this Node's own.
    if (addressSpaceManager.isRegistered(context.getNodeManager())) {
      return List.copyOf(addressSpaceManager.getManagedReferences(getNodeId()));
    }

    // This Node lives in a private, unregistered NodeManager. If a live Node is registered under
    // the same NodeId — a ConditionRefresh snapshot deliberately reuses a live Condition's NodeId
    // — return only the private manager's References so the live Node's References do not leak
    // into the private tree.
    if (addressSpaceManager.getManagedNode(getNodeId()).isPresent()) {
      return context.getNodeManager().getReferences(getNodeId());
    }

    // No Node is registered under this NodeId — for example, a Node in a Namespace still under
    // construction whose NodeManager is not yet registered. Registered managers may still hold
    // References involving this Node, so union the managed and local References.
    var references = new LinkedHashSet<>(addressSpaceManager.getManagedReferences(getNodeId()));

    references.addAll(context.getNodeManager().getReferences(getNodeId()));

    return List.copyOf(references);
  }

  /**
   * Add {@code reference} and its inverse.
   *
   * @param reference the {@link Reference} to add.
   */
  @Override
  public void addReference(Reference reference) {
    context.getNodeManager().addReferences(reference, context.getNamespaceTable());
  }

  /**
   * Remove {@code reference} and its inverse.
   *
   * @param reference the {@link Reference} to remove.
   */
  @Override
  public void removeReference(Reference reference) {
    context.getNodeManager().removeReferences(reference, context.getNamespaceTable());
  }

  public <T> Optional<T> getProperty(QualifiedProperty<T> property) {
    String namespaceUri = property.getNamespaceUri();

    UShort namespaceIndex = context.getServer().getNamespaceTable().getIndex(namespaceUri);

    if (namespaceIndex != null) {
      QualifiedName browseName = new QualifiedName(namespaceIndex, property.getBrowseName());
      EncodingContext encodingContext = context.getServer().getEncodingContext();

      try {
        Object v = getProperty(browseName).orElse(null);

        if (v instanceof ExtensionObject xo) {
          v = xo.decode(encodingContext);
        } else if (v instanceof ExtensionObject[] xos) {
          Object array = Array.newInstance(property.getJavaType().getComponentType(), xos.length);

          for (int i = 0; i < xos.length; i++) {
            Array.set(array, i, xos[i].decode(encodingContext));
          }

          v = array;
        } else if (v instanceof Matrix matrix
            && matrix.getElements() instanceof ExtensionObject[]) {

          v =
              matrix.transform(
                  e -> {
                    if (e instanceof ExtensionObject xo) {
                      return xo.decode(encodingContext);
                    } else {
                      return e;
                    }
                  });
        }

        return Optional.ofNullable(property.getJavaType().cast(v));
      } catch (Throwable t) {
        return Optional.empty();
      }
    } else {
      return Optional.empty();
    }
  }

  public Optional<Object> getProperty(QualifiedName browseName) {
    return getPropertyNode(browseName).map(node -> node.getValue().value().value());
  }

  public <T> void setProperty(QualifiedProperty<T> property, T value) {
    UShort namespaceIndex =
        context.getServer().getNamespaceTable().getIndex(property.getNamespaceUri());

    if (namespaceIndex == null) {
      throw new IllegalArgumentException(
          "property belongs to unregistered " + "namespace: " + property.getNamespaceUri());
    }

    VariableNode node =
        getPropertyNode(property)
            .orElseGet(
                () -> {
                  String browseName = property.getBrowseName();

                  NodeId propertyNodeId =
                      new NodeId(
                          getNodeId().getNamespaceIndex(),
                          String.format(
                              "%s.%s", getNodeId().getIdentifier().toString(), browseName));

                  PropertyTypeNode propertyNode =
                      new PropertyTypeNode(
                          context,
                          propertyNodeId,
                          new QualifiedName(namespaceIndex, browseName),
                          LocalizedText.english(browseName),
                          LocalizedText.NULL_VALUE,
                          uint(0),
                          uint(0),
                          null,
                          null,
                          null,
                          UaVariableNode.INITIAL_VALUE,
                          NodeIds.BaseDataType,
                          ValueRanks.Scalar,
                          null);

                  NodeId dataType =
                      property
                          .getDataType()
                          .toNodeId(context.getNamespaceTable())
                          .orElse(NodeId.NULL_VALUE);

                  propertyNode.setDataType(dataType);
                  propertyNode.setValueRank(property.getValueRank());
                  propertyNode.setArrayDimensions(property.getArrayDimensions());

                  propertyNode.addReference(
                      new Reference(
                          propertyNode.getNodeId(),
                          NodeIds.HasTypeDefinition,
                          NodeIds.PropertyType.expanded(),
                          true));

                  addProperty(propertyNode);

                  context.getNodeManager().addNode(propertyNode);

                  return propertyNode;
                });

    node.setValue(new DataValue(new Variant(value)));
  }

  public Optional<VariableNode> getPropertyNode(QualifiedProperty<?> property) {
    Optional<QualifiedName> qualifiedName =
        property.getQualifiedName(context.getServer().getNamespaceTable());

    return qualifiedName
        .map(this::getPropertyNode)
        .orElseGet(() -> getPropertyNode(property.getBrowseName()));
  }

  public Optional<VariableNode> getPropertyNode(String browseName) {
    return getPropertyNode(new QualifiedName(getNodeId().getNamespaceIndex(), browseName));
  }

  public Optional<VariableNode> getPropertyNode(QualifiedName browseName) {
    Node node =
        getReferences().stream()
            .filter(Reference.HAS_PROPERTY_PREDICATE)
            .flatMap(r -> getManagedNode(r.getTargetNodeId()).stream())
            .filter(n -> n.getBrowseName().equals(browseName))
            .findFirst()
            .orElse(null);

    try {
      return Optional.ofNullable((VariableNode) node);
    } catch (Throwable t) {
      return Optional.empty();
    }
  }

  void addProperty(UaVariableNode node) {
    addReference(
        new Reference(getNodeId(), NodeIds.HasProperty, node.getNodeId().expanded(), true));

    node.addReference(
        new Reference(node.getNodeId(), NodeIds.HasProperty, getNodeId().expanded(), false));
  }

  void removeProperty(UaVariableNode node) {
    removeReference(
        new Reference(getNodeId(), NodeIds.HasProperty, node.getNodeId().expanded(), true));

    node.removeReference(
        new Reference(node.getNodeId(), NodeIds.HasProperty, getNodeId().expanded(), false));
  }

  /**
   * Find a {@link UaNode} with the specified {@code browseName} referenced by this node.
   *
   * @param browseName the Browse Name of the target node.
   * @return the target node, if one was found.
   */
  public Optional<UaNode> findNode(QualifiedName browseName) {
    return findNode(browseName, uaNode -> true, reference -> true);
  }

  /**
   * Find a {@link UaNode} with the specified {@code browseName} referenced by this node.
   *
   * @param browseName the Browse Name of the target node.
   * @param references a {@link Predicate} used to include/exclude references to follow.
   * @return the target node, if one was found.
   */
  public Optional<UaNode> findNode(QualifiedName browseName, Predicate<Reference> references) {
    return findNode(browseName, uaNode -> true, references);
  }

  /**
   * Find a {@link UaNode} with the specified {@code browseName} referenced by this node.
   *
   * @param browseName the Browse Name of the target node.
   * @param nodePredicate a {@link Predicate} used to include/exclude target Nodes.
   * @param referencePredicate a {@link Predicate} used to include/exclude references to follow.
   * @return the target node, if one was found.
   */
  public Optional<UaNode> findNode(
      QualifiedName browseName,
      Predicate<UaNode> nodePredicate,
      Predicate<Reference> referencePredicate) {

    return getReferences().stream()
        .filter(referencePredicate)
        .flatMap(r -> getManagedNode(r.getTargetNodeId()).stream())
        .filter(nodePredicate)
        .filter(n -> n.getBrowseName().equals(browseName))
        .findFirst();
  }

  /**
   * Find a {@link UaNode} with a Browse Name of {@code browseName}, in {@code namespaceUri},
   * referenced by this node.
   *
   * @param namespaceUri the namespace URI of {@code browseName}.
   * @param browseName the Browse Name of the target node.
   * @param nodePredicate a {@link Predicate} used to include/exclude target Nodes.
   * @param referencePredicate a {@link Predicate} used to include/exclude references to follow.
   * @return the target node, if one was found.
   */
  public Optional<UaNode> findNode(
      String namespaceUri,
      String browseName,
      Predicate<UaNode> nodePredicate,
      Predicate<Reference> referencePredicate) {

    return getReferences().stream()
        .filter(referencePredicate)
        .flatMap(r -> getManagedNode(r.getTargetNodeId()).stream())
        .filter(nodePredicate)
        .filter(
            n -> {
              String nodeBrowseName = n.getBrowseName().name();

              UShort index = n.getBrowseName().namespaceIndex();
              String nodeBrowseNameUri = context.getServer().getNamespaceTable().get(index);

              return Objects.equals(browseName, nodeBrowseName)
                  && Objects.equals(namespaceUri, nodeBrowseNameUri);
            })
        .findFirst();
  }

  protected Optional<ObjectNode> getObjectComponent(String namespaceUri, String name) {
    UShort namespaceIndex = context.getServer().getNamespaceTable().getIndex(namespaceUri);

    if (namespaceIndex != null) {
      return getObjectComponent(new QualifiedName(namespaceIndex, name));
    } else {
      return Optional.empty();
    }
  }

  protected Optional<ObjectNode> getObjectComponent(String browseName) {
    return getObjectComponent(new QualifiedName(getNodeId().getNamespaceIndex(), browseName));
  }

  protected Optional<ObjectNode> getObjectComponent(QualifiedName browseName) {
    ObjectNode node =
        (ObjectNode)
            getReferences().stream()
                .filter(Reference.HAS_COMPONENT_PREDICATE)
                .flatMap(r -> getManagedNode(r.getTargetNodeId()).stream())
                .filter(
                    n ->
                        n.getNodeClass() == NodeClass.Object
                            && n.getBrowseName().equals(browseName))
                .findFirst()
                .orElse(null);

    return Optional.ofNullable(node);
  }

  protected Optional<VariableNode> getVariableComponent(String namespaceUri, String name) {
    UShort namespaceIndex = context.getServer().getNamespaceTable().getIndex(namespaceUri);

    if (namespaceIndex != null) {
      return getVariableComponent(new QualifiedName(namespaceIndex, name));
    } else {
      return Optional.empty();
    }
  }

  protected Optional<VariableNode> getVariableComponent(String browseName) {
    return getVariableComponent(new QualifiedName(getNodeId().getNamespaceIndex(), browseName));
  }

  protected Optional<VariableNode> getVariableComponent(QualifiedName browseName) {
    VariableNode node =
        (VariableNode)
            getReferences().stream()
                .filter(Reference.HAS_COMPONENT_PREDICATE)
                .flatMap(r -> getManagedNode(r.getTargetNodeId()).stream())
                .filter(
                    n ->
                        n.getNodeClass() == NodeClass.Variable
                            && n.getBrowseName().equals(browseName))
                .findFirst()
                .orElse(null);

    return Optional.ofNullable(node);
  }

  public synchronized void addAttributeObserver(AttributeObserver observer) {
    if (observers == null) {
      observers = new LinkedList<>();
    }

    observers.add(observer);
  }

  public synchronized void removeAttributeObserver(AttributeObserver observer) {
    if (observers == null) return;

    observers.remove(observer);

    if (observers.isEmpty()) observers = null;
  }

  public synchronized void fireAttributeChanged(AttributeId attributeId, Object attributeValue) {
    if (observers == null) return;

    List<AttributeObserver> toNotify = new ArrayList<>(observers);
    toNotify.forEach(o -> o.attributeChanged(this, attributeId, attributeValue));
  }

  /**
   * Get the {@link AttributeFilterChain} for this Node.
   *
   * @return the {@link AttributeFilterChain} for this Node.
   */
  public AttributeFilterChain getFilterChain() {
    return filterChain;
  }

  @Override
  public @Nullable Object getAttribute(AccessContext context, AttributeId attributeId) {
    return getFilterChain().getAttribute(context.getSessionOrNull(), this, attributeId);
  }

  @Override
  public @Nullable Object readAttribute(AccessContext context, AttributeId attributeId)
      throws UaException {
    Session session = context.getSessionOrNull();

    if (session != null && attributeId == AttributeId.RolePermissions) {
      RolePermissionsReadScope localScope =
          RolePermissionsReadScope.isActive(session)
              ? null
              : RolePermissionsReadScope.open(session);
      try {
        Object value = readRolePermissionsAttribute(session);

        if (value != null) {
          if (value instanceof RolePermissionType[] rolePermissions) {
            RolePermissionType[] sanitized = sanitizeRolePermissions(rolePermissions);
            if (hasFallbackUserRolePermissionsFilter()
                && !hasEffectiveReadRolePermissions(context, session, sanitized)) {
              throw new UaException(StatusCodes.Bad_UserAccessDenied);
            }
            return sanitized;
          } else if (hasFallbackUserRolePermissionsFilter()) {
            throw new UaException(StatusCodes.Bad_UserAccessDenied);
          }
        } else if (isRolePermissionsWritable(context)) {
          // OPC 10000-3 §5.2.9: a Node supporting RolePermissions overrides exposes an empty array
          // when no override is configured, while fallback-governed nodes still enforce
          // ReadRolePermissions against their effective explicit or fallback policy.
          if (hasFallbackUserRolePermissionsFilter()
              && !hasEffectiveReadRolePermissions(context, session, null)) {
            throw new UaException(StatusCodes.Bad_UserAccessDenied);
          }
          return new RolePermissionType[0];
        }

        return value;
      } finally {
        if (localScope != null) {
          localScope.close();
        }
      }
    }

    Object value = getFilterChain().readAttribute(session, this, attributeId);

    if (session != null
        && attributeId == AttributeId.UserRolePermissions
        && value instanceof RolePermissionType[] rolePermissions) {
      return sanitizeRolePermissions(rolePermissions);
    }

    return value;
  }

  private @Nullable Object readRolePermissionsAttribute(Session session) throws UaException {
    RolePermissionsReadScope.RolePermissionsResult cached =
        RolePermissionsReadScope.getRolePermissions(session, this);
    if (cached != null) {
      if (cached instanceof RolePermissionsReadScope.RolePermissionsResult.Value v) {
        return v.value();
      } else {
        throw ((RolePermissionsReadScope.RolePermissionsResult.Failure) cached).exception();
      }
    }

    try {
      Object value = getFilterChain().readAttribute(session, this, AttributeId.RolePermissions);
      RolePermissionsReadScope.putRolePermissionsValue(session, this, value);
      return value;
    } catch (UaException e) {
      RolePermissionsReadScope.putRolePermissionsFailure(session, this, e);
      throw e;
    }
  }

  private static final ThreadLocal<@Nullable Set<NodeSessionKey>> RESOLVING_WRITE_MASK =
      new ThreadLocal<>();

  private static final ThreadLocal<@Nullable Set<NodeSessionKey>> RESOLVING_READ_ROLE_PERMISSIONS =
      new ThreadLocal<>();

  private static final class NodeSessionKey {
    private final UaNode node;
    private final @Nullable Session session;

    private NodeSessionKey(UaNode node, @Nullable Session session) {
      this.node = node;
      this.session = session;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof NodeSessionKey other)) {
        return false;
      }
      return node == other.node && session == other.session;
    }

    @Override
    public int hashCode() {
      return 31 * System.identityHashCode(node) + System.identityHashCode(session);
    }
  }

  private boolean isRolePermissionsWritable(AccessContext context) throws UaException {
    var key = new NodeSessionKey(this, context.getSessionOrNull());
    Set<NodeSessionKey> active = RESOLVING_WRITE_MASK.get();
    if (active != null && active.contains(key)) {
      throw new UaException(
          StatusCodes.Bad_InternalError,
          "Cyclic WriteMask/RolePermissions attribute resolution detected");
    }

    boolean created = false;
    if (active == null) {
      active = new HashSet<>(2);
      RESOLVING_WRITE_MASK.set(active);
      created = true;
    }

    active.add(key);
    Object maskValue;
    try {
      maskValue = readAttribute(context, AttributeId.WriteMask);
    } catch (UaException e) {
      if (e.getStatusCode().getValue() == StatusCodes.Bad_AttributeIdInvalid) {
        return false;
      }
      throw e;
    } finally {
      active.remove(key);
      if (created) {
        RESOLVING_WRITE_MASK.remove();
      }
    }

    if (maskValue == null) {
      return false;
    } else if (maskValue instanceof UInteger mask) {
      return WriteMask.fromMask(mask).contains(WriteMask.RolePermissions);
    } else {
      throw new UaException(StatusCodes.Bad_TypeMismatch);
    }
  }

  private boolean hasEffectiveReadRolePermissions(
      AccessContext context,
      Session session,
      RolePermissionType @Nullable [] fallbackRolePermissions) {

    var key = new NodeSessionKey(this, session);
    Set<NodeSessionKey> active = RESOLVING_READ_ROLE_PERMISSIONS.get();
    if (active != null && active.contains(key)) {
      // Fail closed on a RolePermissions <-> UserRolePermissions cycle.
      return false;
    }

    boolean created = false;
    if (active == null) {
      active = new HashSet<>(2);
      RESOLVING_READ_ROLE_PERMISSIONS.set(active);
      created = true;
    }

    active.add(key);
    try {
      try {
        Object userRolePermissions = readAttribute(context, AttributeId.UserRolePermissions);
        if (userRolePermissions != null) {
          if (userRolePermissions instanceof RolePermissionType[] permissions) {
            return hasReadRolePermissions(session, permissions);
          } else {
            return false;
          }
        }
      } catch (UaException e) {
        if (e.getStatusCode().getValue() != StatusCodes.Bad_AttributeIdInvalid) {
          return false;
        }
      }

      if (fallbackRolePermissions != null) {
        return hasReadRolePermissions(session, fallbackRolePermissions);
      }

      for (AttributeFilter filter : getFilterChain().getFilters()) {
        if (filter instanceof FallbackUserRolePermissionsFilter fallbackFilter) {
          RolePermissionType[] permissions =
              fallbackFilter.getFallbackUserRolePermissions(session, this);
          if (permissions != null) {
            return hasReadRolePermissions(session, permissions);
          }
        }
      }
      return true;
    } finally {
      active.remove(key);
      if (created) {
        RESOLVING_READ_ROLE_PERMISSIONS.remove();
      }
    }
  }

  private boolean hasFallbackUserRolePermissionsFilter() {
    for (AttributeFilter filter : getFilterChain().getFilters()) {
      if (filter instanceof FallbackUserRolePermissionsFilter) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasReadRolePermissions(
      Session session, RolePermissionType[] rolePermissions) {

    List<NodeId> mappedRoles = RolePermissionsReadScope.getRoleIds(session).orElse(List.of());

    for (RolePermissionType rp : rolePermissions) {
      if (isValidRolePermission(rp)
          && (NodeIds.WellKnownRole_Anonymous.equals(rp.getRoleId())
              || mappedRoles.contains(rp.getRoleId()))
          && rp.getPermissions().getReadRolePermissions()) {
        return true;
      }
    }

    return false;
  }

  private static RolePermissionType[] sanitizeRolePermissions(
      RolePermissionType[] rolePermissions) {

    return Stream.of(rolePermissions)
        .filter(UaNode::isValidRolePermission)
        .toArray(RolePermissionType[]::new);
  }

  private static boolean isValidRolePermission(@Nullable RolePermissionType rolePermission) {
    return rolePermission != null
        && rolePermission.getRoleId() != null
        && rolePermission.getPermissions() != null
        && rolePermission.getPermissions().getValue() != null;
  }

  @Override
  public void setAttribute(AccessContext context, AttributeId attributeId, @Nullable Object value) {
    getFilterChain().setAttribute(context.getSessionOrNull(), this, attributeId, value);
  }

  @Override
  public void writeAttribute(AccessContext context, AttributeId attributeId, @Nullable Object value)
      throws UaException {

    getFilterChain().writeAttribute(context.getSessionOrNull(), this, attributeId, value);
  }
}
