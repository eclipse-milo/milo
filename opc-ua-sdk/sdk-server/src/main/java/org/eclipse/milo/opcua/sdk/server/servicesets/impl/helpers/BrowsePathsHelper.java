/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.servicesets.impl.helpers;

import static java.util.Objects.requireNonNull;
import static org.eclipse.milo.opcua.sdk.server.servicesets.AbstractServiceSet.createResponseHeader;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.server.AccessContext;
import org.eclipse.milo.opcua.sdk.server.AddressSpace;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.BrowseContext;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.ReadContext;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.ReferenceResult.ReferenceList;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceManager;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePath;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePathResult;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePathTarget;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePath;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePathElement;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.TranslateBrowsePathsToNodeIdsRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.TranslateBrowsePathsToNodeIdsResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription;
import org.eclipse.milo.opcua.stack.core.util.Lists;

/**
 * Translates the BrowsePaths of a TranslateBrowsePathsToNodeIds request for the Session of an
 * {@link AccessContext}.
 *
 * <p>A path finds only what the Session would find by browsing each step. The {@link
 * AccessController} is asked about the starting Node and about every Node a path reaches. A path
 * whose starting Node the Session may not browse fails with the status of that denial, as Browse
 * does, and a Node the path reaches that the Session may not browse is treated as if it were not
 * there. A context without a Session is internal and is not checked.
 */
public class BrowsePathsHelper {

  private final AccessContext context;
  private final OpcUaServer server;

  public BrowsePathsHelper(AccessContext context, OpcUaServer server) {
    this.context = context;
    this.server = server;
  }

  /**
   * Translate the BrowsePaths of a client's request.
   *
   * @param request the client's request.
   * @return the response to the request.
   * @throws UaException with Bad_NothingToDo if the request has no BrowsePaths, or
   *     Bad_TooManyOperations if it has more than MaxNodesPerTranslateBrowsePathsToNodeIds.
   */
  public TranslateBrowsePathsToNodeIdsResponse translateBrowsePaths(
      TranslateBrowsePathsToNodeIdsRequest request) throws UaException {

    List<BrowsePath> browsePaths = Lists.ofNullable(request.getBrowsePaths());

    if (browsePaths.isEmpty()) {
      throw new UaException(StatusCodes.Bad_NothingToDo);
    }

    if (browsePaths.size()
        > server.getConfig().getLimits().getMaxNodesPerTranslateBrowsePathsToNodeIds().intValue()) {

      throw new UaException(StatusCodes.Bad_TooManyOperations);
    }

    List<BrowsePathResult> results = translate(browsePaths);
    ResponseHeader header = createResponseHeader(request);

    return new TranslateBrowsePathsToNodeIdsResponse(
        header, results.toArray(BrowsePathResult[]::new), new DiagnosticInfo[0]);
  }

  /**
   * Translate any number of BrowsePaths, such as those the server follows to answer another
   * service. The limit on the BrowsePaths of a client's request does not apply.
   *
   * @param browsePaths the BrowsePaths to translate.
   * @return a result for each of {@code browsePaths}, in the same order.
   */
  public List<BrowsePathResult> translate(List<BrowsePath> browsePaths) {
    var results = new ArrayList<BrowsePathResult>(browsePaths.size());

    // Shared by every path in this call, and only this call.
    var lookups = new Lookups(new HashMap<>(), new HashMap<>());

    // One access check covers the starting Node of every path.
    checkBrowseAccess(
        browsePaths.stream().map(BrowsePath::getStartingNode).filter(NodeId::isNotNull).toList(),
        lookups.browseAccess());

    for (BrowsePath browsePath : browsePaths) {
      results.add(translate(browsePath, lookups));
    }

    return results;
  }

  private BrowsePathResult translate(BrowsePath browsePath, Lookups lookups) {

    NodeId startingNode = browsePath.getStartingNode();
    RelativePath relativePath = browsePath.getRelativePath();

    if (startingNode.isNull()) {
      return new BrowsePathResult(
          new StatusCode(StatusCodes.Bad_NodeIdInvalid), new BrowsePathTarget[0]);
    }

    List<RelativePathElement> relativePathElements = Lists.ofNullable(relativePath.getElements());

    if (relativePathElements.isEmpty()) {
      return new BrowsePathResult(
          new StatusCode(StatusCodes.Bad_NothingToDo), new BrowsePathTarget[0]);
    }

    try {
      List<BrowsePathTarget> targets = follow(startingNode, relativePathElements, lookups);

      if (!targets.isEmpty()) {
        return new BrowsePathResult(StatusCode.GOOD, targets.toArray(new BrowsePathTarget[0]));
      } else {
        return new BrowsePathResult(
            new StatusCode(StatusCodes.Bad_NoMatch), new BrowsePathTarget[0]);
      }
    } catch (UaException e) {
      return new BrowsePathResult(e.getStatusCode(), new BrowsePathTarget[0]);
    }
  }

