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
import java.io.OutputStreamWriter;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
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
 * keysets wait in a queue to be written. When the queue is full, new keysets are dropped, and
 * captures of the affected channels cannot be decrypted. The background thread logs the drops: a
 * warning that names the first dropped keyset once it finishes the entry it is writing, and the
 * number dropped once it has written the backlog. Call {@link #close()} after the channels have
 * closed to wait until queued keysets are written.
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

  private static final long IDLE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5L);

  private static final Logger logger = LoggerFactory.getLogger(WiresharkKeyLogWriter.class);

  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  private static final AtomicLong THREAD_NUMBER = new AtomicLong(0L);

  // Held only to read or update the state below, never during file I/O or logging, so a caller
  // never waits for either.
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition keysetQueuedOrClosed = lock.newCondition();

  // Guarded by lock. Every accepted keyset goes through this queue, and at most one writer thread
  // takes from it, so keysets are written in the order they were accepted.
  private final ArrayDeque<SecurityKeyset> queue = new ArrayDeque<>();
  private boolean writerThreadRunning = false;
  private boolean closed = false;

  // Guarded by lock. Keysets dropped since the queue was last empty, and the first of them until
  // the writer thread has warned about it.
  private long droppedKeysets = 0L;
  private @Nullable SecurityKeyset firstDroppedKeyset = null;

  private final CountDownLatch fileClosed = new CountDownLatch(1);

  // Used by one thread at a time: the writer thread, or the thread calling close() when no writer
  // thread is running. The lock hands it from one to the next.
  private final BufferedWriter writer;
  private final int queueCapacity;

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
    this.queueCapacity = queueCapacity;
  }

  /**
   * Queue {@code keyset} to be written to the key log file, without waiting for file I/O or
   * logging.
   *
   * <p>The keyset is dropped if this writer is closed or its queue is full.
   *
   * @param keyset the derived keyset for the new security token.
   */
  @Override
  public void onSecurityKeysCreated(SecurityKeyset keyset) {
    lock.lock();
    try {
      if (closed) {
        return;
      }

      if (queue.size() >= queueCapacity) {
        if (droppedKeysets++ == 0L) {
          firstDroppedKeyset = keyset;
        }
        return;
      }

      // Start the thread before queueing the keyset, so a failed start leaves no keyset waiting
      // for a thread that does not exist.
      if (!writerThreadRunning) {
        newWriterThread().start();
        writerThreadRunning = true;
      }

      queue.add(keyset);
      keysetQueuedOrClosed.signal();
    } finally {
      lock.unlock();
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
    boolean closeFileNow = false;

    lock.lock();
    try {
      if (!closed) {
        closed = true;

        // A running writer thread closes the file once it has written the queue.
        closeFileNow = !writerThreadRunning;
        keysetQueuedOrClosed.signal();
      }
    } finally {
      lock.unlock();
    }

    if (closeFileNow) {
      closeFile();
      return;
    }

    // CountDownLatch.await() throws for an interrupted thread even when the count is zero, so a
    // repeated close() returns before waiting.
    if (fileClosed.getCount() == 0L) {
      return;
    }

    try {
      fileClosed.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();

      throw new InterruptedIOException("interrupted while writing queued keysets");
    }
  }

  private void writeQueuedKeysets() {
    while (true) {
      SecurityKeyset keyset = takeKeyset();
      if (keyset == null) {
        return;
      }

      try {
        write(keyset);
        reportDroppedKeysets();
      } catch (RuntimeException e) {
        // Only logging throws here, for example from a failing logging backend, so the failure
        // is not logged. Keep writing: close() waits for this thread to close the file.
      } catch (Error e) {
        stopWriting();

        throw e;
      }
    }
  }

  /**
   * Give up the writer role after an {@link Error} ends the writer thread, so the next accepted
   * keyset starts a new writer thread and {@link #close()} does not wait forever. If this writer is
   * already closed, close the file now. A keyset still queued when the file closes is not written.
   */
  private void stopWriting() {
    boolean closeFile;

    lock.lock();
    try {
      writerThreadRunning = false;
      closeFile = closed;
    } finally {
      lock.unlock();
    }

    if (closeFile) {
      closeFile();
    }
  }

  /**
   * Take the next queued keyset, waiting while the queue is empty, or return {@code null} when the
   * writer thread should exit: after the idle timeout, or once this writer is closed and the queue
   * is empty. In the second case, close the file before returning.
   */
  private @Nullable SecurityKeyset takeKeyset() {
    boolean closeFile;

    lock.lock();
    try {
      long idleNanos = IDLE_TIMEOUT_NANOS;
      while (queue.isEmpty() && !closed && idleNanos > 0L) {
        try {
          idleNanos = keysetQueuedOrClosed.awaitNanos(idleNanos);
        } catch (InterruptedException e) {
          // Nothing else interrupts this thread; end the idle wait.
          idleNanos = 0L;
        }
      }

      if (!queue.isEmpty()) {
        return queue.remove();
      }

      // Exit while holding the lock, so the next accepted keyset starts a new writer thread
      // instead of waiting for this one.
      writerThreadRunning = false;
      closeFile = closed;
    } finally {
      lock.unlock();
    }

    if (closeFile) {
      closeFile();
    }

    return null;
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
    } catch (IOException | RuntimeException e) {
      // Keep the writer thread alive: close() waits for it to write the queue and close the file.
      logger.warn(
          "Failed to write key log entry for channel={}, token={}",
          keyset.channelId(),
          keyset.tokenId(),
          e);
    }
  }

  private void reportDroppedKeysets() {
    SecurityKeyset firstDropped;
    long dropped = 0L;

    lock.lock();
    try {
      firstDropped = firstDroppedKeyset;
      firstDroppedKeyset = null;

      // Keysets are dropped only while the queue is full, so an empty queue ends the overflow.
      if (queue.isEmpty()) {
        dropped = droppedKeysets;
        droppedKeysets = 0L;
      }
    } finally {
      lock.unlock();
    }

    if (firstDropped != null) {
      logger.warn(
          "Key log writer queue is full; dropping keysets until it catches up,"
              + " starting with channel={}, token={}",
          firstDropped.channelId(),
          firstDropped.tokenId());
    }

    if (dropped > 0L) {
      logger.warn("Key log writer dropped {} keysets while its queue was full", dropped);
    }
  }

  private void closeFile() {
    try {
      writer.close();
    } catch (IOException e) {
      logger.warn("Failed to close key log file", e);
    } finally {
      fileClosed.countDown();
    }
  }

  private Thread newWriterThread() {
    // Created under the lock, so it inherits no thread-locals: copying them can run application
    // code, InheritableThreadLocal.childValue(), on the event-loop thread.
    var thread =
        new Thread(
            null,
            this::writeQueuedKeysets,
            "milo-key-log-writer-" + THREAD_NUMBER.getAndIncrement(),
            0L,
            false);

    // A writer that is never closed must not keep the JVM running.
    thread.setDaemon(true);

    return thread;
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

    return newKeyLogWriter(Files.newByteChannel(keyLogFile, options, attributes));
  }

  static BufferedWriter newKeyLogWriter(WritableByteChannel channel) {
    // Channels.newOutputStream writes every byte or throws. On Java 17, Channels.newWriter ignores
    // the rest of a partial write, which silently truncates an entry, for example at a file-size
    // limit.
    return new BufferedWriter(
        new OutputStreamWriter(Channels.newOutputStream(channel), StandardCharsets.US_ASCII));
  }
}
