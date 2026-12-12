/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.client.uasc;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.MoreExecutors;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.HashedWheelTimer;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.Timeout;
import io.netty.util.Timer;
import io.netty.util.TimerTask;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException;
import org.eclipse.milo.opcua.stack.core.channel.ChannelParameters;
import org.eclipse.milo.opcua.stack.core.channel.ChannelSecurity;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.security.CertificateIdentity;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicyProfile;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.ApplicationType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ApplicationDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ChannelSecurityToken;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.core.util.Unit;
import org.eclipse.milo.opcua.stack.transport.client.AbstractUascClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.ClientApplicationContext;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.OpcClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfigBuilder;
import org.eclipse.milo.opcua.stack.transport.client.uasc.InboundUascResponseHandler.DelegatingUascResponseHandler;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * What a client transport reports to its {@link UascMessageListener}, through the TCP transport's
 * pipeline: a {@link UascClientMessageHandler} that hands its responses to the transport.
 */
class UascMessageListenerTest {

  private static final long CHANNEL_ID = 1;
  private static final long PREVIOUS_TOKEN_ID = 1;
  private static final long CURRENT_TOKEN_ID = 2;

  // A response decoded before its request's deadline answers the request, even when the deadline
  // passes while the listener is still looking at the response: the transport takes the request
  // before it calls the listener, so the timeout finds nothing left to fail.
  @Test
  void responseDecodedBeforeTheDeadlineAnswersItsRequestWhileTheListenerRunsPastIt()
      throws Exception {

    try (var fixture = new Fixture()) {
      CompletableFuture<UaResponseMessageType> future =
          fixture.transport.sendRequestMessage(read(60_000));
      long requestId = fixture.listener.written.get(0).requestId();

      // The transport logs and swallows what a listener throws, so record, and assert afterward.
      var pendingWhileRead = new AtomicBoolean();
      fixture.listener.whileReadingResponse =
          () -> {
            pendingWhileRead.set(!future.isDone());
            fixture.timer.expireAll();
          };
      fixture.receive(requestId, encode(readResponse()));

      assertTrue(pendingWhileRead.get(), "the deadline passes before the response completes");
      assertInstanceOf(ReadResponse.class, future.get(5, SECONDS));
      assertEquals(List.of(), fixture.listener.failed, "the request is not reported failed");
    }
  }

  // A response marks its request as answered before the transport's response methods run, so the
  // deadline can't fail a request whose response arrived in time. If an override of those methods
  // throws before the response completes the request, the deadline still fails it, as it would
  // without a listener, even when the deadline passed while the override ran.
  @Test
  void requestWhoseResponseDispatchThrowsStillTimesOut() throws Exception {
    try (var fixture = new Fixture()) {
      CompletableFuture<UaResponseMessageType> future =
          fixture.transport.sendRequestMessage(read(60_000));
      long requestId = fixture.listener.written.get(0).requestId();

      fixture.transport.beforeHandleResponse =
          () -> {
            fixture.timer.expireAll();
            throw new IllegalStateException("handleResponse override failed");
          };
      assertThrows(
          IllegalStateException.class, () -> fixture.receive(requestId, encode(readResponse())));

      assertTrue(future.isCompletedExceptionally(), "the request is not left pending");
      ExecutionException failure = assertThrows(ExecutionException.class, future::get);
      UaException timeout = assertInstanceOf(UaException.class, failure.getCause());
      assertEquals(StatusCodes.Bad_Timeout, timeout.getStatusCode().value());
    }
  }

  // Without a listener the last chunk used to complete the write even if an earlier chunk was
  // still pending. Its later failure could only reach the pipeline through exceptionCaught.
  @Test
  void withoutListenerTheWriteWaitsForEveryChunk() throws Exception {
    try (var fixture = Fixture.withoutListener()) {
      fixture.chunkHold.armed = true;
      ChannelFuture write = fixture.channel.writeAndFlush(new UascRequest(1, largeRead()));

      ChannelPromise firstChunk = fixture.chunkHold.held;
      assertNotNull(firstChunk);
      assertFalse(write.isDone(), "the first chunk is still pending");

      var failure = new IOException("first chunk not written");
      firstChunk.setFailure(failure);
      fixture.channel.runPendingTasks();

      assertSame(failure, write.cause());
      assertFalse(fixture.channel.isOpen(), "the partly written message closes the channel");
    }
  }

