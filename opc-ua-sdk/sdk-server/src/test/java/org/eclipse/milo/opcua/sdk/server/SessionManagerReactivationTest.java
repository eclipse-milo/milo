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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.channel.Channel;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.access.AccessController.AccessResult;
import org.eclipse.milo.opcua.sdk.server.access.DefaultAccessController;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessListener;
import org.eclipse.milo.opcua.sdk.server.access.ReadAccessScope;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.CompositeValidator;
import org.eclipse.milo.opcua.sdk.server.identity.DefaultUsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity;
import org.eclipse.milo.opcua.sdk.server.identity.Identity.UsernameIdentity;
import org.eclipse.milo.opcua.sdk.server.identity.IdentityTokenChannel;
import org.eclipse.milo.opcua.sdk.server.identity.IdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredEventItem;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultSessionServiceSet;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.sdk.server.subscriptions.SubscriptionManager;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.channel.SecureChannel;
import org.eclipse.milo.opcua.stack.core.channel.ServerSecureChannel;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ActivateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.CancelRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.CreateSessionRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFieldList;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.SignatureData;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.UserIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.UserNameIdentityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransportFactory;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * When {@link SessionManager} reports a re-activated Session's identity or endpoint change to its
 * listeners, and which Session service requests keep a Session alive.
 */
class SessionManagerReactivationTest {

  private static final String ENDPOINT_URL = "opc.tcp://localhost:4840/test";

  private static final String OTHER_ENDPOINT_URL = "opc.tcp://localhost:4840/other";

  /** A SourceNode whose Events only Sessions on the endpoint at {@link #OTHER_ENDPOINT_URL} get. */
  private static final NodeId OTHER_ENDPOINT_ONLY = new NodeId(1, "OtherEndpointOnly");

  /** The only SourceNode whose Events alice may receive. */
  private static final NodeId ALICE_RECEIVABLE = new NodeId(1, "AliceReceivable");

  private static final ReadValueId SERVER_STATUS =
      new ReadValueId(new NodeId(0, 2256), AttributeId.Value.uid(), null, null);

  private static final UserTokenPolicy ANONYMOUS_POLICY =
      new UserTokenPolicy("anonymous", UserTokenType.Anonymous, null, null, null);

  // No security policy URI: the password travels in the clear over the None channel.
  private static final UserTokenPolicy USERNAME_POLICY =
      new UserTokenPolicy("username", UserTokenType.UserName, null, null, null);

  // The password is encrypted with the Session's EphemeralKey.
  private static final UserTokenPolicy ENHANCED_USERNAME_POLICY =
      new UserTokenPolicy(
          "enhanced-username",
          UserTokenType.UserName,
          null,
          null,
          SecurityPolicy.ECC_nistP256_AesGcm.getUri());

  private static final OpcServerTransportFactory NO_OP_TRANSPORTS =
      transportProfile ->
          new OpcServerTransport() {
            @Override
            public void bind(
                ServerApplicationContext applicationContext, InetSocketAddress bindAddress) {}

            @Override
            public void unbind() {}
          };

  private static OpcUaServer server;
  private static SessionManager sessions;

  /** Runs inside every identity validation, until the test that sets it puts back the no-op. */
  private static volatile Consumer<IdentityTokenChannel> duringValidation = ignored -> {};

  /**
   * Whether to accept tokens under {@link #ENHANCED_USERNAME_POLICY}. The SDK's own validators
   * always reject them here, because they need a secured channel.
   */
  private static volatile boolean acceptEnhancedTokens = false;

  private final RecordingListener listener = new RecordingListener();
  private final RecordingInvalidations invalidations = new RecordingInvalidations();
  private final ServiceRequestContext channel = new TestServiceRequestContext(1L, ENDPOINT_URL);
  private final ServiceRequestContext replacementChannel =
      new TestServiceRequestContext(2L, ENDPOINT_URL);
  private final ServiceRequestContext otherEndpointChannel =
      new TestServiceRequestContext(3L, OTHER_ENDPOINT_URL);

