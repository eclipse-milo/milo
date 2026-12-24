/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufHolder;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import java.util.concurrent.RejectedExecutionException;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Internal transport handler that coalesces small outbound flushes to reduce socket write syscalls
 * while flushing immediately once buffered bytes reach {@code flushThresholdBytes}.
 *
 * <p>Unlike Netty's count-only {@code FlushConsolidationHandler}, enforcing a byte threshold avoids
 * stalling large multi-chunk transfers behind queued writes while still batching bursts of small
 * service requests and responses into single gathering writes.
 */
@NullMarked
public final class CoalescingFlushHandler extends ChannelDuplexHandler {

  public static final int DEFAULT_MAX_PENDING_FLUSHES = 128;
  public static final long DEFAULT_FLUSH_THRESHOLD_BYTES = 32 * 1024;

  private final int maxPendingFlushes;
  private final long flushThresholdBytes;
  private final Runnable flushTask;

  private @Nullable ChannelHandlerContext ctx;
  private int pendingFlushes;
  private long pendingBytes;
  private boolean readInProgress;
  private boolean flushScheduled;

  public CoalescingFlushHandler() {
    this(DEFAULT_MAX_PENDING_FLUSHES, DEFAULT_FLUSH_THRESHOLD_BYTES);
  }

  public CoalescingFlushHandler(int maxPendingFlushes, long flushThresholdBytes) {
    if (maxPendingFlushes <= 0) {
      throw new IllegalArgumentException("maxPendingFlushes must be > 0: " + maxPendingFlushes);
    }
    if (flushThresholdBytes <= 0) {
      throw new IllegalArgumentException("flushThresholdBytes must be > 0: " + flushThresholdBytes);
    }
    this.maxPendingFlushes = maxPendingFlushes;
    this.flushThresholdBytes = flushThresholdBytes;
    this.flushTask = this::runScheduledFlush;
  }

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) {
    this.ctx = ctx;
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
    if (msg instanceof ByteBuf buf) {
      pendingBytes += buf.readableBytes();
    } else if (msg instanceof ByteBufHolder holder) {
      pendingBytes += holder.content().readableBytes();
    }
    ctx.write(msg, promise);
  }

  @Override
  public void flush(ChannelHandlerContext ctx) {
    if (pendingBytes >= flushThresholdBytes || ++pendingFlushes >= maxPendingFlushes) {
      flushNow(ctx);
    } else if (!readInProgress && !flushScheduled) {
      flushScheduled = true;
      try {
        ctx.executor().execute(flushTask);
      } catch (RejectedExecutionException e) {
        flushScheduled = false;
        flushNow(ctx);
      }
    }
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) {
    readInProgress = true;
    ctx.fireChannelRead(msg);
  }

  @Override
  public void channelReadComplete(ChannelHandlerContext ctx) {
    readInProgress = false;
    if (pendingFlushes > 0) {
      flushNow(ctx);
    }
    ctx.fireChannelReadComplete();
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) {
    readInProgress = false;
    flushScheduled = false;
    pendingFlushes = 0;
    pendingBytes = 0;
    ctx.fireChannelInactive();
  }

  @Override
  public void channelWritabilityChanged(ChannelHandlerContext ctx) {
    if (!ctx.channel().isWritable() && pendingFlushes > 0) {
      flushNow(ctx);
    }
    ctx.fireChannelWritabilityChanged();
  }

  @Override
  public void disconnect(ChannelHandlerContext ctx, ChannelPromise promise) {
    flushIfNeeded(ctx);
    ctx.disconnect(promise);
  }

  @Override
  public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
    flushIfNeeded(ctx);
    ctx.close(promise);
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    flushIfNeeded(ctx);
    ctx.fireExceptionCaught(cause);
  }

  @Override
  public void handlerRemoved(ChannelHandlerContext ctx) {
    flushIfNeeded(ctx);
    readInProgress = false;
    flushScheduled = false;
    this.ctx = null;
  }

  private void runScheduledFlush() {
    flushScheduled = false;
    ChannelHandlerContext currentCtx = this.ctx;
    if (currentCtx != null && !readInProgress && pendingFlushes > 0) {
      flushNow(currentCtx);
    }
  }

  private void flushIfNeeded(ChannelHandlerContext ctx) {
    if (pendingFlushes > 0) {
      flushNow(ctx);
    }
  }

  private void flushNow(ChannelHandlerContext ctx) {
    pendingFlushes = 0;
    pendingBytes = 0;
    ctx.flush();
  }
}
