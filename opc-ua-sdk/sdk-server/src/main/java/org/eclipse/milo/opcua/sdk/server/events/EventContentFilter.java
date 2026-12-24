/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.events;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.nodes.Node;
import org.eclipse.milo.opcua.sdk.core.nodes.ObjectTypeNode;
import org.eclipse.milo.opcua.sdk.core.nodes.VariableNode;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.AttributeReader;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.RolePermissionsReadScope;
import org.eclipse.milo.opcua.sdk.server.events.internal.RequiredEventFields;
import org.eclipse.milo.opcua.sdk.server.events.operators.Operator;
import org.eclipse.milo.opcua.sdk.server.events.operators.Operators;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.FilterOperator;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.AttributeOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElement;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElementResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ElementOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilterResult;
import org.eclipse.milo.opcua.stack.core.types.structured.FilterOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.LiteralOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class EventContentFilter {

  private static final Logger LOGGER = LoggerFactory.getLogger(EventContentFilter.class);

  public static EventFilterResult validate(FilterContext context, EventFilter filter)
      throws UaException {
    SimpleAttributeOperand[] selectClauses = filter.getSelectClauses();

    if (selectClauses == null || selectClauses.length == 0) {
      // A valid filter has at least one select clause
      throw new UaException(StatusCodes.Bad_EventFilterInvalid);
    }

    List<StatusCode> selectClauseResults = validateSelectClauses(context, selectClauses);

    ContentFilterResult whereClauseResult = validateWhereClause(context, filter.getWhereClause());

    // Part 4 7.22.3: the select clause diagnostics are empty unless diagnostics were requested
    // and encountered. Their indexes would refer to the CreateMonitoredItems response's string
    // table, which this result does not see, so none are returned.
    return new EventFilterResult(
        selectClauseResults.toArray(new StatusCode[0]), new DiagnosticInfo[0], whereClauseResult);
  }

  private static List<StatusCode> validateSelectClauses(
      FilterContext context, SimpleAttributeOperand[] selectClauses) {

    List<StatusCode> statusCodes = new ArrayList<>();

    for (SimpleAttributeOperand select : selectClauses) {
      try {
        validateSimpleOperand(context, select);

        statusCodes.add(StatusCode.GOOD);
      } catch (ValidationException e) {
        statusCodes.add(e.getStatusCode());
      } catch (Throwable t) {
        LOGGER.error("Unexpected error validating operand: {}", select, t);
        statusCodes.add(new StatusCode(StatusCodes.Bad_InternalError));
      }
    }

    return statusCodes;
  }

  private static void validateSimpleOperand(FilterContext context, SimpleAttributeOperand select)
      throws ValidationException {

    NodeId eventTypeId = select.getTypeDefinitionId();

    if (eventTypeId != null && !eventTypeId.equals(NodeIds.BaseEventType)) {
      UaNode node =
          context.getServer().getAddressSpaceManager().getManagedNode(eventTypeId).orElse(null);

      if (node == null || node.getNodeClass() != NodeClass.ObjectType) {
        throw new ValidationException(StatusCodes.Bad_TypeDefinitionInvalid);
      }

      QualifiedName[] browsePath = select.getBrowsePath();

      if (browsePath == null || Arrays.stream(browsePath).anyMatch(Objects::isNull)) {
        throw new ValidationException(StatusCodes.Bad_BrowseNameInvalid);
      }

      Node relativeNode = getRelativeNode(context, node, browsePath);

      if (relativeNode == null) {
        throw new ValidationException(StatusCodes.Bad_NodeIdUnknown);
      }

      UInteger attributeId = select.getAttributeId();

      Set<AttributeId> validAttributes = AttributeId.getAttributes(relativeNode.getNodeClass());

      boolean validAttribute =
          AttributeId.from(attributeId).map(validAttributes::contains).orElse(false);

      if (!validAttribute) {
        throw new ValidationException(StatusCodes.Bad_AttributeIdInvalid);
      }

      String indexRange = select.getIndexRange();
      if (indexRange != null && !indexRange.isEmpty()) {
        if (relativeNode instanceof VariableNode variableNode) {
          int valueRank = variableNode.getValueRank();

          if (valueRank == ValueRanks.Scalar) {
            throw new ValidationException(StatusCodes.Bad_IndexRangeInvalid);
          }
        } else {
          throw new ValidationException(StatusCodes.Bad_IndexRangeInvalid);
        }
      }
    }
  }

  @Nullable
  private static Node getRelativeNode(
      FilterContext context, @NonNull UaNode startingNode, @NonNull QualifiedName[] browsePath) {

    UaNode relativeNode = startingNode;

    Predicate<UaNode> nodePredicate =
        n -> n.getNodeClass() == NodeClass.Object || n.getNodeClass() == NodeClass.Variable;

    ReferenceTypeTree referenceTypeTree =
        startingNode.getNodeContext().getServer().getReferenceTypeTree();

    Predicate<Reference> referencePredicate =
        r ->
            r.isForward()
                && referenceTypeTree.isSubtypeOf(
                    r.getReferenceTypeId(), NodeIds.HierarchicalReferences);

    // find the Node relative to eventNode using browsePath.
    for (QualifiedName targetBrowsePath : browsePath) {
      relativeNode =
          relativeNode.findNode(targetBrowsePath, nodePredicate, referencePredicate).orElse(null);

      if (relativeNode == null) break;
    }

    return relativeNode;
  }

  private static ContentFilterResult validateWhereClause(
      FilterContext context, ContentFilter whereClause) {

    ContentFilterElement[] filterElements = whereClause.getElements();

    if (filterElements == null) {
      return new ContentFilterResult(new ContentFilterElementResult[0], new DiagnosticInfo[0]);
    }

    var elementResults = new ContentFilterElementResult[filterElements.length];

    for (int i = 0; i < filterElements.length; i++) {
      elementResults[i] =
          validateFilterElement(context, filterElements[i], i, filterElements.length);
    }

    return new ContentFilterResult(elementResults, new DiagnosticInfo[0]);
  }

  private static ContentFilterElementResult validateFilterElement(
      @NonNull FilterContext context,
      @NonNull ContentFilterElement filterElement,
      int elementIndex,
      int elementCount) {

    FilterOperator filterOperator = filterElement.getFilterOperator();

    if (!Operators.SUPPORTED_OPERATORS.contains(filterOperator)) {
      return new ContentFilterElementResult(
          new StatusCode(StatusCodes.Bad_FilterOperatorUnsupported),
          new StatusCode[0],
          new DiagnosticInfo[0]);
    }

    ExtensionObject[] xos = filterElement.getFilterOperands();

    if (xos == null || xos.length == 0) {
      return new ContentFilterElementResult(
          new StatusCode(StatusCodes.Bad_FilterOperandCountMismatch),
          new StatusCode[0],
          new DiagnosticInfo[0]);
    }

    FilterOperand[] operands = new FilterOperand[xos.length];
    StatusCode[] operandStatusCodes = new StatusCode[xos.length];

    for (int i = 0; i < xos.length; i++) {
      Object operand;
      try {
        operand = xos[i].decode(context.getServer().getStaticEncodingContext());
      } catch (Exception ignored) {
        operand = null;
      }

      if (operand instanceof FilterOperand filterOperand) {
        operands[i] = filterOperand;

        if (operand instanceof SimpleAttributeOperand sao) {
          try {
            validateSimpleOperand(context, sao);

            operandStatusCodes[i] = StatusCode.GOOD;
          } catch (ValidationException e) {
            operandStatusCodes[i] = e.getStatusCode();
          }
        } else if (operand instanceof ElementOperand elementOperand) {
          operandStatusCodes[i] =
              validateElementOperand(elementOperand, elementIndex, elementCount);
        } else if (operand instanceof LiteralOperand) {
          operandStatusCodes[i] = StatusCode.GOOD;
        } else {
          // includes AttributeOperand and any unknown/unhandle subclasses
          operandStatusCodes[i] = new StatusCode(StatusCodes.Bad_FilterOperandInvalid);
        }
      } else {
        operandStatusCodes[i] = new StatusCode(StatusCodes.Bad_FilterOperandInvalid);
      }
    }

    StatusCode operatorStatus = StatusCode.GOOD;

    try {
      Operator<?> operator = getOperator(filterOperator);
      operator.validate(context, operands);
    } catch (ValidationException e) {
      operatorStatus = e.getStatusCode();
    }

    return new ContentFilterElementResult(
        operatorStatus, operandStatusCodes, new DiagnosticInfo[0]);
  }

  /**
   * Part 4 §7.7.4.2: an ElementOperand index is valid only if it is greater than the index of the
   * element it is part of and it does not reference a non-existent element.
   */
  private static StatusCode validateElementOperand(
      ElementOperand operand, int elementIndex, int elementCount) {

    UInteger index = operand.getIndex();

    if (index == null || index.longValue() <= elementIndex || index.longValue() >= elementCount) {
      return new StatusCode(StatusCodes.Bad_FilterOperandInvalid);
    }

    return StatusCode.GOOD;
  }

  /**
   * Select the fields of an Event.
   *
   * <p>A field the Session of {@code context} may not read holds the StatusCode of the denial in
   * place of its value, {@code Bad_UserAccessDenied} for a Permission the user lacks (Part 4
   * §7.22.3). The server's {@link AccessController#checkEventFieldAccess} decides, and so can the
   * Node, by answering the read with {@code Bad_UserAccessDenied}. If the check of a field throws,
   * that field holds {@code Bad_InternalError}. The fields that {@linkplain RequiredEventFields
   * can't hold a StatusCode} are not checked: a Session that may receive the Event gets them.
   * Nothing is checked if {@code context} has no Session.
   *
   * @param context the Session to select the fields for, and its server.
   * @param selectClauses the clauses that select the fields.
   * @param eventNode the Event.
   * @return the fields, in the order of {@code selectClauses}. A field the Event does not have, or
   *     that could not be read for another reason, is null.
   */
  public static Variant[] select(
      @NonNull FilterContext context,
      @NonNull SimpleAttributeOperand[] selectClauses,
      @NonNull BaseEventTypeNode eventNode) {

    Session session = context.getSession().orElse(null);

    if (session == null) {
      return Arrays.stream(selectClauses)
          .map(operand -> selectField(context, operand, eventNode, null))
          .toArray(Variant[]::new);
    }

    // One scope for all the fields, so the Session's Roles are mapped once per Event. It is always
    // a new one: an Event can fire from inside a Read, which has a scope of its own.
    try (var ignored = RolePermissionsReadScope.open(session)) {
      return Arrays.stream(selectClauses)
          .map(operand -> selectField(context, operand, eventNode, session))
          .toArray(Variant[]::new);
    }
  }

  /** Select one field, checked for {@code session} unless that is {@code null}. */
  private static Variant selectField(
      @NonNull FilterContext context,
      @NonNull SimpleAttributeOperand operand,
      @NonNull BaseEventTypeNode eventNode,
      @Nullable Session session) {

    try {
      UaNode targetNode = findTargetNode(context, operand, eventNode);

      if (targetNode == null) {
        return Variant.NULL_VALUE;
      }

      if (session == null || RequiredEventFields.isSelectedBy(operand)) {
        return readAttribute(context, operand, targetNode).value();
      }

      AccessResult accessResult = checkFieldAccess(context, session, operand, targetNode);

      if (accessResult instanceof AccessResult.Denied denied) {
        return new Variant(denied.statusCode());
      }

      DataValue value = readAttribute(context, operand, targetNode);

      // An attribute filter can deny the read itself.
      return value.statusCode().getValue() == StatusCodes.Bad_UserAccessDenied
          ? new Variant(value.statusCode())
          : value.value();
    } catch (UaException e) {
      return Variant.NULL_VALUE;
    }
  }

  /**
   * Check whether {@code session} may read the field {@code operand} selects from {@code
   * targetNode}. If the check throws, the field is denied and the Event keeps its other fields.
   */
  private static AccessResult checkFieldAccess(
      @NonNull FilterContext context,
      @NonNull Session session,
      @NonNull SimpleAttributeOperand operand,
      @NonNull UaNode targetNode)
      throws UaException {

    AttributeId attributeId = getAttributeId(operand);

    try {
      return context
          .getServer()
          .getAccessController()
          .checkEventFieldAccess(session, targetNode, attributeId);
    } catch (RuntimeException e) {
      LOGGER.error(
          "Error checking access to {} of Event field {}",
          attributeId,
          Arrays.toString(operand.getBrowsePath()),
          e);

      return new AccessResult.Denied(StatusCodes.Bad_InternalError);
    }
  }

  /**
   * Evaluate a where clause against an Event.
   *
   * <p>A field the Session of {@code context} may not read counts as null, as a field the Event
   * does not have does. Whether the Event passes would otherwise tell the user about a value that
   * {@link #select} withholds. The fields are checked as {@code select} checks them, so nothing is
   * checked if {@code context} has no Session.
   *
   * @param context the Session to evaluate the where clause for, and its server.
   * @param whereClause the where clause. Every Event passes one without elements.
   * @param eventNode the Event.
   * @return {@code true} if the Event passes.
   * @throws UaException if the where clause can't be evaluated.
   */
  public static boolean evaluate(
      @NonNull FilterContext context,
      @NonNull ContentFilter whereClause,
      @NonNull BaseEventTypeNode eventNode)
      throws UaException {

    ContentFilterElement[] elements = whereClause.getElements();

    if (elements == null || elements.length == 0) {
      return true;
    }

    Session session = context.getSession().orElse(null);

    if (session == null) {
      return evaluate(context, elements, eventNode);
    }

    // One scope for all the operands, so the Session's Roles are mapped once per where clause.
    try (var ignored = RolePermissionsReadScope.open(session)) {
      return evaluate(context, elements, eventNode);
    }
  }

  private static boolean evaluate(
      @NonNull FilterContext context,
      @NonNull ContentFilterElement[] elements,
      @NonNull BaseEventTypeNode eventNode)
      throws UaException {

    OperatorContext operatorContext = new DefaultOperatorContext(context, elements);

    Object result = evaluate(operatorContext, eventNode, elements[0]);

    if (result == null) {
      return false;
    } else if (result instanceof Boolean b) {
      return b;
    } else {
      throw new UaException(StatusCodes.Bad_ContentFilterInvalid);
    }
  }

  @Nullable
  private static Object evaluate(
      @NonNull OperatorContext context,
      @NonNull BaseEventTypeNode eventNode,
      @NonNull ContentFilterElement element)
      throws UaException {

    FilterOperator filterOperator = element.getFilterOperator();
    if (filterOperator == null) {
      throw new UaException(StatusCodes.Bad_FilterOperatorInvalid);
    }

    FilterOperand[] filterOperands =
        decodeOperands(context.getServer().getStaticEncodingContext(), element.getFilterOperands());

    Operator<?> operator = getOperator(filterOperator);

    return operator.apply(context, eventNode, filterOperands);
  }

  @NonNull
  private static FilterOperand[] decodeOperands(
      EncodingContext context, ExtensionObject @Nullable [] operandXos) throws UaException {

    if (operandXos == null) {
      return new FilterOperand[0];
    }

    var operands = new FilterOperand[operandXos.length];

    for (int i = 0; i < operandXos.length; i++) {
      Object decoded;
      try {
        decoded = operandXos[i].decode(context);
      } catch (Exception e) {
        throw new UaException(
            StatusCodes.Bad_FilterOperandInvalid, "operand " + i + " could not be decoded", e);
      }

      if (decoded instanceof FilterOperand operand) {
        operands[i] = operand;
      } else {
        throw new UaException(
            StatusCodes.Bad_FilterOperandInvalid, "operand " + i + " is not a FilterOperand");
      }
    }

    return operands;
  }

  @NonNull
  private static Operator<?> getOperator(@NonNull FilterOperator filterOperator) {
    return switch (filterOperator) {
      // Basic FilterOperators
      case Equals -> Operators.EQUALS;
      case IsNull -> Operators.IS_NULL;
      case GreaterThan -> Operators.GREATER_THAN;
      case LessThan -> Operators.LESS_THAN;
      case GreaterThanOrEqual -> Operators.GREATER_THAN_OR_EQUAL;
      case LessThanOrEqual -> Operators.LESS_THAN_OR_EQUAL;
      case Like -> Operators.LIKE;
      case Not -> Operators.NOT;
      case Between -> Operators.BETWEEN;
      case InList -> Operators.IN_LIST;
      case And -> Operators.AND;
      case Or -> Operators.OR;
      case Cast -> Operators.CAST;
      case BitwiseAnd -> Operators.BITWISE_AND;
      case BitwiseOr -> Operators.BITWISE_OR;

      // Complex FilterOperators
      case InView -> Operators.UNSUPPORTED;
      case OfType -> Operators.OF_TYPE;
      case RelatedTo -> Operators.UNSUPPORTED;
    };
  }

  @SuppressWarnings("unused")
  private static Object getAttribute(
      @NonNull FilterContext context,
      @NonNull AttributeOperand operand,
      @NonNull BaseEventTypeNode eventNode)
      throws UaException {

    // AttributeOperand is not allowed to be used in EventFilters... it's for the Query services.
    // Right now Query services are unsupported and this class exists to handle the application
    // of the whereClause of a ContentFilter to an event.
    throw new UaException(StatusCodes.Bad_EventFilterInvalid);
  }

  @Nullable
  private static Object getSimpleAttribute(
      @NonNull FilterContext context,
      @NonNull SimpleAttributeOperand operand,
      @NonNull BaseEventTypeNode eventNode)
      throws UaException {

    UaNode targetNode = findTargetNode(context, operand, eventNode);

    if (targetNode == null) {
      return null;
    }

    Session session = context.getSession().orElse(null);

    if (session == null || RequiredEventFields.isSelectedBy(operand)) {
      return readAttribute(context, operand, targetNode).value().value();
    }

    if (checkFieldAccess(context, session, operand, targetNode) instanceof AccessResult.Denied) {
      return null;
    }

    DataValue value = readAttribute(context, operand, targetNode);

    // An attribute filter can deny the read itself, and may leave the value next to the status.
    return value.statusCode().getValue() == StatusCodes.Bad_UserAccessDenied
        ? null
        : value.value().value();
  }

  /**
   * Find the Node {@code operand} names on {@code eventNode}.
   *
   * @return the Node, or {@code null} if the Event is not of the operand's type or has no such
   *     Node.
   */
  @Nullable
  private static UaNode findTargetNode(
      @NonNull FilterContext context,
      @NonNull SimpleAttributeOperand operand,
      @NonNull BaseEventTypeNode eventNode) {

    NodeId typeDefinitionId = operand.getTypeDefinitionId();

    if (typeDefinitionId != null && !typeDefinitionId.equals(NodeIds.BaseEventType)) {
      NodeId eventTypeDefinitionId = eventNode.getTypeDefinitionNode().getNodeId();

      boolean sameOrSubtype =
          typeDefinitionId.equals(eventTypeDefinitionId)
              || subtypeOf(eventTypeDefinitionId, typeDefinitionId, context.getServer());

      if (!sameOrSubtype) {
        return null;
      }
    }

    QualifiedName[] browsePath = operand.getBrowsePath();

    UaNode targetNode = eventNode;

    if (browsePath != null) {
      Predicate<UaNode> nodePredicate =
          n -> n.getNodeClass() == NodeClass.Object || n.getNodeClass() == NodeClass.Variable;

      ReferenceTypeTree referenceTypeTree =
          eventNode.getNodeContext().getServer().getReferenceTypeTree();

      Predicate<Reference> referencePredicate =
          r ->
              r.isForward()
                  && referenceTypeTree.isSubtypeOf(
                      r.getReferenceTypeId(), NodeIds.HierarchicalReferences);

      // find the Node relative to eventNode using browsePath.
      for (QualifiedName targetBrowsePath : browsePath) {
        targetNode =
            targetNode.findNode(targetBrowsePath, nodePredicate, referencePredicate).orElse(null);

        if (targetNode == null) break;
      }
    }

    return targetNode;
  }

  private static DataValue readAttribute(
      @NonNull FilterContext context,
      @NonNull SimpleAttributeOperand operand,
      @NonNull UaNode targetNode)
      throws UaException {

    return AttributeReader.readAttribute(
        context,
        targetNode,
        getAttributeId(operand),
        TimestampsToReturn.Neither,
        operand.getIndexRange(),
        QualifiedName.NULL_VALUE);
  }

  @NonNull
  private static AttributeId getAttributeId(@NonNull SimpleAttributeOperand operand)
      throws UaException {

    return AttributeId.from(operand.getAttributeId())
        .orElseThrow(() -> new UaException(StatusCodes.Bad_AttributeIdInvalid));
  }

  public static boolean subtypeOf(NodeId typeId, NodeId superTypeId, OpcUaServer server) {
    UaNode node = server.getAddressSpaceManager().getManagedNode(typeId).orElse(null);

    if (node instanceof ObjectTypeNode) {
      return getParentTypeDefinition(node, server)
          .map(Node::getNodeId)
          .map(id -> id.equals(superTypeId) || subtypeOf(id, superTypeId, server))
          .orElse(false);
    } else {
      return false;
    }
  }

  private static Optional<UaNode> getParentTypeDefinition(UaNode node, OpcUaServer server) {
    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();
    NamespaceTable namespaceTable = server.getNamespaceTable();

    return addressSpaceManager.getManagedReferences(node.getNodeId()).stream()
        .filter(Reference.SUBTYPE_OF)
        .flatMap(r -> r.getTargetNodeId().toNodeId(namespaceTable).stream())
        .findFirst()
        .flatMap(addressSpaceManager::getManagedNode);
  }

  static class DefaultOperatorContext implements OperatorContext {

    private final FilterContext filterContext;
    private final ContentFilterElement[] elements;

    // Indices of the elements currently being evaluated, used to detect ElementOperand cycles.
    private final Set<Integer> evaluatingElements = new HashSet<>();

    // Results of elements already evaluated for this event. Element evaluation has no side
    // effects within a single event, so an element referenced from more than one place is
    // evaluated once and its result (or failure) is reused.
    private final Map<Integer, ElementResult> elementResults = new HashMap<>();

    DefaultOperatorContext(FilterContext filterContext, ContentFilterElement[] elements) {
      this.filterContext = filterContext;
      this.elements = elements;
    }

    @Override
    public Optional<Session> getSession() {
      return filterContext.getSession();
    }

    @Override
    public OpcUaServer getServer() {
      return filterContext.getServer();
    }

    @Override
    public ContentFilterElement[] getElements() {
      return elements;
    }

    @Nullable
    @Override
    public Object resolve(FilterOperand operand, BaseEventTypeNode eventNode) throws UaException {
      if (operand instanceof LiteralOperand literalOperand) {
        return literalOperand.getValue().value();
      } else if (operand instanceof ElementOperand elementOperand) {
        UInteger index = elementOperand.getIndex();

        if (index == null || index.longValue() >= elements.length) {
          throw new UaException(
              StatusCodes.Bad_FilterOperandInvalid, "ElementOperand index out of range: " + index);
        }

        int elementIndex = index.intValue();

        ElementResult cached = elementResults.get(elementIndex);
        if (cached != null) {
          return cached.get();
        }

        // Guard against self- or mutually referential ElementOperands, which would otherwise
        // recurse until a StackOverflowError escaped the per-event handler.
        if (!evaluatingElements.add(elementIndex)) {
          throw new UaException(
              StatusCodes.Bad_FilterOperandInvalid,
              "ElementOperand cycle detected at index: " + elementIndex);
        }

        ElementResult result;
        try {
          result = ElementResult.value(evaluate(this, eventNode, elements[elementIndex]));
        } catch (UaException e) {
          result = ElementResult.failure(e);
        } finally {
          evaluatingElements.remove(elementIndex);
        }

        elementResults.put(elementIndex, result);

        return result.get();
      } else if (operand instanceof AttributeOperand ao) {
        return getAttribute(filterContext, ao, eventNode);
      } else if (operand instanceof SimpleAttributeOperand sao) {
        return getSimpleAttribute(filterContext, sao, eventNode);
      } else {
        throw new UaException(StatusCodes.Bad_FilterOperandInvalid);
      }
    }
  }

  /** The outcome of evaluating one ContentFilterElement: a value (possibly null) or a failure. */
  private record ElementResult(@Nullable Object value, @Nullable UaException failure) {

    static ElementResult value(@Nullable Object value) {
      return new ElementResult(value, null);
    }

    static ElementResult failure(UaException failure) {
      return new ElementResult(null, failure);
    }

    @Nullable Object get() throws UaException {
      if (failure != null) {
        throw failure;
      }
      return value;
    }
  }
}