  @BeforeAll
  static void setUpSharedServer() {
    EndpointConfig endpoint = endpointConfig("/test");
    EndpointConfig otherEndpoint = endpointConfig("/other");

    OpcUaServerConfig config =
        OpcUaServerConfig.builder()
            .setApplicationUri("urn:eclipse:milo:test:server")
            .setApplicationName(LocalizedText.english("test server"))
            .setProductUri("urn:eclipse:milo:test")
            .setCertificateManager(new DefaultCertificateManager())
            .setIdentityValidator(new HookedValidator())
            .setEndpoints(Set.of(endpoint, otherEndpoint))
            .setAccessControllerFactory(TestAccessController::new)
            .build();

    server = new OpcUaServer(config, NO_OP_TRANSPORTS);
    sessions = server.getSessionManager();
  }

  private static EndpointConfig endpointConfig(String path) {
    return EndpointConfig.newBuilder()
        .setBindAddress("localhost")
        .setBindPort(4840)
        .setHostname("localhost")
        .setPath(path)
        .setSecurityPolicy(SecurityPolicy.None)
        .setSecurityMode(MessageSecurityMode.None)
        .addTokenPolicy(ANONYMOUS_POLICY)
        .addTokenPolicy(USERNAME_POLICY)
        .addTokenPolicy(ENHANCED_USERNAME_POLICY)
        .build();
  }

  @AfterAll
  static void tearDownSharedServer() {
    if (sessions != null) {
      sessions.shutdown();
    }
  }

  @BeforeEach
  void setUp() {
    sessions.addSessionListener(listener);
    server.getAccessControlManager().addReadAccessListener(invalidations);
  }

  @AfterEach
  void tearDown() throws Exception {
    if (!sessions.getAllSessions().isEmpty()) {
      closeSession();
      listener.closed.get(10, SECONDS);
    }
    sessions.removeSessionListener(listener);
    server.getAccessControlManager().removeReadAccessListener(invalidations);
  }

  /**
   * Part 4 §5.7.3.1: ActivateSession on the Session's SecureChannel may replace its user identity.
   * A listener that derives anything from the identity must hear about that exactly once, after the
   * new identity is in place, and in order with the other lifecycle notifications. The first
   * activation is not an identity change; onSessionCreated already covers that Session.
   */
  @Test
  void sameChannelReactivationWithAnotherUserReportsTheIdentityChangeOnce() throws Exception {
    NodeId token = createSession();

    sessions.activateSession(channel, activateAnonymous(token));
    sessions.activateSession(channel, activateUsername(token, USERNAME_POLICY.getPolicyId()));
    closeSession();

    listener.closed.get(10, SECONDS);
    assertEquals(List.of("created", "identityChanged", "closed"), listener.events);
    UsernameIdentity identity =
        assertInstanceOf(UsernameIdentity.class, listener.identitiesSeen.get(0));
    assertEquals("alice", identity.getUsername(), "the listener sees the new identity");
    assertEquals(
        List.of(listener.closed.get()),
        invalidations.sessions(),
        "the Session's read access answers are invalidated once, for that Session only");
  }

  /**
   * Part 4 §5.7.2.1: the Server closes a Session only when no Service request arrives on it for the
   * whole Session timeout. Each successful ActivateSession is such a request, whether it activates
   * the Session, re-activates it on the same SecureChannel, or moves it to another one. Each of the
   * three paths has to record it, or the Session expires a timeout after CreateSession or the
   * previous request.
   */
  @Test
  void everySuccessfulActivationRestartsTheSessionTimeout() throws Exception {
    NodeId token = createSession();
    Session session = sessions.getAllSessions().iterator().next();

    long beforeActivation = nextMillis();
    sessions.activateSession(channel, activateAnonymous(token));
    assertLastContactNotBefore(beforeActivation, session, "first activation");

    long beforeReactivation = nextMillis();
    sessions.activateSession(channel, activateAnonymous(token));
    assertLastContactNotBefore(beforeReactivation, session, "same-channel re-activation");

    long beforeMove = nextMillis();
    sessions.activateSession(replacementChannel, activateAnonymous(token));
    assertLastContactNotBefore(beforeMove, session, "re-activation on another channel");
  }

