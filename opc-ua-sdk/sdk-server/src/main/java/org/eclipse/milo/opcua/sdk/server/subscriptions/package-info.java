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
 * Server-side Subscriptions and MonitoredItems (OPC UA Part 4 §5.13 and §5.12).
 *
 * <p>Each Session owns a {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager} that implements the
 * Subscription and MonitoredItem service sets for that Session. It creates {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription}s, validates and creates the
 * MonitoredItems that belong to them, and answers Publish requests from the shared {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.PublishQueue}. A Subscription can outlive its
 * Session through TransferSubscriptions, in which case it moves to the new Session's manager. A
 * request from the Session that already owns it renews its lifetime and returns {@code
 * Bad_NothingToDo} for that Subscription, leaving the Session's Publish requests alone (Part 4
 * §5.14.7.4 and §5.14.1.2, row 22).
 *
 * <h2>Data flow</h2>
 *
 * <p>CreateMonitoredItems reads the attributes it needs from the {@link
 * org.eclipse.milo.opcua.sdk.server.AddressSpace}, validates the request against them, and creates
 * a {@link org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem} or {@link
 * org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem}. Data items are handed to the owning
 * AddressSpace through {@code onDataItemsCreated}, and from then on the AddressSpace samples them
 * and pushes values with {@link org.eclipse.milo.opcua.sdk.server.items.DataItem#setValue}. Event
 * items are registered with the server's event notifier. Each item filters what it is given and
 * keeps a bounded queue of notifications. An event item also holds back each Event its Session may
 * not receive, as the server's {@link org.eclipse.milo.opcua.sdk.server.access.AccessController}
 * decides from the Session's access to the item's notifier and the ReceiveEvents Permission on the
 * Event's EventType and SourceNode (OPC 10000-3 §8.55); see {@link
 * org.eclipse.milo.opcua.sdk.server.access}. When the user, channel, or Session behind an event
 * item changes, the item holds its queue back until the queued Events are checked for the Session
 * as it is now, and drops those it may not receive. The Subscription's publishing timer drains
 * those queues into NotificationMessages and completes queued Publish requests with them.
 *
 * <p>Deletion can overtake an item's creation callbacks, including when a listener deletes the
 * Subscription from inside a callback. The server-wide data item listener still hears of the
 * deletion synchronously. The AddressSpace hears of it once its creation callback finishes, so it
 * never starts sampling an item after it has already stopped sampling it. The Subscription keeps
 * track of pending creations through a transfer. Neither callback waits for the other.
 *
 * <p>New items join a Subscription under its lock, and only if it still belongs to the Session that
 * created them. The manager's map and the Subscription's owner must agree. TransferSubscriptions
 * takes the same lock and verifies that the owner it checked still owns the Subscription before
 * moving it, and that the Subscription is still on the server, which expiry and deletion remove it
 * from. An overtaken transfer or creation returns {@code Bad_SubscriptionIdInvalid} for the
 * affected operations. A failed creation also releases its reserved quota. An item that joins while
 * a transfer checks read access for the new Session is checked for that Session before the
 * Subscription moves. DeleteMonitoredItems makes the same check under the lock before it removes
 * anything. A request that looked the Subscription up before a transfer, a deletion or the end of
 * the lifetime returns {@code Bad_SubscriptionIdInvalid}, so it neither deletes another Session's
 * items nor counts items out a second time.
 *
 * <p>The same ownership check protects changes to the Subscription, its monitored items and
 * triggering links, and acknowledgements in Publish. A delayed request cannot stop the new owner's
 * updates or retire a message it can still recover. ModifyMonitoredItems asks the AddressSpace to
 * revise parameters and validates Event filters before taking the lock. Under the lock it checks
 * the owner and applies the prepared changes to items that still belong to the Subscription. It
 * reports the changes to the AddressSpace after releasing the lock.
 *
 * <p>A Subscription is deleted under the same lock. DeleteSubscriptions, and a Session that closes
 * and deletes its Subscriptions, verify that the Session still owns the Subscription, then take it
 * off the Session and off the server and close it, as one step. A transfer and a deletion of the
 * same Subscription therefore can't both succeed. Whichever takes the lock second finds the
 * Subscription moved or gone: the transfer and DeleteSubscriptions return {@code
 * Bad_SubscriptionIdInvalid}, and a closing Session leaves a Subscription that has moved with its
 * new Session. The lifetime runs out under that lock too, so a deleted Subscription does not also
 * report {@code Bad_Timeout}. A Session that closes without deleting its Subscriptions only drops
 * them from its manager. They stay on the server for a transfer until their lifetime runs out.
 *
 * <p>Closing a Subscription can throw, from its state listener or from the scheduler that cancels
 * its timer, and it has left its Session and the server by then. The manager finishes the deletion
 * all the same: it reports it once, outside the lock, and releases the items' quota, and only then
 * lets the failure reach the caller. A closing Session first deletes its other Subscriptions and
 * answers its Publish requests, so none of them is still on the server when a callback runs.
 *
 * <p>A Session takes no more Subscriptions once it has begun to close. CreateSubscription and
 * TransferSubscriptions can reach a manager after its Session closed, because they resolve the
 * Session first and a transfer then checks read access outside any lock. Each asks the manager for
 * admission before it changes anything, and returns {@code Bad_SessionClosed} when the close came
 * first. One that was admitted just before the close holds the Subscription's lock until it is
 * done. A new Subscription is listed at once, and the close waits for that lock before it deletes
 * the Subscription with the Session's others.
 *
 * <p>A Subscription that a transfer is moving is listed only when the move ends, and a close never
 * waits for it. The transfer may itself be waiting for the close: the close can run on the
 * transfer's own thread, from the Subscription's setter, or on a thread that is moving another
 * Subscription to a Session the transfer is closing. The close calls no method of such a
 * Subscription either, since an application can override any of them, {@code getId} included, to
 * take the Subscription's lock. The manager reads a Subscription's id before it takes the lock that
 * guards its admissions, and under that lock it looks Subscriptions up by id and compares them by
 * identity. A close that deletes the Session's Subscriptions instead takes each arrival off the
 * server as it begins, before it answers its own Publish requests, so neither their callbacks nor
 * another transfer can find it. The transfer then deletes the arrival itself as its move ends,
 * under the lock it holds. It does so whether the move succeeded or failed, once the old Session
 * has given the Subscription up. A move that fails earlier has changed nothing, so the Subscription
 * stays with its old Session and goes back on the server. The old Session can also delete the
 * Subscription in that interval, from a callback as it is told of the transfer. That deletion
 * stands: the Subscription is not moved, deleted again or put back, and the transfer returns {@code
 * Bad_SubscriptionIdInvalid}. The Subscription is gone before the old Session's Publish responses
 * go out, whose callbacks could transfer it as well. The deletion is reported once no lock on the
 * Subscription is held, which is when the transfer releases it, or at the end of the publishing
 * cycle that the transfer runs in. A failure of the arrival to close is thrown there, and fails the
 * transfer or that cycle. Where the move had already failed, that failure is the one thrown. Either
 * way every Subscription that a closing Session took is deleted, and none is left on the server
 * without a live owner. A transfer whose arrival was deleted has still happened and answers Good,
 * but hands nothing over to the closed Session.
 *
 * <p>If the Subscription's setter throws after the old manager lets go and the new Session does not
 * delete the Subscription, neither Session lists it. Another Session can still transfer it. Until
 * then the server alone counts its items and releases them when the lifetime runs out.
 *
 * <p>{@code SubscriptionManager.transferSubscription} makes the whole move: the old Session is told
 * and gives the Subscription up, and the new Session lists it only once it owns it. The manager's
 * map is read without the Subscription's lock, so an earlier entry would be acted on. The method
 * runs only inside the service's {@code TransferPublishScope}, which holds the old Session's
 * Publish responses back until the lock is released, and fails without one before it changes
 * anything.
 *
 * <p>A Subscription makes one move at a time. A second TransferSubscriptions on another thread
 * waits for the lock, and finds the Subscription where the first one put it. The lock does not keep
 * out a request made on the thread that holds it, from a callback inside the move: the
 * Subscription's setter, or a Publish callback of a Session that closes there. The service refuses
 * such a request with {@code Bad_SubscriptionIdInvalid} while its {@code TransferPublishScope} for
 * the Subscription is open on that thread. The callbacks of the old Session's Publish responses run
 * once the scope has closed, and can transfer the Subscription on.
 *
 * <p>The ready check is a hint. If an item becomes unavailable before the publishing cycle gathers
 * notifications, the cycle can collect nothing. It then answers with a keep-alive if due or returns
 * the request to the Session's queue in its original arrival order. Even if another request filled
 * the queue during the gather, the oldest request is the one rejected. Neither path advances the
 * sequence number or adds a message for Republish.
 *
 * <p>A value the server can't encode costs only its own item. When a cycle's notifications can't be
 * encoded together, they are written again one value at a time, and each value that fails is sent
 * as a status in its place: {@code Bad_EncodingLimitsExceeded} if it is too large or too deeply
 * nested for the encoder, {@code Bad_EncodingError} otherwise. A data item gets a DataValue with
 * that status, no value, its own timestamps and its Overflow bit (Part 4 §7.25.2); an event field
 * holds that StatusCode (Part 4 §7.22.3). EventId, EventType and ReceiveTime can't hold a
 * StatusCode, so a MonitoredEventItem encodes each of them it selects as it selects an event's
 * fields, which costs a few dozen bytes of encoding per event. An event with one the server can't
 * encode is dropped there, before it is queued, and never reaches a NotificationMessage; the other
 * events and items are sent.
 *
 * <p>The Session's MaxResponseMessageSize is a limit on whole responses, which the transport
 * enforces: a NotificationMessage over it is answered with Bad_ResponseTooLarge, and so is a
 * Republish of it (Part 4 §5.14.5.1). Its sequence number is used, and it stays available for
 * Republish until acknowledged or discarded. Part 4 §7.22.3 also applies the limit to each event
 * field: a field over it is sent as {@code Bad_EncodingLimitsExceeded}, and an event whose EventId,
 * EventType or ReceiveTime is over it is dropped, as if it could not be encoded. That check is made
 * against the Session the event is selected for: an event queued when TransferSubscriptions moves
 * its Subscription to a Session with a smaller limit is not checked again, and a required field
 * over the new limit is sent as a StatusCode. Data change values get no per-value check; one over
 * the limit makes its Publish response too large.
 *
 * <p>When a NotificationMessage reaches its notification limit, the Subscription resumes with the
 * remaining MonitoredItems before it takes newly ready items. Only items that still belong to the
 * Subscription keep their place. A deleted item's queued values must never follow the Subscription
 * to another Session, since TransferSubscriptions checks only the items it moves.
 *
 * <p>At each publishing tick, a valid Publish request in the Session's queue renews the
 * Subscription's lifetime, even if no response is due yet or the queue is holding the request for a
 * possible status retry. With none, the lifetime counts down. Completed, expired or stale requests
 * do not count. Reserving a request for a status or handing it to the executor takes it out of the
 * queue (Part 4 §5.14.1.2, row 27).
 *
 * <p>The publishing timer is started again whatever a cycle throws, and each Publish request the
 * cycle took is answered, with a ServiceFault if the cycle failed before it responded.
 *
 * <p>Returning an unused request to the Session's queue can start a publishing cycle for another
 * Subscription on the same thread. Two Subscriptions could then each hold their own lock while
 * waiting for the other. The outermost cycle returns requests only after releasing its lock,
 * including requests from cycles that ran inside a response callback.
 *
 * <p>The PublishQueue holds a bounded number of Publish requests per Session. The bound is {@link
 * org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits#getMaxPublishRequestsPerSession}, or
 * one more than the Session's Subscription count if that is larger. A request that arrives when the
 * queue is full replaces the oldest one, which is answered with {@code Bad_TooManyPublishRequests}
 * (Part 4 §5.14.5.1).
 *
 * <p>A Publish request is answered with a NotificationMessage only while its Session is on the
 * SecureChannel the request arrived on. When ActivateSession moves the Session to another
 * SecureChannel, the requests still queued from the previous one are answered with {@code
 * Bad_SecureChannelIdInvalid}. So is any request from that channel that reaches {@code
 * SubscriptionManager.publish()} later, before it acknowledges anything, and any the queue receives
 * or hands out later (Part 4 §5.7.3.1). The client's requests on the new channel are then the first
 * in line.
 *
 * <p>Publish requests stay with the Session that received them. TransferSubscriptions removes a
 * waiting Subscription from its old queue. A delivery already on the executor checks ownership
 * under the Subscription's lock and returns an unused request to the old queue. A returned request
 * keeps its original place in arrival order, even if it is the oldest request and must be rejected
 * because the queue filled in the meantime. The former Session receives {@code
 * Good_SubscriptionTransferred} once, then uses its requests for its remaining Subscriptions or
 * receives {@code Bad_NoSubscription} (Part 4 §5.14.7.1 and §5.14.5.3).
 *
 * <p>The queue tracks outstanding requests on the executor and in publishing cycles as well as
 * those still queued. A ready response or fault claims its request by removing it from that set
 * under the queue lock. Closing the Session claims the entire remaining set for {@code
 * Bad_SessionClosed} under the same lock, even when the Subscriptions survive for transfer (Part 4
 * §5.7.4.1). Subscriptions selected for deletion leave transfer lookup before the first fault
 * callback runs. Each winner completes its futures after releasing the queue lock.
 *
 * <p>A Subscription that expires on a live Session returns its delayed deliveries to the queue and
 * leaves one {@code Bad_Timeout} status change for the oldest available request or the next
 * Publish. The queue reserves requests in arrival order. A status can start only after the transfer
 * or expiry has released its Subscription and the reserved request is ready. A nested callback may
 * release a later reservation first. If an earlier request is cancelled or fails to encode its
 * status, the next eligible request takes its place. Once encoding starts, another status can
 * proceed independently.
 *
 * <p>Until all pending statuses have been sent, the queue holds the surplus within its usual limit.
 * That leaves a request for a retry even if another Publish arrives during encoding. A successful
 * response releases the surplus immediately, including for calls made by its completion callbacks.
 * The same rule applies to new, returned and reclaimed requests. If the last Subscription has
 * expired, the surplus receives {@code Bad_NoSubscription} (Part 4 §5.14.1.1 and §5.14.5.3). Expiry
 * responses and faults from polling wait for the outermost publishing cycle to release its lock.
 *
 * <p>A Subscription keeps its place among waiters while its matched request is on the executor. If
 * the request is cancelled, the delivery checks under the publishing lock whether the Subscription
 * still needs a request from this Session. An earlier delivery may have already sent its
 * keep-alive. Once the lock is released, the queue can match the next request in priority order
 * without waiting for another publishing interval.
 *
 * <h2>Ownership</h2>
 *
 * <p>The AddressSpace owns sampling: when and how a value is read. This package owns everything the
 * specification makes the server responsible for regardless of the data source: request validation,
 * quotas, monitoring mode, filters and deadbands, queue overflow, sequence numbers, keep-alives,
 * and lifetime.
 *
 * <p>TransferSubscriptions moves the Subscription's MonitoredItems from the former Session's count
 * to the new Session's count under the Subscription's lock. The server-wide count stays the same.
 * The new Session's limit applies when it creates more items.
 *
 * <p>An Event item's registration with the server's EventNotifier follows the item across
 * transfers. Creation and SetMonitoringMode check the sampling state after the notifier call. A
 * concurrent mode change may have completed its call first. Both paths also check that the
 * Subscription is still open and still owns the item, in case a deletion already unregistered it.
 * Modifying an item's parameters leaves its mode and registration alone.
 *
 * <p>Read access control for data items is split. CreateMonitoredItems fails an item only for
 * denials that are not about read access, such as an AccessRestriction the channel does not
 * satisfy. Part 4 §5.13.2.1 requires an item the Session may not read to be created anyway and to
 * report {@code Bad_UserAccessDenied} or {@code Bad_NotReadable} in the Publish response, including
 * when access rights change later. A MonitoredDataItem therefore carries the result of the most
 * recent read access check, exposes it through {@link
 * org.eclipse.milo.opcua.sdk.server.items.DataItem#getReadAccessResult}, and replaces the values it
 * is given with the denial status while access is denied; this package seeds that result at create
 * time. It also re-checks every data item of a Session whose identity or endpoint changes, with
 * {@link org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager#refreshReadAccess}
 * from ActivateSession, and TransferSubscriptions checks the items it moves for their new Session,
 * whoever samples them. For every other change, keeping the result current is the server's
 * responsibility, and the server chooses where that happens: the sampling framework in {@link
 * org.eclipse.milo.opcua.sdk.server.sampling} refreshes it before every sample, an AddressSpace
 * that samples on its own can do the same through {@link
 * org.eclipse.milo.opcua.sdk.server.items.DataItem#setReadAccessResult}, or a component of the
 * server's own can refresh every item it knows of on configuration events, on any schedule that
 * bounds how stale a result can be. That method is safe to call from any thread alongside the
 * sampler's {@code setValue} and is idempotent, and results apply in call order, so a refresher
 * with several triggers must order its checks per item. Its overload that also takes the Session
 * and access epoch read before the check applies a result only if neither has changed since, so a
 * result checked before a transfer or an identity or endpoint change never replaces the answer the
 * SDK applied for it. An item whose result is never refreshed is stale, not unsafe: it keeps
 * enforcing the result it was created with.
 *
 * <p>A sampler's read access check governs subsequent samples. What a data item queued before a
 * transfer or a change of identity or endpoint was sampled for the Session as it was, so {@link
 * org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem} holds its queue back from Publish from
 * the moment the change commits until the SDK has checked the item for the Session as it is now.
 * ActivateSession, TransferSubscriptions, and a CreateMonitoredItems that such a change overtakes
 * each make that check and apply its answer. Each reads the item's count of moves before its check,
 * and the answer is applied only while the item is on that stay, so a check that two transfers
 * overtook by moving the item away and back changes nothing. Two of these checks can also overlap
 * on the same stay and at the same access epoch, such as a create's second check and the refresh of
 * the change that overtook the create. Each begins with the item before it calls the
 * AccessController, and the item keeps the decision of the check that began last, whichever answers
 * first. A new item is bound to the Session as its create-time check saw it and enforces that
 * check's denial from the start, also across a transfer. The denial is reported once the item has
 * joined its Subscription, and only if the Session is still as the check saw it, so a denial is
 * never queued for a Session the item was not on. Nothing is applied at that point, so a decision
 * that reached the item meanwhile stands. A sampler's own refresh governs the samples that follow
 * and never releases the queue. The answer of the SDK's check decides what the queue keeps.
 *
 * <ul>
 *   <li>Another user gets nothing the item queued, even one who may read the Node, as with the
 *       NotificationMessages kept for Republish below. The item also forgets the last sample that
 *       passed the filter, so neither a transfer's initial value nor a late result brings it back,
 *       and the next sample is reported whatever its value. A source that samples periodically
 *       delivers that sample within one sampling interval. A source that reports only changes
 *       leaves the client without a value until the Node next changes. The user has to stay the
 *       same along the item's whole way: each item records the Session and {@link
 *       org.eclipse.milo.opcua.sdk.server.Session#getUserEpoch() user epoch} its queue was sampled
 *       for, and a transfer hands that record on as it moves the item, and only if neither
 *       Session's user has changed since it compared them. Values that passed through a Session
 *       whose user changed are discarded even when a later transfer returns them to the first user.
 *   <li>The same user, activated again, on another channel, or on another Session after a transfer,
 *       keeps the queued samples the check allows, in order. On denial the item drops them, even if
 *       a denial already follows them, and withholds the last sample that passed the filter, since
 *       a transfer can request initial values after Publish drains the queue. That request moves
 *       with each item, and the answer that releases the item's queue sends the initial value in
 *       the same step. The value is sent once, whichever check answers first, and never after a
 *       Publish has already sent the queue.
 *   <li>A check that throws denies the item with {@code Bad_InternalError}, whatever it was
 *       answered before, since that can be the previous user's answer. The item is checked again
 *       until a check can be made. A transfer's own check is made before anything moves, so a
 *       transfer whose check throws is refused instead.
 *   <li>A check that decides nothing, because it left the item out or does not know the Node,
 *       discards the queued samples as a change of user does and releases the item, which would
 *       otherwise publish nothing until the Session changed again. The item keeps the answer it had
 *       and reports a denial it still enforces. A transfer's own check that a change of the new
 *       Session overtook is not applied, whatever it answered. A denial from it moves with the
 *       item, kept aside, and the item enforces it only here, when the first check to answer for
 *       the Session as it is decides nothing, so it never goes on under the answer from its old
 *       Session. That holds whether that check answers before the transfer has applied its own
 *       answers or after. A decision stands instead, and the denial kept aside is never reported
 *       and never comes back.
 * </ul>
 *
 * <p>The NotificationMessages a Subscription keeps for Republish are held to the same boundary.
 * Each was sent to the Session as it was at the time, and Republish would otherwise hand it to
 * whoever holds the Session or the Subscription now. After a transfer or a change of identity or
 * endpoint, the Subscription holds every kept message back from the moment the change commits:
 * Republish answers {@code Bad_MessageNotAvailable} for it, and Publish and TransferSubscriptions
 * leave it out of the available sequence numbers. {@link
 * org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager#recheckRetainedMessages} then
 * decides for the Session as it is now.
 *
 * <ul>
 *   <li>A message sent to another user is discarded, even if the new user may read the same Nodes.
 *       A change of user loses the messages the previous user had not acknowledged, and switching
 *       back does not restore them: the Session counts its changes of user in its {@link
 *       org.eclipse.milo.opcua.sdk.server.Session#getUserEpoch() user epoch}.
 *   <li>For the same user, the recheck asks the AccessController about the Nodes the values in each
 *       message came from, and checks each of its Events as the event item did: access to the
 *       notifier the item monitors, and the ReceiveEvents decision for the Event's EventType and
 *       SourceNode. Only a grant keeps a value: a Node the controller does not know counts against
 *       the message, since a kept value cannot be read again. A data item's own report that its
 *       Node may not be read counts as a value of that Node.
 * </ul>
 *
 * <p>The user has to stay the same along the Subscription's whole way. A Subscription counts the
 * changes of the user it publishes for: the changes of user of each Session while the Subscription
 * is on it, and the moves that do not keep the user. A kept message is recoverable only at the
 * count it was sent at. TransferSubscriptions reads the user epochs of both Sessions before it
 * compares their users, and the move keeps the count only if the Session the Subscription leaves is
 * still at the epoch read. A change of the new Session's user since its epoch was read counts as a
 * change on that Session. So the messages that passed through a Session whose user changed are
 * discarded even when the user changed back, or a later transfer returns the Subscription to the
 * first user. A kept message records these counts and neither a Session nor a user identity, and
 * the Subscription compares identities only through the transfer, outside its lock.
 *
 * <p>The transfer passes the two epochs to the three-argument {@code setSubscriptionManager} of the
 * Subscription and {@code setSession} of each event item. Both make the move through the
 * one-argument setter, so a subclass that overrides that setter still hears of every move. The
 * one-argument setter settles the count as it makes the move: it reads the user epoch of the
 * Session it leaves at that moment, and what a subclass builds once its call to the superclass has
 * returned is built for the user of the new Session. The transfer's comparison is for that one
 * move, from the owner the Subscription or item had when the transfer asked to the owner it asked
 * for, and is gone when the three-argument call returns or throws. Called on its own, the
 * one-argument setter moves to another Session without keeping the user, since nobody compared the
 * two. Called with the owner the Subscription or item already has, it moves nothing and keeps what
 * was built for the user.
 *
 * <p>The recheck discards the messages the Session may not have and makes the rest available again,
 * so a client that activates its Session again, reconnects on another channel, or moves its
 * Subscription to another Session of the same user can still recover what it missed (Part 4 §6.7).
 * A message is kept or discarded whole, since it is recovered whole: one value or Event the Session
 * may not receive costs it the other notifications in the message, and a message that holds an
 * item's report that its Node may not be read is discarded for a Session that still may not read
 * the Node. A message that holds a notification of unknown origin, which an event item reports for
 * what a subclass of the item added on its own, is discarded as well, since nothing says what to
 * check it against. TransferSubscriptions reports the available sequence numbers after this check
 * (Part 4 §5.14.7.2), and none if another transfer has moved the Subscription since. Republish is
 * answered only for the Session that owns the Subscription when the message is read.
 *
 * <p>The Events an event item has queued and not yet published follow the same rule. {@link
 * org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem} counts the changes of user as a
 * Subscription does, and {@link
 * org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem#recheckQueuedEvents} drops the Events
 * queued for another user without asking whether the new user may receive them. The same user keeps
 * the queued Events the notifier and ReceiveEvents checks allow, across an activation, a new
 * channel, or a transfer. A one-time Event dropped this way is not sent again, so a client that
 * changes the user of a Session should expect to miss the Events that were not yet published. The
 * RefreshStart, RefreshEnd, RefreshRequired, and EventQueueOverflow Events describe the item and
 * stay queued, and an item that may have dropped a Condition's Event asks for a RefreshRequired
 * marker, so the client knows to call ConditionRefresh.
 *
 * <p>A kept message belongs to the Session as it was when the message was sent, whatever its values
 * were queued for. A value an item queued before a change and published after it is in a message of
 * the Session as it is after the change, so discarding the previous user's kept messages does not
 * reach it. What an item may publish from its queue after a change is the item's decision,
 * described above.
 *
 * <p>A component that refreshes on its own schedule can learn of every data item on the server from
 * a {@link org.eclipse.milo.opcua.sdk.server.DataItemListener}, and of the events that change a
 * result between refreshes: {@link
 * org.eclipse.milo.opcua.sdk.server.DataItemListener#onDataItemsTransferred} when items move to
 * another Session, {@link
 * org.eclipse.milo.opcua.sdk.server.SessionListener#onSessionIdentityChanged} and {@link
 * org.eclipse.milo.opcua.sdk.server.SessionListener#onSessionEndpointChanged} when a Session's user
 * or security changes, a {@link org.eclipse.milo.opcua.sdk.server.access.ReadAccessListener} for
 * every {@link org.eclipse.milo.opcua.sdk.server.access.AccessControlManager#invalidateReadAccess},
 * and {@link org.eclipse.milo.opcua.sdk.server.Session#isClosed} to skip a Session that has closed
 * since it was last seen.
 */
package org.eclipse.milo.opcua.sdk.server.subscriptions;
