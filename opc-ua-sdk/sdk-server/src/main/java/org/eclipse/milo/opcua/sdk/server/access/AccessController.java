/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.access;

import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.AddNodesItem;
import org.eclipse.milo.opcua.stack.core.types.structured.AddReferencesItem;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteNodesItem;
import org.eclipse.milo.opcua.stack.core.types.structured.DeleteReferencesItem;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryUpdateDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.jspecify.annotations.Nullable;

public interface AccessController {

  /**
   * Check if the current Session has read access to the Nodes and Attributes identified by {@code
   * readValueIds}.
   *
   * <p>A Node the AddressSpace does not know can get {@link AccessResult#NODE_UNKNOWN}, which is
   * neither allowed nor denied. A caller that decides what to read branches on {@link
   * AccessResult#isDenied()}, so such a Node is still read and reports {@code Bad_NodeIdUnknown}.
   *
   * @param session the Session to check access for.
   * @param readValueIds the Nodes and Attributes to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link ReadValueId}.
   */
  Map<ReadValueId, AccessResult> checkReadAccess(Session session, List<ReadValueId> readValueIds);

  /**
   * Check if the current Session may read the history of the Nodes identified by {@code
   * historyReadValueIds}: the historical values of a Variable, or the historical Events of an
   * Object or View.
   *
   * <p>HistoryRead answers a denied operation with the denial's status and does not pass it to the
   * AddressSpace. As with {@link #checkReadAccess}, a Node the AddressSpace does not know can get
   * {@link AccessResult#NODE_UNKNOWN}; it is still passed on, and the AddressSpace answers {@code
   * Bad_NodeIdUnknown}.
   *
   * <p>HistoryRead also runs this check for a request that only releases continuation points.
   *
   * @param session the Session to check access for.
   * @param historyReadValueIds the Nodes to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link HistoryReadValueId}.
   */
  Map<HistoryReadValueId, AccessResult> checkHistoryReadAccess(
      Session session, List<HistoryReadValueId> historyReadValueIds);

  /**
   * Check if the current Session has write access to the Nodes and Attributes identified by {@code
   * writeValues}.
   *
   * @param session the Session to check access for.
   * @param writeValues the Nodes and Attributes to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link WriteValue}.
   */
  Map<WriteValue, AccessResult> checkWriteAccess(Session session, List<WriteValue> writeValues);

  /**
   * Check if the current Session may change the history of the Node each of {@code
   * historyUpdateDetails} identifies.
   *
   * <p>What an entry needs depends on what it does: inserting, replacing, and deleting history are
   * separate permissions (OPC 10000-3, 8.55).
   *
   * <p>HistoryUpdate looks up each result with the same {@link HistoryUpdateDetails} instance that
   * was passed in, sends the entries that are not denied to the AddressSpace, and answers each
   * denied entry with the status code of its denial.
   *
   * @param session the Session to check access for.
   * @param historyUpdateDetails the history updates to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link HistoryUpdateDetails}.
   */
  Map<HistoryUpdateDetails, AccessResult> checkHistoryUpdateAccess(
      Session session, List<HistoryUpdateDetails> historyUpdateDetails);

  /**
   * Check if the current Session has permission to browse the Nodes identified by {@code nodeIds}.
   *
   * <p>Browse and TranslateBrowsePathsToNodeIds answer an operation whose starting Node is denied
   * with the status code of its denial. A denied Node that they reach through a Reference is left
   * out of their results instead. When requested, Browse also checks the local TypeDefinitions of
   * Objects and Variables. If only the type is denied, Browse keeps the Reference and returns a
   * null {@code typeDefinition}.
   *
   * @param session the Session to check access for.
   * @param nodeIds the {@link NodeId}s of Nodes to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link NodeId}.
   */
  Map<NodeId, AccessResult> checkBrowseAccess(Session session, List<NodeId> nodeIds);

  /**
   * Check if the current Session has permission to call Methods on the Objects or ObjectTypes
   * identified in each {@link CallMethodRequest}.
   *
   * @param session the Session to check access for.
   * @param requests the {@link CallMethodRequest}s to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link CallMethodRequest}.
   */
  Map<CallMethodRequest, AccessResult> checkCallAccess(
      Session session, List<CallMethodRequest> requests);