  /**
   * Part 4 §5.7.3.1: a Client has to call ActivateSession before any Service request other than
   * CloseSession, or the Server closes the Session. Cancel is a Service request on the Session, so
   * it is refused and closes the Session like a Read would. Answering it Good left the Session open
   * and ready to be activated.
   */
  @Test
  void cancelBeforeActivateSessionIsRefusedAndClosesTheSession() throws Exception {
    NodeId token = createSession();
    var serviceSet = new DefaultSessionServiceSet(server);

    UaException cancelFailure =
        assertThrows(
            UaException.class,
            () -> serviceSet.onCancel(channel, new CancelRequest(requestHeader(token), uint(1))));
    assertEquals(StatusCodes.Bad_SessionNotActivated, cancelFailure.getStatusCode().value());

    UaException activateFailure =
        assertThrows(
            UaException.class, () -> sessions.activateSession(channel, activateAnonymous(token)));
    assertEquals(StatusCodes.Bad_SessionIdInvalid, activateFailure.getStatusCode().value());

    // The closed notification is queued. Wait for it, or it can reach the next test's listener.
    listener.closed.get(10, SECONDS);
  }

  // A re-activation that fails, here with a policy id the endpoint does not offer, leaves the
  // identity as it was, so there is no change to report.
  @Test
  void failedReactivationReportsNoIdentityChange() throws Exception {
    NodeId token = createSession();

    sessions.activateSession(channel, activateAnonymous(token));
    UaException failure =
        assertThrows(
            UaException.class,
            () -> sessions.activateSession(channel, activateUsername(token, "unknown-policy")));
    closeSession();

    listener.closed.get(10, SECONDS);
    assertEquals(List.of("created", "closed"), listener.events, failure.getMessage());
    assertEquals(List.of(), invalidations.sessions(), "nothing changed, nothing is invalidated");
  }

  /**
   * Part 4 §5.7.3.1: ActivateSession may move a Session onto a replacement SecureChannel. A
   * listener that derives anything from the Session's endpoint or security mode must hear about
   * that exactly once, after the move is committed, and in order with the other notifications.
   */
  @Test
  void reactivationOnAReplacementChannelReportsTheEndpointChangeOnce() throws Exception {
    NodeId token = createSession();

    sessions.activateSession(channel, activateAnonymous(token));
    sessions.activateSession(replacementChannel, activateAnonymous(token));
    closeSession();

    listener.closed.get(10, SECONDS);
    assertEquals(List.of("created", "endpointChanged", "closed"), listener.events);
    assertEquals(
        List.of(2L), listener.channelIdsSeen, "the listener sees the Session on its new channel");
    assertEquals(
        List.of(listener.closed.get()),
        invalidations.sessions(),
        "the Session's read access answers are invalidated once, for that Session only");
  }

  // A re-activation on another channel that fails, here because it presents another identity,
  // leaves the Session on its previous channel, so there is no change to report.
  @Test
  void failedReactivationOnAReplacementChannelReportsNoEndpointChange() throws Exception {
    NodeId token = createSession();

    sessions.activateSession(channel, activateAnonymous(token));
    UaException failure =
        assertThrows(
            UaException.class,
            () ->
                sessions.activateSession(
                    replacementChannel, activateUsername(token, USERNAME_POLICY.getPolicyId())));
    closeSession();

    listener.closed.get(10, SECONDS);
    assertEquals(List.of("created", "closed"), listener.events, failure.getMessage());
  }

  /**
   * A re-activation on another channel is validated before the Session moves to that channel, and
   * may fail. Until it commits, the Session's access decisions are made for the endpoint it is on.
   * An Event checked for the candidate endpoint while the identity is validated would otherwise be
   * queued, and published over the previous channel after the re-activation failed.
   */
  @Test
  void anEventDuringAFailedReactivationIsCheckedForTheEndpointTheSessionIsOn() throws Exception {
    NodeId token = createSession();
    sessions.activateSession(channel, activateAnonymous(token));
    Session session = sessions.getAllSessions().iterator().next();
    MonitoredEventItem item = putEventItem(session);

    try {
      BaseEventTypeNode event = event(NodeIds.BaseEventType, OTHER_ENDPOINT_ONLY, "candidate");
      SecurityConfiguration committed = session.getSecurityConfiguration();
      duringValidation =
          tokenChannel -> {
            // A custom access check can also consult the channel configuration and cache its
            // answer.
            assertSame(committed, session.getSecurityConfiguration());
            assertEquals(ENDPOINT_URL, session.getEndpoint().getEndpointUrl());
            assertEquals(OTHER_ENDPOINT_URL, tokenChannel.endpoint().getEndpointUrl());
            assertNotSame(committed, tokenChannel.securityConfiguration());
            item.onEvent(event);
          };

      assertThrows(
          UaException.class,
          () ->
              sessions.activateSession(
                  otherEndpointChannel, activateUsername(token, USERNAME_POLICY.getPolicyId())));

      assertSame(committed, session.getSecurityConfiguration());
      assertFalse(item.hasNotifications(), "the Event was checked for the Session's endpoint");
    } finally {
      duringValidation = ignored -> {};
      subscriptions(session.getSubscriptionManager()).clear();
    }
  }