  /**
   * Follow {@code elements} from {@code startingNode} and return the targets of the last element.
   *
   * <p>Part 4 §5.9.4.1: "If a Node has multiple targets with the same BrowseName, the Server shall
   * return a list of NodeIds." Every Node that matches an intermediate element is followed, not
   * only the first, and the targets reached through any of them are returned. A Node reached
   * through several matches is followed once, and each target is returned once.
   *
   * @throws UaException with Bad_NoMatch if no Node matches an intermediate element, or as thrown
   *     by {@link #matches}.
   */
  private List<BrowsePathTarget> follow(
      NodeId startingNode, List<RelativePathElement> elements, Lookups lookups) throws UaException {

    Set<NodeId> nodeIds = Set.of(startingNode);

    for (RelativePathElement element : elements.subList(0, elements.size() - 1)) {
      var nextNodeIds = new LinkedHashSet<NodeId>();

      // Only Nodes on this Server have their BrowseNames read, so every match is one of them.
      for (ExpandedNodeId match : matches(nodeIds, element, lookups)) {
        match.toNodeId(server.getNamespaceTable()).ifPresent(nextNodeIds::add);
      }

      if (nextNodeIds.isEmpty()) {
        throw new UaException(StatusCodes.Bad_NoMatch);
      }

      nodeIds = nextNodeIds;
    }

    var targetIds = new LinkedHashSet<ExpandedNodeId>();

    for (ExpandedNodeId match : matches(nodeIds, elements.get(elements.size() - 1), lookups)) {
      targetIds.add(BrowseUtil.normalize(match, server.getNamespaceTable()));
    }

    return targetIds.stream().map(id -> new BrowsePathTarget(id, UInteger.MAX)).toList();
  }

  /**
   * Get the targets of {@code element}'s references from each of {@code nodeIds} whose BrowseName
   * matches the element's target name, in the order found.
   *
   * <p>A Node that can't be browsed, or has no target that passes the filters, contributes no
   * matches. Only if every Node fails is the first failure thrown, so a path through a single Node
   * fails the same way it would on its own.
   *
   * @throws UaException with Bad_BrowseNameInvalid if the element's target name is null, or the
   *     first failure from {@link #targetNodes} if it failed for every Node.
   */
  private List<ExpandedNodeId> matches(
      Set<NodeId> nodeIds, RelativePathElement element, Lookups lookups) throws UaException {

    QualifiedName targetName = element.getTargetName();

    if (targetName.isNull()) {
      throw new UaException(StatusCodes.Bad_BrowseNameInvalid);
    }

    var matches = new ArrayList<ExpandedNodeId>();

    UaException firstFailure = null;
    boolean browsedAny = false;

    for (NodeId nodeId : nodeIds) {
      try {
        for (TargetNode targetNode : targetNodes(nodeId, element, lookups)) {
          if (targetName.equals(targetNode.browseName())) {
            matches.add(targetNode.nodeId());
          }
        }

        browsedAny = true;
      } catch (UaException e) {
        if (firstFailure == null) {
          firstFailure = e;
        }
      }
    }

    if (!browsedAny && firstFailure != null) {
      throw firstFailure;
    }

    return matches;
  }

  /**
   * Get the Nodes that {@code element}'s references lead to from {@code nodeId} and that the
   * Session may browse, with their BrowseNames, before any matching on the element's target name.
   *
   * <p>Paths in one request often share their leading elements. Each Node and reference filter is
   * browsed and read once per request; later paths reuse the result from {@code lookups}.
   *
   * @throws UaException as thrown by {@link #browseTargets}.
   */
  private List<TargetNode> targetNodes(NodeId nodeId, RelativePathElement element, Lookups lookups)
      throws UaException {

    var key =
        new BrowseKey(
            nodeId,
            element.getReferenceTypeId(),
            element.getIncludeSubtypes(),
            element.getIsInverse());

    List<TargetNode> targetNodes = lookups.targetNodes().get(key);

    if (targetNodes == null) {
      List<ExpandedNodeId> targetNodeIds = browseTargets(key, lookups.browseAccess());
      List<QualifiedName> browseNames = readBrowseNames(targetNodeIds);

      targetNodes = new ArrayList<>(targetNodeIds.size());

      for (int i = 0; i < targetNodeIds.size(); i++) {
        targetNodes.add(new TargetNode(targetNodeIds.get(i), browseNames.get(i)));
      }

      lookups.targetNodes().put(key, targetNodes);
    }

    return targetNodes;
  }

