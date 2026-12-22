/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.EventLoop;
import io.netty.util.Timeout;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.structured.PublishResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.util.ExecutionQueue;
import org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback;
import org.eclipse.milo.opcua.stack.transport.client.uasc.MessageStats;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascClientConfig;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascMessageListener;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascRequest;
import org.eclipse.milo.opcua.stack.transport.client.uasc.UascResponseHandler;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public abstract class AbstractUascClientTransport
    implements OpcClientTransport, ChannelBoundTransport, UascResponseHandler {

  protected final Logger logger = LoggerFactory.getLogger(getClass());

  /** Source of RequestIds; take them with {@link #nextRequestId()}, which wraps the sequence. */
  protected final AtomicLong requestId = new AtomicLong(1L);

  // Every in-flight request, from submission until a response, failure, or timeout completes it.
  // See the package documentation for the channel and request lifecycle this bookkeeping supports.
  private final Map<Long, PendingRequest> pendingRequests = new ConcurrentHashMap<>();

  // Subclasses can use this field, so it keeps its type while ExecutionQueue is deprecated.
  protected final ExecutionQueue publishResponseQueue;

  protected final OpcClientTransportConfig config;

  private final @Nullable UascMessageListener messageListener;

  /**
   * Create a transport with the resources in {@code config}.
   *
   * <p>If {@code config} is also a {@link UascClientConfig} with a {@link
   * UascClientConfig#getMessageListener() message listener}, this transport reports its service
   * requests to that listener. Writes and responses are reported only from a pipeline whose message
   * handler measures them and hands responses to this transport, as the TCP transport's pipeline
   * does.
   *
   * @param config the transport configuration.
   */
  public AbstractUascClientTransport(OpcClientTransportConfig config) {
    this.config = config;

    messageListener =
        config instanceof UascClientConfig uascConfig ? uascConfig.getMessageListener() : null;

    publishResponseQueue = new ExecutionQueue(config.getExecutor());
  }

  protected abstract CompletableFuture<Channel> getChannel();

  /**
   * Return the currently active {@link Channel} without touching the channel state machine, or
   * {@code null} if the caller should fall back to {@link #getChannel()}.
   */
  protected @Nullable Channel getChannelOrNull() {
    return null;
  }

  /**
   * {@inheritDoc}
   *
   * <p>Completing or cancelling the returned future before the request is written withdraws it: the
   * request never reaches the server. A request waiting for a channel is written once one arrives,
   * unless it has been withdrawn by then.
   */
  @Override
  public CompletableFuture<UaResponseMessageType> sendRequestMessage(
      UaRequestMessageType requestMessage) {

    var result = new CompletableFuture<UaResponseMessageType>();
    var request = new UascRequest(nextRequestId(), requestMessage);
    PendingRequest pending = addPendingRequest(request, result);

    if (pending == null) {
      return result;
    }

    try {
      Channel activeChannel = getChannelOrNull();
      if (activeChannel != null) {
        writeRequest(request, pending, activeChannel);
        return result;
      }

      getChannel()
          .whenComplete((channel, ex) -> {
            if (ex != null) {
              failPendingRequest(request.getRequestId(), ex);
              return;
            }

            writeRequest(request, pending, channel);
          });
    } catch (Throwable t) {
      failPendingRequest(request.getRequestId(), t);
    }

    return result;
  }

  /**
   * {@inheritDoc}
   *
   * <p>Builds and sends the request as {@link #sendRequestMessage(ChannelRequestBuilder, long)}
   * does.
   */
  @Override
  public CompletableFuture<UaResponseMessageType> sendRequestMessage(
      Callable<UaRequestMessageType> requestSupplier, long channelTimeoutMillis) {

    ChannelRequestBuilder builder = channel -> requestSupplier.call();

    return sendRequestMessage(builder, channelTimeoutMillis);
  }

  /**
   * {@inheritDoc}
   *
   * <p>The request is built on {@link OpcClientTransportConfig#getExecutor()}, or on one of Milo's
   * fallback threads if that executor rejects it, only after {@link #getChannel()} completes, and
   * is written directly to that channel via {@link #sendRequestMessage(UaRequestMessageType,
   * Channel, CompletableFuture)} so a channel that closes during construction never redirects to a
   * replacement. An executor that runs rejected work on the submitting thread (such as {@link
   * java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy}) may run the builder on a Netty event
   * loop; Milo does not guard against that.
   *
   * <p>Completing or cancelling the returned future withdraws the request if it has not been
   * written yet: while waiting for the channel, {@code builder} is not called at all.
   */
  @Override
  public CompletableFuture<UaResponseMessageType> sendRequestMessage(
      ChannelRequestBuilder builder, long channelTimeoutMillis) {

    CompletableFuture<Channel> channelReady;
    try {
      channelReady = getChannel().copy();
    } catch (Throwable t) {
      return CompletableFuture.failedFuture(t);
    }

    if (channelTimeoutMillis > 0) {
      channelReady.orTimeout(channelTimeoutMillis, TimeUnit.MILLISECONDS);
    }

    var result = new CompletableFuture<UaResponseMessageType>();

    channelReady.whenCompleteAsync(
        (channel, error) -> {
          if (result.isDone()) {
            // The caller gave up while waiting for the channel.
            return;
          }

          if (error != null) {
            result.completeExceptionally(
                error instanceof TimeoutException
                    ? new UaException(StatusCodes.Bad_Timeout, "timed out waiting for channel")
                    : error);
            return;
          }

          try {
            UaRequestMessageType requestMessage = builder.build(channel);

            sendRequestMessage(requestMessage, channel, result);
          } catch (Throwable t) {
            result.completeExceptionally(t);
          }
        },
        this::execute);

    return result;
  }

  /**
   * {@inheritDoc}
   *
   * <p>Like every request future, the returned future completes on {@link
   * OpcClientTransportConfig#getExecutor()}, or on one of Milo's fallback threads if that executor
   * rejects it, including when {@code channel} is not active.
   */
  @Override
  public CompletableFuture<UaResponseMessageType> sendRequestMessageOn(
      Channel channel, UaRequestMessageType request) {

    var result = new CompletableFuture<UaResponseMessageType>();

    if (!channel.isActive()) {
      execute(() ->
          result.completeExceptionally(
              new UaException(StatusCodes.Bad_ServerNotConnected, "channel is not active")));

      return result;
    }

    sendRequestMessage(request, channel, result);

    return result;
  }

  /**
   * Send {@code requestMessage} on {@code channel} only.
   *
   * <p>Equivalent to {@link #sendRequestMessage(UaRequestMessageType, Channel, CompletableFuture)}
   * with a new response future, which this method returns. Subclasses that observe, defer, or
   * answer channel-bound requests override that method instead.
   *
   * @param requestMessage the request to send.
   * @param channel the channel to write the request to.
   * @return a future that completes with the response.
   */
  protected final CompletableFuture<UaResponseMessageType> sendRequestMessage(
      UaRequestMessageType requestMessage, Channel channel) {

    var result = new CompletableFuture<UaResponseMessageType>();

    sendRequestMessage(requestMessage, channel, result);

    return result;
  }

  /**
   * Send {@code requestMessage} on {@code channel} only, completing {@code result} with its
   * response.
   *
   * <p>{@code result} belongs to the caller. If it is completed or cancelled before the request is
   * written, the request is withdrawn: it is never written, and no response is awaited. Once the
   * request is written, cancelling {@code result} only stops the wait; the server may still act on
   * the request.
   *
   * <p>Subclasses override this method to observe, defer, or answer requests sent on a specific
   * channel. An override that sends the request calls {@code super} with the same {@code result},
   * even after handing the call to another thread, so a caller that gives up still withdraws it. An
   * override that answers the request itself completes {@code result}. Either way, the override
   * must eventually complete {@code result}, or pass it to {@code super}, which does.
   *
   * @param requestMessage the request to send.
   * @param channel the channel to write the request to; the request is never written to another.
   * @param result the future to complete with the response.
   */
  protected void sendRequestMessage(
      UaRequestMessageType requestMessage,
      Channel channel,
      CompletableFuture<UaResponseMessageType> result) {

    if (result.isDone()) {
      return;
    }

    var request = new UascRequest(nextRequestId(), requestMessage);
    PendingRequest pending = addPendingRequest(request, result);

    if (pending != null) {
      writeRequest(request, pending, channel);
    }
  }

  /**
   * Take the next RequestId, for a service request or a channel message such as OpenSecureChannel.
   * Part 6 6.7.2.4 makes RequestId a UInt32 and the Server echoes back only those 32 bits, so the
   * sequence wraps from UInt32.MaxValue to 1 instead of growing past what a response can carry.
   *
   * @return the next RequestId.
   */
  protected long nextRequestId() {
    return requestId.getAndUpdate(id -> id >= UInteger.MAX_VALUE ? 1L : id + 1L);
  }

  private @Nullable PendingRequest addPendingRequest(
      UascRequest request, CompletableFuture<UaResponseMessageType> result) {

    long timeoutHint = getTimeoutHint(request);

    long reqId = request.getRequestId();
    var pending =
        new PendingRequest(
            reqId,
            request.getRequestMessage().getClass().getSimpleName(),
            messageListener != null ? request : null,
            result,
            timeoutHint > 0);

    pendingRequests.put(reqId, pending);

    // Schedule the request timeout up front, so the future fails when the timeout hint elapses
    // even if no channel ever arrives.
    try {
      scheduleRequestTimeout(pending, reqId, timeoutHint);
    } catch (Throwable t) {
      failPendingRequest(reqId, t);
      return null;
    }

    return pending;
  }

  private static long getTimeoutHint(UascRequest request) {
    RequestHeader requestHeader = request.getRequestMessage().getRequestHeader();

    return requestHeader.getTimeoutHint() != null ? requestHeader.getTimeoutHint().longValue() : 0L;
  }

  /**
   * Write {@code request} to {@code channel} on the channel's event loop, unless it has completed
   * or its caller has given up on it by then.
   *
   * <p>The check and the write run in one event-loop task, and the write encodes the request before
   * that task ends, so a caller that gives up before the task runs never has its request reach the
   * wire. Once the task has passed the check, the request is committed.
   */
  private void writeRequest(UascRequest request, PendingRequest pending, Channel channel) {
    EventLoop eventLoop = channel.eventLoop();

    if (eventLoop.inEventLoop()) {
      writeRequestOnEventLoop(request, pending, channel);
    } else {
      try {
        eventLoop.execute(() -> writeRequestOnEventLoop(request, pending, channel));
      } catch (Throwable t) {
        // The event loop is shutting down; the request can't be written.
        failPendingRequest(request.getRequestId(), t);
      }
    }
  }

  private void writeRequestOnEventLoop(
      UascRequest request, PendingRequest pending, Channel channel) {

    // Record the carrying channel before the write. A concurrent failPendingOn can observe the
    // request before markWritten and skip it, but the request still terminates: every error path
    // closes the channel, so a write that raced the failure either fails its write promise or is
    // failed by the channel's later channelInactive.
    if (pending.markWritten(channel)) {
      // A chunk can fail and close the channel before writeAndFlush returns. Observe the write
      // failure before channelInactive can fail the request with Bad_ConnectionClosed.
      channel.writeAndFlush(request, channel.newPromise().addListener(pending));
    } else {
      // Already terminated, or withdrawn by its caller: drop the entry and its timeout.
      removePendingRequest(request.getRequestId());
    }
  }

  private @Nullable PendingRequest removePendingRequest(long requestId) {
    PendingRequest pending = pendingRequests.get(requestId);

    if (pending == null || !pending.tryComplete()) {
      return null;
    }

    pendingRequests.remove(requestId);
    return pending;
  }

  /**
   * Remove the pending request identified by {@code requestId}, cancel its timeout, and complete
   * its future exceptionally with {@code exception}.
   *
   * @param requestId identifies the pending request to fail.
   * @param exception the exception to complete the request's future with.
   * @return {@code true} if a pending request was found and failed.
   */
  private boolean failPendingRequest(long requestId, Throwable exception) {
    PendingRequest pending = removePendingRequest(requestId);
    if (pending == null) {
      return false;
    }

    pending.failure = exception;
    execute(pending);
    return true;
  }

  /**
   * Fail the pending request identified by {@code requestId} with {@code exception}, as {@link
   * #failPendingRequest} does, unless its response has already been read: then the response
   * completes it, and the timeout fails it only if handing the response to {@link #handleResponse}
   * or {@link #handleReceiveFailure} did not.
   *
   * @param requestId identifies the pending request that timed out.
   * @param exception the exception to complete the request's future with.
   */
  private void timeOutPendingRequest(long requestId, UaException exception) {
    PendingRequest pending = pendingRequests.get(requestId);
    if (pending == null) {
      return;
    }

    if (pending.tryTimeOut()) {
      pendingRequests.remove(requestId);

      pending.failure = exception;
      execute(pending);
      return;
    }

    // Otherwise the request has completed, or its response was read on its channel's event loop,
    // which hands the response to handleResponse or handleReceiveFailure in the same task. Look
    // again once that task is done: if an override of those methods threw before the response
    // completed the request, the timeout fails it, as it would without a listener.
    Channel channel = pending.getAnsweringChannel();
    if (channel != null) {
      try {
        channel.eventLoop().execute(() -> failPendingRequest(requestId, exception));
      } catch (Throwable t) {
        failPendingRequest(requestId, exception);
      }
    }
  }

  private void execute(Runnable command) {
    RejectedExecutionFallback.execute(config.getExecutor(), command);
  }

  private void scheduleRequestTimeout(PendingRequest pending, long reqId, long timeoutHint) {
    if (timeoutHint <= 0) {
      return;
    }

    Timeout timeout =
        config
            .getWheelTimer()
            .newTimeout(
                t -> {
                  UaException exception =
                      new UaException(
                          StatusCodes.Bad_Timeout,
                          String.format("requestId=%s timed out after %sms", reqId, timeoutHint));

                  timeOutPendingRequest(reqId, exception);
                },
                timeoutHint,
                TimeUnit.MILLISECONDS);

    if (!pending.attachTimeout(timeout)) {
      // The request completed before the timeout could be attached; don't leave it in the wheel.
      timeout.cancel();
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>Reports the response to the message listener, if there is one and {@code stats} is not
   * {@code null}. First it marks the response's request as answered, so a failure made from the
   * response is not reported to the listener again, and the request's timeout can't fail it while
   * the listener runs. The response then completes or fails its request through {@link
   * #handleResponse} or {@link #handleReceiveFailure}, as it would without a listener. If neither
   * completes it, because an override throws first, the request's timeout still fails it.
   */
  @Override
  public void handleResponseRead(
      long requestId, UaResponseMessageType responseMessage, @Nullable MessageStats stats) {

    UascMessageListener listener = messageListener;
    if (listener == null || stats == null) {
      return;
    }

    // A request that already timed out is not marked, and its late response is still reported.
    PendingRequest pending = pendingRequests.get(requestId);
    if (pending != null) {
      pending.markResponseRead();
    }

    try {
      listener.onResponseRead(this, requestId, responseMessage, stats);
    } catch (Throwable t) {
      logger.warn("Message listener failed, requestId={}", requestId, t);
    }
  }

  @Override
  public void handleResponse(long requestId, UaResponseMessageType responseMessage) {
    PendingRequest pending = removePendingRequest(requestId);

    if (pending != null) {
      pending.response = responseMessage;
      if (responseMessage instanceof PublishResponse) {
        publishResponseQueue.submit(pending);
      } else {
        execute(pending);
      }
    } else {
      logger.warn("Received response for unknown request, requestId={}", requestId);
    }
  }

  @Override
  public void handleSendFailure(long requestId, UaException exception) {
    if (!failPendingRequest(requestId, exception)) {
      logger.warn("Send failed for unknown request, requestId={}", requestId);
    }
  }

  @Override
  public void handleReceiveFailure(long requestId, UaException exception) {
    if (!failPendingRequest(requestId, exception)) {
      logger.warn("Receive failed for unknown request, requestId={}", requestId);
    }
  }

  @Override
  public void handleChannelError(Channel channel, UaException exception) {
    failPendingOn(channel, exception);
  }

  @Override
  public void handleChannelInactive(Channel channel) {
    failPendingOn(channel, new UaException(StatusCodes.Bad_ConnectionClosed, "connection closed"));
  }

  /**
   * Fail every pending request carried by {@code channel}, plus any unwritten request that has no
   * timeout hint: if the transport's next channel never arrives, nothing else would ever complete
   * it.
   *
   * <p>Unwritten requests with a timeout hint survive so they can be written to the transport's
   * next channel; see the package documentation for the channel and request lifecycle.
   *
   * @param channel the {@link Channel} that failed.
   * @param exception the {@link UaException} to fail the affected requests with.
   */
  private void failPendingOn(Channel channel, UaException exception) {
    pendingRequests.forEach((requestId, pending) -> {
      if (pending.shouldFailOn(channel)) {
        failPendingRequest(requestId, exception);
      }
    });
  }

  /**
   * State for one in-flight request: the caller's response future, the timeout backing it, and the
   * channel it was written to, if any. The record guards its own state transitions with
   * synchronized methods; the containing map is only an index, cleaned up by whichever thread wins
   * {@link #tryComplete()}.
   */
  private final class PendingRequest implements ChannelFutureListener, Runnable {

    final long requestId;
    final String requestTypeName;
    final CompletableFuture<UaResponseMessageType> future;

    // The request as written, kept only for the message listener.
    private final @Nullable UascRequest observedRequest;

    private final boolean hasTimeout;

    private boolean completed;
    private @Nullable Timeout timeout;
    private @Nullable Channel channel;

    // Written once by the thread that wins tryComplete(), before submitting this Runnable.
    @Nullable UaResponseMessageType response;
    @Nullable Throwable failure;

    // Set once the request's response has been read, before the message listener sees it. From
    // then on the timeout waits for the response to complete the request, and a failure is not
    // reported to the listener again.
    private boolean responseRead;

    /**
     * @param observedRequest the request, if the transport has a message listener to report it to.
     * @param future the caller's response future; completing or cancelling it before the write
     *     withdraws the request.
     * @param hasTimeout {@code true} if the request has a timeout hint, i.e. a timeout is or will
     *     shortly be scheduled for it. Recorded at construction so {@link #shouldFailOn} does not
     *     depend on when {@link #attachTimeout} runs.
     */
    PendingRequest(
        long requestId,
        String requestTypeName,
        @Nullable UascRequest observedRequest,
        CompletableFuture<UaResponseMessageType> future,
        boolean hasTimeout) {

      this.requestId = requestId;
      this.requestTypeName = requestTypeName;
      this.observedRequest = observedRequest;
      this.future = future;
      this.hasTimeout = hasTimeout;
    }

    /**
     * Record {@code channel} as the request's carrying channel.
     *
     * @param channel the {@link Channel} the request is about to be written to.
     * @return {@code true} if the request is still pending and its caller still wants it, so the
     *     caller of this method should write it.
     */
    synchronized boolean markWritten(Channel channel) {
      if (completed || future.isDone()) {
        return false;
      }
      this.channel = channel;
      return true;
    }

    /**
     * Attach the request's timeout.
     *
     * @param timeout the {@link Timeout} backing this request.
     * @return {@code true} if attached; {@code false} if the request already completed and the
     *     caller should cancel {@code timeout}.
     */
    synchronized boolean attachTimeout(Timeout timeout) {
      if (completed) {
        return false;
      }
      this.timeout = timeout;
      return true;
    }

    /**
     * Attempt the transition to completed, cancelling any attached timeout.
     *
     * @return {@code true} if this caller won the transition and now owns completing the future.
     */
    synchronized boolean tryComplete() {
      if (completed) {
        return false;
      }
      completed = true;
      if (timeout != null) {
        timeout.cancel();
      }
      return true;
    }

    /**
     * Decide whether the failure of {@code channel} fails this request: written requests fail with
     * their carrying channel; unwritten requests survive to be written to the transport's next
     * channel, unless they have no timeout hint, in which case nothing would ever complete them if
     * that next channel never arrives, so they fail now too.
     *
     * @param channel the {@link Channel} that failed.
     * @return {@code true} if this request must fail along with {@code channel}.
     */
    synchronized boolean shouldFailOn(Channel channel) {
      return this.channel == channel || (this.channel == null && !hasTimeout);
    }

    /**
     * Record that the request's response has been read, unless the request has already completed or
     * was never written, so no response can answer it.
     */
    synchronized void markResponseRead() {
      if (!completed && channel != null) {
        responseRead = true;
      }
    }

    /**
     * Attempt the transition to completed for the request's timeout.
     *
     * @return {@code true} if the timeout won the transition; {@code false} if the request already
     *     completed or its response has been read.
     */
    synchronized boolean tryTimeOut() {
      return !responseRead && tryComplete();
    }

    /**
     * Get the channel whose event loop is completing this request with its response.
     *
     * @return the channel the request was written to, if its response has been read and the request
     *     has not completed yet; otherwise {@code null}.
     */
    synchronized @Nullable Channel getAnsweringChannel() {
      return responseRead && !completed ? channel : null;
    }

    /**
     * Whether the request's failure is news to the message listener. It is not if the failure was
     * made from a response the listener has seen, or if the caller gave the request up before it
     * was written, by completing or cancelling its future: such a request is never written.
     */
    synchronized boolean isFailureReportable() {
      boolean withdrawn = channel == null && future.isDone();

      return !responseRead && !withdrawn;
    }

    @Override
    public void operationComplete(ChannelFuture f) {
      if (!f.isSuccess()) {
        if (failPendingRequest(requestId, f.cause())) {
          logger.debug("Write failed, request={}, requestId={}", requestTypeName, requestId);
        }
      } else {
        notifyRequestWritten();

        if (logger.isTraceEnabled()) {
          logger.trace("Write succeeded, request={}, requestId={}", requestTypeName, requestId);
        }
      }
    }

    @Override
    public void run() {
      Throwable ex = this.failure;
      if (ex != null) {
        if (isFailureReportable()) {
          notifyRequestFailed(ex);
        }
        future.completeExceptionally(ex);
      } else {
        future.complete(this.response);
      }
    }

    private void notifyRequestWritten() {
      UascMessageListener listener = messageListener;
      UascRequest request = observedRequest;
      if (listener == null || request == null) {
        return;
      }

      // Absent if the message handler failed to encode the request; the failure is reported.
      MessageStats stats = request.getStats();
      if (stats == null) {
        return;
      }

      try {
        listener.onRequestWritten(
            AbstractUascClientTransport.this, requestId, request.getRequestMessage(), stats);
      } catch (Throwable t) {
        logger.warn("Message listener failed, requestId={}", requestId, t);
      }
    }

    private void notifyRequestFailed(Throwable failure) {
      UascMessageListener listener = messageListener;
      UascRequest request = observedRequest;
      if (listener == null || request == null) {
        return;
      }

      try {
        listener.onRequestFailed(
            AbstractUascClientTransport.this, requestId, request.getRequestMessage(), failure);
      } catch (Throwable t) {
        logger.warn("Message listener failed, requestId={}", requestId, t);
      }
    }
  }
}
