/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.channel;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link SecurityKeysListener} that writes keysets to a file in the Wireshark OPC UA key log
 * format.
 *
 * <p>With TShark 4.4.19, set {@code opcua.debug_file} ("OPCUA debug file") to this file and {@code
 * opcua.tcp.port} to the server listening port. Decode As alone does not configure the direction
 * used to select keys. Verify decrypted requests and responses for the chosen policy.
 *
 * <p>Keysets are written to the file by a background thread, so a slow file system does not delay
 * the channel that derived the keys or other channels sharing its event-loop thread. Up to 1024
 * keysets wait in a queue to be written. When the queue is full, new keysets are dropped and a
 * warning is logged; captures of the affected channels cannot be decrypted. Call {@link #close()}
 * after the channels have closed to wait until queued keysets are written.
 *
 * <p>On file systems that support POSIX permissions, a new key log file is created readable and
 * writable only by its owner ({@code rw-------}). An existing file keeps its permissions. On other
 * file systems, such as those on Windows, a new file gets the default access controls of its parent
 * directory.
 *
 * <p>This class is thread-safe. Keysets are written in the order they are received, each as six
 * consecutive lines.
 *
 * @see SecurityKeyset
 */
public class WiresharkKeyLogWriter implements SecurityKeysListener, Closeable {

  private static final int QUEUE_CAPACITY = 1024;

  private static final long IDLE_THREAD_TIMEOUT_SECONDS = 5L;

  private static final Logger logger = LoggerFactory.getLogger(WiresharkKeyLogWriter.class);

  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  private static final AtomicLong THREAD_NUMBER = new AtomicLong(0L);

  private final Object dropLock = new Object();

  // Guarded by dropLock.
  private long droppedKeysets = 0L;

  private final BufferedWriter writer;
  private final ThreadPoolExecutor executor;

  /**
   * Create a new writer that appends to {@code keyLogFile}.
   *
   * <p>The file is created if it does not exist. See the class documentation for the permissions a
   * new file gets.
   *
   * @param keyLogFile the path to the key log file.
   * @throws IOException if the file cannot be opened for writing.
   */
  public WiresharkKeyLogWriter(Path keyLogFile) throws IOException {
    this(openKeyLogFile(keyLogFile), QUEUE_CAPACITY);
  }

  WiresharkKeyLogWriter(BufferedWriter writer, int queueCapacity) {
    this.writer = writer;

    // A single thread keeps entries in order and whole. It exits while idle, so a writer that is
    // never closed does not hold a thread, and it is a daemon so it never keeps the JVM running.
    this.executor =
        new ThreadPoolExecutor(
            1,
            1,
            IDLE_THREAD_TIMEOUT_SECONDS,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(queueCapacity),
            WiresharkKeyLogWriter::newWriterThread) {

          @Override
          protected void terminated() {
            reportDroppedKeysets();
            closeFile();
          }
        };

    executor.allowCoreThreadTimeOut(true);
  }

  /**
   * Queue {@code keyset} to be written to the key log file, without waiting for file I/O.
   *
   * <p>The keyset is dropped if this writer is closed or its queue is full.
   *
   * @param keyset the derived keyset for the new security token.
   */
  @Override
  public void onSecurityKeysCreated(SecurityKeyset keyset) {
    try {
      executor.execute(() -> write(keyset));
    } catch (RejectedExecutionException e) {
      onRejected(keyset);
    }
  }

  /**
   * Stop accepting keysets, wait until queued keysets are written, and close the file.
   *
   * <p>Keysets received after this call are dropped without logging. Failures to write or close the
   * file are logged, not thrown. Calling this method again has no further effect.
   *
   * @throws InterruptedIOException if the calling thread is interrupted while waiting. The file is
   *     still closed once the queued keysets are written.
   */
  @Override
  public void close() throws IOException {
    executor.shutdown();

    try {
      executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();

      throw new InterruptedIOException("interrupted while writing queued keysets");
    }
  }

  private void write(SecurityKeyset keyset) {
    try {
      String suffix = keyset.channelId() + "_" + keyset.tokenId();

      writer.write(
          "client_iv_" + suffix + ": " + HEX.formatHex(keyset.clientInitializationVector()));
      writer.newLine();
      writer.write("client_key_" + suffix + ": " + HEX.formatHex(keyset.clientEncryptionKey()));
      writer.newLine();
      writer.write("client_siglen_" + suffix + ": " + keyset.signatureSize());
      writer.newLine();
      writer.write(
          "server_iv_" + suffix + ": " + HEX.formatHex(keyset.serverInitializationVector()));
      writer.newLine();
      writer.write("server_key_" + suffix + ": " + HEX.formatHex(keyset.serverEncryptionKey()));
      writer.newLine();
      writer.write("server_siglen_" + suffix + ": " + keyset.signatureSize());
      writer.newLine();
      writer.flush();
    } catch (IOException e) {
      logger.warn(
          "Failed to write key log entry for channel={}, token={}",
          keyset.channelId(),
          keyset.tokenId(),
          e);
    }

    if (executor.getQueue().isEmpty()) {
      reportDroppedKeysets();
    }
  }

  private void onRejected(SecurityKeyset keyset) {
    synchronized (dropLock) {
      // A keyset rejected because this writer is closed is dropped silently. Checking under the
      // lock ensures that every counted drop is reported, at the latest when the writer terminates.
      if (executor.isShutdown()) {
        return;
      }

      // Warn once when the writer falls behind, not for every keyset dropped until it catches up.
      if (droppedKeysets++ == 0L) {
        logger.warn(
            "Key log writer queue is full; dropping keysets until it catches up,"
                + " starting with channel={}, token={}",
            keyset.channelId(),
            keyset.tokenId());
      } else {
        logger.debug(
            "Dropped key log entry for channel={}, token={}", keyset.channelId(), keyset.tokenId());
      }
    }
  }

  private void reportDroppedKeysets() {
    synchronized (dropLock) {
      if (droppedKeysets > 0L) {
        logger.warn("Key log writer dropped {} keysets while its queue was full", droppedKeysets);

        droppedKeysets = 0L;
      }
    }
  }

  private void closeFile() {
    try {
      writer.close();
    } catch (IOException e) {
      logger.warn("Failed to close key log file", e);
    }
  }

  private static BufferedWriter openKeyLogFile(Path keyLogFile) throws IOException {
    Set<StandardOpenOption> options = Set.of(StandardOpenOption.CREATE, StandardOpenOption.APPEND);

    // Set the owner-only mode when the file is created, not afterward, so it is never readable by
    // others. The mode applies only if the file does not already exist.
    FileAttribute<?>[] attributes;
    if (keyLogFile.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      attributes =
          new FileAttribute<?>[] {
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
          };
    } else {
      attributes = new FileAttribute<?>[0];
    }

    SeekableByteChannel channel = Files.newByteChannel(keyLogFile, options, attributes);

    return new BufferedWriter(Channels.newWriter(channel, StandardCharsets.US_ASCII));
  }

  private static Thread newWriterThread(Runnable runnable) {
    var thread = new Thread(runnable, "milo-key-log-writer-" + THREAD_NUMBER.getAndIncrement());
    thread.setDaemon(true);
    return thread;
  }
}