  /**
   * Check if the current Session has permission to add the Nodes described by {@code nodesToAdd}.
   *
   * <p>The Nodes do not exist yet, so a decision is made from what each {@link AddNodesItem} asks
   * for: the parent Node it would be referenced from, the namespace of the requested NodeId, the
   * NodeClass, or the type definition.
   *
   * <p>AddNodes sends the items that are not denied to the AddressSpace and answers each denied
   * item with the status code of its denial.
   *
   * @param session the Session to check access for.
   * @param nodesToAdd the {@link AddNodesItem}s describing the Nodes to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link AddNodesItem}.
   */
  Map<AddNodesItem, AccessResult> checkAddNodesAccess(
      Session session, List<AddNodesItem> nodesToAdd);

  /**
   * Check if the current Session has permission to add References to the Nodes identified by {@code
   * referenceToAdd}.
   *
   * @param session the Session to check access for.
   * @param referencesToAdd the {@link AddReferencesItem}s identifying Nodes to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link AddReferencesItem}.
   */
  Map<AddReferencesItem, AccessResult> checkAddReferencesAccess(
      Session session, List<AddReferencesItem> referencesToAdd);

  /**
   * Check if the current Session has permission to delete Nodes identified by {@code
   * nodesToDelete}.
   *
   * @param session the Session to check access for.
   * @param nodesToDelete the {@link DeleteNodesItem}s identifying Nodes to check access for.
   * @return a Map containing the {@link AccessResult} for each {@link DeleteNodesItem}.
   */
  Map<DeleteNodesItem, AccessResult> checkDeleteNodesAccess(
      Session session, List<DeleteNodesItem> nodesToDelete);

  /**
   * Check if the current Session has permission to delete References from the Nodes identified by
   * {@code referencesToDelete}.
   *
   * @param session the Session to check access for.
   * @param referencesToDelete the {@link DeleteReferencesItem}s identifying the Nodes to check
   *     access for.
   * @return a Map containing the {@link AccessResult} for each {@link DeleteReferencesItem}.
   */
  Map<DeleteReferencesItem, AccessResult> checkDeleteReferencesAccess(
      Session session, List<DeleteReferencesItem> referencesToDelete);

  /**
   * Check if the current Session may receive an Event whose EventType field is {@code eventType}
   * and whose SourceNode field is {@code sourceNode}: the ReceiveEvents Permission (OPC 10000-3
   * §8.55).
   *
   * <p>An event MonitoredItem asks before it delivers each Event its filter passes, live Events and
   * the Condition Events ConditionRefresh replays alike, and holds back an Event whose result is a
   * denial. It asks through {@link ReceiveEventsAccessCache}, which keeps the answer for the
   * Session and the pair of Nodes until {@link AccessControlManager#invalidateReadAccess} drops it,
   * so the answer must depend only on the Session and the two Nodes. The RefreshStart, RefreshEnd,
   * RefreshRequired, and EventQueueOverflow Events tell a client about its own MonitoredItem and
   * are delivered without asking.
   *
   * <p>The default implementation allows every Event, so a controller that does not override it
   * delivers every Event, as before this check existed.
   *
   * @param session the Session to check access for.
   * @param eventType the Node the Event's EventType field identifies, or {@code null} if the Event
   *     has none.
   * @param sourceNode the Node the Event's SourceNode field identifies, or {@code null} if the
   *     Event has none.
   * @return the {@link AccessResult} for the Event; anything but a denial delivers it.
   */
  default AccessResult checkReceiveEventsAccess(
      Session session, @Nullable NodeId eventType, @Nullable NodeId sourceNode) {

    return AccessResult.ALLOWED;
  }

  /**
   * Check if the current Session may read {@code attributeId} of {@code node}, a Node an Event it
   * may receive takes one of its fields from (OPC 10000-4 §7.22.3).
   *
   * <p>An event MonitoredItem asks for each field its filter selects from an Event it delivers, and
   * sends the status of a denial in place of the field's value. It also asks for each field its
   * where clause compares, and a denied field counts as null there. It asks for every Event, and
   * the answer is not kept. The EventId, EventType, and ReceiveTime fields cannot hold a status, so
   * they are used without asking, and so are the fields of the RefreshStart, RefreshEnd,
   * RefreshRequired, and EventQueueOverflow Events.
   *
   * <p>The call is made on the thread that fires the Event. A Condition fires its Events while it
   * is locked, so an implementation must be quick and must not wait for another thread.
   *
   * <p>The Node is passed, not its NodeId, because the Nodes of most Events exist only while the
   * Event is delivered and no AddressSpace answers for them. Those of a Condition are in the
   * AddressSpace, except when ConditionRefresh replays the Event from copies of them.
   *
   * <p>The default implementation allows every field, so a controller that does not override it
   * delivers every field, as before this check existed. A controller that wraps {@link
   * DefaultAccessController} delegates this method to it to have the fields checked.
   *
   * @param session the Session to check access for.
   * @param node the Node the field is read from.
   * @param attributeId the attribute the field is read from.
   * @return the {@link AccessResult} for the field; anything but a denial sends its value.
   */
  default AccessResult checkEventFieldAccess(
      Session session, UaNode node, AttributeId attributeId) {

    return AccessResult.ALLOWED;
  }

