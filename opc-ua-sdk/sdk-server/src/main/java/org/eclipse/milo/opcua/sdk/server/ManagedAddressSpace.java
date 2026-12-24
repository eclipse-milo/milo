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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.methods.MethodInvocationHandler;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaServerNode;
import org.eclipse.milo.opcua.sdk.server.nodes.factories.NodeFactory;
import org.eclipse.milo.opcua.sdk.server.sampling.AddressSpaceSamplingGroup;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingGroup;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingGroupFactory;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingManager;
import org.eclipse.milo.opcua.sdk.server.sampling.SamplingManagerConfig;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.Diagnostic;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An {@link AddressSpace} backed by a {@link UaNodeManager}, with the service implementations that
 * reading, writing, browsing, and calling its Nodes need.
 *
 * <p>Data MonitoredItems are sampled by a {@link SamplingManager} of this AddressSpace's own, which
 * the four data item callbacks forward to by default; see {@link #getSamplingManager()}. The
 * sampling interval of a created or modified item is revised to the one that manager samples at, so
 * the client is told the interval in effect. A subclass that samples some other way overrides the
 * four callbacks instead, and {@link #reviseSamplingInterval} to select intervals per item if its
 * sampler supports other intervals.
 */
public abstract class ManagedAddressSpace implements AddressSpace {

  private static final Consumer<Diagnostic> NOOP_DIAGNOSTIC = diagnostic -> {};

  private final Logger logger = LoggerFactory.getLogger(getClass());

  private final UaNodeContext nodeContext;
  private final NodeFactory nodeFactory;

  private final OpcUaServer server;
  private final UaNodeManager nodeManager;

  private final Object samplingManagerLock = new Object();
  private volatile @Nullable SamplingManager samplingManager;

  public ManagedAddressSpace(OpcUaServer server) {
    this(server, new UaNodeManager());
  }

  public ManagedAddressSpace(OpcUaServer server, UaNodeManager nodeManager) {
    this.server = server;

    this.nodeManager = nodeManager;

    nodeContext =
        new UaNodeContext() {
          @Override
          public OpcUaServer getServer() {
            return ManagedAddressSpace.this.getServer();
          }

          @Override
          public NodeManager<UaNode> getNodeManager() {
            return ManagedAddressSpace.this.getNodeManager();
          }
        };

    nodeFactory = createNodeFactory();
  }

  /**
   * @deprecated the legacy {@link NodeFactory} is replaced by {@link
   *     org.eclipse.milo.opcua.sdk.server.nodes.instantiation.NodeInstantiator}, obtained from
   *     {@code getServer().getNodeInstantiator()} and targeted at {@link #getNodeManager()}. See
   *     {@code docs/features/node-instantiation-migration.md}.
   */
  @Deprecated
  protected NodeFactory createNodeFactory() {
    return new NodeFactory(nodeContext);
  }

  protected OpcUaServer getServer() {
    return server;
  }

  public UaNodeContext getNodeContext() {
    return nodeContext;
  }

  /**
   * @deprecated the legacy {@link NodeFactory} is replaced by {@link
   *     org.eclipse.milo.opcua.sdk.server.nodes.instantiation.NodeInstantiator}, obtained from
   *     {@code getServer().getNodeInstantiator()} and targeted at {@link #getNodeManager()}. See
   *     {@code docs/features/node-instantiation-migration.md}.
   */
  @Deprecated
  public NodeFactory getNodeFactory() {
    return nodeFactory;
  }

  public UaNodeManager getNodeManager() {
    return nodeManager;
  }

  /**
   * Get the {@link SamplingManager} that samples this AddressSpace's data MonitoredItems.
   *
   * <p>It is created on first use from {@link #samplingGroupFactory()} and {@link
   * #samplingManagerConfig()}, and the default {@code onDataItems*} and {@code
   * onMonitoringModeChanged} callbacks forward to it. {@link ManagedAddressSpaceWithLifecycle},
   * {@link ManagedAddressSpaceFragmentWithLifecycle}, and {@link ManagedNamespaceWithLifecycle}
   * start it after their registration and every lifecycle the subclass adds, and stop it before any
   * of them; a {@code ManagedAddressSpace} without one of those lifecycles must start and stop it
   * itself, since items that arrive before it starts are kept but not sampled.
   *
   * <p>Configure this manager through the two hooks rather than wiring another {@link
   * SamplingManager} beside it: {@link #onCreateDataItem} and {@link #onModifyDataItem} revise
   * sampling intervals with this manager's configuration, so a manager wired separately would
   * sample at intervals other than the ones the client is told.
   *
   * @return the {@link SamplingManager} for this AddressSpace.
   */
  public SamplingManager getSamplingManager() {
    SamplingManager manager = samplingManager;

    if (manager == null) {
      synchronized (samplingManagerLock) {
        manager = samplingManager;

        if (manager == null) {
          manager = new SamplingManager(server, samplingGroupFactory(), samplingManagerConfig());
          samplingManager = manager;
        }
      }
    }

    return manager;
  }

  /**
   * Start {@code lifecycleManager}, then {@link #getSamplingManager()}, so sampling begins after
   * every lifecycle the subclass added, and a {@link SamplingGroup} can use what they started. If
   * sampling fails to start, {@code lifecycleManager} is shut down again before the failure
   * propagates, so nothing stays registered.
   */
  final void startupWithSampling(LifecycleManager lifecycleManager) {
    lifecycleManager.startup();

    try {
      getSamplingManager().startup();
    } catch (Throwable t) {
      try {
        lifecycleManager.shutdown();
      } catch (Throwable cleanupFailure) {
        t.addSuppressed(cleanupFailure);
      }
      throw t;
    }
  }

  /**
   * Stop {@link #getSamplingManager()}, if it was started, then {@code lifecycleManager}, so no
   * sampling cycle runs on what the subclass's lifecycles release.
   */
  final void shutdownWithSampling(LifecycleManager lifecycleManager) {
    try {
      SamplingManager manager = samplingManager;

      if (manager != null && manager.isRunning()) {
        manager.shutdown();
      }
    } finally {
      lifecycleManager.shutdown();
    }
  }

  /**
   * The factory {@link #getSamplingManager()} creates its groups with.
   *
   * <p>The default creates an {@link AddressSpaceSamplingGroup} that reads through this
   * AddressSpace. Override to sample with a {@link SamplingGroup} of your own.
   *
   * @return the {@link SamplingGroupFactory} for this AddressSpace's groups.
   */
  protected SamplingGroupFactory samplingGroupFactory() {
    return (server, intervalMillis) -> new AddressSpaceSamplingGroup(server, this, intervalMillis);
  }

  /**
   * The configuration {@link #getSamplingManager()} is created with.
   *
   * <p>The default is {@link SamplingManagerConfig#defaults()}. Override to change, for example,
   * the minimum sampling interval or the {@link
   * org.eclipse.milo.opcua.sdk.server.sampling.ReadAccessPolicy}.
   *
   * @return the {@link SamplingManagerConfig} for this AddressSpace's sampling.
   */
  protected SamplingManagerConfig samplingManagerConfig() {
    return SamplingManagerConfig.defaults();
  }

  /**
   * {@inheritDoc}
   *
   * <p>Revises the sampling interval with {@link #reviseSamplingInterval}, by default to the one
   * {@link #getSamplingManager()} samples at. The queue size is returned as requested.
   */
  @Override
  public RevisedDataItemParameters onCreateDataItem(
      ReadValueId itemToMonitor, Double requestedSamplingInterval, UInteger requestedQueueSize) {

    return new RevisedDataItemParameters(
        reviseSamplingInterval(itemToMonitor, requestedSamplingInterval), requestedQueueSize);
  }

  /**
   * {@inheritDoc}
   *
   * <p>Revises the sampling interval the same way as {@link #onCreateDataItem}, so an item whose
   * interval a ModifyMonitoredItems changes is told the interval it is sampled at from then on.
   */
  @Override
  public RevisedDataItemParameters onModifyDataItem(
      ReadValueId itemToModify, Double requestedSamplingInterval, UInteger requestedQueueSize) {

    return new RevisedDataItemParameters(
        reviseSamplingInterval(itemToModify, requestedSamplingInterval), requestedQueueSize);
  }

  /**
   * Revise a requested sampling interval for {@link #onCreateDataItem} and {@link
   * #onModifyDataItem}.
   *
   * <p>The default returns the interval {@link #getSamplingManager()} samples at: rounded up to the
   * next interval its {@link SamplingManagerConfig} supports, and never faster than requested (Part
   * 4 §7.21). A subclass that samples its items some other way overrides this to return an interval
   * its own sampler supports for the given Node and Attribute.
   *
   * <p>A subclass that returns zero for report-by-exception must also route that item to its own
   * push implementation through the data-item callbacks. The sampling manager only supports
   * periodic sampling. To preserve a client's zero request for a Variable's Value, set the
   * Variable's MinimumSamplingInterval to zero and configure the server's minimum to allow zero.
   * With the Variable's default MinimumSamplingInterval of -1, a zero request becomes the
   * Subscription's publishing interval before this hook is called.
   *
   * @param itemToMonitor the Node, Attribute, index range, and data encoding being monitored.
   * @param requestedSamplingInterval the requested sampling interval, in milliseconds, after the
   *     server's limits and the Node's MinimumSamplingInterval have been applied.
   * @return the revised sampling interval, in milliseconds.
   */
  protected double reviseSamplingInterval(
      ReadValueId itemToMonitor, double requestedSamplingInterval) {
    return getSamplingManager().getConfig().reviseSamplingInterval(requestedSamplingInterval);
  }

  @Override
  public void onDataItemsCreated(List<DataItem> dataItems) {
    getSamplingManager().onDataItemsCreated(dataItems);
  }

  @Override
  public void onDataItemsModified(List<DataItem> dataItems) {
    getSamplingManager().onDataItemsModified(dataItems);
  }

  @Override
  public void onDataItemsDeleted(List<DataItem> dataItems) {
    getSamplingManager().onDataItemsDeleted(dataItems);
  }

  @Override
  public void onMonitoringModeChanged(List<MonitoredItem> monitoredItems) {
    getSamplingManager().onMonitoringModeChanged(monitoredItems);
  }

  @Override
  public List<ReferenceResult> browse(
      BrowseContext context, ViewDescription view, List<NodeId> nodeIds) {
    var results = new ArrayList<ReferenceResult>();

    for (NodeId nodeId : nodeIds) {
      if (nodeManager.containsNode(nodeId)) {
        List<Reference> references = nodeManager.getReferences(nodeId);

        logger.debug("Browsed {} references for {}", references.size(), nodeId);

        results.add(ReferenceResult.of(references));
      } else {
        results.add(ReferenceResult.unknown());
      }
    }

    return results;
  }

  @Override
  public ReferenceResult.ReferenceList gather(
      BrowseContext context, ViewDescription viewDescription, NodeId nodeId) {
    List<Reference> references = nodeManager.getReferences(nodeId);

    logger.debug("Gathered {} references for {}", references.size(), nodeId);

    return ReferenceResult.of(references);
  }

  @Override
  public List<DataValue> read(
      ReadContext context,
      Double maxAge,
      TimestampsToReturn timestamps,
      List<ReadValueId> readValueIds) {

    var results = new ArrayList<DataValue>(readValueIds.size());

    OperationDiagnostics<ReadValueId> diagnostics = context.getOperationDiagnostics();
    boolean reportDiagnostics = diagnostics.isRequested();
    boolean debug = logger.isDebugEnabled();

    for (int i = 0, size = readValueIds.size(); i < size; i++) {
      ReadValueId readValueId = readValueIds.get(i);
      UaServerNode node = nodeManager.get(readValueId.getNodeId());

      if (node != null) {
        Consumer<Diagnostic> diagnosticConsumer =
            reportDiagnostics
                ? diagnostic -> diagnostics.report(readValueId, diagnostic)
                : NOOP_DIAGNOSTIC;

        DataValue value =
            AttributeReader.readAttribute(
                context,
                node,
                readValueId.getAttributeId(),
                timestamps,
                readValueId.getIndexRange(),
                readValueId.getDataEncoding(),
                diagnosticConsumer);

        if (debug) {
          AttributeId aid = AttributeId.fromOrNull(readValueId.getAttributeId());
          logger.debug(
              "read: nodeId={}, attributeId={}, value={}",
              node.getNodeId(),
              aid != null ? aid.toString() : "unknown",
              value);
        }

        results.add(value);
      } else {
        results.add(new DataValue(StatusCodes.Bad_NodeIdUnknown));
      }
    }

    return results;
  }

  @Override
  public List<StatusCode> write(WriteContext context, List<WriteValue> writeValues) {

    var results = new ArrayList<StatusCode>(writeValues.size());

    OperationDiagnostics<WriteValue> diagnostics = context.getOperationDiagnostics();
    boolean reportDiagnostics = diagnostics.isRequested();
    boolean debug = logger.isDebugEnabled();

    for (int i = 0, size = writeValues.size(); i < size; i++) {
      WriteValue writeValue = writeValues.get(i);
      UaServerNode node = nodeManager.get(writeValue.getNodeId());

      if (node != null) {
        Consumer<Diagnostic> diagnosticConsumer =
            reportDiagnostics
                ? diagnostic -> diagnostics.report(writeValue, diagnostic)
                : NOOP_DIAGNOSTIC;

        StatusCode result =
            AttributeWriter.writeAttribute(
                context,
                node,
                writeValue.getAttributeId(),
                writeValue.getValue(),
                writeValue.getIndexRange(),
                diagnosticConsumer);

        results.add(result);

        if (debug) {
          AttributeId aid = AttributeId.fromOrNull(writeValue.getAttributeId());
          logger.debug(
              "write: nodeId={}, attributeId={}, value={}, result={}",
              node.getNodeId(),
              aid != null ? aid.toString() : "unknown",
              writeValue.getValue().value(),
              result);
        }
      } else {
        results.add(new StatusCode(StatusCodes.Bad_NodeIdUnknown));
      }
    }

    return results;
  }

  /**
   * Invoke one or more methods belonging to this {@link AddressSpace}.
   *
   * @param context the {@link CallContext}.
   * @param requests The {@link CallMethodRequest}s for the methods to invoke.
   */
  @Override
  public List<CallMethodResult> call(CallContext context, List<CallMethodRequest> requests) {
    var results = new ArrayList<CallMethodResult>(requests.size());

    Semaphore semaphore = context.getSession().map(Session::getCallSemaphore).orElse(null);

    for (CallMethodRequest request : requests) {
      if (semaphore == null || semaphore.tryAcquire()) {
        try {
          MethodInvocationHandler handler =
              getInvocationHandler(request.getObjectId(), request.getMethodId());

          results.add(handler.invoke(context, request));
        } catch (UaException e) {
          e.getDiagnostic()
              .ifPresent(
                  diagnostic -> context.getOperationDiagnostics().report(request, diagnostic));

          results.add(
              new CallMethodResult(
                  e.getStatusCode(), new StatusCode[0], new DiagnosticInfo[0], new Variant[0]));
        } catch (Throwable t) {
          logger.error(
              "Uncaught Throwable invoking method handler for methodId={}.",
              request.getMethodId(),
              t);

          results.add(
              new CallMethodResult(
                  new StatusCode(StatusCodes.Bad_InternalError),
                  new StatusCode[0],
                  new DiagnosticInfo[0],
                  new Variant[0]));
        } finally {
          if (semaphore != null) {
            semaphore.release();
          }
        }
      } else {
        results.add(
            new CallMethodResult(
                new StatusCode(StatusCodes.Bad_ResourceUnavailable),
                new StatusCode[0],
                new DiagnosticInfo[0],
                new Variant[0]));
      }
    }

    return results;
  }

  /**
   * Get the {@link MethodInvocationHandler} for the method identified by {@code methodId}.
   *
   * @param objectId the {@link NodeId} identifying the object the method will be invoked on.
   * @param methodId the {@link NodeId} identifying the method.
   * @return the {@link MethodInvocationHandler} for {@code methodId}.
   * @throws UaException a {@link UaException} containing the appropriate operation result if either
   *     the object or method can't be found.
   */
  protected MethodInvocationHandler getInvocationHandler(NodeId objectId, NodeId methodId)
      throws UaException {
    UaNode node =
        nodeManager
            .getNode(objectId)
            .orElseThrow(() -> new UaException(StatusCodes.Bad_NodeIdUnknown));

    // ObjectTypes are valid targets for type-level Methods, so they cannot be rejected
    // unconditionally. Validate modelled Methods before consulting ConditionManager; otherwise an
    // instance Method called on its type node could reach a handler and return an unrelated error.
    if (node instanceof UaObjectTypeNode objectTypeNode) {
      validateObjectTypeMethodCall(objectTypeNode, methodId);
    }

    MethodInvocationHandler conditionHandler =
        server.getConditionManager().findMethodInvocationHandler(objectId, methodId).orElse(null);
    if (conditionHandler != null) {
      return conditionHandler;
    }

    UaMethodNode methodNode = null;

    if (node instanceof UaObjectNode objectNode) {
      methodNode = objectNode.findMethodNode(methodId);

      if (methodNode == null) {
        methodNode = server.getConditionManager().findMethodNode(objectId, methodId).orElse(null);
      }
    } else if (node instanceof UaObjectTypeNode objectTypeNode) {
      methodNode = objectTypeNode.findMethodNode(methodId);
    }

    if (methodNode != null) {
      return methodNode.getInvocationHandler(objectId);
    } else {
      throw new UaException(StatusCodes.Bad_MethodInvalid);
    }
  }

  /*
   * Part 4 §5.12.2 permits an ObjectType as ObjectId only when the Method has no ModellingRule. A
   * Method with a ModellingRule is an InstanceDeclaration, for which generic Call processing
   * returns Bad_MethodInvalid. Part 9 §§5.5.6 and 5.7.3 specialize that result to Bad_NodeIdInvalid
   * when a Condition instance Method such as AddComment or Acknowledge is called on a Condition
   * type node.
   */
  private void validateObjectTypeMethodCall(UaObjectTypeNode objectTypeNode, NodeId methodId)
      throws UaException {

    UaNode requestedNode = server.getAddressSpaceManager().getManagedNode(methodId).orElse(null);

    if (requestedNode instanceof UaMethodNode requestedMethod
        && requestedMethod.getModellingRuleNode().isPresent()) {

      long statusCode =
          isConditionType(objectTypeNode.getNodeId()) && isConditionInstanceMethod(requestedMethod)
              ? StatusCodes.Bad_NodeIdInvalid
              : StatusCodes.Bad_MethodInvalid;

      throw new UaException(statusCode);
    }
  }

  /*
   * Derive Condition ownership from the Method's inverse ComponentOf reference instead of keeping
   * a list of Method NodeIds. This also covers inherited and vendor-defined Methods declared by a
   * subtype of ConditionType.
   */
  private boolean isConditionInstanceMethod(UaMethodNode methodNode) {
    return methodNode.getReferences().stream()
        .filter(
            reference ->
                reference.isInverse()
                    && (reference.getReferenceTypeId().equals(NodeIds.HasComponent)
                        || server
                            .getReferenceTypeTree()
                            .isSubtypeOf(reference.getReferenceTypeId(), NodeIds.HasComponent)))
        .flatMap(
            reference ->
                server
                    .getAddressSpaceManager()
                    .getManagedNode(reference.getTargetNodeId())
                    .stream())
        .filter(UaObjectTypeNode.class::isInstance)
        .map(UaObjectTypeNode.class::cast)
        .anyMatch(typeNode -> isConditionType(typeNode.getNodeId()));
  }

  private boolean isConditionType(NodeId typeId) {
    // TypeTree.isSubtypeOf() does not consider a type to be a subtype of itself.
    return NodeIds.ConditionType.equals(typeId)
        || server.getObjectTypeTree().isSubtypeOf(typeId, NodeIds.ConditionType);
  }
}
