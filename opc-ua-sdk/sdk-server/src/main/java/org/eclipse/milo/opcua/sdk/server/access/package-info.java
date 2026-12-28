/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

/**
 * Authorization: whether a Session may read, write, browse, call, or manage a Node, which Events it
 * may receive, and how the decisions handed to MonitoredItems stay current.
 *
 * <p>The SDK's default Read, HistoryRead, Write, HistoryUpdate, Browse, Call, AddNodes,
 * DeleteNodes, AddReferences, and DeleteReferences paths consult the {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessController}. TranslateBrowsePathsToNodeIds checks
 * browse access through it, on the starting Node and on every Node a path reaches.
 * CreateMonitoredItems checks read access through it, and TransferSubscriptions rechecks read
 * access for transferred data items. Event MonitoredItems check access to their notifier and the
 * ReceiveEvents Permission through it before they deliver each Event, and access to each field they
 * send.
 *
 * <p>A Call can name the Method of an Object by the MethodId of the Object's type. The default
 * controller checks the Method the Call invokes, the one the Object itself has, whichever MethodId
 * the request holds (OPC 10000-4 §5.12.2.2).
 *
 * <p>Browse and TranslateBrowsePathsToNodeIds answer an operation whose starting Node the Session
 * may not browse with the status of the denial, {@code Bad_UserAccessDenied} for a missing Browse
 * Permission (OPC 10000-3 §4.9.3), as the other services answer their denied operations. A Node the
 * Session may not browse that they reach through a Reference is left out instead: Browse drops the
 * Reference, and a path does not continue through the Node.
 *
 * <p>BrowseNext returns previously filtered references without rechecking access. Applications must
 * enforce their policy for that path and for direct AddressSpace calls.
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.access.DefaultAccessController} decides from the
 * Node's access attributes as read for the requesting Session, so an application shapes its answers
 * through {@code RolePermissions}, through attribute filters that supply {@code UserAccessLevel},
 * {@code UserWriteMask}, {@code UserExecutable}, and {@code UserRolePermissions}, and through the
 * server's {@code RoleMapper}. Role permission checks always include the implicit {@code Anonymous}
 * Role alongside the Session's mapped Roles (OPC 10000-3 §4.9.1), and non-{@code
 * Read(RolePermissions)} checks consult {@link
 * org.eclipse.milo.opcua.sdk.server.access.FallbackUserRolePermissionsFilter} when a Node omits
 * public {@code RolePermissions} and {@code UserRolePermissions} attributes. When a Node carries a
 * {@link org.eclipse.milo.opcua.sdk.server.access.FallbackUserRolePermissionsFilter}, {@code
 * Write(RolePermissions)} and {@code Write(Historizing)} enforce the fallback policy against the
 * implicit {@code Anonymous} Role even when no {@code RoleMapper} is configured, and {@code
 * Read(RolePermissions)} enforces {@code ReadRolePermissions} when explicit public {@code
 * UserRolePermissions} are exposed. On the default Read service path, {@link
 * org.eclipse.milo.opcua.sdk.server.access.RolePermissionsReadScope} memoizes resolved role IDs and
 * {@code RolePermissions} filter-chain evaluations for the duration of a single synchronous Read so
 * access control and attribute reads do not invoke filters or {@code RoleMapper} twice. An
 * application whose rules go beyond attributes supplies its own controller through {@link
 * org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigBuilder#setAccessControllerFactory}.
 *
 * <h2>Role permissions</h2>
 *
 * <p>Every {@code UaNode} starts with {@link
 * org.eclipse.milo.opcua.sdk.server.access.RolePermissionsSupport#derivedUserRolePermissionsFilter()}
 * at the front of its filter chain, so setting a Node's {@code RolePermissions} is enough for them
 * to apply. For a Session, the filter answers {@code UserRolePermissions} with the entries for the
 * Session's Roles and removes from {@code UserAccessLevel}, {@code UserWriteMask}, and {@code
 * UserExecutable} what those Permissions withhold (OPC 10000-3 §8.55). The controller checks the
 * same Permissions itself. When the Session has roles, it checks Browse, Read and Write of a
 * Variable's Value, WriteAttribute, Call, the history Permissions, the node management Permissions,
 * and ReceiveEvents. ReadRolePermissions, WriteRolePermissions, and WriteHistorizing are checked
 * against the implicit {@code Anonymous} Role even without a {@code RoleMapper}. A client therefore
 * reads user access attributes that agree with the controller's decisions.
 *
 * <p>Browse governs more than Browse and TranslateBrowsePathsToNodeIds. When the Session has roles,
 * a Read of any attribute other than Value, {@code RolePermissions}, and {@code
 * UserRolePermissions} needs it too (OPC 10000-3 §8.55), NodeId and NodeClass included, and is
 * otherwise denied with {@code Bad_UserAccessDenied}. A data MonitoredItem on such an attribute is
 * still created and reports that status as its value. An event MonitoredItem names its notifier's
 * EventNotifier attribute, so it fails at creation when the Session can't browse the notifier, and
 * an existing one delivers nothing while the Session can't.
 *
 * <p>For a VariableType's Value write, the controller checks the ValueForVariableType bit of {@code
 * WriteMask} and {@code UserWriteMask} when those attributes are present.
 *
 * <p>Permissions only take rights away. A filter further down the chain supplies the value they are
 * removed from, and a filter ahead of the derived one changes what clients read but not what the
 * controller allows. A Node without {@code RolePermissions} or {@code UserRolePermissions} is
 * decided from its access attributes alone, and its {@code UserRolePermissions} answers {@code
 * Bad_AttributeIdInvalid}.
 *
 * <p>Within a Read, the first resolution of {@code RolePermissions} for a Node governs later
 * checks, even when no policy was present. A failed lookup remains a failure for the rest of that
 * Read. The next request resolves permissions afresh.
 *
 * <h2>Read access for MonitoredItems</h2>
 *
 * <p>A data MonitoredItem carries the read access result it was created with and enforces it on
 * every value (Part 4 §5.13.2.1), so something has to refresh that result as permissions change.
 * The sampling framework does so before every sample, asking the controller directly or, on its
 * cached policy, the {@link org.eclipse.milo.opcua.sdk.server.access.ReadAccessCache}. The cache is
 * keyed by Session, Node, and Attribute, keeps grants and denials alike, except a denial that says
 * the check could not be made and one from a check that could not read a Node's {@code
 * RolePermissions}. It has no time-to-live: an entry stays until {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessControlManager#invalidateReadAccess} drops it with
 * a {@link org.eclipse.milo.opcua.sdk.server.access.ReadAccessScope} or the Session closes, and is
 * answered only at the Session's access epoch it was decided at. After dropping entries the manager
 * tells every {@link org.eclipse.milo.opcua.sdk.server.access.ReadAccessListener}, for components
 * that refresh results on their own.
 *
 * <p>A queued value was sampled for the Session as it was at the time. An ActivateSession that
 * changes the Session's user identity or endpoint, or a TransferSubscriptions that moves the item,
 * therefore holds the item's queue back the moment it commits, without telling the item, and the
 * SDK's own {@link org.eclipse.milo.opcua.sdk.server.access.AccessController#checkReadAccess} for
 * the change releases it. That check asks the controller directly, never the cache. Another user
 * gets nothing the item queued; the same user gets what the check allows. See {@link
 * org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem}.
 *
 * <p>The attributes a check decides from can be unreadable, for example while a device is not ready
 * after a restart. The controller then denies with the status of the failed read, and {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult#isReadCheckFailure()}
 * tells that denial from one for want of rights. The item withholds its values under either.
 *
 * <p>The controller can also throw, for example because the {@code RoleMapper} it asks does. The
 * answer an item had may be the previous user's, so when the check for an ActivateSession throws,
 * every data item of the Session is denied with {@code Bad_InternalError}, which also says that the
 * check could not be made. A TransferSubscriptions whose check throws is refused.
 *
 * <p>A check that could not be made can succeed later without any change the SDK is told of, so
 * when an ActivateSession or a TransferSubscriptions leaves an item with such a denial, {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager#scheduleReadAccessRetry()}
 * checks the item again until a check can be made. This does not depend on who samples the item.
 *
 * <h2>Access to Events for event MonitoredItems</h2>
 *
 * <p>Which Events an event MonitoredItem delivers depends on the Session as well as on the item's
 * filter. When the Session has roles, an Event reaches it only if its Permissions include
 * ReceiveEvents on both the Node the Event's EventType field identifies and the Node its SourceNode
 * field identifies (OPC 10000-3 §8.55). An EventType or SourceNode restricts Events only when it
 * has {@code RolePermissions} or {@code UserRolePermissions}, or a {@link
 * org.eclipse.milo.opcua.sdk.server.access.FallbackUserRolePermissionsFilter} supplies permissions
 * for it; a null EventType or SourceNode, or one the AddressSpace does not know, restricts nothing.
 * Condition Events replayed by ConditionRefresh are checked like live Events; the RefreshStart,
 * RefreshEnd, RefreshRequired, and EventQueueOverflow Events describe the item itself and are
 * delivered without a check.
 *
 * <p>The Session also needs access to the notifier the item monitors, as it did to create the item.
 * The user may have changed since, so the item asks the {@link
 * org.eclipse.milo.opcua.sdk.server.access.ReadAccessCache} for each Event.
 *
 * <p>The fields of an Event the Session may receive are checked one by one with {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessController#checkEventFieldAccess}, from the
 * attributes of the Node each is read from. An Event's Nodes have the {@code RolePermissions} of
 * the EventType's Nodes they are instantiated from, and an application can set others before it
 * fires the Event. A field the Session may not read holds the status of the denial in place of its
 * value (OPC 10000-4 §7.22.3), and one whose check throws holds {@code Bad_InternalError}. EventId,
 * EventType, and ReceiveTime can't hold a status and are always sent. The where clause is evaluated
 * with the same checks. A field the Session may not read counts as null there, so that whether the
 * Event arrives does not depend on a value the item withholds.
 *
 * <p>Events arrive far more often than their types and sources change, so an item asks the {@link
 * org.eclipse.milo.opcua.sdk.server.access.ReceiveEventsAccessCache}, which is keyed by Session,
 * EventType, and SourceNode. It keeps grants and denials with {@code Bad_UserAccessDenied} or
 * {@code Bad_SecurityModeInsufficient}. A failed RolePermissions read can leave a managed Node's
 * derived UserRolePermissions empty. The controller preserves the failure status so a timeout
 * denies the current Event and the next Event gets a fresh check. The cache has no time-to-live.
 * The same {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessControlManager#invalidateReadAccess} that drops
 * read decisions drops the ReceiveEvents decisions for Events whose EventType or SourceNode the
 * scope covers, since a change to a role mapping or to a Node's {@code RolePermissions} can alter
 * both. A Subscription transferred to another Session asks that Session's own decisions. Each
 * decision is also tied to the {@link org.eclipse.milo.opcua.sdk.server.Session#getAccessEpoch()
 * access epoch} it was made at, which changes with the Session's identity and endpoint, so a
 * decision for the previous user or channel is never answered after the change, even before the
 * SDK's invalidation for it runs. The default controller resolves the Session's roles afresh for
 * each check, even inside a Read that memoizes them, because an Event can fire from within a Read
 * and its decision outlives that Read.
 *
 * <p>A queued Event was checked for the Session as it was when the Event arrived. An item publishes
 * its queue only while every Event in it was checked for the Session it is on now, at that
 * Session's current access epoch. An ActivateSession that changes the Session's user identity or
 * endpoint, or a TransferSubscriptions that moves the item, therefore holds the queue back the
 * moment it commits, without telling the item. The SDK then calls {@link
 * org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem#recheckQueuedEvents}, outside any
 * Subscription lock, which checks every queued Event again for the Session as it is now, drops the
 * Events it may not receive, and releases the rest. Publishing never waits on a check: an item held
 * back reports nothing, and its Events go out on a later cycle. A reactivation on another channel
 * leaves the Session's endpoint and security configuration unchanged during token validation.
 * Access checks can use both even when the validator itself fires an Event.
 *
 * <p>The recheck drops an Event queued for another user without a check, even one the new user may
 * receive, as a Subscription does with the NotificationMessages it keeps for Republish. The item
 * tells a change of user from the Session's {@link
 * org.eclipse.milo.opcua.sdk.server.Session#getUserEpoch() user epoch}, and a transfer keeps the
 * user only while the users it compared are still the two Sessions' users. A one-time Event dropped
 * this way is not sent again. The Events that describe the item itself belong to no user and stay
 * queued, and an item that may have dropped a Condition's Event asks the ConditionManager for a
 * RefreshRequired marker.
 *
 * <p>A NotificationMessage kept for Republish was sent to the Session as it was at the time. A
 * Subscription makes a kept message available only while it was sent to, or has since been checked
 * for, the Session the Subscription belongs to now, at that Session's current access epoch, so the
 * same two changes hold the kept messages back the moment they commit. The SDK then calls {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager#recheckRetainedMessages},
 * outside any Subscription lock. It discards the messages sent to another user without a check, and
 * for the rest asks {@link
 * org.eclipse.milo.opcua.sdk.server.access.AccessController#checkReadAccess} about the Nodes each
 * message's values came from, and takes the notifier and ReceiveEvents decisions for each of its
 * Events. It discards the messages the Session may not receive and makes the others available
 * again. A value is kept only on a grant; a Node the controller does not know counts against the
 * message. A message is kept or discarded whole, so one value or Event the Session may not receive
 * costs it the rest of that message.
 *
 * <h2>Ownership</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.sdk.server.access.AccessControlManager}, one per {@link
 * org.eclipse.milo.opcua.sdk.server.OpcUaServer}, owns the controller, the caches, and the
 * listeners. When a Session's identity or endpoint changes or a Subscription is transferred, the
 * SDK invalidates cached decisions and rechecks the affected data items, queued Events, and
 * NotificationMessages kept for Republish.
 *
 * <p>Successful Writes of {@code AccessLevel}, {@code AccessLevelEx}, {@code AccessRestrictions},
 * or {@code RolePermissions} invalidate both caches for the affected Nodes across all Sessions. The
 * next sample or Event gets a fresh decision. Applications must invalidate after committing their
 * own changes.
 *
 * <h2>Runtime boundaries</h2>
 *
 * <p>The controller runs on service request threads, on sampling threads, and on the threads that
 * fire Events. Its attribute reads go through the Node filter chain, so a filter that supplies an
 * access attribute must be quick and thread-safe and must not ask the controller in turn. The
 * caches are safe from any thread; an invalidation holds each cache's write lock while it scans, so
 * a scope's predicate must be cheap, and listeners run synchronously on the invalidating thread.
 *
 * <h2>Boundaries with other packages</h2>
 *
 * <p>{@code sampling} depends on this package and decides when to refresh; {@code ReadAccessPolicy}
 * lives there because how a group refreshes is a sampling concern. {@code items} owns the gate that
 * enforces a result. This package never reads values and never stores a result on an item.
 */
@NullMarked
package org.eclipse.milo.opcua.sdk.server.access;

import org.jspecify.annotations.NullMarked;