  /**
   * Part 4 §5.13.2.1: a new user can have other read access than the previous one, so every data
   * item of the Session is re-checked before ActivateSession returns, whoever samples it, rather
   * than enforcing the previous user's answer until something else refreshes it.
   */
  @Test
  void identityChangeRechecksTheSessionsDataItemsBeforeActivateSessionReturns() throws Exception {
    NodeId token = createSession();
    sessions.activateSession(channel, activateAnonymous(token));
    Session session = sessions.getAllSessions().iterator().next();
    MonitoredDataItem item = putDataItem(session, AccessResult.DENIED_USER_ACCESS);

    try {
      sessions.activateSession(channel, activateUsername(token, USERNAME_POLICY.getPolicyId()));

      assertEquals(
          AccessResult.ALLOWED,
          item.getReadAccessResult(),
          "the answer for alice, who may read ServerStatus, replaced the previous user's");
    } finally {
      subscriptions(session.getSubscriptionManager()).clear();
    }
  }

  // The same for a move to a replacement channel, whose security mode feeds AccessRestrictions.
  @Test
  void endpointChangeRechecksTheSessionsDataItemsBeforeActivateSessionReturns() throws Exception {
    NodeId token = createSession();
    sessions.activateSession(channel, activateAnonymous(token));
    Session session = sessions.getAllSessions().iterator().next();
    MonitoredDataItem item = putDataItem(session, AccessResult.DENIED_SECURITY_MODE);

    try {
      sessions.activateSession(replacementChannel, activateAnonymous(token));

      assertEquals(
          AccessResult.ALLOWED,
          item.getReadAccessResult(),
          "the answer for the replacement channel replaced the previous channel's");
    } finally {
      subscriptions(session.getSubscriptionManager()).clear();
    }
  }

  /**
   * OPC 10000-4 §5.7.3.1: an Event queued for the previous user was checked against that user's
   * Permissions, and its fields were selected for that user. The identity change holds the queue
   * back and checks it again before ActivateSession returns.
   *
   * <p>Until #2428 that check released the queued Events the new user may receive, and this test
   * expected alice to get the one from her SourceNode. A change of user now drops every Event
   * queued for the previous user, so alice gets neither. The item publishes again by the time
   * ActivateSession returns: the Event that arrives next goes out, which it would not while the
   * queue was still held back.
   */
  @Test
  void identityChangeDropsTheEventsQueuedForThePreviousUserBeforeActivateSessionReturns()
      throws Exception {

    NodeId token = createSession();
    sessions.activateSession(channel, activateAnonymous(token));
    Session session = sessions.getAllSessions().iterator().next();
    MonitoredEventItem item = putEventItem(session);

    try {
      item.onEvent(event(NodeIds.BaseEventType, NodeIds.Server, "for anyone but alice"));
      item.onEvent(event(NodeIds.BaseEventType, ALICE_RECEIVABLE, "for alice"));
      assertTrue(item.hasNotifications(), "the anonymous user may receive both Events");

      sessions.activateSession(channel, activateUsername(token, USERNAME_POLICY.getPolicyId()));
      item.onEvent(event(NodeIds.BaseEventType, ALICE_RECEIVABLE, "after the change"));

      assertEquals(
          List.of("after the change"),
          drainMessages(item),
          "alice gets none of the Events queued for the previous user");
    } finally {
      subscriptions(session.getSubscriptionManager()).clear();
    }
  }

