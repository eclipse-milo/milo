# Wireshark key log

Use [Diagnostics and Wireshark](https://github.com/eclipse-milo/milo/wiki/Diagnostics-and-Wireshark) for Milo 1.2.0-SNAPSHOT capture setup, cleanup, and handling of sensitive key material. The executed capture procedure uses TShark 4.4.19 with Basic256Sha256 and SignAndEncrypt; other analyzer versions, policies, and capture workflows need their own validation.

<a id="table-of-contents"></a>
<a id="overview"></a>
<a id="usage"></a>
<a id="client"></a>
<a id="server"></a>
<a id="loading-in-wireshark"></a>
<a id="custom-listener"></a>

## Application guide

The Wiki covers [key-writer configuration and lifetime](https://github.com/eclipse-milo/milo/wiki/Diagnostics-and-Wireshark#opt-in-to-a-key-log), the tested [capture and inspection procedure](https://github.com/eclipse-milo/milo/wiki/Diagnostics-and-Wireshark#capture-and-inspect), and [capture resource handling](https://github.com/eclipse-milo/milo/wiki/Diagnostics-and-Wireshark#handle-capture-resources). It records the client/server scope, listener failure behavior, analyzer preferences, and limits of the executed capture evidence.

<a id="how-it-works"></a>
<a id="key-components"></a>

## Implementation

The SDK configurations pass the configured [SecurityKeysListener](../../opc-ua-stack/stack-core/src/main/java/org/eclipse/milo/opcua/stack/core/channel/SecurityKeysListener.java) through [ClientApplicationContext](../../opc-ua-stack/transport/src/main/java/org/eclipse/milo/opcua/stack/transport/client/ClientApplicationContext.java) or [ServerApplicationContext](../../opc-ua-stack/transport/src/main/java/org/eclipse/milo/opcua/stack/transport/server/ServerApplicationContext.java). The integration points are `installSecurityToken()` in [UascClientMessageHandler](../../opc-ua-stack/transport/src/main/java/org/eclipse/milo/opcua/stack/transport/client/uasc/UascClientMessageHandler.java) and `openSecureChannel()` in [UascServerAsymmetricHandler](../../opc-ua-stack/transport/src/main/java/org/eclipse/milo/opcua/stack/transport/server/uasc/UascServerAsymmetricHandler.java).

Both paths notify after symmetric key derivation and installation. No listener is called for a None-policy channel. Preserve the callback on initial token installation and renewal when changing these handlers; a valid Session alone does not prove that key export succeeded.

<a id="key-log-file-format"></a>
<a id="design-decisions"></a>
<a id="signing-keys-are-excluded-from-the-keyset"></a>

## Key-log representation

[WiresharkKeyLogWriter](../../opc-ua-stack/stack-core/src/main/java/org/eclipse/milo/opcua/stack/core/channel/WiresharkKeyLogWriter.java) writes one six-line entry per keyset, in the order it receives them. Each direction has an IV, encryption key, and decimal signature length; names carry the channel ID and token ID. IVs and keys use uppercase hexadecimal without separators. The writer appends and flushes each entry.

On a file system with POSIX permissions, the writer creates a new key file as `rw-------` in the same call that opens it, so the file is never readable by other users. An existing file keeps its mode. Other file systems, such as Windows, give a new file the default access controls of its parent directory.

[SecurityKeyset](../../opc-ua-stack/stack-core/src/main/java/org/eclipse/milo/opcua/stack/core/channel/SecurityKeyset.java) carries both directions' encryption material and the signature size, but excludes signing keys. The exact field names, order, and numeric formatting are pinned by the writer test linked below. Keep that format and the analyzer capture result separate: a passing format test does not establish dissector compatibility.

<a id="listener-is-invoked-synchronously-on-the-event-loop"></a>
<a id="securitykeyset-uses-defensive-copying-for-byte-arrays"></a>

## Threading and value ownership

Listener invocation is synchronous on the Netty event-loop thread, which other channels can share. Preserve prompt callback completion and thread safety across channels. A slow custom listener delays every channel on its event-loop thread, and a throwing one can fail channel opening or renewal. A custom listener owns any off-thread queue it uses and that queue's shutdown.

`WiresharkKeyLogWriter` does no file I/O and no logging in the callback, and it never holds its lock during either. It queues the keyset for one daemon writer thread, which writes and flushes entries in order and exits after 5 seconds idle. Every accepted keyset goes through that one queue, and a new writer thread starts only after the previous one has stopped taking from it, so no keyset can be written ahead of one queued earlier. The two threads can briefly overlap, but their writes cannot. The queue holds 1024 keysets. When it is full, the callback drops the keyset rather than wait, and only counts it. The writer thread logs a warning naming the first dropped keyset once it finishes the entry it is writing, and logs how many it dropped once it has written the backlog. Keep that policy: blocking, writing, or logging on the caller when the queue is full brings back the event-loop stall. `close()` stops accepting keysets, waits for queued ones, and closes the file. If the caller is interrupted, the writer thread still writes the queued keysets and then closes the file. The writer logs write and close failures instead of throwing. If an `Error` ends the writer thread, it gives up its role first, so `close()` still returns and closes the file.

The file is written through `Channels.newOutputStream`, which completes partial writes or throws. On Java 17, a writer from `Channels.newWriter` ignores the rest of a partial write, which silently truncates an entry, for example at a file-size limit.

`SecurityKeyset` copies byte arrays in its constructor and accessors. Preserve both copies so callers cannot mutate another listener's view or corrupt retained key material.

## Testing

[SecurityKeysetTest](../../opc-ua-stack/stack-core/src/test/java/org/eclipse/milo/opcua/stack/core/channel/SecurityKeysetTest.java) checks constructor and accessor copies and value round-tripping. [WiresharkKeyLogWriterTest](../../opc-ua-stack/stack-core/src/test/java/org/eclipse/milo/opcua/stack/core/channel/WiresharkKeyLogWriterTest.java) checks the exact six-line representation, append behavior, non-interleaved writes from concurrent threads, the owner-only mode of a new file on POSIX file systems, and that callers do not wait for a stalled file, even when the queue is full or the file is closing. It also checks that an interrupted `close()` still writes the queued keysets, that a repeated `close()` does not throw for an interrupted caller, that `close()` returns after an `Error` ends the writer thread, and that partial channel writes do not truncate an entry.

The Wiki records the TShark capture check and its tested scope. Follow the repository's [test invocation guidance](../../.claude/docs/running-tests.md) and [test quality guidelines](../../.claude/docs/test-documentation-and-quality-guidelines.md).
