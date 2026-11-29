/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;

import com.google.common.collect.Sets;
import com.google.common.eventbus.EventBus;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.ReferenceTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.VariableTypeTree;
import org.eclipse.milo.opcua.sdk.server.access.AccessControlManager;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.conditions.ConditionManager;
import org.eclipse.milo.opcua.sdk.server.conditions.DefaultConditionManager;
import org.eclipse.milo.opcua.sdk.server.diagnostics.ServerDiagnosticsSummary;
import org.eclipse.milo.opcua.sdk.server.events.EventNotifierScope;
import org.eclipse.milo.opcua.sdk.server.events.TransientEvent;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.model.ObjectTypeInitializer;
import org.eclipse.milo.opcua.sdk.server.model.VariableTypeInitializer;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.namespaces.OpcUaNamespace;
import org.eclipse.milo.opcua.sdk.server.namespaces.ServerNamespace;
import org.eclipse.milo.opcua.sdk.server.nodes.factories.EventFactory;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.EventInstantiator;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.NodeInstantiator;
import org.eclipse.milo.opcua.sdk.server.nodes.instantiation.TypeModelCache;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTarget;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetHandle;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetListener;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetManager;
import org.eclipse.milo.opcua.sdk.server.reverse.ReverseConnectTargetSnapshot;
import org.eclipse.milo.opcua.sdk.server.servicesets.AttributeServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.DiscoveryServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.MethodServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.MonitoredItemServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.NodeManagementServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.QueryServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.Service;
import org.eclipse.milo.opcua.sdk.server.servicesets.SessionServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.SubscriptionServiceSet;
import org.eclipse.milo.opcua.sdk.server.servicesets.ViewServiceSet;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.sdk.server.typetree.DataTypeTreeBuilder;
import org.eclipse.milo.opcua.sdk.server.typetree.ObjectTypeTreeBuilder;
import org.eclipse.milo.opcua.sdk.server.typetree.ReferenceTypeTreeBuilder;
import org.eclipse.milo.opcua.sdk.server.typetree.VariableTypeTreeBuilder;
import org.eclipse.milo.opcua.stack.core.Diagnostic;
import org.eclipse.milo.opcua.stack.core.DiagnosticEncoder;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.ReturnDiagnostics;
import org.eclipse.milo.opcua.stack.core.ReturnDiagnostics.Level;
import org.eclipse.milo.opcua.stack.core.ServerTable;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaExceptionStatus;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeysListener;
import org.eclipse.milo.opcua.stack.core.channel.messages.ErrorMessage;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingManager;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateCompatibility;
import org.eclipse.milo.opcua.stack.core.security.CertificateGroup;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentitySelectionContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentitySelector;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateIdentitySelector;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfiles;
import org.eclipse.milo.opcua.stack.core.security.SecurityProviderResolver;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.DefaultDataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.core.util.Lazy;
import org.eclipse.milo.opcua.stack.core.util.LongSequence;
import org.eclipse.milo.opcua.stack.core.util.ManifestUtil;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;
import org.eclipse.milo.opcua.stack.transport.server.EndpointSelectionKey;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransportFactory;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hosts the address space, services, and transports for an OPC UA server application.
 *
 * <p>The standard address space is initialized during construction. Application components that
 * must start after that initialization but before the server becomes externally visible can be
 * registered with {@link #addLifecycleParticipant(Lifecycle)} before calling {@link #startup()}.
 * The server then owns their lifecycle through startup rollback or terminal shutdown.
 */
public class OpcUaServer extends AbstractServiceHandler {

  public static final String SDK_VERSION = ManifestUtil.read("X-SDK-Version").orElse("dev");

  static {
    Logger logger = LoggerFactory.getLogger(OpcUaServer.class);
    logger.info("Java version: {}", System.getProperty("java.version"));
    logger.info("Eclipse Milo OPC UA Stack version: {}", Stack.VERSION);
    logger.info("Eclipse Milo OPC UA Server SDK version: {}", SDK_VERSION);
  }

  private final Logger logger = LoggerFactory.getLogger(getClass());

  private final Map<UInteger, Subscription> subscriptions = new ConcurrentHashMap<>();
  private final AtomicLong monitoredItemCount = new AtomicLong(0L);

  private final NamespaceTable namespaceTable = new NamespaceTable();
  private final ServerTable serverTable = new ServerTable();

  private final AddressSpaceManager addressSpaceManager = new AddressSpaceManager(this);
  private final SessionManager sessionManager;

  private final List<DataItemListener> dataItemListeners = new CopyOnWriteArrayList<>();
  private final DataItemListener dataItemListener = new DataItemListenerDispatcher();

  private final EncodingManager encodingManager = DefaultEncodingManager.createAndInitialize();

  private final ObjectTypeManager objectTypeManager = new ObjectTypeManager();
  private final VariableTypeManager variableTypeManager = new VariableTypeManager();

  private final TypeModelCache typeModelCache = new TypeModelCache(this);
  private final NodeInstantiator nodeInstantiator = new NodeInstantiator(this);

  private final Lazy<DataTypeTree> dataTypeTree = new Lazy<>();
  private final Lazy<ObjectTypeTree> objectTypeTree = new Lazy<>();
  private final Lazy<ReferenceTypeTree> referenceTypeTree = new Lazy<>();
  private final Lazy<VariableTypeTree> variableTypeTree = new Lazy<>();

  private final DataTypeManager staticDataTypeManager =
      DefaultDataTypeManager.createAndInitialize(namespaceTable);

  private final DataTypeManager dynamicDataTypeManager =
      DefaultDataTypeManager.createAndInitialize(namespaceTable);

  private final Set<NodeId> registeredViews = Sets.newConcurrentHashSet();

  private final ServerDiagnosticsSummary diagnosticsSummary = new ServerDiagnosticsSummary(this);

  private final Lazy<List<ResolvedEndpoint>> resolvedEndpoints = new Lazy<>();
  private final Lazy<EndpointSelectionIndex> endpointSelectionIndex = new Lazy<>();
  private final Lazy<NoneEndpointKey[]> noneEndpointKeys = new Lazy<>();

  private record NoneEndpointKey(String transportProfileUri, String path) {}

  private final List<EndpointConfig> boundEndpoints = new CopyOnWriteArrayList<>();
  private final CertificateIdentitySelector endpointCertificateIdentitySelector =
      DefaultCertificateIdentitySelector.create();
  private final SecurityProviderResolver securityProviderResolver =
      SecurityProviderResolver.create();

  /**
   * SecureChannel id sequence, starting at a random value in [1..{@link Integer#MAX_VALUE}], and
   * wrapping back to 1 after {@link UInteger#MAX_VALUE}.
   */
  private final LongSequence secureChannelIds =
      new LongSequence(1L, UInteger.MAX_VALUE, new Random().nextInt(Integer.MAX_VALUE - 1) + 1);

  private final AtomicLong secureChannelTokenIds = new AtomicLong();

  private final Map<TransportProfile, OpcServerTransport> transports = new ConcurrentHashMap<>();

  // lifecycleState and the lifecycle futures are guarded by lifecycleLock.
  // lifecycleParticipants is mutated under the lock and only while state is NEW, so the startup
  // thread may iterate it unlocked once the state leaves NEW and registration is closed.
  // startedParticipants is written by the thread executing startup. A rollback reads it on a thread
  // started after those writes, and a shutdown only after startupFinished completes, which orders
  // the accesses.
  private final Object lifecycleLock = new Object();
  private final List<Lifecycle> lifecycleParticipants = new ArrayList<>();
  private final List<Lifecycle> startedParticipants = new ArrayList<>();

  private ServerLifecycleState lifecycleState = ServerLifecycleState.NEW;

  // A shutdown waits for startup on startupFinished, which nothing else depends on. Startup
  // completes it before startupCompletion, so the shutdown is released before any caller's callback
  // can run; a callback may itself wait for the shutdown. It carries the failures a startup
  // rollback
  // could not clean up, which are part of the shutdown's result.
  private @Nullable CompletableFuture<List<Throwable>> startupFinished;
  private @Nullable CompletableFuture<OpcUaServer> startupCompletion;
  private @Nullable CompletableFuture<OpcUaServer> shutdownCompletion;

  private final EventBus eventBus = new EventBus("server");
  private final EventFactory eventFactory = new EventFactory(this);
  private final EventInstantiator eventInstantiator = new EventInstantiator(this);
  private final EventNotifier eventNotifier = new ServerEventNotifier(this);
  private final ConditionManager conditionManager = new DefaultConditionManager(this);

  private final EncodingContext staticEncodingContext;
  private final EncodingContext dynamicEncodingContext;

  private final OpcUaNamespace opcUaNamespace;
  private final ServerNamespace serverNamespace;

  private final AccessControlManager accessControlManager;

  private final OpcUaServerConfig config;
  private final OpcServerTransportFactory transportFactory;
  private final ServerApplicationContext applicationContext;
  private final ReverseConnectTargetManager reverseConnectTargetManager;

  public OpcUaServer(OpcUaServerConfig config, OpcServerTransportFactory transportFactory) {
    this(config, transportFactory, new ServiceSets() {});
  }

  /**
   * Create an OpcUaServer using the service set implementations supplied by {@code serviceSets}.
   *
   * @param config the {@link OpcUaServerConfig}.
   * @param transportFactory the {@link OpcServerTransportFactory}.
   * @param serviceSets the {@link ServiceSets} supplying the service set implementations this
   *     server uses.
   */
  public OpcUaServer(
      OpcUaServerConfig config,
      OpcServerTransportFactory transportFactory,
      ServiceSets serviceSets) {

    this.config = config;
    this.transportFactory = transportFactory;

    applicationContext = new ServerApplicationContextImpl();
    reverseConnectTargetManager =
        new ReverseConnectTargetManager(
            applicationContext,
            applicationContext::getEndpointDescriptions,
            // Use a non-mutating lookup so target validation does not eagerly install transports
            // into the server's cache. Transports are populated by getOrCreateTransport during
            // endpoint binding, before the reverse-connect manager starts scheduling attempts.
            transports::get,
            config.getApplicationUri(),
            config.getExecutor(),
            config.getScheduledExecutorService(),
            config.getReverseConnectTargets());

    staticEncodingContext =
        new EncodingContext() {
          @Override
          public DataTypeManager getDataTypeManager() {
            return staticDataTypeManager;
          }

          @Override
          public EncodingManager getEncodingManager() {
            return encodingManager;
          }

          @Override
          public EncodingLimits getEncodingLimits() {
            return config.getEncodingLimits();
          }

          @Override
          public NamespaceTable getNamespaceTable() {
            return namespaceTable;
          }

          @Override
          public ServerTable getServerTable() {
            return serverTable;
          }
        };

    dynamicEncodingContext =
        new EncodingContext() {
          @Override
          public DataTypeManager getDataTypeManager() {
            return dynamicDataTypeManager;
          }

          @Override
          public EncodingManager getEncodingManager() {
            return encodingManager;
          }

          @Override
          public EncodingLimits getEncodingLimits() {
            return config.getEncodingLimits();
          }

          @Override
          public NamespaceTable getNamespaceTable() {
            return namespaceTable;
          }

          @Override
          public ServerTable getServerTable() {
            return serverTable;
          }
        };

    Stream<String> paths =
        config.getEndpoints().stream()
            .map(e -> EndpointUtil.getPath(e.getEndpointUrl()))
            .distinct();

    DiscoveryServiceSet discoveryServiceSet = serviceSets.createDiscoveryServiceSet(this);
    AttributeServiceSet attributeServiceSet = serviceSets.createAttributeServiceSet(this);
    MethodServiceSet methodServiceSet = serviceSets.createMethodServiceSet(this);
    MonitoredItemServiceSet monitoredItemServiceSet =
        serviceSets.createMonitoredItemServiceSet(this);
    NodeManagementServiceSet nodeManagementServiceSet =
        serviceSets.createNodeManagementServiceSet(this);
    QueryServiceSet queryServiceSet = serviceSets.createQueryServiceSet(this);
    SessionServiceSet sessionServiceSet = serviceSets.createSessionServiceSet(this);
    SubscriptionServiceSet subscriptionServiceSet = serviceSets.createSubscriptionServiceSet(this);
    ViewServiceSet viewServiceSet = serviceSets.createViewServiceSet(this);

    paths.forEach(
        path -> {
          addServiceSet(path, discoveryServiceSet);

          if (!path.endsWith("/discovery")) {
            addServiceSet(path, attributeServiceSet);
            addServiceSet(path, methodServiceSet);
            addServiceSet(path, monitoredItemServiceSet);
            addServiceSet(path, nodeManagementServiceSet);
            addServiceSet(path, queryServiceSet);
            addServiceSet(path, sessionServiceSet);
            addServiceSet(path, subscriptionServiceSet);
            addServiceSet(path, viewServiceSet);
          }
        });

    ObjectTypeInitializer.initialize(namespaceTable, objectTypeManager);

    VariableTypeInitializer.initialize(namespaceTable, variableTypeManager);

    serverTable.add(config.getApplicationUri());

    sessionManager = new SessionManager(this, config.getExecutor());

    accessControlManager = new AccessControlManager(this);

    opcUaNamespace = new OpcUaNamespace(this);
    opcUaNamespace.startup();

    serverNamespace = new ServerNamespace(this);
    serverNamespace.startup();
  }

  /**
   * Start this server and make its configured endpoints externally visible.
   *
   * <p>Registered lifecycle participants are started synchronously in registration order after the
   * standard address space and event facilities are available, but before the first passive
   * transport bind or reverse-connect attempt. If startup fails, each participant whose {@link
   * Lifecycle#startup()} call completed normally is shut down in reverse order before this future
   * fails.
   *
   * <p>Startup is single-flight. Concurrent and later calls join the first, and each caller
   * receives its own future, so cancelling or completing one affects neither startup, other
   * callers, nor a shutdown's wait for startup to finish. Once startup begins, the server is
   * terminal: a failed or shut-down server cannot be started again.
   *
   * <p>A {@link #shutdown()} requested before endpoints are bound abandons startup and fails this
   * future; a later request lets startup complete and then tears the server down.
   *
   * <p>Binding happens on the calling thread. Reverse-connect targets start after it, without
   * blocking the caller, so the returned future may complete on the server executor. A failed
   * startup rolls back on a thread of its own, as {@link #shutdown()} does, and the future fails
   * there.
   *
   * @return a future completed with this server when startup succeeds.
   */
  public CompletableFuture<OpcUaServer> startup() {
    CompletableFuture<List<Throwable>> finished;
    CompletableFuture<OpcUaServer> completion;

    synchronized (lifecycleLock) {
      if (startupCompletion != null) {
        return forCaller(startupCompletion);
      }
      if (lifecycleState != ServerLifecycleState.NEW) {
        return CompletableFuture.failedFuture(
            new IllegalStateException("cannot start server when state=" + lifecycleState));
      }

      lifecycleState = ServerLifecycleState.STARTING;
      startupFinished = finished = new CompletableFuture<>();
      startupCompletion = completion = new CompletableFuture<>();
    }

    try {
      startupInternal();
    } catch (Throwable t) {
      failStartup(t, finished, completion);
      return forCaller(completion);
    }

    // Startup validates targets internally; it runs after binding so the reverse-connect transport
    // lookup finds the bound transport without having to create one as a side effect.
    reverseConnectTargetManager
        .startupAsync()
        .whenComplete(
            (ignored, reverseConnectFailure) -> {
              Throwable failure = reverseConnectFailure;
              if (failure == null
                  && boundEndpoints.isEmpty()
                  && !reverseConnectTargetManager.hasSchedulableTargets()) {
                failure = new UaException(StatusCodes.Bad_ConfigurationError, "No endpoints bound");
              }

              if (failure != null) {
                failStartup(failure, finished, completion);
                return;
              }

              synchronized (lifecycleLock) {
                // A shutdown requested late in startup leaves state at SHUTTING_DOWN; startup
                // still succeeded, and that shutdown tears the server down once it has.
                if (lifecycleState == ServerLifecycleState.STARTING) {
                  lifecycleState = ServerLifecycleState.RUNNING;
                }
              }

              finishStartup(finished, completion, null, List.of());
            });

    return forCaller(completion);
  }

  private void failStartup(
      Throwable failure,
      CompletableFuture<List<Throwable>> finished,
      CompletableFuture<OpcUaServer> completion) {

    runTeardown(
        "milo-server-startup-rollback",
        () -> {
          List<Throwable> cleanupFailures = rollbackStartup(failure);

          synchronized (lifecycleLock) {
            if (lifecycleState == ServerLifecycleState.STARTING) {
              lifecycleState = ServerLifecycleState.STARTUP_FAILED;
            }
          }

          finishStartup(finished, completion, failure, cleanupFailures);
        });
  }

  /**
   * Release a shutdown's wait for startup, handing it what a rollback could not clean up, then tell
   * callers how startup ended. Callers' callbacks run as the completion completes, and one may wait
   * for that shutdown.
   */
  private void finishStartup(
      CompletableFuture<List<Throwable>> finished,
      CompletableFuture<OpcUaServer> completion,
      @Nullable Throwable failure,
      List<Throwable> cleanupFailures) {

    finished.complete(cleanupFailures);

    if (failure == null) {
      completion.complete(this);
    } else {
      completion.completeExceptionally(failure);
    }
  }

  private void startupInternal() throws UaException {
    // Reject ambiguous endpoint configurations before binding anything: two Session-capable
    // endpoints mapping to the same wire-observable selection key cannot be told apart at
    // OpenSecureChannel time, so runtime selection would depend on collection ordering.
    getEndpointSelectionIndex().validate();

    eventFactory.startup();
    eventInstantiator.startup();

    // Participants run application code that may request shutdown re-entrantly. Honor such a
    // request between participants, and once more before the server becomes externally visible.
    for (Lifecycle participant : lifecycleParticipants) {
      abortStartupIfShutdownRequested();
      participant.startup();
      startedParticipants.add(participant);
    }
    abortStartupIfShutdownRequested();

    bindEndpoints();
  }

  private void bindEndpoints() {
    List<ResolvedEndpoint> endpoints =
        getResolvedEndpoints().stream()
            .sorted(Comparator.comparing(e -> e.endpointConfig().getTransportProfile()))
            .toList();

    for (ResolvedEndpoint resolvedEndpoint : endpoints) {
      EndpointConfig endpoint = resolvedEndpoint.endpointConfig();

      logger.info(
          "Binding endpoint {} to {}:{} [{}/{}]",
          endpoint.getEndpointUrl(),
          endpoint.getBindAddress(),
          endpoint.getBindPort(),
          endpoint.getSecurityPolicy(),
          endpoint.getSecurityMode());

      TransportProfile transportProfile = endpoint.getTransportProfile();
      OpcServerTransport transport = getOrCreateTransport(transportProfile);

      if (transport != null) {
        try {
          var bindAddress =
              new InetSocketAddress(endpoint.getBindAddress(), endpoint.getBindPort());
          transport.bind(applicationContext, bindAddress);

          boundEndpoints.add(endpoint);
        } catch (Exception e) {
          logger.warn(
              "Failed to bind endpoint {} to {}:{} [{}/{}]",
              endpoint.getEndpointUrl(),
              endpoint.getBindAddress(),
              endpoint.getBindPort(),
              endpoint.getSecurityPolicy(),
              endpoint.getSecurityMode(),
              e);
        }
      } else {
        logger.warn("No OpcServerTransport for TransportProfile: {}", transportProfile);
      }
    }
  }

  private void abortStartupIfShutdownRequested() {
    synchronized (lifecycleLock) {
      if (lifecycleState != ServerLifecycleState.STARTING) {
        throw new IllegalStateException("server shutdown requested during startup");
      }
    }
  }

  /**
   * Register a server-owned lifecycle participant.
   *
   * <p>The participant is started during {@link #startup()} after core server facilities and the
   * standard address space are ready, but before an endpoint can accept connections. If its startup
   * completes normally, it is shut down exactly once during startup rollback or terminal server
   * shutdown, in reverse registration order and while the standard address space still exists.
   *
   * <p>Registration transfers exclusive lifecycle ownership to this server: the caller must not
   * invoke the participant's lifecycle methods unless it first removes the participant. The same
   * instance cannot be registered more than once. Concurrent registrations are ordered by the order
   * in which they acquire the server's lifecycle lock.
   *
   * <p>Participant callbacks run synchronously as part of a server startup or shutdown. A
   * participant may initiate a server shutdown from its startup callback, but it must not block
   * waiting for the enclosing server lifecycle operation to complete.
   *
   * @param participant the lifecycle participant whose startup and shutdown this server will own.
   * @throws IllegalArgumentException if the same participant instance is already registered.
   * @throws IllegalStateException if startup or shutdown has begun.
   */
  public void addLifecycleParticipant(Lifecycle participant) {
    Objects.requireNonNull(participant, "participant");

    synchronized (lifecycleLock) {
      requireLifecycleRegistrationOpen();
      if (lifecycleParticipants.stream().anyMatch(p -> p == participant)) {
        throw new IllegalArgumentException("lifecycle participant is already registered");
      }
      lifecycleParticipants.add(participant);
    }
  }

  /**
   * Remove a lifecycle participant before the server startup begins.
   *
   * <p>A successful removal returns lifecycle ownership to the caller; this server will not invoke
   * the participant. Removal is matched by object identity, not {@link Object#equals(Object)}.
   *
   * @param participant the lifecycle participant instance to remove.
   * @return {@code true} if the participant was registered and removed.
   * @throws IllegalStateException if startup or shutdown has begun.
   */
  public boolean removeLifecycleParticipant(Lifecycle participant) {
    Objects.requireNonNull(participant, "participant");

    synchronized (lifecycleLock) {
      requireLifecycleRegistrationOpen();
      return lifecycleParticipants.removeIf(p -> p == participant);
    }
  }

  private void requireLifecycleRegistrationOpen() {
    if (lifecycleState != ServerLifecycleState.NEW) {
      throw new IllegalStateException(
          "lifecycle participants cannot be changed when server state=" + lifecycleState);
    }
  }

  /**
   * Stop accepting new sessions and tear down the server runtime.
   *
   * <p>The first call starts the shutdown sequence on a thread of its own, and every call returns
   * at once. The sequence rejects new sessions, stops reverse-connect activity and waits for its
   * sockets to close, unbinds the transports and waits for their channels to close, then drains
   * session listener work, closes sessions, stops successfully started lifecycle participants in
   * reverse registration order, and tears down the remaining namespaces, diagnostics, events, and
   * subscriptions. Nothing a client can reach is stopped while a channel is still open: a socket
   * whose pipeline refuses or holds its close is closed past it, and the sequence waits for that. A
   * shutdown requested during startup runs once startup has finished or rolled back.
   *
   * <p>Shutdown is single-flight, so terminal lifecycle code runs once. Each caller receives its
   * own future for that one shutdown; cancelling or completing it affects neither the shutdown nor
   * other callers.
   *
   * <p>Every step runs even if an earlier one fails. The first failure completes the returned
   * future exceptionally, and later failures are attached to it as suppressed exceptions; a
   * transport that fails to unbind is one such failure. After a failed startup, the failures its
   * rollback could not clean up come first, in the order they happened. Calling shutdown before
   * startup does not start or stop registered participants.
   *
   * <p>The sequence drains session listener callbacks, so a session listener that requests shutdown
   * receives an already-completed future unless the shutdown has finished; a callback that waited
   * for the real result would wait for itself. Other code on the server executor or a Netty event
   * loop must not wait for the returned future either: the shutdown needs those threads.
   *
   * @return a future completed, on the shutdown's own thread, once the shutdown sequence has
   *     finished.
   */
  public CompletableFuture<OpcUaServer> shutdown() {
    sessionManager.beginShutdown();

    CompletableFuture<OpcUaServer> completion;
    Runnable teardown = null;

    synchronized (lifecycleLock) {
      if (shutdownCompletion == null) {
        CompletableFuture<List<Throwable>> startup = startupFinished;
        CompletableFuture<OpcUaServer> shutdown = shutdownCompletion = new CompletableFuture<>();
        lifecycleState = ServerLifecycleState.SHUTTING_DOWN;

        teardown = () -> performShutdown(startup, shutdown);
      }

      completion = shutdownCompletion;
    }

    if (teardown != null) {
      runTeardown("milo-server-shutdown", teardown);
    }

    if (sessionManager.isSessionListenerCallback() && !completion.isDone()) {
      // The shutdown drains listener callbacks, this one included.
      return CompletableFuture.completedFuture(this);
    }

    return forCaller(completion);
  }

  /**
   * The server's shutdown sequence. It runs on a thread of its own, and each step waits for the one
   * before it to finish.
   */
  private void performShutdown(
      @Nullable CompletableFuture<List<Throwable>> startup,
      CompletableFuture<OpcUaServer> completion) {

    var failures = new FailureAccumulator();

    if (startup != null) {
      // Startup finishes, or rolls back, before the teardown looks at what it started. What a
      // rollback could not clean up, such as a transport still bound, is this teardown's failure
      // too.
      startup.join().forEach(failures::record);
    }

    // Close everything a client can reach first. Until the last channel has closed, a client can
    // still send requests that need the sessions, participants, and namespaces stopped below.
    failures.run(reverseConnectTargetManager::shutdown);
    unbindTransports(failures);

    failures.run(sessionManager::shutdown);

    // Participants may depend on the standard namespaces and event facilities, so stop them after
    // external visibility and sessions are quiesced but before any core address-space teardown.
    stopStartedParticipants(failures);

    failures.run(conditionManager::shutdown);
    failures.run(serverNamespace::shutdown);
    failures.run(opcUaNamespace::shutdown);
    stopEventServices(failures);

    for (Subscription subscription : subscriptions.values()) {
      failures.run(subscription::deleteSubscription);
    }

    synchronized (lifecycleLock) {
      lifecycleState = ServerLifecycleState.SHUTDOWN;
    }

    Throwable failure = failures.failure();
    if (failure == null) {
      completion.complete(this);
    } else {
      completion.completeExceptionally(failure);
    }
  }

  /**
   * Undo the externally visible effects of a failed startup, in the same order as {@link
   * #performShutdown}, on the rollback's own thread.
   *
   * <p>Cleanup failures are attached to {@code startupFailure} as suppressed exceptions.
   *
   * @return the cleanup failures, in the order they happened.
   */
  private List<Throwable> rollbackStartup(Throwable startupFailure) {
    sessionManager.beginShutdown();

    var failures = new FailureAccumulator(startupFailure);
    failures.run(reverseConnectTargetManager::shutdown);
    unbindTransports(failures);
    failures.run(sessionManager::shutdown);
    stopStartedParticipants(failures);
    stopEventServices(failures);

    return failures.recorded();
  }

  /**
   * Run a teardown on a thread of its own.
   *
   * <p>A teardown waits, step by step, for the reverse-connect manager, the transports, and the
   * session listener callbacks, which need the server executor and Netty's event loops. On its own
   * thread it never waits on the thread it runs on, whichever thread asked for it.
   */
  private static void runTeardown(String name, Runnable teardown) {
    var thread = new Thread(teardown, name);
    thread.setDaemon(true);
    thread.start();
  }

  /**
   * Give a caller its own future for one of the server's lifecycle completions, so that completing
   * or cancelling it affects no one else.
   */
  private static <T> CompletableFuture<T> forCaller(CompletableFuture<T> completion) {
    var future = new CompletableFuture<T>();

    completion.whenComplete(
        (value, failure) -> {
          if (failure == null) {
            future.complete(value);
          } else {
            future.completeExceptionally(failure);
          }
        });

    return future;
  }

  private void stopStartedParticipants(FailureAccumulator failures) {
    List<Lifecycle> participants = new ArrayList<>(startedParticipants);
    startedParticipants.clear();

    Collections.reverse(participants);
    participants.forEach(participant -> failures.run(participant::shutdown));
  }

  private void stopEventServices(FailureAccumulator failures) {
    // AbstractLifecycle rejects shutdown when never started, so guard the path where shutdown is
    // requested before startup ever ran. Repeat shutdown of a started lifecycle is a no-op.
    if (eventInstantiator.isRunning()) {
      failures.run(eventInstantiator::shutdown);
    }
    if (eventFactory.isRunning()) {
      failures.run(eventFactory::shutdown);
    }
  }

  /**
   * Unbind every transport and wait for each to finish, whatever happens to the others. A transport
   * that fails to unbind fails the shutdown, and its failure is logged.
   */
  private void unbindTransports(FailureAccumulator failures) {
    for (OpcServerTransport transport : transports.values()) {
      try {
        transport.unbind();
      } catch (Throwable t) {
        logger.warn("Error unbinding transport", t);
        failures.record(t);
      }
    }

    transports.clear();
    boundEndpoints.clear();
  }

  /**
   * Accumulates failures from a best-effort teardown sequence: the first failure becomes the
   * primary, and later failures are attached to it as suppressed exceptions.
   */
  private static final class FailureAccumulator {

    private @Nullable Throwable failure;
    private final List<Throwable> recorded = new ArrayList<>();

    FailureAccumulator() {}

    FailureAccumulator(@Nullable Throwable failure) {
      this.failure = failure;
    }

    /** Run {@code step}, capturing anything it throws. */
    void run(Runnable step) {
      try {
        step.run();
      } catch (Throwable t) {
        record(t);
      }
    }

    /** Record {@code t} as the primary failure, or attach it to the primary one. */
    void record(Throwable t) {
      recorded.add(t);

      if (failure == null) {
        failure = t;
      } else if (failure != t) {
        failure.addSuppressed(t);
      }
    }

    @Nullable Throwable failure() {
      return failure;
    }

    /** The failures recorded, in order, without one given at construction. */
    List<Throwable> recorded() {
      return List.copyOf(recorded);
    }
  }

  private enum ServerLifecycleState {
    NEW,
    STARTING,
    RUNNING,
    STARTUP_FAILED,
    SHUTTING_DOWN,
    SHUTDOWN
  }

  public OpcUaServerConfig getConfig() {
    return config;
  }

  /**
   * Get the {@link AccessController} the service implementations authorize requests with.
   *
   * <p>A shortcut for {@code getAccessControlManager().getAccessController()}. It is final so that
   * every check, including the read access cache's, uses the one controller; install a custom
   * controller with {@link OpcUaServerConfigBuilder#setAccessControllerFactory} instead.
   *
   * @return this server's {@link AccessController}.
   */
  public final AccessController getAccessController() {
    return accessControlManager.getAccessController();
  }

  /**
   * Get the {@link AccessControlManager}: the controller, the read access cache, and read access
   * invalidation.
   *
   * <p>It is final for the same reason as {@link #getAccessController()}: the services, the cache,
   * and invalidation must all reach the one manager the server created.
   *
   * @return this server's {@link AccessControlManager}.
   */
  public final AccessControlManager getAccessControlManager() {
    return accessControlManager;
  }

  public ServerApplicationContext getApplicationContext() {
    return applicationContext;
  }

  public AddressSpaceManager getAddressSpaceManager() {
    return addressSpaceManager;
  }

  public SessionManager getSessionManager() {
    return sessionManager;
  }

  /**
   * Add a {@link DataItemListener} to be notified about every data MonitoredItem on this server.
   *
   * @param listener the {@link DataItemListener} to add.
   */
  public void addDataItemListener(DataItemListener listener) {
    dataItemListeners.add(listener);
  }

  /**
   * Remove a previously added {@link DataItemListener}.
   *
   * @param listener the {@link DataItemListener} to remove.
   */
  public void removeDataItemListener(DataItemListener listener) {
    dataItemListeners.remove(listener);
  }

  /**
   * Get the {@link DataItemListener} the SDK's service implementations notify about data
   * MonitoredItems.
   *
   * <p>It forwards each notification to every listener added with {@link #addDataItemListener},
   * catching and logging anything a listener throws. This is for the SDK's own use; application
   * code registers with {@link #addDataItemListener} rather than calling it.
   *
   * @return the {@link DataItemListener} that notifies the registered listeners.
   */
  public DataItemListener getDataItemListener() {
    return dataItemListener;
  }

  public OpcUaNamespace getOpcUaNamespace() {
    return opcUaNamespace;
  }

  public ServerNamespace getServerNamespace() {
    return serverNamespace;
  }

  public EncodingManager getEncodingManager() {
    return encodingManager;
  }

  public DataTypeManager getStaticDataTypeManager() {
    return staticDataTypeManager;
  }

  public DataTypeManager getDynamicDataTypeManager() {
    return dynamicDataTypeManager;
  }

  public EncodingContext getStaticEncodingContext() {
    return staticEncodingContext;
  }

  public EncodingContext getDynamicEncodingContext() {
    return dynamicEncodingContext;
  }

  public NamespaceTable getNamespaceTable() {
    return namespaceTable;
  }

  public ServerTable getServerTable() {
    return serverTable;
  }

  public ServerDiagnosticsSummary getDiagnosticsSummary() {
    return diagnosticsSummary;
  }

  /**
   * Get an internal EventBus used to decouple communication between internal components of the
   * Server implementation.
   *
   * <p>This EventBus is not intended for use by user implementations.
   *
   * @return an internal EventBus used to decouple communication between internal components of the
   *     Server implementation.
   */
  public EventBus getInternalEventBus() {
    return eventBus;
  }

  /**
   * Get the shared {@link EventFactory}.
   *
   * @return the shared {@link EventFactory}.
   * @deprecated use {@link #getEventInstantiator()}, which validates the expected Java class at
   *     plan time instead of casting after creation. See {@code
   *     docs/features/node-instantiation-migration.md}.
   */
  @Deprecated
  public EventFactory getEventFactory() {
    return eventFactory;
  }

  /**
   * Get the shared {@link EventInstantiator}, used to create transient Event instances.
   *
   * @return the shared {@link EventInstantiator}.
   */
  public EventInstantiator getEventInstantiator() {
    return eventInstantiator;
  }

  /**
   * Get the Server's {@link EventNotifier}.
   *
   * @return the Server's {@link EventNotifier}.
   */
  public EventNotifier getEventNotifier() {
    return eventNotifier;
  }

  /**
   * Get the Server's {@link ConditionManager}.
   *
   * @return the Server's {@link ConditionManager}.
   */
  public ConditionManager getConditionManager() {
    return conditionManager;
  }

  /**
   * Create a new {@link TransientEvent} of the type identified by {@code typeDefinitionId}.
   *
   * <p>The Event Node is created with an auto-generated NodeId by the server's {@link
   * EventInstantiator}, and is deleted when the {@link TransientEvent} is closed. The EventType,
   * EventId, Time, and ReceiveTime fields are pre-populated with sensible defaults that may be
   * overwritten; all other fields must be populated by the caller before firing.
   *
   * @param typeDefinitionId the {@link NodeId} of the ObjectTypeNode representing the Event type
   *     definition.
   * @return a new {@link TransientEvent}.
   * @throws UaException if an error occurs creating the Event instance.
   */
  public TransientEvent newEvent(NodeId typeDefinitionId) throws UaException {
    BaseEventTypeNode eventNode =
        eventInstantiator.createEvent(new NodeId(1, UUID.randomUUID()), typeDefinitionId);

    eventNode.setEventId(NonceUtil.generateNonce(16));
    eventNode.setTime(DateTime.now());
    eventNode.setReceiveTime(DateTime.NULL_VALUE);

    return new TransientEvent(this, eventNode);
  }

  public ObjectTypeManager getObjectTypeManager() {
    return objectTypeManager;
  }

  public VariableTypeManager getVariableTypeManager() {
    return variableTypeManager;
  }

  /**
   * Get the Server's {@link TypeModelCache}, holding compiled {@link
   * org.eclipse.milo.opcua.sdk.server.nodes.instantiation.TypeInstantiationModel}s of this Server's
   * TypeDefinitions.
   *
   * @return the Server's {@link TypeModelCache}.
   */
  public TypeModelCache getTypeModelCache() {
    return typeModelCache;
  }

  /**
   * Get the Server's {@link NodeInstantiator}, the facade for describing, planning, and applying
   * TypeDefinition instantiations.
   *
   * @return the Server's {@link NodeInstantiator}.
   */
  public NodeInstantiator getNodeInstantiator() {
    return nodeInstantiator;
  }

  /**
   * Get the Server's {@link DataTypeTree}.
   *
   * @return the Server's {@link DataTypeTree}.
   */
  public DataTypeTree getDataTypeTree() {
    return dataTypeTree.get(() -> DataTypeTreeBuilder.build(this));
  }

  /**
   * Re-build and return the Server's {@link DataTypeTree}.
   *
   * @return the re-built {@link DataTypeTree}.
   */
  public DataTypeTree updateDataTypeTree() {
    dataTypeTree.reset();

    return getDataTypeTree();
  }

  /**
   * Get the Server's {@link ObjectTypeTree}.
   *
   * @return the Server's {@link ObjectTypeTree}.
   */
  public ObjectTypeTree getObjectTypeTree() {
    return objectTypeTree.get(() -> ObjectTypeTreeBuilder.build(this));
  }

  /**
   * Re-build and return the Server's {@link ObjectTypeTree}.
   *
   * @return the re-built {@link ObjectTypeTree}.
   */
  public ObjectTypeTree updateObjectTypeTree() {
    objectTypeTree.reset();

    return getObjectTypeTree();
  }

  /**
   * Get the Server's {@link ReferenceTypeTree}.
   *
   * @return the Server's {@link ReferenceTypeTree}.
   */
  public ReferenceTypeTree getReferenceTypeTree() {
    return referenceTypeTree.get(() -> ReferenceTypeTreeBuilder.build(this));
  }

  /**
   * Re-build and return the Server's {@link ReferenceTypeTree}.
   *
   * @return the re-built {@link ReferenceTypeTree}.
   */
  public ReferenceTypeTree updateReferenceTypeTree() {
    referenceTypeTree.reset();

    return getReferenceTypeTree();
  }

  /**
   * Get the Server's {@link VariableTypeTree}.
   *
   * @return the Server's {@link VariableTypeTree}.
   */
  public VariableTypeTree getVariableTypeTree() {
    return variableTypeTree.get(() -> VariableTypeTreeBuilder.build(this));
  }

  /**
   * Re-build and return the Server's {@link VariableTypeTree}.
   *
   * @return the re-built {@link VariableTypeTree}.
   */
  public VariableTypeTree updateVariableTypeTree() {
    variableTypeTree.reset();

    return getVariableTypeTree();
  }

  public Set<NodeId> getRegisteredViews() {
    return registeredViews;
  }

  public Map<UInteger, Subscription> getSubscriptions() {
    return subscriptions;
  }

  public AtomicLong getMonitoredItemCount() {
    return monitoredItemCount;
  }

  public Optional<KeyPair> getKeyPair(ByteString thumbprint) {
    return config.getCertificateManager().getKeyPair(thumbprint);
  }

  public Optional<X509Certificate> getCertificate(ByteString thumbprint) {
    return config.getCertificateManager().getCertificate(thumbprint);
  }

  public Optional<X509Certificate[]> getCertificateChain(ByteString thumbprint) {
    return config.getCertificateManager().getCertificateChain(thumbprint);
  }

  public ExecutorService getExecutorService() {
    return config.getExecutor();
  }

  public ScheduledExecutorService getScheduledExecutorService() {
    return config.getScheduledExecutorService();
  }

  public Optional<RoleMapper> getRoleMapper() {
    return config.getRoleMapper();
  }

  /**
   * Add a server-managed Reverse Connect target at runtime.
   *
   * <p>If this server is already running and the target is enabled and not paused, the target is
   * validated against the configured {@code opc.tcp} endpoints and scheduled immediately. The
   * returned handle can pause, resume, trigger, remove, or inspect the target after it has been
   * registered.
   *
   * <pre>{@code
   * ReverseConnectTarget target =
   *     ReverseConnectTarget.builder()
   *         .setClientListenerUrl("opc.tcp://client.example.com:48060")
   *         .setEndpointUrl("opc.tcp://server.example.com:12686/milo")
   *         .setRegistrationPeriod(uint(1_000))
   *         .setConnectTimeout(uint(5_000))
   *         .build();
   *
   * ReverseConnectTargetHandle handle = server.addReverseConnectTarget(target);
   * try {
   *   handle.trigger().get();
   * } finally {
   *   handle.remove().get();
   * }
   * }</pre>
   *
   * <p>This method waits for the registration, so it is for independent callers; listener callbacks
   * and code on the server's own threads use {@link
   * #addReverseConnectTargetAsync(ReverseConnectTarget)}.
   *
   * @param target the immutable target configuration to register.
   * @return a runtime handle for the registered target.
   * @throws IllegalArgumentException if another target with the same id is already registered or
   *     the running server cannot use the target endpoint.
   * @throws IllegalStateException if the server's reverse target manager has already shut down, or
   *     with its subclass {@link io.netty.util.concurrent.BlockingOperationException} if called on
   *     the manager's lane or on an event loop where its sockets close.
   */
  public ReverseConnectTargetHandle addReverseConnectTarget(ReverseConnectTarget target) {
    return reverseConnectTargetManager.addTarget(target);
  }

  /**
   * Register a server-managed Reverse Connect target at runtime, without waiting.
   *
   * <p>This is the asynchronous form of {@link #addReverseConnectTarget(ReverseConnectTarget)}.
   *
   * @param target the immutable target configuration to register.
   * @return a future completed with a runtime handle for the registered target, or failed with
   *     {@link IllegalArgumentException} if another target with the same id is already registered
   *     or the running server cannot use the target endpoint, or with {@link IllegalStateException}
   *     if the server's reverse target manager has already shut down.
   */
  public CompletableFuture<ReverseConnectTargetHandle> addReverseConnectTargetAsync(
      ReverseConnectTarget target) {

    return reverseConnectTargetManager.addTargetAsync(target);
  }

  /**
   * Replace an existing server-managed Reverse Connect target.
   *
   * <p>The replacement keeps the same target id and applies the new enabled/paused state. It
   * cancels a pending dial and closes the previous configuration's sockets that the client has not
   * yet sent {@code Hello} on; reverse-opened channels already handed to the server path remain
   * open.
   *
   * @param target the replacement target configuration.
   * @return a completed future containing the updated target snapshot, or a failed future if the
   *     target id is not registered, the running server cannot use the replacement endpoint, or the
   *     server's reverse target manager has already shut down.
   */
  public CompletableFuture<ReverseConnectTargetSnapshot> updateReverseConnectTarget(
      ReverseConnectTarget target) {

    return reverseConnectTargetManager.update(target);
  }

  /**
   * Remove a server-managed Reverse Connect target and close resources it owns.
   *
   * <p>Removal cancels a pending dial and closes every socket the target owns, including
   * reverse-opened channels already handed to the server path.
   *
   * @param targetId the target id to remove.
   * @return a future completed with the final snapshot for the removed target once its sockets have
   *     closed, or failed if the target id is not registered.
   */
  public CompletableFuture<ReverseConnectTargetSnapshot> removeReverseConnectTarget(UUID targetId) {
    return reverseConnectTargetManager.remove(targetId);
  }

  /**
   * Get immutable runtime snapshots for all server-managed Reverse Connect targets.
   *
   * @return a snapshot list ordered by target registration order.
   */
  public List<ReverseConnectTargetSnapshot> getReverseConnectTargetSnapshots() {
    return reverseConnectTargetManager.snapshots();
  }

  /**
   * Get the immutable runtime snapshot for a server-managed Reverse Connect target.
   *
   * @param targetId the target id to inspect.
   * @return the target snapshot, or {@link Optional#empty()} if the target is not registered.
   */
  public Optional<ReverseConnectTargetSnapshot> getReverseConnectTargetSnapshot(UUID targetId) {
    return reverseConnectTargetManager.snapshot(targetId);
  }

  /**
   * Register a listener for server-managed Reverse Connect target lifecycle events.
   *
   * <p>Listener callbacks are dispatched on this server's configured executor.
   *
   * @param listener the listener to register.
   */
  public void addReverseConnectTargetListener(ReverseConnectTargetListener listener) {
    reverseConnectTargetManager.addListener(listener);
  }

  /**
   * Remove a previously registered Reverse Connect target listener.
   *
   * @param listener the listener to remove.
   */
  public void removeReverseConnectTargetListener(ReverseConnectTargetListener listener) {
    reverseConnectTargetManager.removeListener(listener);
  }

  /**
   * Get the {@link EndpointConfig}s that were successfully bound during {@link #startup()}.
   *
   * <p>The returned list is populated during {@link #startup()} and cleared by {@link #shutdown()}
   * (and on a failed startup that rolls back). Callers querying after shutdown observe an empty
   * list; server instances are terminal and cannot be restarted.
   *
   * @return the {@link EndpointConfig}s that are currently bound, or an empty list when the server
   *     is not running.
   */
  public List<EndpointConfig> getBoundEndpoints() {
    return List.copyOf(boundEndpoints);
  }

  private OpcServerTransport getOrCreateTransport(TransportProfile transportProfile) {
    return transports.computeIfAbsent(transportProfile, transportFactory::create);
  }

  /**
   * Reset the endpoint descriptions cache.
   *
   * <p>If any of the EndpointConfig returned by {@link OpcUaServerConfig#getEndpoints()} has
   * changed, e.g., because the certificate has changed, the cached EndpointDescriptions need to be
   * reset.
   *
   * <p><b>Limitation:</b> resetting the cache re-resolves which endpoints are advertised, but
   * socket binding is performed once during {@link #startup()} and is not re-attempted here. An
   * endpoint that was unsatisfiable at startup (and therefore never bound) may become advertised
   * after a reset (e.g. following post-startup certificate provisioning), in which case its URL is
   * advertised without a listening socket behind it. Conversely, an endpoint bound at startup
   * remains bound even if it no longer resolves. Re-binding after a reset is not currently
   * supported; a server restart is required to change the set of bound sockets.
   *
   * <p>When the endpoint set is next resolved, it is validated for selection-key collisions the
   * same way {@link #startup()} validates the initial configuration. A collision cannot fail an
   * already-running server, so it is logged as an error instead; the colliding endpoints are not
   * selectable until the configuration is corrected and the cache reset again.
   */
  public void resetEndpointDescriptionCache() {
    resolvedEndpoints.reset();
    endpointSelectionIndex.reset();
    noneEndpointKeys.reset();
  }

  private boolean hasNoneEndpoint(String transportProfileUri, String path) {
    NoneEndpointKey[] keys =
        noneEndpointKeys.get(
            () -> {
              var set = new HashSet<NoneEndpointKey>();
              for (ResolvedEndpoint resolved : getResolvedEndpoints()) {
                EndpointDescription e = resolved.endpointDescription();
                if (Objects.equals(e.getSecurityPolicyUri(), SecurityPolicy.None.getUri())
                    && e.getTransportProfileUri() != null) {
                  set.add(
                      new NoneEndpointKey(
                          e.getTransportProfileUri(), EndpointUtil.getPath(e.getEndpointUrl())));
                }
              }
              return set.toArray(NoneEndpointKey[]::new);
            });
    if (keys == null) {
      return false;
    }
    for (NoneEndpointKey key : keys) {
      if (key.transportProfileUri().equals(transportProfileUri) && key.path().equals(path)) {
        return true;
      }
    }
    return false;
  }

  private EndpointSelectionIndex getEndpointSelectionIndex() {
    return endpointSelectionIndex.get(
        () -> {
          var index = EndpointSelectionIndex.build(getResolvedEndpoints());
          try {
            index.validate();
          } catch (UaException e) {
            logger.error("Colliding endpoints will not be selectable: {}", e.getMessage());
          }
          return index;
        });
  }

  private List<ResolvedEndpoint> getResolvedEndpoints() {
    return resolvedEndpoints.get(
        () -> {
          // Resolve (validate + select certificate) each configured endpoint first. Endpoints that
          // cannot be satisfied are omitted here so that the ApplicationDescription advertised in
          // every EndpointDescription, and the discovery URLs returned by GetEndpoints, are derived
          // from the same set of endpoints that actually resolved -- never from raw config that
          // includes unsatisfiable endpoints.
          Set<EndpointConfig> configs = config.getEndpoints();

          List<ResolvedCertificate> resolved =
              configs.stream().map(this::resolveCertificate).flatMap(Optional::stream).toList();

          int omittedCount = configs.size() - resolved.size();
          if (omittedCount > 0) {
            logger.warn(
                "Omitted {} of {} configured endpoint(s) from advertisement; see preceding "
                    + "per-endpoint warnings for the specific reasons.",
                omittedCount,
                configs.size());
          }

          List<String> resolvedEndpointUrls =
              resolved.stream().map(r -> r.endpointConfig().getEndpointUrl()).distinct().toList();

          ApplicationDescription applicationDescription =
              buildApplicationDescription(resolvedEndpointUrls);
          UserTokenPolicyIds userTokenPolicyIds =
              UserTokenPolicyIds.assign(
                  resolved.stream().map(ResolvedCertificate::endpointConfig).toList());

          return resolved.stream()
              .map(r -> buildResolvedEndpoint(r, applicationDescription, userTokenPolicyIds))
              .toList();
        });
  }

  /**
   * Validate an {@link EndpointConfig} and select the certificate to advertise for it.
   *
   * <p>This is the first phase of endpoint resolution: it performs all validation that may cause an
   * endpoint to be omitted from advertisement, without yet constructing an {@link
   * EndpointDescription}. Separating this phase lets the shared {@link ApplicationDescription} (and
   * therefore its {@code discoveryUrls}) be derived solely from endpoints that successfully
   * resolved.
   *
   * @param endpoint the configured endpoint to resolve.
   * @return a {@link ResolvedCertificate} if the endpoint can be advertised, otherwise an empty
   *     {@link Optional}.
   */
  private Optional<ResolvedCertificate> resolveCertificate(EndpointConfig endpoint) {
    SecurityPolicyProfile profile = SecurityPolicyProfiles.get(endpoint.getSecurityPolicy());

    try {
      CertificateIdentity certificateIdentity = null;
      X509Certificate certificate = endpoint.getCertificate();
      // A fixed certificate without a selection request is advertised verbatim; everything else
      // selects a managed identity.
      boolean managed = endpoint.getEndpointCertificateConfig().isPresent() || certificate == null;

      if (endpoint.getSecurityPolicy() != SecurityPolicy.None) {
        securityProviderResolver.resolve(profile);

        if (managed) {
          certificateIdentity = resolveCertificateIdentity(endpoint, profile, certificate);
          certificate = certificateIdentity.certificate();
        } else if (profile.secureChannelEnhancements()) {
          // The legacy fixed-certificate API (setCertificate) advertises the certificate verbatim,
          // bypassing the CertificateIdentitySelector compatibility checks. Enhanced policies (e.g.
          // ECC) require a matching certificate family, so an RSA fixed certificate paired with an
          // ECC policy can never complete a handshake. Omit such endpoints from advertisement
          // rather than advertise an unusable endpoint.
          CertificateCompatibility.checkCompatible(profile, certificate);
        }
      } else if (managed) {
        certificateIdentity =
            resolveUserTokenCertificateIdentity(endpoint, certificate).orElse(null);

        if (certificateIdentity != null) {
          certificate = certificateIdentity.certificate();
        }
      }

      return Optional.of(new ResolvedCertificate(endpoint, certificateIdentity, certificate));
    } catch (UaException | EndpointResolutionException e) {
      logOmittedEndpoint(endpoint, e.getMessage());
      return Optional.empty();
    }
  }

  private ResolvedEndpoint buildResolvedEndpoint(
      ResolvedCertificate resolved,
      ApplicationDescription applicationDescription,
      UserTokenPolicyIds userTokenPolicyIds) {

    EndpointConfig endpoint = resolved.endpointConfig();

    return new ResolvedEndpoint(
        endpoint,
        resolved.certificateIdentity(),
        new EndpointDescription(
            endpoint.getEndpointUrl(),
            applicationDescription,
            certificateByteString(resolved.certificate()),
            endpoint.getSecurityMode(),
            endpoint.getSecurityPolicy().getUri(),
            userTokenPolicyIds.policiesFor(endpoint),
            endpoint.getTransportProfile().getUri(),
            ubyte(getSecurityLevel(endpoint.getSecurityPolicy(), endpoint.getSecurityMode()))));
  }

  /**
   * An {@link EndpointConfig} that resolved successfully, paired with the certificate to advertise.
   */
  private record ResolvedCertificate(
      EndpointConfig endpointConfig,
      @Nullable CertificateIdentity certificateIdentity,
      @Nullable X509Certificate certificate) {}

  private CertificateIdentity resolveCertificateIdentity(
      EndpointConfig endpoint, SecurityPolicyProfile profile, @Nullable X509Certificate certificate)
      throws UaException, EndpointResolutionException {

    CertificateManager certificateManager = config.getCertificateManager();

    if (certificateManager == null) {
      throw new EndpointResolutionException("no CertificateManager configured");
    }

    NodeId certificateGroupId = effectiveCertificateGroupId(endpoint);
    CertificateGroup certificateGroup =
        certificateManager
            .getCertificateGroup(certificateGroupId)
            .orElseThrow(
                () ->
                    new EndpointResolutionException(
                        "certificate group not registered: "
                            + certificateGroupId.toParseableString()));

    NodeId certificateTypeId =
        endpoint
            .getEndpointCertificateConfig()
            .flatMap(EndpointCertificateConfig::getCertificateTypeId)
            .orElse(null);

    CertificateIdentitySelectionContext context =
        CertificateIdentitySelectionContext.forEndpointAdvertisement(
            List.of(certificateGroup), profile, certificateTypeId, certificate);

    CertificateIdentity selectedIdentity =
        endpointCertificateIdentitySelector
            .select(context)
            .orElseThrow(
                () -> new EndpointResolutionException("no compatible certificate identity found"));

    if (certificate != null
        && !CertificateUtil.thumbprint(certificate).equals(selectedIdentity.thumbprint())) {
      throw new EndpointResolutionException(
          "explicit endpoint certificate is not available as a compatible local identity");
    }

    return selectedIdentity;
  }

  /**
   * Select the certificate a {@link SecurityPolicy#None} endpoint advertises so clients can encrypt
   * legacy UserName and IssuedToken secrets.
   *
   * <p>Returns empty when no token policy needs one. An implicit DefaultApplicationGroup request
   * that cannot be satisfied also returns empty, after a WARN, so the endpoint stays advertised
   * without a certificate and anonymous access keeps working. An explicit {@link
   * EndpointCertificateConfig} that cannot be satisfied still omits the endpoint.
   */
  private Optional<CertificateIdentity> resolveUserTokenCertificateIdentity(
      EndpointConfig endpoint, @Nullable X509Certificate certificate)
      throws UaException, EndpointResolutionException {

    List<SecurityPolicyProfile> tokenProfiles =
        getEncryptedUserTokenSecurityPolicyProfiles(endpoint);

    if (tokenProfiles.isEmpty()) {
      return Optional.empty();
    }

    String failureReason = "no compatible certificate identity found";

    for (SecurityPolicyProfile tokenProfile : tokenProfiles) {
      try {
        securityProviderResolver.resolve(tokenProfile);

        return Optional.of(resolveCertificateIdentity(endpoint, tokenProfile, certificate));
      } catch (UaException | EndpointResolutionException e) {
        failureReason = Objects.toString(e.getMessage(), e.getClass().getSimpleName());
      }
    }

    if (endpoint.getEndpointCertificateConfig().isPresent()) {
      throw new EndpointResolutionException(failureReason);
    }

    logger.warn(
        "Advertising endpoint without a certificate; encrypted user tokens will be rejected:"
            + " endpointUrl={}, reason={}",
        endpoint.getEndpointUrl(),
        failureReason);

    return Optional.empty();
  }

  private static List<SecurityPolicyProfile> getEncryptedUserTokenSecurityPolicyProfiles(
      EndpointConfig endpoint) {

    List<SecurityPolicyProfile> profiles = new ArrayList<>();

    for (UserTokenPolicy tokenPolicy : endpoint.getTokenPolicies()) {
      UserTokenType tokenType = tokenPolicy.getTokenType();

      if (tokenType == UserTokenType.UserName || tokenType == UserTokenType.IssuedToken) {
        SecurityPolicy securityPolicy;
        try {
          securityPolicy =
              SecurityPolicy.fromUri(endpoint.getEffectiveTokenSecurityPolicyUri(tokenPolicy));
        } catch (UaException e) {
          // An unknown token security policy cannot use this server's certificate, so it does not
          // decide whether the endpoint advertises one.
          continue;
        }

        SecurityPolicyProfile profile = SecurityPolicyProfiles.get(securityPolicy);

        if (securityPolicy != SecurityPolicy.None
            && !profile.usesEnhancedUserTokenSecret()
            && !profiles.contains(profile)) {
          profiles.add(profile);
        }
      }
    }

    return profiles;
  }

  private static NodeId effectiveCertificateGroupId(EndpointConfig endpoint) {
    return endpoint
        .getEndpointCertificateConfig()
        .map(EndpointCertificateConfig::getCertificateGroupId)
        .orElse(NodeIds.ServerConfiguration_CertificateGroups_DefaultApplicationGroup);
  }

  private void logOmittedEndpoint(EndpointConfig endpoint, String reason) {
    String certificateGroup = effectiveCertificateGroupId(endpoint).toParseableString();
    String certificateType =
        endpoint
            .getEndpointCertificateConfig()
            .flatMap(EndpointCertificateConfig::getCertificateTypeId)
            .map(NodeId::toParseableString)
            .orElse("<policy-preferred>");

    logger.warn(
        "Omitting endpoint advertisement: endpointUrl={}, securityPolicyUri={}, securityMode={},"
            + " certificateGroup={}, certificateType={}, reason={}",
        endpoint.getEndpointUrl(),
        endpoint.getSecurityPolicy().getUri(),
        endpoint.getSecurityMode(),
        certificateGroup,
        certificateType,
        reason);
  }

  private ByteString certificateByteString(@Nullable X509Certificate certificate) {
    if (certificate != null) {
      try {
        return ByteString.of(certificate.getEncoded());
      } catch (CertificateEncodingException e) {
        logger.error("Error decoding certificate.", e);
        return ByteString.NULL_VALUE;
      }
    } else {
      return ByteString.NULL_VALUE;
    }
  }

  /**
   * Build the {@link ApplicationDescription} embedded in every advertised {@link
   * EndpointDescription}.
   *
   * <p>The {@code discoveryUrls} are derived from {@code resolvedEndpointUrls} -- the URLs of
   * endpoints that successfully resolved -- rather than from raw {@link
   * OpcUaServerConfig#getEndpoints()}. This keeps the embedded ApplicationDescription consistent
   * with the discovery URLs advertised by {@code DefaultDiscoveryServiceSet}, which is likewise
   * derived from the resolved {@link EndpointDescription}s, so unsatisfiable/omitted endpoints do
   * not leak phantom discovery URLs into either path. As with the discovery service, {@code
   * /discovery} URLs are preferred when present and all resolved URLs are used otherwise.
   *
   * @param resolvedEndpointUrls the distinct endpoint URLs of endpoints that resolved successfully.
   * @return the {@link ApplicationDescription} to embed in resolved {@link EndpointDescription}s.
   */
  private ApplicationDescription buildApplicationDescription(List<String> resolvedEndpointUrls) {
    List<String> discoveryUrls =
        resolvedEndpointUrls.stream().filter(url -> url.endsWith("/discovery")).distinct().toList();

    if (discoveryUrls.isEmpty()) {
      discoveryUrls = resolvedEndpointUrls.stream().distinct().toList();
    }

    return new ApplicationDescription(
        config.getApplicationUri(),
        config.getProductUri(),
        config.getApplicationName(),
        ApplicationType.Server,
        null,
        null,
        discoveryUrls.toArray(new String[0]));
  }

  private short getSecurityLevel(SecurityPolicy securityPolicy, MessageSecurityMode securityMode) {
    return securityPolicy.getProfile().getSecurityLevel(securityMode);
  }

  private static final class EndpointResolutionException extends Exception {

    private EndpointResolutionException(String message) {
      super(message);
    }
  }

  private class ServerApplicationContextImpl implements ServerApplicationContext {

    @Override
    public List<EndpointDescription> getEndpointDescriptions() {
      return getResolvedEndpoints().stream().map(ResolvedEndpoint::endpointDescription).toList();
    }

    @Override
    public Optional<EndpointDescription> selectEndpoint(
        EndpointSelectionKey key, @Nullable String requestedEndpointUrl) {

      return getEndpointSelectionIndex()
          .select(key, requestedEndpointUrl)
          .map(ResolvedEndpoint::endpointDescription);
    }

    @Override
    public EncodingContext getEncodingContext() {
      return staticEncodingContext;
    }

    @Override
    public CertificateManager getCertificateManager() {
      return config.getCertificateManager();
    }

    @Override
    public Long getNextSecureChannelId() {
      return secureChannelIds.getAndIncrement();
    }

    @Override
    public @Nullable SecurityKeysListener getSecurityKeysListener() {
      return config.getSecurityKeysListener().orElse(null);
    }

    @Override
    public Long getNextSecureChannelTokenId() {
      return secureChannelTokenIds.getAndIncrement();
    }

    @Override
    public CompletableFuture<UaResponseMessageType> handleServiceRequest(
        ServiceRequestContext context, UaRequestMessageType requestMessage) {

      var future = new CompletableFuture<UaResponseMessageType>();

      getExecutorService().execute(() -> handleServiceRequest(context, requestMessage, future));

      return future;
    }

    private void handleServiceRequest(
        ServiceRequestContext context,
        UaRequestMessageType requestMessage,
        CompletableFuture<UaResponseMessageType> future) {

      String path = EndpointUtil.getPath(context.getEndpointUrl());

      if (context.getSecureChannel().getSecurityPolicy() == SecurityPolicy.None) {
        // An unsecured channel is discovery-only unless an explicit SecurityPolicy.None endpoint
        // currently exists for this transport and path. The cached set is reset whenever
        // resetEndpointDescriptionCache() is called, so removing the None endpoint and resetting
        // the cache still locks down already-open unsecured channels.
        if (!hasNoneEndpoint(context.getTransportProfile().getUri(), path)) {

          if (!isDiscoveryService(requestMessage)) {
            var errorMessage =
                new ErrorMessage(
                    StatusCodes.Bad_SecurityPolicyRejected,
                    StatusCodes.lookup(StatusCodes.Bad_SecurityPolicyRejected)
                        .map(ss -> ss[1])
                        .orElse(""));

            context.getChannel().pipeline().fireUserEventTriggered(errorMessage);

            future.completeExceptionally(new UaException(StatusCodes.Bad_SecurityPolicyRejected));
            return;
          }
        }
      }

      Service service = Service.from(requestMessage.getTypeId());
      ServiceHandler serviceHandler = service != null ? getServiceHandler(path, service) : null;

      if (serviceHandler != null) {
        if (logger.isTraceEnabled()) {
          logger.trace(
              "Service request received: path={} handle={} service={} remote={}",
              path,
              requestMessage.getRequestHeader().getRequestHandle(),
              service,
              context.getChannel().remoteAddress());
        }

        if (serviceHandler instanceof AsyncServiceHandler asyncServiceHandler) {
          asyncServiceHandler
              .handleAsync(context, requestMessage)
              .whenComplete(
                  (r, ex) -> {
                    if (ex != null) {
                      logger.debug(
                          "Service request completed exceptionally: path={} handle={}"
                              + " service={} remote={}",
                          path,
                          requestMessage.getRequestHeader().getRequestHandle(),
                          service,
                          context.getChannel().remoteAddress(),
                          ex);

                      fail(future, context, requestMessage, service, ex);
                    } else {
                      logServiceRequestCompleted(path, requestMessage, service, context);

                      future.complete(r);
                    }
                  });
        } else {
          try {
            UaResponseMessageType response = serviceHandler.handle(context, requestMessage);

            logServiceRequestCompleted(path, requestMessage, service, context);

            future.complete(response);
          } catch (UaException e) {
            logger.debug(
                "Service request completed exceptionally: path={} handle={} service={} remote={}",
                path,
                requestMessage.getRequestHeader().getRequestHandle(),
                service,
                context.getChannel().remoteAddress(),
                e);

            fail(future, context, requestMessage, service, e);
          }
        }
      } else {
        logger.warn("No ServiceHandler registered for path={} service={}", path, service);

        future.completeExceptionally(new UaException(StatusCodes.Bad_NotImplemented));
      }
    }

    /**
     * Complete {@code future} for a failed request: with a ServiceFault carrying the failure's
     * service-level diagnostic when the request asked for one and the {@link DiagnosticsPolicy}
     * allows it, otherwise exceptionally, leaving the transport to build a bare ServiceFault.
     */
    private void fail(
        CompletableFuture<UaResponseMessageType> future,
        ServiceRequestContext context,
        UaRequestMessageType requestMessage,
        Service service,
        Throwable failure) {

      ServiceFault serviceFault = null;
      try {
        serviceFault = serviceFaultWithDiagnostics(context, requestMessage, service, failure);
      } catch (Throwable t) {
        // Diagnostics are best effort; the request must still be answered.
        logger.warn("Failed to build a ServiceFault with diagnostics; sending none", t);
      }

      if (serviceFault != null) {
        future.complete(serviceFault);
      } else {
        future.completeExceptionally(failure);
      }
    }

    private @Nullable ServiceFault serviceFaultWithDiagnostics(
        ServiceRequestContext context,
        UaRequestMessageType requestMessage,
        Service service,
        Throwable failure) {

      RequestHeader requestHeader = requestMessage.getRequestHeader();
      ReturnDiagnostics returnDiagnostics =
          ReturnDiagnostics.decode(requestHeader.getReturnDiagnostics());

      if (!returnDiagnostics.isRequested(Level.SERVICE)) {
        return null;
      }

      UaExceptionStatus status = UaExceptionStatus.extract(failure).orElse(null);
      Diagnostic diagnostic = status != null ? status.getDiagnostic().orElse(null) : null;

      if (status == null || diagnostic == null) {
        return null;
      }

      Session session =
          isDiscoveryService(requestMessage)
                  || service == Service.SESSION_CREATE_SESSION
                  || service == Service.SESSION_ACTIVATE_SESSION
              ? null
              : sessionManager.findActivatedSession(context, requestHeader);

      Diagnostic allowed =
          config
              .getDiagnosticsPolicy()
              .filter(
                  new DiagnosticsRequest(session, service, Level.SERVICE),
                  status.getStatusCode(),
                  diagnostic);

      var encoder = new DiagnosticEncoder(returnDiagnostics, diagnosticsByteBudget(session));
      DiagnosticInfo serviceDiagnostics = encoder.encode(Level.SERVICE, allowed);

      if (serviceDiagnostics == null) {
        return null;
      }

      return new ServiceFault(
          new ResponseHeader(
              DateTime.now(),
              requestHeader.getRequestHandle(),
              status.getStatusCode(),
              serviceDiagnostics,
              encoder.stringTable(),
              null));
    }

    /**
     * The diagnostics budget for a ServiceFault, sized like that of every other response: an eighth
     * of the smaller of the server's maximum message size and the Session's MaxResponseMessageSize,
     * and at most the encoder's default.
     */
    private int diagnosticsByteBudget(@Nullable Session session) {
      long limit = config.getEncodingLimits().getMaxMessageSize();

      UInteger sessionLimit = session != null ? session.getMaxResponseMessageSize() : null;
      if (sessionLimit != null && sessionLimit.longValue() > 0) {
        limit = limit > 0 ? Math.min(limit, sessionLimit.longValue()) : sessionLimit.longValue();
      }

      if (limit > 0) {
        return (int) Math.min(DiagnosticEncoder.DEFAULT_BYTE_BUDGET, limit / 8);
      } else {
        return DiagnosticEncoder.DEFAULT_BYTE_BUDGET;
      }
    }

    private void logServiceRequestCompleted(
        String path,
        UaRequestMessageType requestMessage,
        Service service,
        ServiceRequestContext context) {

      if (logger.isTraceEnabled()) {
        logger.trace(
            "Service request completed: path={} handle={} service={} remote={}",
            path,
            requestMessage.getRequestHeader().getRequestHandle(),
            service,
            context.getChannel().remoteAddress());
      }
    }

    /**
     * Return {@code true} if {@code requestMessage} is one of the Discovery service requests:
     *
     * <ul>
     *   <li>FindServersRequest
     *   <li>GetEndpointsRequest
     *   <li>RegisterServerRequest
     *   <li>FindServersOnNetworkRequest
     *   <li>RegisterServer2Request
     * </ul>
     *
     * @param requestMessage the {@link UaRequestMessageType} to check.
     * @return {@code true} if {@code requestMessage} is one of the Discovery service requests.
     */
    private boolean isDiscoveryService(UaRequestMessageType requestMessage) {
      Service service = Service.from(requestMessage.getTypeId());

      if (service != null) {
        return switch (service) {
          case DISCOVERY_FIND_SERVERS,
              DISCOVERY_GET_ENDPOINTS,
              DISCOVERY_REGISTER_SERVER,
              DISCOVERY_FIND_SERVERS_ON_NETWORK,
              DISCOVERY_REGISTER_SERVER_2 ->
              true;
          default -> false;
        };
      }

      return false;
    }
  }

  /**
   * An {@link EventNotifier} that scopes delivery to {@link EventItem}s by the notifier hierarchy.
   *
   * <p>Delivery rules for a fired Event with SourceNode S, evaluated per registered listener:
   *
   * <ul>
   *   <li>listeners that are not {@link EventItem}s always receive the Event.
   *   <li>an item monitoring the Server Object (i=2253) always receives the Event (Part 5 root
   *       notifier rule).
   *   <li>an item monitoring node M receives the Event iff S = M or S is reachable from M via
   *       forward HasEventSource/HasNotifier References (subtypes honored). Reachability is
   *       resolved at fire time by walking inverse References up from S, so the hierarchy must be
   *       wired with Reference pairs (both directions), as {@code
   *       ManagedNamespace.registerEventNotifier} does.
   *   <li>an Event whose SourceNode is null or outside any wired hierarchy reaches only
   *       Server-object items.
   * </ul>
   */
  private static class ServerEventNotifier implements EventNotifier {

    private static final Logger logger = LoggerFactory.getLogger(ServerEventNotifier.class);

    private final Set<EventListener> eventListeners =
        Collections.synchronizedSet(new LinkedHashSet<>());

    private final OpcUaServer server;

    private ServerEventNotifier(OpcUaServer server) {
      this.server = server;
    }

    @Override
    public void fire(BaseEventTypeNode event) {
      List<EventListener> toNotify;
      synchronized (eventListeners) {
        toNotify = List.copyOf(eventListeners);
      }

      if (toNotify.isEmpty()) {
        return;
      }

      // The notifier-scope walk is only consulted for non-Server MonitoredItems; when every
      // listener monitors the Server Object (or is a non-MonitoredItem subscriber) the BFS would
      // be discarded, so skip it entirely in that common case.
      boolean scopeNeeded =
          toNotify.stream()
              .anyMatch(
                  l ->
                      l instanceof MonitoredItem item
                          && !NodeIds.Server.equals(item.getReadValueId().getNodeId()));

      Set<NodeId> notifierScope =
          scopeNeeded ? EventNotifierScope.resolve(server, event) : Set.of();

      for (EventListener eventListener : toNotify) {
        if (isInScope(eventListener, notifierScope)) {
          try {
            eventListener.onEvent(event);
          } catch (Exception e) {
            logger.error("Error notifying EventListener {}: {}", eventListener, e.getMessage(), e);
          }
        }
      }
    }

    private boolean isInScope(EventListener eventListener, Set<NodeId> notifierScope) {
      if (eventListener instanceof MonitoredItem item) {
        return EventNotifierScope.contains(item, notifierScope);
      } else {
        return true;
      }
    }

    @Override
    public void register(EventListener eventListener) {
      eventListeners.add(eventListener);
    }

    @Override
    public void unregister(EventListener eventListener) {
      eventListeners.remove(eventListener);
    }
  }

  /** Forwards each data item notification to every registered listener. */
  private class DataItemListenerDispatcher implements DataItemListener {

    @Override
    public void onDataItemsCreated(List<DataItem> dataItems) {
      notify("onDataItemsCreated", listener -> listener.onDataItemsCreated(dataItems));
    }

    @Override
    public void onDataItemsDeleted(List<DataItem> dataItems) {
      notify("onDataItemsDeleted", listener -> listener.onDataItemsDeleted(dataItems));
    }

    @Override
    public void onMonitoringModeChanged(List<DataItem> dataItems) {
      notify("onMonitoringModeChanged", listener -> listener.onMonitoringModeChanged(dataItems));
    }

    @Override
    public void onDataItemsTransferred(
        List<DataItem> dataItems, Session oldSession, Session newSession) {
      notify(
          "onDataItemsTransferred",
          listener -> listener.onDataItemsTransferred(dataItems, oldSession, newSession));
    }

    private void notify(String callback, Consumer<DataItemListener> notification) {
      for (DataItemListener listener : dataItemListeners) {
        try {
          notification.accept(listener);
        } catch (Throwable t) {
          logger.error("Uncaught Throwable in DataItemListener.{}", callback, t);
        }
      }
    }
  }
}
