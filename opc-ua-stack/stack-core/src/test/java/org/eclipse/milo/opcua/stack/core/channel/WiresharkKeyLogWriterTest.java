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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class WiresharkKeyLogWriterTest {

  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  @TempDir Path tempDir;

  @Test
  void singleEntryFormat() throws IOException {
    Path keyLogFile = tempDir.resolve("keys.log");

    // Use values that exercise the Wireshark format: large channelId, AES-256 keys
    byte[] clientKey =
        hexToBytes("0102030405060708090A0B0C0D0E0F101112131415161718191A1B1C1D1E1F20");
    byte[] clientIv = hexToBytes("A1A2A3A4A5A6A7A8A9AAABACADAEAF10");
    byte[] serverKey =
        hexToBytes("2122232425262728292A2B2C2D2E2F303132333435363738393A3B3C3D3E3F40");
    byte[] serverIv = hexToBytes("B1B2B3B4B5B6B7B8B9BABBBCBDBEBF10");

    SecurityKeyset keyset =
        new SecurityKeyset(2265448448L, 1L, clientKey, clientIv, serverKey, serverIv, 32);

    var writer = new WiresharkKeyLogWriter(keyLogFile);
    writer.onSecurityKeysCreated(keyset);
    writer.close();

    List<String> lines = Files.readAllLines(keyLogFile);
    assertEquals(6, lines.size());

    String suffix = "2265448448_1";
    assertEquals("client_iv_" + suffix + ": " + HEX.formatHex(clientIv), lines.get(0));
    assertEquals("client_key_" + suffix + ": " + HEX.formatHex(clientKey), lines.get(1));
    assertEquals("client_siglen_" + suffix + ": 32", lines.get(2));
    assertEquals("server_iv_" + suffix + ": " + HEX.formatHex(serverIv), lines.get(3));
    assertEquals("server_key_" + suffix + ": " + HEX.formatHex(serverKey), lines.get(4));
    assertEquals("server_siglen_" + suffix + ": 32", lines.get(5));
  }

  // A new writer appends to an existing key log, so keys from an earlier run stay in the file.
  @Test
  void appendMode() throws IOException {
    Path keyLogFile = tempDir.resolve("keys.log");

    byte[] key = {0x01, 0x02};
    byte[] iv = {0x03, 0x04};

    SecurityKeyset keyset1 = new SecurityKeyset(100L, 1L, key, iv, key, iv, 20);
    SecurityKeyset keyset2 = new SecurityKeyset(100L, 2L, key, iv, key, iv, 20);

    var firstWriter = new WiresharkKeyLogWriter(keyLogFile);
    firstWriter.onSecurityKeysCreated(keyset1);
    firstWriter.close();

    var secondWriter = new WiresharkKeyLogWriter(keyLogFile);
    secondWriter.onSecurityKeysCreated(keyset2);
    secondWriter.close();

    List<String> lines = Files.readAllLines(keyLogFile);
    assertEquals(12, lines.size());

    // First entry uses token 1
    assertTrue(lines.get(0).contains("100_1"));
    // Second entry uses token 2
    assertTrue(lines.get(6).contains("100_2"));
  }

  @Test
  void threadSafetyConcurrentWrites() throws Exception {
    Path keyLogFile = tempDir.resolve("keys.log");

    int numThreads = 20;
    byte[] key = {0x0A, 0x0B, 0x0C, 0x0D};
    byte[] iv = {0x01, 0x02, 0x03, 0x04};

    var writer = new WiresharkKeyLogWriter(keyLogFile);
    ExecutorService executor = Executors.newFixedThreadPool(numThreads);
    var latch = new CountDownLatch(numThreads);

    List<SecurityKeyset> keysets = new ArrayList<>();
    for (int i = 0; i < numThreads; i++) {
      keysets.add(new SecurityKeyset(1L, i + 1L, key, iv, key, iv, 20));
    }

    for (SecurityKeyset keyset : keysets) {
      executor.submit(
          () -> {
            try {
              writer.onSecurityKeysCreated(keyset);
            } finally {
              latch.countDown();
            }
          });
    }

    latch.await();
    executor.shutdown();
    writer.close();

    List<String> lines = Files.readAllLines(keyLogFile);

    // Each keyset produces 6 lines
    assertEquals(numThreads * 6, lines.size());

    // Verify no interleaved lines: every 6th line should start a new entry
    for (int i = 0; i < lines.size(); i++) {
      int posInEntry = i % 6;
      switch (posInEntry) {
        case 0 -> assertTrue(lines.get(i).startsWith("client_iv_"));
        case 1 -> assertTrue(lines.get(i).startsWith("client_key_"));
        case 2 -> assertTrue(lines.get(i).startsWith("client_siglen_"));
        case 3 -> assertTrue(lines.get(i).startsWith("server_iv_"));
        case 4 -> assertTrue(lines.get(i).startsWith("server_key_"));
        case 5 -> assertTrue(lines.get(i).startsWith("server_siglen_"));
      }
    }
  }

  // Issue #2408: the key file was created with the mode the process umask allowed, usually
  // readable by other users on the host.
  @Test
  void newKeyLogFileIsReadableOnlyByOwner() throws IOException {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));

    Path keyLogFile = tempDir.resolve("keys.log");

    new WiresharkKeyLogWriter(keyLogFile).close();

    assertEquals(
        PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(keyLogFile));
  }

  // Issue #2408: keys were written and flushed on the caller's thread, which is the channel's
  // Netty event-loop thread, so a slow file stalled every channel sharing that thread. Callers
  // must not wait even when the queue is full; new keysets are dropped instead.
  @Test
  void stalledFileDoesNotBlockCallersAndFullQueueDropsNewKeysets() throws Exception {
    var file = StalledFile.stallingFlush();
    var writer = new WiresharkKeyLogWriter(file, 1);

    try {
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            // Token 1 stalls in the writer thread, token 2 fills the one-slot queue, and tokens 3
            // and 4 find it full.
            writer.onSecurityKeysCreated(keysetWithToken(1));
            file.stalled.await();

            for (long tokenId = 2; tokenId <= 4; tokenId++) {
              writer.onSecurityKeysCreated(keysetWithToken(tokenId));
            }
          },
          "a caller waited for the stalled file");
    } finally {
      file.released.countDown();
      writer.close();
    }

    assertEquals(List.of("client_iv_7_1: 0304", "client_iv_7_2: 0304"), file.entries());
  }

  // A channel can still renew its keys after the application calls close(). That late callback
  // must not wait while the file closes: it used to wait for a lock that was held for the whole
  // file close, which stalled the event loop when the close was slow.
  @Test
  void callbackAfterCloseDoesNotWaitForTheFileToClose() throws Exception {
    var file = StalledFile.stallingClose();
    var writer = new WiresharkKeyLogWriter(file, 1);
    ExecutorService closer = Executors.newSingleThreadExecutor();

    try {
      Future<?> closing =
          closer.submit(
              () -> {
                writer.close();
                return null;
              });
      assertTrue(file.stalled.await(5, TimeUnit.SECONDS), "close() did not reach the file");

      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> writer.onSecurityKeysCreated(keysetWithToken(1)),
          "the callback waited for the file to close");

      file.released.countDown();
      closing.get(5, TimeUnit.SECONDS);
    } finally {
      // Let a stalled close finish even when an assertion failed.
      file.released.countDown();
      closer.shutdownNow();
    }

    assertEquals(List.of(), file.entries());
  }

  // close() promises that an interrupted caller loses no accepted keysets: the writer thread still
  // writes them and then closes the file. Closing the file as soon as the wait is interrupted would
  // drop the keysets still queued.
  //
  // A repeated close() then has no further effect, even for an interrupted caller.
  // CountDownLatch.await() throws for an interrupted thread even when its count is zero.
  @Test
  void interruptedCloseStillWritesQueuedKeysetsAndClosesFile() throws Exception {
    var file = StalledFile.stallingFlush();
    var writer = new WiresharkKeyLogWriter(file, 2);

    try {
      writer.onSecurityKeysCreated(keysetWithToken(1));
      writer.onSecurityKeysCreated(keysetWithToken(2));
      assertTrue(file.stalled.await(5, TimeUnit.SECONDS), "the writer thread did not stall");

      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedIOException.class, writer::close);
            assertTrue(Thread.interrupted(), "close() did not restore the interrupt flag");
          },
          "close() did not return when interrupted");
    } finally {
      file.released.countDown();
    }

    assertTrue(file.closed.await(5, TimeUnit.SECONDS), "the file was not closed");
    assertEquals(List.of("client_iv_7_1: 0304", "client_iv_7_2: 0304"), file.entries());

    // The file signals from inside close(). The writer only signals completion after it returns.
    assertTimeoutPreemptively(Duration.ofSeconds(5), writer::close, "the writer did not finish");

    Thread.currentThread().interrupt();
    try {
      writer.close();
    } finally {
      assertTrue(Thread.interrupted(), "close() cleared the interrupt flag");
    }
  }

  // An Error that ends the writer thread must not leave close() waiting forever for that thread
  // to close the file.
  @Test
  void closeReturnsAfterAnErrorEndsTheWriterThread() throws Exception {
    var file = new FailingFile();
    var writer = new WiresharkKeyLogWriter(file, 1);

    writer.onSecurityKeysCreated(keysetWithToken(1));
    assertTrue(file.failed.await(5, TimeUnit.SECONDS), "the writer thread did not write");

    assertTimeoutPreemptively(
        Duration.ofSeconds(5), writer::close, "close() waited for the ended writer thread");
  }

  // On Java 17, a writer from Channels.newWriter ignores the rest of a partial channel write, so an
  // entry written near a file-size limit was cut short with no error. Every byte must reach the
  // channel, or the write must fail.
  @Test
  void keyLogWriterCompletesPartialChannelWrites() throws IOException {
    var file = new ByteArrayOutputStream();

    // Accept at most 8 bytes per write, as a file system can near a file-size limit.
    WritableByteChannel channel =
        new WritableByteChannel() {
          @Override
          public int write(ByteBuffer source) {
            int length = Math.min(source.remaining(), 8);
            for (int i = 0; i < length; i++) {
              file.write(source.get());
            }
            return length;
          }

          @Override
          public boolean isOpen() {
            return true;
          }

          @Override
          public void close() {}
        };

    try (BufferedWriter writer = WiresharkKeyLogWriter.newKeyLogWriter(channel)) {
      writer.write("client_iv_7_1: 0304");
      writer.newLine();
    }

    assertEquals(
        "client_iv_7_1: 0304" + System.lineSeparator(), file.toString(StandardCharsets.US_ASCII));
  }

  private static SecurityKeyset keysetWithToken(long tokenId) {
    byte[] key = {0x01, 0x02};
    byte[] iv = {0x03, 0x04};

    return new SecurityKeyset(7L, tokenId, key, iv, key, iv, 20);
  }

  private static byte[] hexToBytes(String hex) {
    return HexFormat.of().parseHex(hex);
  }

  /** A key log file whose flush() throws an {@link Error}. */
  private static class FailingFile extends BufferedWriter {

    final CountDownLatch failed = new CountDownLatch(1);

    private FailingFile() {
      super(new StringWriter());
    }

    @Override
    public void flush() {
      failed.countDown();

      throw new ExpectedError();
    }
  }

  /**
   * The {@link Error} a {@link FailingFile} throws; its stack trace in the test output is expected.
   */
  private static class ExpectedError extends Error {}

  /** A key log file that stalls in flush() or in close() until the test releases it. */
  private static class StalledFile extends BufferedWriter {

    final CountDownLatch stalled = new CountDownLatch(1);
    final CountDownLatch released = new CountDownLatch(1);
    final CountDownLatch closed = new CountDownLatch(1);

    private final StringWriter content;
    private final boolean stallInClose;

    private StalledFile(StringWriter content, boolean stallInClose) {
      super(content);

      this.content = content;
      this.stallInClose = stallInClose;
    }

    static StalledFile stallingFlush() {
      return new StalledFile(new StringWriter(), false);
    }

    static StalledFile stallingClose() {
      return new StalledFile(new StringWriter(), true);
    }

    @Override
    public void flush() throws IOException {
      if (!stallInClose) {
        stall();
      }
      super.flush();
    }

    @Override
    public void close() throws IOException {
      if (stallInClose) {
        stall();
      }
      super.close();
      closed.countDown();
    }

    /** The first line of each entry written so far. */
    List<String> entries() {
      return content.toString().lines().filter(line -> line.startsWith("client_iv_")).toList();
    }

    private void stall() throws InterruptedIOException {
      stalled.countDown();
      try {
        released.await();
      } catch (InterruptedException e) {
        throw new InterruptedIOException();
      }
    }
  }
}