  /**
   * OPC 10000-6 §6.8.2: the server keeps an EphemeralKey until a token has used it, and a client
   * can't use the same one again, whether the server accepted its token or not. An anonymous token
   * doesn't use the key, so it must not take it away from the username token that follows.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theEphemeralKeyIsClearedOnceATokenHasUsedIt(boolean accepted) throws Exception {
    NodeId token = createSession();
    Session session = sessions.getAllSessions().iterator().next();
    var keyPair = new KeyPair(null, null);
    session.setUserTokenEphemeralKeyPair(keyPair, ByteString.of(new byte[64]));

    sessions.activateSession(channel, activateAnonymous(token));
    assertEquals(
        Optional.of(keyPair), session.getUserTokenEphemeralKeyPair(), "nothing has used the key");

    ActivateSessionRequest request =
        activateUsername(token, ENHANCED_USERNAME_POLICY.getPolicyId());
    acceptEnhancedTokens = accepted;
    try {
      if (accepted) {
        sessions.activateSession(channel, request);
      } else {
        assertThrows(UaException.class, () -> sessions.activateSession(channel, request));
      }
    } finally {
      acceptEnhancedTokens = false;
    }

    assertNotEquals(
        Optional.of(keyPair), session.getUserTokenEphemeralKeyPair(), "the key can be used again");
  }

  /**
   * ActivateSession requests can overlap. One that is still being validated must not clear the key
   * that the response to another has given to the client in the meantime.
   */
  @Test
  void aKeyIssuedDuringValidationIsKept() throws Exception {
    NodeId token = createSession();
    Session session = sessions.getAllSessions().iterator().next();
    session.setUserTokenEphemeralKeyPair(new KeyPair(null, null), ByteString.of(new byte[64]));

    var newKeyPair = new KeyPair(null, null);
    duringValidation =
        ignored -> session.setUserTokenEphemeralKeyPair(newKeyPair, ByteString.of(new byte[64]));
    acceptEnhancedTokens = true;
    try {
      sessions.activateSession(
          channel, activateUsername(token, ENHANCED_USERNAME_POLICY.getPolicyId()));
    } finally {
      acceptEnhancedTokens = false;
      duringValidation = ignored -> {};
    }

    assertEquals(Optional.of(newKeyPair), session.getUserTokenEphemeralKeyPair());
  }

  /**
   * Put an event item on the Server object into {@code session}'s Subscriptions, selecting each
   * Event's Message.
   */
  private MonitoredEventItem putEventItem(Session session) throws Exception {
    var item =
        new MonitoredEventItem(
            server,
            session,
            uint(2),
            uint(1),
            new ReadValueId(NodeIds.Server, AttributeId.EventNotifier.uid(), null, null),
            MonitoringMode.Reporting,
            TimestampsToReturn.Neither,
            uint(2),
            0.0,
            uint(10),
            true);

    var message =
        new SimpleAttributeOperand(
            NodeIds.BaseEventType,
            new QualifiedName[] {new QualifiedName(0, "Message")},
            AttributeId.Value.uid(),
            null);
    item.installFilter(
        new EventFilter(new SimpleAttributeOperand[] {message}, new ContentFilter(null)));

    Subscription subscription = mock(Subscription.class);
    when(subscription.getMonitoredItems()).thenReturn(Map.of(item.getId(), item));
    subscriptions(session.getSubscriptionManager()).put(uint(1), subscription);

    return item;
  }

  /** An Event of {@code eventType} from {@code sourceNode} whose Message is {@code message}. */
  private static BaseEventTypeNode event(NodeId eventType, NodeId sourceNode, String message)
      throws UaException {
    UaNodeContext nodeContext = mock(UaNodeContext.class);
    when(nodeContext.getServer()).thenReturn(server);

    UaVariableNode messageNode = mock(UaVariableNode.class);
    when(messageNode.getNodeClass()).thenReturn(NodeClass.Variable);
    when(messageNode.readAttribute(any(), eq(AttributeId.Value)))
        .thenReturn(new DataValue(new Variant(LocalizedText.english(message))));
    for (AttributeId accessLevel : List.of(AttributeId.AccessLevel, AttributeId.UserAccessLevel)) {
      when(messageNode.readAttribute(any(), eq(accessLevel)))
          .thenReturn(AccessLevel.toValue(AccessLevel.READ_ONLY));
    }

    BaseEventTypeNode event = mock(BaseEventTypeNode.class);
    when(event.getNodeContext()).thenReturn(nodeContext);
    when(event.getEventType()).thenReturn(eventType);
    when(event.getSourceNode()).thenReturn(sourceNode);
    when(event.findNode(eq(new QualifiedName(0, "Message")), any(), any()))
        .thenReturn(Optional.of(messageNode));

    return event;
  }

  /** Publish {@code item}'s queue, if it is not held back, and return each Event's Message. */
  private static List<String> drainMessages(MonitoredEventItem item) {
    var notifications = new ArrayList<UaStructuredType>();
    item.getNotifications(notifications, Integer.MAX_VALUE);

    return notifications.stream()
        .map(n -> ((LocalizedText) ((EventFieldList) n).getEventFields()[0].value()).text())
        .toList();
  }

