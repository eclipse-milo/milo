/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import java.nio.file.ClosedWatchServiceException;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs a callback when the directory its {@link WatchKey} was registered for may have changed.
 *
 * <p>A key that becomes invalid, for example because its directory was deleted, is no longer
 * watched. The runner returns once no key is valid, the {@link WatchService} is closed, or its
 * thread is interrupted.
 */
public class WatchKeyRunner implements Runnable {

  private final Logger logger = LoggerFactory.getLogger(getClass());

  private final WatchService watchService;
  private final Map<WatchKey, Runnable> watchKeys;

  public WatchKeyRunner(WatchService watchService, Map<WatchKey, Runnable> watchKeys) {
    this.watchService = watchService;
    this.watchKeys = watchKeys;
  }

  @Override
  public void run() {
    while (!Thread.currentThread().isInterrupted()) {
      try {
        WatchKey key = watchService.take();
        Runnable callback = watchKeys.get(key);

        // OVERFLOW counts too: it says that events were lost, so something may have changed.
        if (callback != null && !key.pollEvents().isEmpty()) {
          callback.run();
        }

        if (!key.reset()) {
          logger.warn("{} can no longer be watched for changes", key.watchable());

          if (watchKeys.keySet().stream().noneMatch(WatchKey::isValid)) {
            break;
          }
        }
      } catch (ClosedWatchServiceException e) {
        logger.info("Watcher got closed");
        return;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        logger.info("Watcher interrupted");
        return;
      }
    }
  }
}