  /**
   * Browse {@code key}'s Node and return the targets of the references that pass its ReferenceType
   * and direction filters, in reference order, without the targets the Session may not browse.
   *
   * <p>Each target is resolved against the ServerTable and NamespaceTable as Browse resolves its
   * targets, so a target written with this Server's URI is a Node here, checked and named like any
   * other. A target that can't be resolved is kept as written, and matches no target name.
   *
   * <p>A target the Session may not browse is left out the same way as a reference that isn't
   * there, so the result doesn't reveal it, and a path never continues through it. Only a starting
   * Node can therefore be one the Session may not browse, and browsing it fails with the status of
   * that denial (OPC 10000-3 §4.9.3).
   *
   * @throws UaException with the status of the denial if the Session may not browse the Node,
   *     Bad_NodeIdUnknown if the Node can't be browsed, or Bad_NoMatch if no target passes the
   *     filters.
   */
  private List<ExpandedNodeId> browseTargets(BrowseKey key, Map<NodeId, AccessResult> browseAccess)
      throws UaException {

    checkBrowseAccess(List.of(key.nodeId()), browseAccess);

    if (browseAccess.get(key.nodeId()) instanceof AccessResult.Denied denied) {
      throw new UaException(denied.statusCode());
    }

    NodeId referenceTypeId = key.referenceTypeId();

    var browseContext = new BrowseContext(server, context.getSession().orElse(null));

    var view = new ViewDescription(NodeId.NULL_VALUE, DateTime.NULL_VALUE, UInteger.valueOf(0));

    AddressSpace.ReferenceResult result =
        server.getAddressSpaceManager().browse(browseContext, view, List.of(key.nodeId())).get(0);

    if (!(result instanceof ReferenceList rl)) {
      throw new UaException(StatusCodes.Bad_NodeIdUnknown);
    }

    ReferenceTypeTree referenceTypeTree = server.getReferenceTypeTree();

    var targetNodeIds = new ArrayList<ExpandedNodeId>();

    // A symmetric Reference is forward from both of its ends, whichever way it is stored, so only
    // an element that isn't inverse follows it.
    for (Reference reference : BrowseUtil.symmetricAsForward(server, rl.references())) {
      NodeId typeId = reference.getReferenceTypeId();

      boolean typeMatches =
          referenceTypeId.isNull()
              || typeId.equals(referenceTypeId)
              || (key.includeSubtypes() && referenceTypeTree.isSubtypeOf(typeId, referenceTypeId));

      if (typeMatches && reference.isInverse() == key.isInverse()) {
        ExpandedNodeId targetNodeId = reference.getTargetNodeId();

        targetNodeIds.add(
            BrowseUtil.normalize(targetNodeId, server.getServerTable(), server.getNamespaceTable())
                .orElse(targetNodeId));
      }
    }

    // A target on another Server has no Node here to check, and never matches a target name.
    List<NodeId> localTargetNodeIds =
        targetNodeIds.stream()
            .flatMap(id -> id.toNodeId(server.getNamespaceTable()).stream())
            .toList();

    checkBrowseAccess(localTargetNodeIds, browseAccess);

    targetNodeIds.removeIf(id ->
        id.toNodeId(server.getNamespaceTable())
            .map(nodeId -> !browseAccess.get(nodeId).isAllowed())
            .orElse(false));

    if (targetNodeIds.isEmpty()) {
      throw new UaException(StatusCodes.Bad_NoMatch);
    }

    return targetNodeIds;
  }

