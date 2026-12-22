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

import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import org.jspecify.annotations.NullMarked;

/**
 * Withholds every read from the socket while paused, whichever handler asks for it.
 *
 * <p>Turning off autoRead is not enough to pause a connection. Netty's decoders ask for another
 * read when the last one produced no message for the next handler, which is what an undecodable
 * request or an OpenSecureChannel request looks like to them. A client could keep sending those,
 * and have their answers queued, without ever reading.
 *
 * <p>Must be the first handler in the pipeline, because a read passes only the handlers before the
 * one that asked for it, and only used on the event loop.
 *
 * <p>Something else that turns autoRead off during a pause can't be told apart from the pause
 * itself, so {@link #resume} turns it back on.
 */
@NullMarked
final class PausableReadHandler extends ChannelOutboundHandlerAdapter {

  private boolean paused;
  private boolean autoReadDisabled;
  private boolean readWithheld;

  @Override
  public void read(ChannelHandlerContext ctx) throws Exception {
    if (paused) {
      readWithheld = true;
    } else {
      super.read(ctx);
    }
  }

  /** Withhold reads until {@link #resume}. Does nothing if already paused. */
  void pause(ChannelHandlerContext ctx) {
    if (paused) {
      return;
    }
    paused = true;

    // A customizer may have turned autoRead off already. Then it isn't this handler's to restore.
    ChannelConfig config = ctx.channel().config();
    if (config.isAutoRead()) {
      autoReadDisabled = true;
      config.setAutoRead(false);
    }
  }

  /**
   * Stop withholding reads, and read again if one was withheld or autoRead was on. Does nothing if
   * not paused.
   */
  void resume(ChannelHandlerContext ctx) {
    if (!paused) {
      return;
    }

    boolean restoreAutoRead = autoReadDisabled;
    boolean replayRead = readWithheld;
    paused = false;
    autoReadDisabled = false;
    readWithheld = false;

    // Turning autoRead on only reads if it was off. If something else has turned it on during the
    // pause, the read that caused was withheld and has to be replayed.
    ChannelConfig config = ctx.channel().config();
    if (restoreAutoRead && !config.isAutoRead()) {
      config.setAutoRead(true);
    } else if (replayRead) {
      ctx.channel().read();
    }
  }
}