  /**
   * Put a data item for ServerStatus into {@code session}'s Subscriptions, enforcing {@code result}
   * as if an earlier check had answered it.
   */
  private MonitoredDataItem putDataItem(Session session, AccessResult result)
      throws ReflectiveOperationException {

    var item =
        new MonitoredDataItem(
            server,
            session,
            uint(1),
            uint(1),
            SERVER_STATUS,
            MonitoringMode.Reporting,
            TimestampsToReturn.Both,
            uint(1),
            1000.0,
            uint(1),
            true);
    item.setReadAccessResult(result);

    Subscription subscription = mock(Subscription.class);
    when(subscription.getMonitoredItems()).thenReturn(Map.of(item.getId(), item));
    subscriptions(session.getSubscriptionManager()).put(uint(1), subscription);

    return item;
  }

  @SuppressWarnings("unchecked")
  private static Map<UInteger, Subscription> subscriptions(SubscriptionManager manager)
      throws ReflectiveOperationException {

    Field field = SubscriptionManager.class.getDeclaredField("subscriptions");
    field.setAccessible(true);
    return (Map<UInteger, Subscription>) field.get(manager);
  }

  /** Wait for the wall clock to tick, so a contact time recorded from now on is distinguishable. */
  private static long nextMillis() {
    long now = System.currentTimeMillis();
    long next;

    while ((next = System.currentTimeMillis()) == now) {
      Thread.onSpinWait();
    }

    return next;
  }

  private static void assertLastContactNotBefore(long millis, Session session, String request) {
    DateTime lastContact = session.getLastContactTime();

    assertNotNull(lastContact, request + " records no contact");
    assertTrue(
        lastContact.getJavaTime() >= millis,
        request + " does not record contact: " + lastContact.getJavaInstant());
  }

  private NodeId createSession() throws UaException {
    return sessions.createSession(channel, createSessionRequest()).getAuthenticationToken();
  }

  private void closeSession() {
    sessions.getAllSessions().forEach(session -> session.close(true));
  }

  private static CreateSessionRequest createSessionRequest() {
    return new CreateSessionRequest(
        requestHeader(NodeId.NULL_VALUE),
        new ApplicationDescription(
            "urn:test:client",
            "urn:test:client-product",
            LocalizedText.english("client"),
            ApplicationType.Client,
            null,
            null,
            null),
        null,
        ENDPOINT_URL,
        "test-session",
        NonceUtil.generateNonce(32),
        ByteString.NULL_VALUE,
        60_000.0,
        uint(0));
  }

  private static ActivateSessionRequest activateAnonymous(NodeId token) {
    return activateSessionRequest(token, null);
  }

  /** A username token for "alice" presented under {@code policyId}. */
  private ActivateSessionRequest activateUsername(NodeId token, String policyId) {
    var identityToken =
        new UserNameIdentityToken(
            policyId, "alice", ByteString.of("secret".getBytes(StandardCharsets.UTF_8)), null);

    return activateSessionRequest(
        token, ExtensionObject.encode(server.getStaticEncodingContext(), identityToken));
  }

  private static ActivateSessionRequest activateSessionRequest(
      NodeId token, @Nullable ExtensionObject userIdentityToken) {

    return new ActivateSessionRequest(
        requestHeader(token),
        new SignatureData(null, null),
        null,
        null,
        userIdentityToken,
        new SignatureData(null, null));
  }

  private static RequestHeader requestHeader(NodeId authToken) {
    return new RequestHeader(authToken, DateTime.now(), uint(1), uint(0), null, uint(10_000), null);
  }

  /**
   * The default controller, except that alice may receive only Events from {@link
   * #ALICE_RECEIVABLE}, that Events from {@link #OTHER_ENDPOINT_ONLY} go only to Sessions on the
   * endpoint at {@link #OTHER_ENDPOINT_URL}.
   */
  private static final class TestAccessController extends DefaultAccessController {

    TestAccessController(OpcUaServer server) {
      super(server);
    }