  /**
   * Ask the {@link AccessController} whether the Session may browse each of {@code nodeIds} that
   * isn't in {@code browseAccess} yet, in one call, and record the answers there.
   *
   * <p>Without a Session the request is internal, and every Node may be browsed.
   *
   * <p>If that call throws, the Nodes are checked again one at a time, so the failure only affects
   * the Node that caused it. A Node whose own check throws, or gets no answer, may not be browsed,
   * and a path that starts there fails with Bad_InternalError.
   */
  private void checkBrowseAccess(
      Collection<NodeId> nodeIds, Map<NodeId, AccessResult> browseAccess) {

    List<NodeId> unchecked =
        nodeIds.stream().filter(nodeId -> !browseAccess.containsKey(nodeId)).distinct().toList();

    if (unchecked.isEmpty()) {
      return;
    }

    Session session = context.getSession().orElse(null);

    if (session == null) {
      unchecked.forEach(nodeId -> browseAccess.put(nodeId, AccessResult.ALLOWED));
      return;
    }

    AccessController accessController = server.getAccessController();

    try {
      Map<NodeId, AccessResult> results = accessController.checkBrowseAccess(session, unchecked);

      unchecked.forEach(nodeId -> browseAccess.put(nodeId, requireNonNull(results.get(nodeId))));
    } catch (Exception batchFailure) {
      for (NodeId nodeId : unchecked) {
        try {
          AccessResult result =
              accessController.checkBrowseAccess(session, List.of(nodeId)).get(nodeId);

          browseAccess.put(nodeId, requireNonNull(result));
        } catch (Exception failure) {
          browseAccess.put(nodeId, new AccessResult.Denied(StatusCodes.Bad_InternalError));
        }
      }
    }
  }

  /**
   * Read the BrowseName of each target in {@code targetNodeIds}, in one Read through the {@link
   * AddressSpaceManager}, so each name is the one a Read of that Node returns to the Session.
   *
   * <p>A target on another Server, or whose Read fails, gets the null QualifiedName, which matches
   * no target name.
   *
   * @param targetNodeIds the targets to read the BrowseNames of.
   * @return the BrowseName of each target, in the order of {@code targetNodeIds}.
   */
  private List<QualifiedName> readBrowseNames(List<ExpandedNodeId> targetNodeIds) {
    var browseNames =
        new ArrayList<>(Collections.nCopies(targetNodeIds.size(), QualifiedName.NULL_VALUE));

    // Only targets on this Server are read; readIndices maps each Read back to its target.
    var readValueIds = new ArrayList<ReadValueId>(targetNodeIds.size());
    var readIndices = new ArrayList<Integer>(targetNodeIds.size());

    for (int i = 0; i < targetNodeIds.size(); i++) {
      Optional<NodeId> nodeId = targetNodeIds.get(i).toNodeId(server.getNamespaceTable());

      if (nodeId.isPresent()) {
        readValueIds.add(
            new ReadValueId(
                nodeId.get(), AttributeId.BrowseName.uid(), null, QualifiedName.NULL_VALUE));
        readIndices.add(i);
      }
    }

    List<DataValue> values = readAll(readValueIds);

    for (int i = 0; i < values.size(); i++) {
      if (values.get(i).value().value() instanceof QualifiedName browseName) {
        browseNames.set(readIndices.get(i), browseName);
      }
    }

    return browseNames;
  }

  /**
   * Read {@code readValueIds} in one call to the {@link AddressSpaceManager}.
   *
   * <p>If that call throws, read them again one at a time, so the failure only affects the
   * operation that caused it. An operation whose own Read throws gets a Bad_InternalError value.
   */
  private List<DataValue> readAll(List<ReadValueId> readValueIds) {
    AddressSpaceManager addressSpaceManager = server.getAddressSpaceManager();

    var readContext = new ReadContext(server, context.getSession().orElse(null));

    try {
      return addressSpaceManager.read(readContext, 0.0, TimestampsToReturn.Neither, readValueIds);
    } catch (Exception batchFailure) {
      var values = new ArrayList<DataValue>(readValueIds.size());

      for (ReadValueId readValueId : readValueIds) {
        try {
          DataValue value =
              addressSpaceManager
                  .read(readContext, 0.0, TimestampsToReturn.Neither, List.of(readValueId))
                  .get(0);

          values.add(value);
        } catch (Exception failure) {
          values.add(new DataValue(StatusCodes.Bad_InternalError));
        }
      }

      return values;
    }
  }

  /**
   * What one request has looked up so far.
   *
   * @param targetNodes the targets found from each Node browsed, by Node and reference filters.
   * @param browseAccess the {@link AccessController}'s answer for each Node it has been asked
   *     about.
   */
  private record Lookups(
      Map<BrowseKey, List<TargetNode>> targetNodes, Map<NodeId, AccessResult> browseAccess) {}

  /** A Node to browse, and the ReferenceType and direction filters to apply to its references. */
  private record BrowseKey(
      NodeId nodeId, NodeId referenceTypeId, boolean includeSubtypes, boolean isInverse) {}

  /**
   * A target of a browsed reference and its BrowseName, or the null QualifiedName if it couldn't be
   * read.
   */
  private record TargetNode(ExpandedNodeId nodeId, QualifiedName browseName) {}
}
