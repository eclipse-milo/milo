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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.client.AddressSpace.BrowseOptions;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.NamespaceReference;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId.ServerReference;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePath;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePathResult;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePath;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePathElement;
import org.eclipse.milo.opcua.stack.core.util.Lists;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Browse and TranslateBrowsePathsToNodeIds see a symmetric Reference as forward from both of its
 * ends (#2323).
 *
 * <p>OPC 10000-3 §5.3.2: symmetric ReferenceTypes "imply the same semantic coming from the
 * SourceNode or the TargetNode. Therefore both directions are considered to be forward References."
 *
 * <p>OPC 10000-4 §5.9.2.2, browseDirection: "Symmetric References are always considered to be in
 * forward direction therefore the isForward flag is always set to TRUE and symmetric References are
 * not returned if browseDirection is set to INVERSE."
 *
 * <p>OPC 10000-4 §7.30, isInverse: "Only inverse references shall be followed if this value is
 * TRUE. Only forward references shall be followed if this value is FALSE."
 *
 * <p>Each pair of Folders is linked with {@link UaNode#addReference}, which stores the Reference on
 * its source and an inverse copy on its target, the usual way a model adds one. Browse and
 * TranslateBrowsePathsToNodeIds used to go by that stored direction, so the far end of a symmetric
 * Reference saw it as inverse.
 */
class SymmetricReferenceBrowseTest extends AbstractClientServerTest {

  private static final Named<NodeId> ANY_TYPE = named("any type", NodeId.NULL_VALUE);

  private static final Named<NodeId> ASSOCIATED_WITH =
      named("AssociatedWith", NodeIds.AssociatedWith);

  private static final Named<NodeId> NON_HIERARCHICAL_REFERENCES =
      named("NonHierarchicalReferences", NodeIds.NonHierarchicalReferences);

  private static final Named<NodeId> REPRESENTS_SAME_ENTITY_AS =
      named("RepresentsSameEntityAs", NodeIds.RepresentsSameEntityAs);

  private static final Named<NodeId> HAS_EFFECT = named("HasEffect", NodeIds.HasEffect);

  /** The name of each Folder, by NodeId. */
  private final Map<NodeId, String> names = new HashMap<>();

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    namespace.configure(
        (context, nodeManager) -> {
          Map<String, UaFolderNode> folders = new HashMap<>();

          for (String name : List.of("A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L")) {
            var folder =
                new UaFolderNode(
                    context, nodeId(name), newQualifiedName(name), LocalizedText.english(name));

            nodeManager.addNode(folder);
            folders.put(name, folder);
            names.put(folder.getNodeId(), name);
          }

          // A AssociatedWith B, symmetric, stored from A.
          link(folders.get("A"), NodeIds.AssociatedWith, folders.get("B"));

          // C RepresentsSameHardwareAs D, a symmetric subtype of RepresentsSameEntityAs.
          link(folders.get("C"), NodeIds.RepresentsSameHardwareAs, folders.get("D"));

          // E AssociatedWith F, stored from both ends.
          link(folders.get("E"), NodeIds.AssociatedWith, folders.get("F"));
          link(folders.get("F"), NodeIds.AssociatedWith, folders.get("E"));

          // G HasEffect H, not symmetric, the control.
          link(folders.get("G"), NodeIds.HasEffect, folders.get("H"));

          // I AssociatedWith J, stored from both ends, with I's target written with its namespace
          // URI. The inverse copy that J's Reference gives I has a namespace index instead.
          UaFolderNode i = folders.get("I");
          i.addReference(
              new Reference(
                  i.getNodeId(),
                  NodeIds.AssociatedWith,
                  nodeId("J").expanded(server.getNamespaceTable()),
                  true));
          link(folders.get("J"), NodeIds.AssociatedWith, i);

          // K AssociatedWith L, stored from both ends, with K's target written with this Server's
          // URI. The inverse copy that L's Reference gives K has a server index instead.
          UaFolderNode k = folders.get("K");
          k.addReference(
              new Reference(
                  k.getNodeId(),
                  NodeIds.AssociatedWith,
                  new ExpandedNodeId(
                      ServerReference.of(server.getConfig().getApplicationUri()),
                      NamespaceReference.of(namespace.getNamespaceIndex()),
                      nodeId("L").getIdentifier()),
                  true));
          link(folders.get("L"), NodeIds.AssociatedWith, k);
        });
  }

  Stream<Arguments> browses() {
    return Stream.of(
        // From the end it was stored on, and from the other end.
        arguments("A", BrowseDirection.Forward, ASSOCIATED_WITH, false, "B(fwd)"),
        arguments("A", BrowseDirection.Inverse, ASSOCIATED_WITH, false, "-"),
        arguments("A", BrowseDirection.Both, ASSOCIATED_WITH, false, "B(fwd)"),
        arguments("B", BrowseDirection.Forward, ASSOCIATED_WITH, false, "A(fwd)"),
        arguments("B", BrowseDirection.Inverse, ASSOCIATED_WITH, false, "-"),
        arguments("B", BrowseDirection.Both, ASSOCIATED_WITH, false, "A(fwd)"),

        // The References and NonHierarchicalReferences types are symmetric themselves.
        arguments("B", BrowseDirection.Forward, ANY_TYPE, true, "A(fwd)"),
        arguments("B", BrowseDirection.Forward, NON_HIERARCHICAL_REFERENCES, true, "A(fwd)"),

        // A symmetric subtype of the type browsed for.
        arguments("C", BrowseDirection.Forward, REPRESENTS_SAME_ENTITY_AS, true, "D(fwd)"),
        arguments("D", BrowseDirection.Forward, REPRESENTS_SAME_ENTITY_AS, true, "C(fwd)"),
        arguments("D", BrowseDirection.Inverse, REPRESENTS_SAME_ENTITY_AS, true, "-"),

        // Stored from both ends, so each end stores it as forward and as inverse.
        arguments("E", BrowseDirection.Forward, ASSOCIATED_WITH, false, "F(fwd)"),
        arguments("E", BrowseDirection.Inverse, ASSOCIATED_WITH, false, "-"),
        arguments("E", BrowseDirection.Both, ASSOCIATED_WITH, false, "F(fwd)"),

        // The same, with its two copies' targets written differently: one Reference still.
        arguments("I", BrowseDirection.Forward, ASSOCIATED_WITH, false, "J(fwd)"),
        arguments("I", BrowseDirection.Both, ASSOCIATED_WITH, false, "J(fwd)"),
        arguments("K", BrowseDirection.Both, ASSOCIATED_WITH, false, "L(fwd)"),

        // A Reference that isn't symmetric is still inverse from its target, even when browsed
        // for through NonHierarchicalReferences, which is symmetric: the Reference's own type
        // decides.
        arguments("H", BrowseDirection.Forward, HAS_EFFECT, false, "-"),
        arguments("H", BrowseDirection.Inverse, HAS_EFFECT, false, "G(inv)"),
        arguments("H", BrowseDirection.Both, NON_HIERARCHICAL_REFERENCES, true, "G(inv)"));
  }

  /**
   * OPC 10000-4 §5.9.2.2: Browse returns a symmetric Reference with isForward TRUE from either end,
   * and never for INVERSE. A Reference stored from both ends is one Reference, returned once.
   */
  @ParameterizedTest(name = "{0} {1} {2}, includeSubtypes={3}")
  @MethodSource("browses")
  void browseSeesSymmetricReferenceAsForwardFromBothEnds(
      String from,
      BrowseDirection direction,
      NodeId referenceTypeId,
      boolean includeSubtypes,
      String expected)
      throws UaException {

    BrowseResult result =
        client.browse(
            new BrowseDescription(
                nodeId(from),
                direction,
                referenceTypeId,
                includeSubtypes,
                uint(0),
                uint(BrowseResultMask.All.getValue())));

    // An empty list with a bad status would pass for "-".
    assertEquals(StatusCode.GOOD, result.getStatusCode());
    assertEquals(expected, describe(Lists.ofNullable(result.getReferences())));
  }

  /** The client's AddressSpace.browse passes the direction through and gets the server's answer. */
  @Test
  void addressSpaceBrowseSeesSymmetricReferenceAsForwardFromTarget() throws UaException {
    var options =
        new BrowseOptions(
            BrowseDirection.Forward,
            NodeIds.AssociatedWith,
            false,
            uint(0),
            uint(BrowseResultMask.All.getValue()),
            uint(0));

    List<ReferenceDescription> references = client.getAddressSpace().browse(nodeId("B"), options);

    assertEquals("A(fwd)", describe(references));
  }

  Stream<Arguments> translations() {
    return Stream.of(
        arguments("A", ASSOCIATED_WITH, false, false, "B", "B"),
        arguments("B", ASSOCIATED_WITH, false, false, "A", "A"),
        arguments("B", ASSOCIATED_WITH, true, false, "A", "Bad_NoMatch"),
        arguments("D", REPRESENTS_SAME_ENTITY_AS, false, true, "C", "C"),
        arguments("H", HAS_EFFECT, true, false, "G", "G"),

        // The forward copy that is kept is written with this Server's URI, and still followed.
        arguments("K", ASSOCIATED_WITH, false, false, "L", "L"));
  }

  /**
   * OPC 10000-4 §7.30: a RelativePath element follows a symmetric Reference from either end when
   * isInverse is FALSE, and never when it is TRUE.
   */
  @ParameterizedTest(name = "from {0} {1}, isInverse={2}, includeSubtypes={3}, to {4}")
  @MethodSource("translations")
  void translateFollowsSymmetricReferenceForwardFromBothEnds(
      String from,
      NodeId referenceTypeId,
      boolean isInverse,
      boolean includeSubtypes,
      String targetName,
      String expected)
      throws UaException {

    var element =
        new RelativePathElement(
            referenceTypeId, isInverse, includeSubtypes, newQualifiedName(targetName));

    var path = new BrowsePath(nodeId(from), new RelativePath(new RelativePathElement[] {element}));

    BrowsePathResult result = client.translateBrowsePaths(List.of(path)).getResults()[0];

    String actual;
    if (result.getStatusCode().isGood()) {
      actual =
          Lists.ofNullable(result.getTargets()).stream()
              .map(target -> Objects.requireNonNullElse(name(target.getTargetId()), "?"))
              .collect(Collectors.joining(","));
    } else if (result.getStatusCode().getValue() == StatusCodes.Bad_NoMatch) {
      actual = "Bad_NoMatch";
    } else {
      actual = result.getStatusCode().toString();
    }

    assertEquals(expected, actual);
  }

  private NodeId nodeId(String name) {
    return newNodeId("Symmetric." + name);
  }

  /** Get the name of the Folder {@code nodeId} identifies, or null if it isn't one of them. */
  private @Nullable String name(ExpandedNodeId nodeId) {
    return nodeId.toNodeId(client.getNamespaceTable()).map(names::get).orElse(null);
  }

  /**
   * Describe the References to this test's Folders, such as "A(fwd)", sorted, or "-" if there are
   * none. A Browse of any type also returns each Folder's other References, which are left out.
   */
  private String describe(List<ReferenceDescription> references) {
    var described = new ArrayList<String>();

    for (ReferenceDescription reference : references) {
      String name = name(reference.getNodeId());

      if (name != null) {
        described.add(name + (reference.getIsForward() ? "(fwd)" : "(inv)"));
      }
    }

    Collections.sort(described);

    return described.isEmpty() ? "-" : String.join(",", described);
  }

  private static void link(UaNode source, NodeId referenceTypeId, UaNode target) {
    source.addReference(
        new Reference(source.getNodeId(), referenceTypeId, target.getNodeId().expanded(), true));
  }
}