    @Override
    public AccessResult checkReceiveEventsAccess(
        Session session, @Nullable NodeId eventType, @Nullable NodeId sourceNode) {

      if (session.getIdentity() instanceof UsernameIdentity user
          && user.getUsername().equals("alice")
          && !ALICE_RECEIVABLE.equals(sourceNode)) {
        return AccessResult.DENIED_USER_ACCESS;
      }

      if (OTHER_ENDPOINT_ONLY.equals(sourceNode)
          && !OTHER_ENDPOINT_URL.equals(session.getEndpoint().getEndpointUrl())) {
        return AccessResult.DENIED_USER_ACCESS;
      }

      return AccessResult.ALLOWED;
    }
  }

  /** Accepts anonymous users and any password, running {@link #duringValidation} first. */
  private static final class HookedValidator implements IdentityValidator {

    private final IdentityValidator delegate =
        new CompositeValidator(
            AnonymousIdentityValidator.INSTANCE, new UsernameIdentityValidator(challenge -> true));

    @Override
    public Identity validateIdentityToken(
        Session session, UserIdentityToken token, UserTokenPolicy policy, SignatureData signature)
        throws UaException {

      throw new AssertionError("ActivateSession must supply the channel carrying the token");
    }

    @Override
    public Identity validateIdentityToken(
        Session session,
        UserIdentityToken token,
        UserTokenPolicy policy,
        SignatureData signature,
        IdentityTokenChannel channel)
        throws UaException {

      duringValidation.accept(channel);

      if (acceptEnhancedTokens
          && policy.equals(ENHANCED_USERNAME_POLICY)
          && token instanceof UserNameIdentityToken usernameToken) {
        return new DefaultUsernameIdentity(usernameToken.getUserName());
      }

      return delegate.validateIdentityToken(session, token, policy, signature, channel);
    }

    @Override
    public Set<UserTokenType> getSupportedTokenTypes() {
      return delegate.getSupportedTokenTypes();
    }
  }

  /** Records the order of notifications and what each change delivered. */
  private static final class RecordingListener implements SessionListener {

    final List<String> events = new CopyOnWriteArrayList<>();
    final List<Identity> identitiesSeen = new CopyOnWriteArrayList<>();
    final List<Long> channelIdsSeen = new CopyOnWriteArrayList<>();
    final CompletableFuture<Session> closed = new CompletableFuture<>();

    @Override
    public void onSessionCreated(Session session) {
      events.add("created");
    }

    @Override
    public void onSessionIdentityChanged(Session session) {
      events.add("identityChanged");
      identitiesSeen.add(session.getIdentity());
    }

    @Override
    public void onSessionEndpointChanged(Session session) {
      events.add("endpointChanged");
      channelIdsSeen.add(session.getSecureChannelId());
    }

    @Override
    public void onSessionClosed(Session session) {
      events.add("closed");
      closed.complete(session);
    }
  }

  /** Records the Session each read access invalidation was for. */
  private static final class RecordingInvalidations implements ReadAccessListener {

    final List<ReadAccessScope> scopes = new CopyOnWriteArrayList<>();

    @Override
    public void onReadAccessChanged(@NonNull ReadAccessScope scope) {
      scopes.add(scope);
    }

    List<Session> sessions() {
      return scopes.stream().map(scope -> scope.session().orElseThrow()).toList();
    }
  }

  /** A request arriving over an unsecured channel to a None endpoint. */
  private static final class TestServiceRequestContext implements ServiceRequestContext {

    private final ServerSecureChannel secureChannel = new ServerSecureChannel();
    private final String endpointUrl;

    TestServiceRequestContext(long channelId, String endpointUrl) {
      this.endpointUrl = endpointUrl;

      secureChannel.setChannelId(channelId);
      secureChannel.setSecurityPolicy(SecurityPolicy.None);
      secureChannel.setMessageSecurityMode(MessageSecurityMode.None);
    }

    @Override
    public String getEndpointUrl() {
      return endpointUrl;
    }

    @Override
    public TransportProfile getTransportProfile() {
      return TransportProfile.TCP_UASC_UABINARY;
    }

    @Override
    public Channel getChannel() {
      throw new UnsupportedOperationException();
    }

    @Override
    public SecureChannel getSecureChannel() {
      return secureChannel;
    }

    @Override
    public Optional<EndpointDescription> getEndpoint() {
      return Optional.empty();
    }

    @Override
    public Long receivedAtNanos() {
      return System.nanoTime();
    }

    @Override
    public InetAddress clientAddress() {
      return InetAddress.getLoopbackAddress();
    }
  }
}
