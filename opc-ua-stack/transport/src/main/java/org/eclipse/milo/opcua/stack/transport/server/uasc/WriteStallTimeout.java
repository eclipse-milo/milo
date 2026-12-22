/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.uasc;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.util.ReferenceCountUtil;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Closes a connection whose socket accepts no data at all for {@link #TIMEOUT_SECONDS}.
 *
 * <p>Any progress, even part of a chunk, starts a new interval, so a slow client is never closed
 * for being slow. Because progress is only checked at the end of an interval, a connection closes
 * between one and two intervals after its last progress.
 *
 * <p>Instances belong to one channel and must only be used on its event loop.
 */
@NullMarked
final class WriteStallTimeout {

  static final long TIMEOUT_SECONDS = 30;

  private static final Logger LOGGER = LoggerFactory.getLogger(WriteStallTimeout.class);

  private @Nullable ScheduledFuture<?> check;

  private @Nullable Object currentChunk;
  private long pendingBytes;
  private long currentProgress;

  /** Start watching for a stall. Does nothing if already started. */
  void start(ChannelHandlerContext ctx) {
    ChannelOutboundBuffer buffer = ctx.channel().unsafe().outboundBuffer();

    if (check == null && buffer != null) {
      schedule(ctx, buffer);
    }
  }

  /** Stop watching for a stall. */
  void stop() {
    ReferenceCountUtil.release(currentChunk);
    currentChunk = null;

    if (check != null) {
      check.cancel(false);
      check = null;
    }
  }

  private void schedule(ChannelHandlerContext ctx, ChannelOutboundBuffer buffer) {
    // No single value shows every kind of progress. The pending byte count only drops when a whole
    // chunk has been written, and it can return to the same value if as much is queued meanwhile,
    // because this can start partway through writing a response. By then a different chunk is being
    // written. Within one chunk, only the progress changes.
    //
    // Retaining the chunk keeps Netty from recycling it. A later chunk could otherwise be the same
    // object.
    currentChunk = ReferenceCountUtil.retain(buffer.current());
    pendingBytes = buffer.totalPendingWriteBytes();
    currentProgress = buffer.currentProgress();

    check = ctx.executor().schedule(() -> check(ctx), TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  private void check(ChannelHandlerContext ctx) {
    // The buffer is null once the channel has closed. An empty buffer isn't stalled: another
    // handler, such as Netty's traffic shaping, can make the channel unwritable while it holds data
    // back itself.
    ChannelOutboundBuffer buffer = ctx.channel().unsafe().outboundBuffer();
    boolean stalled =
        buffer != null
            && !buffer.isEmpty()
            && buffer.current() == currentChunk
            && buffer.totalPendingWriteBytes() == pendingBytes
            && buffer.currentProgress() == currentProgress;

    stop();

    if (stalled) {
      LOGGER.warn(
          "[remote={}] closing connection: client accepted no data for {} seconds",
          ctx.channel().remoteAddress(),
          TIMEOUT_SECONDS);

      // An Error message could not be delivered: it would wait behind the stalled data.
      ctx.close();
    } else if (buffer != null) {
      schedule(ctx, buffer);
    }
  }
}