  /** The result of an access control check. */
  sealed interface AccessResult {

    /** Access is allowed. */
    AccessResult ALLOWED = new Allowed();

    /** Access is denied due to an invalid attribute id. */
    AccessResult DENIED_ATTRIBUTE_ID_INVALID = new Denied(StatusCodes.Bad_AttributeIdInvalid);

    /** Access is denied because the Node's AccessLevel does not allow reading. */
    AccessResult DENIED_NOT_READABLE = new Denied(StatusCodes.Bad_NotReadable);

    /**
     * Access is denied because the Node does not allow writing: its AccessLevel for a Variable, or
     * its EventNotifier for the event history of an Object or View.
     */
    AccessResult DENIED_NOT_WRITABLE = new Denied(StatusCodes.Bad_NotWritable);

    /** Access is denied because the Node does not make its history available for reading. */
    AccessResult DENIED_HISTORY_NOT_READABLE =
        new Denied(StatusCodes.Bad_HistoryOperationUnsupported);

    /** Access is denied due to insufficient user access rights. */
    AccessResult DENIED_USER_ACCESS = new Denied(StatusCodes.Bad_UserAccessDenied);

    /** Access is denied due to insufficient security mode. */
    AccessResult DENIED_SECURITY_MODE = new Denied(StatusCodes.Bad_SecurityModeInsufficient);

    /**
     * No decision: the Node is not known to the AddressSpace, so there are no attributes to decide
     * from. Neither {@link #isAllowed()} nor {@link #isDenied()} is true.
     */
    AccessResult NODE_UNKNOWN = new NodeUnknown();

    /** Access is allowed. */
    record Allowed() implements AccessResult {}

    /**
     * No decision could be made because the AddressSpace does not know the Node.
     *
     * <p>A service that goes on to ask the AddressSpace for the Node, such as Read, proceeds and
     * lets the AddressSpace answer {@code Bad_NodeIdUnknown} as it would have anyway. A component
     * that refreshes a previous decision, such as the read access result of a MonitoredItem, leaves
     * that decision in place, the same as for a check that failed; a MonitoredItem whose decision
     * is a denial reports {@code Bad_NodeIdUnknown} in its place.
     */
    record NodeUnknown() implements AccessResult {}

    /**
     * Access is denied for the reason described by {@code statusCode}.
     *
     * @param statusCode the {@link StatusCode} describing the reason access is denied.
     */
    record Denied(StatusCode statusCode) implements AccessResult {
      public Denied(long code) {
        this(new StatusCode(code));
      }
    }

    /**
     * @return {@code true} if access is allowed.
     */
    default boolean isAllowed() {
      return this instanceof Allowed;
    }

    /**
     * @return {@code true} if access is denied.
     */
    default boolean isDenied() {
      return this instanceof Denied;
    }

    /**
     * @return {@code true} if this result is a decision, allowed or denied, rather than {@link
     *     #NODE_UNKNOWN}.
     */
    default boolean isDecision() {
      return this instanceof Allowed || this instanceof Denied;
    }

    /**
     * Whether this result of a read access check is a denial because the check could not be made,
     * such as when the attributes it decides from could not be read, rather than because the
     * Session may not read the Node.
     *
     * <p>Access is withheld as for any denial, but the answer says nothing about access rights and
     * can change without a change to them, for example when a device is ready again. A component
     * that keeps the result of a check has to check again rather than keep this one.
     *
     * <p>The status tells the two apart. {@code Bad_UserAccessDenied}, {@code Bad_NotReadable},
     * {@code Bad_SecurityModeInsufficient}, and {@code Bad_AttributeIdInvalid} deny the read. An
     * {@link AccessController} that denies with any other status has the read checked again.
     *
     * @return {@code true} if this is a denial with a status other than those four.
     */
    default boolean isReadCheckFailure() {
      if (this instanceof Denied denied) {
        long code = denied.statusCode().getValue();

        return code != StatusCodes.Bad_UserAccessDenied
            && code != StatusCodes.Bad_NotReadable
            && code != StatusCodes.Bad_SecurityModeInsufficient
            && code != StatusCodes.Bad_AttributeIdInvalid;
      }

      return false;
    }
  }
}