  // A failed final write used to wait for every earlier chunk. Without a timeout or a channel
  // close, a request could hang even though the transport already knew it had failed.
  @Test
  void finalChunkFailureDoesNotWaitForAnEarlierWrite() throws Exception {
    try (var fixture = Fixture.withoutListener()) {
      var failure = new IOException("final chunk not written");
      fixture.chunkHold.armed = true;
      fixture.chunkHold.finalFailure = failure;

      ChannelFuture write = fixture.channel.writeAndFlush(new UascRequest(1, largeRead()));
      fixture.channel.runPendingTasks();

      ChannelPromise firstChunk = fixture.chunkHold.held;
      assertNotNull(firstChunk);
      assertFalse(firstChunk.isDone());
      assertSame(failure, write.cause());

      firstChunk.setSuccess();
      assertSame(failure, write.cause());
    }
  }

  // An outbound handler can fail a chunk before writeAndFlush returns. If channelInactive gets
  // to the request first, the caller sees Bad_ConnectionClosed instead of the write failure.
  @Test
  void synchronousChunkFailureReachesTheCallerBeforeChannelCleanup() throws Exception {
    try (var fixture = new Fixture()) {
      var failure = new IOException("first chunk not written");
      fixture.chunkHold.armed = true;
      fixture.chunkHold.immediateFailure = failure;

      CompletableFuture<UaResponseMessageType> future =
          fixture.transport.sendRequestMessage(largeRead());
      fixture.channel.runPendingTasks();

      ExecutionException thrown =
          assertThrows(ExecutionException.class, () -> future.get(5, SECONDS));
      assertSame(failure, thrown.getCause());
      assertFalse(fixture.channel.isOpen());
      assertEquals(List.of(), fixture.listener.written);
      assertEquals(List.of(1L), fixture.listener.failedIds());
    }
  }

  // The transport reports a request written when its write promise succeeds, so the promise must
  // follow every chunk, not only the last: a handler nearer the socket can finish an earlier
  // chunk's write after the last one's. A failed earlier chunk fails the request, and still closes
  // the channel, as it does without a listener: the server has received part of a message.
  @Test
  void requestWhoseEarlierChunkFailsToWriteIsReportedFailedNotWritten() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.chunkHold.armed = true;

      CompletableFuture<UaResponseMessageType> future =
          fixture.transport.sendRequestMessage(largeRead());

      ChannelPromise firstChunk = fixture.chunkHold.held;
      assertNotNull(firstChunk, "the request is written in several chunks");
      assertEquals(List.of(), fixture.listener.written, "not written while a chunk is pending");

      firstChunk.setFailure(new IOException("first chunk not written"));
      fixture.channel.runPendingTasks();

