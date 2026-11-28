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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CoalescingFlushHandlerTest {

  @Test
  void rejectsNonPositiveThresholds() {
    assertThrows(IllegalArgumentException.class, () -> new CoalescingFlushHandler(0, 1024));
    assertThrows(IllegalArgumentException.class, () -> new CoalescingFlushHandler(16, 0));
  }

  @Test
  void coalescesWritesDuringReadAndFlushesOnReadComplete() {
    AtomicInteger flushCount = new AtomicInteger();
    var channel =
        new EmbeddedChannel(flushCounter(flushCount), new CoalescingFlushHandler(128, 32 * 1024));

    // Simulate a read batch producing 4 small writes + flushes.
    channel.pipeline().fireChannelRead("req1");
    for (int i = 0; i < 4; i++) {
      channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[32]));
    }
    assertEquals(0, flushCount.get(), "flushes during read should coalesce");
    assertNull(channel.readOutbound());

    channel.pipeline().fireChannelReadComplete();
    assertEquals(1, flushCount.get(), "readComplete must flush coalesced writes once");
    for (int i = 0; i < 4; i++) {
      ByteBuf out = channel.readOutbound();
      assertEquals(32, out.readableBytes());
      out.release();
    }

    channel.finishAndReleaseAll();
  }

  @Test
  void flushesImmediatelyWhenByteOrCountThresholdReached() {
    AtomicInteger flushCount = new AtomicInteger();
    var channel = new EmbeddedChannel(flushCounter(flushCount), new CoalescingFlushHandler(3, 128));

    // Byte threshold reached in a single write.
    channel.pipeline().fireChannelRead("req");
    channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[128]));
    assertEquals(1, flushCount.get());

    // Count threshold reached on 3rd small write.
    channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16]));
    channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16]));
    assertEquals(1, flushCount.get());
    channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16]));
    assertEquals(2, flushCount.get());

    channel.pipeline().fireChannelReadComplete();
    assertEquals(2, flushCount.get());

    channel.finishAndReleaseAll();
  }

  @Test
  void schedulesFlushOutsideReadAndCoalescesQueuedEventLoopWrites() {
    AtomicInteger flushCount = new AtomicInteger();
    var channel =
        new EmbeddedChannel(flushCounter(flushCount), new CoalescingFlushHandler(128, 32 * 1024));

    // Queue two writeAndFlush tasks on the EventLoop before draining tasks. The first schedules
    // flushTask at the tail of the EventLoop queue, so the second executes before flushTask and
    // both coalesce into a single flush.
    channel.eventLoop().execute(() -> channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16])));
    channel.eventLoop().execute(() -> channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16])));
    assertEquals(0, flushCount.get());

    channel.runPendingTasks();
    assertEquals(1, flushCount.get());

    ByteBuf first = channel.readOutbound();
    ByteBuf second = channel.readOutbound();
    assertEquals(16, first.readableBytes());
    assertEquals(16, second.readableBytes());
    first.release();
    second.release();

    channel.finishAndReleaseAll();
  }

  @Test
  void channelInactiveResetsStateCleanly() {
    AtomicInteger flushCount = new AtomicInteger();
    var channel =
        new EmbeddedChannel(flushCounter(flushCount), new CoalescingFlushHandler(128, 32 * 1024));

    channel.pipeline().fireChannelRead("req");
    channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16]));
    channel.pipeline().fireChannelInactive();
    channel.pipeline().fireChannelReadComplete();

    assertEquals(0, flushCount.get(), "channelInactive must clear pending flush state");
    channel.finishAndReleaseAll();
  }

  @Test
  void flushesPendingWritesOnHandlerRemoved() {
    AtomicInteger flushCount = new AtomicInteger();
    var handler = new CoalescingFlushHandler(128, 32 * 1024);
    var channel = new EmbeddedChannel(flushCounter(flushCount), handler);

    channel.pipeline().fireChannelRead("req");
    channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16]));
    assertEquals(0, flushCount.get());

    channel.pipeline().remove(handler);
    assertEquals(1, flushCount.get());

    ByteBuf out = channel.readOutbound();
    assertEquals(16, out.readableBytes());
    out.release();

    channel.finishAndReleaseAll();
  }

  @Test
  void flushesPendingWritesOnClose() {
    AtomicInteger flushCount = new AtomicInteger();
    var channel =
        new EmbeddedChannel(flushCounter(flushCount), new CoalescingFlushHandler(128, 32 * 1024));

    channel.pipeline().fireChannelRead("req");
    channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16]));
    assertEquals(0, flushCount.get());

    channel.close();
    assertEquals(1, flushCount.get(), "close must flush pending writes before closing");

    ByteBuf out = channel.readOutbound();
    assertEquals(16, out.readableBytes());
    out.release();

    channel.finishAndReleaseAll();
  }

  @Test
  void flushesPendingWritesOnDisconnect() {
    AtomicInteger flushCount = new AtomicInteger();
    var channel =
        new EmbeddedChannel(flushCounter(flushCount), new CoalescingFlushHandler(128, 32 * 1024));

    channel.pipeline().fireChannelRead("req");
    channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[16]));
    assertEquals(0, flushCount.get());

    channel.disconnect();
    assertEquals(1, flushCount.get(), "disconnect must flush pending writes");

    ByteBuf out = channel.readOutbound();
    assertEquals(16, out.readableBytes());
    out.release();

    channel.finishAndReleaseAll();
  }

  private static ChannelOutboundHandlerAdapter flushCounter(AtomicInteger counter) {
    return new ChannelOutboundHandlerAdapter() {
      @Override
      public void flush(ChannelHandlerContext ctx) {
        counter.incrementAndGet();
        ctx.flush();
      }
    };
  }
}