      assertEquals(List.of(), fixture.listener.written, "the request is not reported written");
      assertEquals(List.of(1L), fixture.listener.failedIds(), "the request is reported failed");
      assertTrue(future.isCompletedExceptionally(), "the request fails");
      assertFalse(fixture.channel.isOpen(), "the partly written message closes the channel");
    }
  }

  // Without a listener, the message handler emits a ServiceFault as the failure of its request, as
  // it did before listeners existed, so code that reads the handler's UascResponses directly sees
  // no change. Only a listener needs the ServiceFault passed on as a response.
  @Test
  void withoutListenerServiceFaultIsEmittedAsFailure() throws Exception {
    try (var fixture = Fixture.withoutListener()) {
      fixture.receive(1, encode(serviceFault()));

      UascResponse response = fixture.channel.readInbound();
      assertTrue(response.isFailure(), "a ServiceFault fails its request");
      assertInstanceOf(UaServiceFaultException.class, response.getException());
    }
  }

  // A ServiceFault is reported once, as the response it is: the transport fails the request with a
  // UaServiceFaultException, and does not report that failure again. A response that can't be
  // decoded has nothing to report as read, so it is reported as a failure.
  @Test
  void serviceFaultIsReportedAsReadAndUndecodableResponseAsFailed() throws Exception {
    try (var fixture = new Fixture()) {
      CompletableFuture<UaResponseMessageType> faulted =
          fixture.transport.sendRequestMessage(read(0));
      CompletableFuture<UaResponseMessageType> undecodable =
          fixture.transport.sendRequestMessage(read(0));

      long faultedId = fixture.listener.written.get(0).requestId();
      long undecodableId = fixture.listener.written.get(1).requestId();

      fixture.receive(faultedId, encode(serviceFault()));
      fixture.receive(undecodableId, Arrays.copyOf(encode(readResponse()), 6));

      ExecutionException fault =
          assertThrows(ExecutionException.class, () -> faulted.get(5, SECONDS));
      assertInstanceOf(UaServiceFaultException.class, fault.getCause());
      assertThrows(ExecutionException.class, () -> undecodable.get(5, SECONDS));

      assertEquals(List.of(faultedId), fixture.listener.readIds(), "the ServiceFault is read");
      assertInstanceOf(ServiceFault.class, fixture.listener.read.get(0).message());
      assertEquals(
          List.of(undecodableId),
          fixture.listener.failedIds(),
          "only the undecodable response's request is reported failed");
    }
  }

  // A transport subclass that overrides handleResponse or handleReceiveFailure still sees every
  // response when a listener is installed: reporting a response must not take a path around them.
  @Test
  void responsesStillReachTheTransportsResponseMethods() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.transport.sendRequestMessage(read(0));
      fixture.transport.sendRequestMessage(read(0));

      fixture.receive(fixture.listener.written.get(0).requestId(), encode(readResponse()));
      fixture.receive(fixture.listener.written.get(1).requestId(), encode(serviceFault()));

      List<Object> handled = fixture.transport.handled;
      assertEquals(2, handled.size(), "each response reaches the transport's response methods");
      assertInstanceOf(ReadResponse.class, handled.get(0));
      assertInstanceOf(UaServiceFaultException.class, handled.get(1));
    }
  }

  // The TokenId comes from the response's chunk headers, not the channel's current token: after a
  // renewal the server may still answer with the previous token. The stats are read from the chunks
  // before the decoder takes them, so they cover every chunk of a multi-chunk response.
  @Test
  void multiChunkResponseIsReportedWithTheTokenInItsChunkHeaders() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.transport.sendRequestMessage(read(0));
      long requestId = fixture.listener.written.get(0).requestId();

      byte[] body = encode(readResponse());
      ByteBuf first = fixture.secureMessage('C', requestId, Arrays.copyOfRange(body, 0, 10));
      ByteBuf last =
          fixture.secureMessage('F', requestId, Arrays.copyOfRange(body, 10, body.length));
      long wireBytes = first.readableBytes() + last.readableBytes();

      fixture.channel.writeInbound(first);
      fixture.channel.writeInbound(last);

      MessageStats stats = fixture.listener.read.get(0).stats();
      assertEquals(CHANNEL_ID, stats.secureChannelId());
      assertEquals(PREVIOUS_TOKEN_ID, stats.tokenId());
      assertEquals(2, stats.chunkCount());
      assertEquals(wireBytes, stats.wireBytes());
      assertEquals(body.length, stats.bodyBytes());
    }
  }

  // A request its caller withdraws before it is written is never sent and has no one waiting on
  // it. It is not reported, even when its timeout fails it before the transport gets to drop it.
  @Test
  void withdrawnRequestThatTimesOutIsNotReportedFailed() throws Exception {
    try (var fixture = Fixture.waitingForChannel()) {
      CompletableFuture<UaResponseMessageType> withdrawn =
          fixture.transport.sendRequestMessage(read(60_000));
      fixture.transport.sendRequestMessage(read(60_000));

      withdrawn.cancel(false);
      fixture.timer.expireAll();

      assertEquals(List.of(2L), fixture.listener.failedIds(), "only the request still wanted");
    }
  }

  private static ReadRequest read(long timeoutHint) {
    return new ReadRequest(
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), null, uint(timeoutHint), null),
        0.0,
        TimestampsToReturn.Neither,
        null);
  }

  /** A Read whose AuditEntryId takes 20,000 bytes, so it is written in several 8 KiB chunks. */
  private static ReadRequest largeRead() {
    return new ReadRequest(
        new RequestHeader(
            NodeId.NULL_VALUE, DateTime.now(), uint(0), uint(0), "x".repeat(20_000), uint(0), null),
        0.0,
        TimestampsToReturn.Neither,
        null);
  }

  private static ReadResponse readResponse() {
    return new ReadResponse(
        new ResponseHeader(DateTime.now(), uint(0), StatusCode.GOOD, null, null, null), null, null);
  }

  private static ServiceFault serviceFault() {
    return new ServiceFault(
        new ResponseHeader(
            DateTime.now(),
            uint(0),
            new StatusCode(StatusCodes.Bad_ServiceUnsupported),
            null,
            null,
            null));
  }

  private static byte[] encode(UaResponseMessageType response) {
    ByteBuf buffer = Unpooled.buffer();
    try {
      new OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE)
          .setBuffer(buffer)
          .encodeMessage(null, response);
      byte[] bytes = new byte[buffer.readableBytes()];
      buffer.readBytes(bytes);
      return bytes;
    } finally {
      buffer.release();
    }
  }

  /** One report to the listener: a request written, a response read, or a request failed. */
  private record Report(long requestId, Object message, @Nullable MessageStats stats) {}

  private static final class RecordingListener implements UascMessageListener {

    final List<Report> written = new CopyOnWriteArrayList<>();
    final List<Report> read = new CopyOnWriteArrayList<>();
    final List<Report> failed = new CopyOnWriteArrayList<>();

    volatile Runnable whileReadingResponse = () -> {};

    @Override
    public void onRequestWritten(
        OpcClientTransport transport,
        long requestId,
        UaRequestMessageType request,
        MessageStats stats) {

      written.add(new Report(requestId, request, stats));
    }

    @Override
    public void onResponseRead(
        OpcClientTransport transport,
        long requestId,
        UaResponseMessageType response,
        MessageStats stats) {

      whileReadingResponse.run();
      read.add(new Report(requestId, response, stats));
    }

    @Override
    public void onRequestFailed(
        OpcClientTransport transport,
        long requestId,
        UaRequestMessageType request,
        Throwable failure) {

      failed.add(new Report(requestId, failure, null));
    }

    List<Long> readIds() {
      return read.stream().map(Report::requestId).toList();
    }

    List<Long> failedIds() {
      return failed.stream().map(Report::requestId).toList();
    }
  }

  /**
   * Sits between the message handler and the channel's head. Once armed, it takes the first chunk
   * written and keeps its write promise, as a handler that finishes writes out of order would, so a
   * test can complete that write after the chunks behind it. Set {@code immediateFailure} to fail
   * the first write before the handler returns instead.
   */
  private static final class ChunkHold extends ChannelOutboundHandlerAdapter {

    volatile boolean armed;
    volatile @Nullable ChannelPromise held;
    volatile @Nullable IOException immediateFailure;
    volatile @Nullable IOException finalFailure;

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
      if (armed && held == null) {
        ReferenceCountUtil.release(msg);
        held = promise;
        if (immediateFailure != null) {
          promise.setFailure(immediateFailure);
        }
      } else if (finalFailure != null
          && msg instanceof ByteBuf chunk
          && chunk.getByte(chunk.readerIndex() + 3) == 'F') {
        ReferenceCountUtil.release(msg);
        promise.setFailure(finalFailure);
      } else {
        ctx.write(msg, promise);
      }
    }
  }

  /**
   * A wheel timer that never runs on its own. A test expires its timeouts, which runs their tasks
   * as the wheel would at their deadline, even if the task's request was taken in the meantime.
   */
  private static final class ManualTimer extends HashedWheelTimer {

    private final List<Timeout> timeouts = new CopyOnWriteArrayList<>();

    @Override
    public Timeout newTimeout(TimerTask task, long delay, TimeUnit unit) {
      Timer timer = this;

      var timeout =
          new Timeout() {
            private volatile boolean cancelled;

            @Override
            public Timer timer() {
              return timer;
            }

            @Override
            public TimerTask task() {
              return task;
            }

            @Override
            public boolean isExpired() {
              return false;
            }

            @Override
            public boolean isCancelled() {
              return cancelled;
            }

            @Override
            public boolean cancel() {
              cancelled = true;
              return true;
            }
          };

      timeouts.add(timeout);
      return timeout;
    }

    void forgetAll() {
      timeouts.clear();
    }

    void expireAll() {
      for (Timeout timeout : timeouts) {
        try {
          timeout.task().run(timeout);
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      }
    }
  }

  /**
   * A client transport, with a direct executor, a {@link ManualTimer}, and a {@link
   * RecordingListener}, whose channel is an {@link EmbeddedChannel} with a {@link ChunkHold}, a
   * {@link UascClientMessageHandler}, and the {@link DelegatingUascResponseHandler} that hands
   * responses to the transport. The handler has an open SecureChannel that uses SecurityPolicy None
   * and has renewed its token once.
   */
  private static final class Fixture implements AutoCloseable {

    final RecordingListener listener = new RecordingListener();
    final ManualTimer timer = new ManualTimer();
    final ChunkHold chunkHold = new ChunkHold();
    final Transport transport;
    final EmbeddedChannel channel;

    private int sequenceNumber = 1;

    /** A fixture whose transport reports to its listener and has its channel. */
    Fixture() throws Exception {
      this(true, true);
    }

    /** A fixture whose transport reports to its listener and is still waiting for its channel. */
    static Fixture waitingForChannel() throws Exception {
      return new Fixture(true, false);
    }

    /**
     * A fixture whose transport has no listener, and whose pipeline ends at the message handler, so
     * a test reads the {@link UascResponse}s the handler emits.
     */
    static Fixture withoutListener() throws Exception {
      return new Fixture(false, true);
    }

    private Fixture(boolean listening, boolean channelReady) throws Exception {
      OpcTcpClientTransportConfigBuilder builder =
          OpcTcpClientTransportConfig.newBuilder()
              .setExecutor(MoreExecutors.newDirectExecutorService())
              .setWheelTimer(timer);

      if (listening) {
        builder.setMessageListener(listener);
      }

      OpcTcpClientTransportConfig config = builder.build();

      transport = new Transport(config);

      var handler =
          new UascClientMessageHandler(
              config,
              application(),
              new AtomicLong(1)::getAndIncrement,
              new CompletableFuture<>(),
              new ArrayList<>(),
              new ChannelParameters(65535, 65535, 8192, 0, 0, 65535, 8192, 0));

      channel =
          listening
              ? new EmbeddedChannel(
                  chunkHold, handler, new DelegatingUascResponseHandler(transport))
              : new EmbeddedChannel(chunkHold, handler);
      channel.runPendingTasks();

      // Discard the OpenSecureChannel request and its timeout, and install the SecureChannel the
      // request would have opened.
      channel.releaseOutbound();
      timer.forgetAll();

      var secureChannel = new ClientSecureChannel(SecurityPolicy.None, MessageSecurityMode.None);
      secureChannel.setChannelId(CHANNEL_ID);
      secureChannel.setChannelSecurity(
          new ChannelSecurity(null, token(CURRENT_TOKEN_ID), null, token(PREVIOUS_TOKEN_ID)));
      secureChannel.setChannel(channel);

      Field field = UascClientMessageHandler.class.getDeclaredField("secureChannel");
      field.setAccessible(true);
      field.set(handler, secureChannel);

      if (channelReady) {
        transport.channelReady.complete(channel);
      }
    }

    /** Receive {@code body} as a single-chunk response to {@code requestId}. */
    void receive(long requestId, byte[] body) {
      channel.writeInbound(secureMessage('F', requestId, body));
    }

    /**
     * A SecureMessage chunk on SecureChannel 1 and the previous token, as SecurityPolicy None
     * frames it, with the next sequence number.
     */
    ByteBuf secureMessage(char chunkType, long requestId, byte[] body) {
      ByteBuf chunk = Unpooled.buffer();
      chunk.writeBytes(new byte[] {'M', 'S', 'G', (byte) chunkType});
      chunk.writeIntLE(24 + body.length);
      chunk.writeIntLE((int) CHANNEL_ID).writeIntLE((int) PREVIOUS_TOKEN_ID);
      chunk.writeIntLE(sequenceNumber++).writeIntLE((int) requestId).writeBytes(body);
      return chunk;
    }

    @Override
    public void close() {
      Object outbound;
      while ((outbound = channel.readOutbound()) != null) {
        ReferenceCountUtil.release(outbound);
      }

      channel.finishAndReleaseAll();
      timer.stop();
    }

    private static ChannelSecurityToken token(long tokenId) {
      return new ChannelSecurityToken(
          uint(CHANNEL_ID), uint(tokenId), DateTime.now(), uint(3_600_000));
    }

    private static ClientApplicationContext application() {
      var endpoint =
          new EndpointDescription(
              "opc.tcp://localhost:0/test",
              new ApplicationDescription(
                  "urn:eclipse:milo:test",
                  "urn:eclipse:milo:test",
                  LocalizedText.english("test"),
                  ApplicationType.Client,
                  null,
                  null,
                  null),
              ByteString.NULL_VALUE,
              MessageSecurityMode.None,
              SecurityPolicy.None.getUri(),
              null,
              null,
              ubyte(0));

      return new ClientApplicationContext() {
        @Override
        public EndpointDescription getEndpoint() {
          return endpoint;
        }

        @Override
        public Optional<CertificateIdentity> getCertificateIdentity(SecurityPolicyProfile profile) {
          return Optional.empty();
        }

        @Override
        public CertificateValidator getCertificateValidator() {
          return new CertificateValidator.InsecureCertificateValidator();
        }

        @Override
        public EncodingContext getEncodingContext() {
          return DefaultEncodingContext.INSTANCE;
        }

        @Override
        public UInteger getRequestTimeout() {
          return uint(60_000);
        }
      };
    }
  }

  /**
   * A transport whose channel is the fixture's, and which records the responses and receive
   * failures passed to its response methods, as a subclass that observes them would.
   */
  private static final class Transport extends AbstractUascClientTransport {

    final CompletableFuture<Channel> channelReady = new CompletableFuture<>();
    final List<Object> handled = new CopyOnWriteArrayList<>();

    // Runs before the response completes its request, as an override's own work would.
    volatile Runnable beforeHandleResponse = () -> {};

    Transport(OpcClientTransportConfig config) {
      super(config);
    }

    @Override
    public void handleResponse(long requestId, UaResponseMessageType responseMessage) {
      handled.add(responseMessage);
      beforeHandleResponse.run();
      super.handleResponse(requestId, responseMessage);
    }

    @Override
    public void handleReceiveFailure(long requestId, UaException exception) {
      handled.add(exception);
      super.handleReceiveFailure(requestId, exception);
    }

    @Override
    protected CompletableFuture<Channel> getChannel() {
      return channelReady;
    }

    @Override
    public OpcClientTransportConfig getConfig() {
      return config;
    }

    @Override
    public CompletableFuture<Unit> connect(ClientApplicationContext context) {
      return CompletableFuture.completedFuture(Unit.VALUE);
    }

    @Override
    public CompletableFuture<Unit> disconnect() {
      return CompletableFuture.completedFuture(Unit.VALUE);
    }
  }
}
