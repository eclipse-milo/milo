/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.security;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.UnrecoverableKeyException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class KeyStoreCertificateStoreTest extends CertificateStoreTest {

  private final Path testPath = Files.createTempDirectory("KeyStoreCertificateStoreTest");
  private final Path keyStorePath = testPath.resolve("testKeyStore.pfx");

  KeyStoreCertificateStoreTest() throws IOException {}

  @AfterEach
  void deleteTestFiles() {
    try {
      Files.deleteIfExists(keyStorePath);
      Files.deleteIfExists(testPath);
    } catch (Exception ignored) {
      testPath.toFile().deleteOnExit();
      keyStorePath.toFile().deleteOnExit();
    }
  }

  @Override
  protected CertificateStore newCertificateStore() throws Exception {
    KeyStoreCertificateStore store = newKeyStoreCertificateStore("password"::toCharArray);

    store.initialize();

    return store;
  }

  /**
   * Opening a second store over the same file is the only way to tell that {@link
   * CertificateStore#set(NodeId, CertificateStore.Entry)} actually wrote anything; the assertions
   * inherited from {@link CertificateStoreTest} all pass against the in-memory KeyStore alone.
   */
  @Test
  void entriesAreWrittenToDisk() throws Exception {
    var certificateTypeId = new NodeId(2, "persisted");

    certificateStore.set(certificateTypeId, newEntry());

    assertNotNull(newCertificateStore().get(certificateTypeId));
  }

  @Test
  void failedWriteLeavesKeyStoreIntact() throws Exception {
    var certificateTypeId = new NodeId(2, "unwritable");
    var failWrite = new AtomicBoolean(false);

    KeyStoreCertificateStore store =
        newKeyStoreCertificateStore(
            () -> {
              if (failWrite.get()) {
                throw new IllegalStateException("KeyStore password unavailable");
              }
              return "password".toCharArray();
            });

    store.initialize();
    store.set(new NodeId(2, "survivor"), newEntry());

    failWrite.set(true);
    assertThrows(IllegalStateException.class, () -> store.set(certificateTypeId, newEntry()));
    failWrite.set(false);

    // The failed write must be rolled back in memory...
    assertFalse(store.contains(certificateTypeId));

    // ...must not have left a partially written temporary file behind...
    try (Stream<Path> files = Files.list(testPath)) {
      assertEquals(List.of(keyStorePath), files.toList());
    }

    // ...and must not have damaged what was already on disk.
    CertificateStore reopened = newCertificateStore();
    assertTrue(reopened.contains(new NodeId(2, "survivor")));
    assertFalse(reopened.contains(certificateTypeId));
  }

  /**
   * Reloading has to re-read the file: {@code loadEntries()} alone only re-queries the KeyStore
   * already held in memory, which cannot see anything another writer has done.
   */
  @Test
  void reloadPicksUpExternalChanges() throws Exception {
    var certificateTypeId = new NodeId(2, "external");

    KeyStoreCertificateStore store = newKeyStoreCertificateStore("password"::toCharArray);
    store.initialize();

    // A second store over the same file stands in for anything that rewrites the KeyStore
    // out from under this one.
    newCertificateStore().set(certificateTypeId, newEntry());
    assertFalse(store.contains(certificateTypeId));

    store.reload(keyStorePath);

    assertTrue(store.contains(certificateTypeId));
    assertNotNull(store.get(certificateTypeId));
  }

  // Application-owned entries may be committed after this store initializes. A later certificate
  // update must merge that completed write without needing the foreign entry's password.
  @Test
  void setPreservesCompletedExternalChanges() throws Exception {
    var certificateTypeId = new NodeId(2, "managed");
    CertificateStore.Entry externalEntry = newEntry();

    writeExternalEntry("application-pending", externalEntry, "external-password".toCharArray());

    certificateStore.set(certificateTypeId, newEntry());

    KeyStore persisted = loadKeyStore();
    assertTrue(persisted.isKeyEntry("managed"));
    assertNotNull(persisted.getKey("application-pending", "external-password".toCharArray()));
  }

  // An operator may delete the KeyStore file while the store is running. A write then has nothing
  // to merge and must recreate the file from memory rather than fail.
  @Test
  void setRecreatesDeletedKeyStoreFile() throws Exception {
    Files.delete(keyStorePath);

    certificateStore.set(new NodeId(2, "recreated"), newEntry());

    KeyStore persisted = loadKeyStore();
    assertTrue(persisted.isKeyEntry("test"));
    assertTrue(persisted.isKeyEntry("recreated"));
  }

  // A removal after external file deletion must update both the recreated file and the in-memory
  // cache, or subsequent reads keep returning the deleted certificate.
  @Test
  void removeRecreatesDeletedKeyStoreFileWithoutLeavingStaleCacheEntry() throws Exception {
    Files.delete(keyStorePath);

    assertNotNull(certificateStore.remove(new NodeId(2, "test")));

    assertFalse(certificateStore.contains(new NodeId(2, "test")));
    assertFalse(loadKeyStore().containsAlias("test"));
  }

  // Removal is also a whole-file rewrite, so it must preserve external entries committed before
  // the removal begins while deleting only its own target alias.
  @Test
  void removePreservesCompletedExternalChanges() throws Exception {
    CertificateStore.Entry externalEntry = newEntry();

    writeExternalEntry("application-pending", externalEntry, "external-password".toCharArray());

    assertNotNull(certificateStore.remove(new NodeId(2, "test")));

    KeyStore persisted = loadKeyStore();
    assertFalse(persisted.containsAlias("test"));
    assertNotNull(persisted.getKey("application-pending", "external-password".toCharArray()));
  }

  @Test
  void watchEventsResolveAgainstTheWatchedDirectory() {
    Path watchedDirectory = keyStorePath.getParent();

    // A directory watch reports the file name relative to the directory it was registered on,
    // not a path that can be resolved against the working directory.
    assertTrue(
        KeyStoreCertificateStore.isKeyStoreEvent(
            watchEvent(StandardWatchEventKinds.ENTRY_CREATE, keyStorePath.getFileName()),
            watchedDirectory,
            keyStorePath));

    assertFalse(
        KeyStoreCertificateStore.isKeyStoreEvent(
            watchEvent(StandardWatchEventKinds.ENTRY_MODIFY, Path.of(".keystore123.tmp")),
            watchedDirectory,
            keyStorePath));

    // Nothing is known about what was dropped, so an overflow has to be treated as a change.
    assertTrue(
        KeyStoreCertificateStore.isKeyStoreEvent(
            watchEvent(StandardWatchEventKinds.OVERFLOW, null), watchedDirectory, keyStorePath));
  }

  @Test
  void watchForChangesReloadsTheKeyStore() throws Exception {
    var certificateTypeId = new NodeId(2, "watched");

    KeyStoreCertificateStore store = newKeyStoreCertificateStore("password"::toCharArray, true);
    store.initialize();

    try {
      newCertificateStore().set(certificateTypeId, newEntry());

      // The KeyStore is replaced by a rename, which arrives as a creation rather than a
      // modification, and on platforms without a native watcher it arrives only when the polling
      // interval next elapses.
      assertTrue(
          awaitContains(store, certificateTypeId),
          "watchForChanges did not reload the KeyStore within the timeout");
    } finally {
      store.close();
    }
  }

  @Test
  void defaultAliasesPreserveRsaAndNameCurrentEccTypes() throws IOException {
    try (var store =
        new KeyStoreCertificateStore(
            new KeyStoreCertificateStore.Settings(
                keyStorePath, "password"::toCharArray, alias -> "password".toCharArray()))) {

      assertEquals(
          "server-rsa-sha256", store.getAlias(NodeIds.RsaSha256ApplicationCertificateType));
      assertEquals(
          "server-ecc-nistp256", store.getAlias(NodeIds.EccNistP256ApplicationCertificateType));
      assertEquals(
          "server-ecc-nistp384", store.getAlias(NodeIds.EccNistP384ApplicationCertificateType));
      assertEquals(
          "server-ecc-brainpoolp256r1",
          store.getAlias(NodeIds.EccBrainpoolP256r1ApplicationCertificateType));
      assertEquals(
          "server-ecc-brainpoolp384r1",
          store.getAlias(NodeIds.EccBrainpoolP384r1ApplicationCertificateType));
      assertEquals(
          "server-ecc-curve25519", store.getAlias(NodeIds.EccCurve25519ApplicationCertificateType));
      assertEquals(
          "server-ecc-curve448", store.getAlias(NodeIds.EccCurve448ApplicationCertificateType));
      assertEquals(
          new NodeId(2, "custom").toParseableString(), store.getAlias(new NodeId(2, "custom")));
    }
  }

  @Test
  void configuredAliasPrefixNamesStandardCertificateTypes() throws IOException {
    try (var store =
        new KeyStoreCertificateStore(
            new KeyStoreCertificateStore.Settings(
                keyStorePath,
                "password"::toCharArray,
                alias -> "password".toCharArray(),
                "client-"))) {

      assertEquals(
          "client-rsa-sha256", store.getAlias(NodeIds.RsaSha256ApplicationCertificateType));
      assertEquals(
          "client-ecc-nistp256", store.getAlias(NodeIds.EccNistP256ApplicationCertificateType));
      assertEquals(
          "client-ecc-nistp384", store.getAlias(NodeIds.EccNistP384ApplicationCertificateType));
      assertEquals(
          "client-ecc-brainpoolp256r1",
          store.getAlias(NodeIds.EccBrainpoolP256r1ApplicationCertificateType));
      assertEquals(
          "client-ecc-brainpoolp384r1",
          store.getAlias(NodeIds.EccBrainpoolP384r1ApplicationCertificateType));
      assertEquals(
          "client-ecc-curve25519", store.getAlias(NodeIds.EccCurve25519ApplicationCertificateType));
      assertEquals(
          "client-ecc-curve448", store.getAlias(NodeIds.EccCurve448ApplicationCertificateType));
      assertEquals(
          new NodeId(2, "custom").toParseableString(), store.getAlias(new NodeId(2, "custom")));
    }
  }

  @Test
  void initializeIgnoresUnmanagedPrivateKeyEntries() throws Exception {
    TestCertificateFactory factory = new TestCertificateFactory();
    KeyPair keyPair = factory.createRsaSha256KeyPair();
    X509Certificate[] certificateChain = factory.createRsaSha256CertificateChain(keyPair);
    KeyStore keyStore = KeyStore.getInstance("pkcs12");
    keyStore.load(null, "password".toCharArray());
    keyStore.setKeyEntry(
        "unmanaged", keyPair.getPrivate(), "other-password".toCharArray(), certificateChain);

    try (var outputStream = Files.newOutputStream(keyStorePath)) {
      keyStore.store(outputStream, "password".toCharArray());
    }

    var store =
        new KeyStoreCertificateStore(
            new KeyStoreCertificateStore.Settings(
                keyStorePath,
                "password"::toCharArray,
                alias ->
                    "unmanaged".equals(alias)
                        ? "wrong-password".toCharArray()
                        : "password".toCharArray()));

    assertDoesNotThrow(store::initialize);
    assertFalse(store.contains(NodeIds.RsaSha256ApplicationCertificateType));

    store.close();
  }

  @Test
  void initializeDoesNotRequestPasswordsForMissingPreloadedAliases() throws Exception {
    TestCertificateFactory factory = new TestCertificateFactory();
    KeyPair keyPair = factory.createRsaSha256KeyPair();
    X509Certificate[] certificateChain = factory.createRsaSha256CertificateChain(keyPair);
    KeyStore keyStore = KeyStore.getInstance("pkcs12");
    keyStore.load(null, "password".toCharArray());
    keyStore.setKeyEntry(
        "server-rsa-sha256", keyPair.getPrivate(), "password".toCharArray(), certificateChain);

    try (var outputStream = Files.newOutputStream(keyStorePath)) {
      keyStore.store(outputStream, "password".toCharArray());
    }

    var store =
        new KeyStoreCertificateStore(
            new KeyStoreCertificateStore.Settings(
                keyStorePath,
                "password"::toCharArray,
                alias -> {
                  if (!"server-rsa-sha256".equals(alias)) {
                    throw new AssertionError("unexpected password request for alias: " + alias);
                  }

                  return "password".toCharArray();
                }));

    assertDoesNotThrow(store::initialize);
    assertTrue(store.contains(NodeIds.RsaSha256ApplicationCertificateType));
    assertFalse(store.contains(NodeIds.EccNistP256ApplicationCertificateType));
    assertFalse(store.contains(NodeIds.EccNistP384ApplicationCertificateType));
    assertFalse(store.contains(NodeIds.EccBrainpoolP256r1ApplicationCertificateType));
    assertFalse(store.contains(NodeIds.EccBrainpoolP384r1ApplicationCertificateType));
    assertFalse(store.contains(NodeIds.EccCurve25519ApplicationCertificateType));
    assertFalse(store.contains(NodeIds.EccCurve448ApplicationCertificateType));

    store.close();
  }

  @Nested
  @Isolated("Captures System.err to verify warning logs")
  class UnreadableEntries {

    private static final NodeId RSA = NodeIds.RsaSha256ApplicationCertificateType;
    private static final NodeId ECC_P256 = NodeIds.EccNistP256ApplicationCertificateType;
    private static final NodeId ECC_P384 = NodeIds.EccNistP384ApplicationCertificateType;
    private static final char[] PASSWORD = "password".toCharArray();
    private static final char[] OTHER_PASSWORD = "other-password".toCharArray();
    private static final String CALLBACK_ERROR_MARKER = "CALLBACK_SECRET_MARKER_DO_NOT_LOG";

    // Regression for #2301: one unreadable standard entry (wrong entry password, a throwing
    // per-alias password function, or a null alias password) must not abort initialize() and
    // disable healthy identities. The automatic preload WARN must name the alias and type without
    // logging exception messages/stacks from password callbacks, while direct get() preserves the
    // original cause and names the alias, contains()/hasCertificate() still report present, and
    // provisioning leaves the unreadable entry untouched.
    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableEccEntryCases")
    void initializeSkipsUnreadableEntryAndKeepsHealthyEntries(
        String caseName,
        char[] eccEntryPassword,
        Function<String, char[]> aliasPasswords,
        Class<? extends Throwable> expectedCause)
        throws Exception {

      var factory = new TestCertificateFactory();
      KeyPair rsaKeyPair = factory.createRsaSha256KeyPair();
      CertificateStore.Entry eccEntry = newEccP256Entry();

      KeyStore keyStore = KeyStore.getInstance("pkcs12");
      keyStore.load(null, PASSWORD);
      keyStore.setKeyEntry(
          "server-rsa-sha256",
          rsaKeyPair.getPrivate(),
          PASSWORD,
          factory.createRsaSha256CertificateChain(rsaKeyPair));
      keyStore.setKeyEntry(
          "server-ecc-nistp256", eccEntry.privateKey, eccEntryPassword, eccEntry.certificateChain);
      try (var out = Files.newOutputStream(keyStorePath)) {
        keyStore.store(out, PASSWORD);
      }

      var store =
          new KeyStoreCertificateStore(
              new KeyStoreCertificateStore.Settings(keyStorePath, PASSWORD::clone, aliasPasswords));

      try {
        String logs = captureStderr(store::initialize);
        assertWarnLineContains(logs, "server-ecc-nistp256", ECC_P256);
        assertFalse(
            logs.contains(CALLBACK_ERROR_MARKER),
            "preload warning must not log password callback exception messages, got:\n" + logs);
        assertFalse(
            logs.contains("\tat "), "preload warning must not log stack traces, got:\n" + logs);

        // Both an RSA-only group and a multi-type group keep serving the healthy RSA identity.
        DefaultCertificateGroup rsaOnlyGroup = newGroup(store, List.of(RSA));
        assertEquals(List.of(RSA), groupTypes(rsaOnlyGroup));
        assertTrue(rsaOnlyGroup.getKeyPair(RSA).isPresent());

        DefaultCertificateGroup multiTypeGroup = newGroup(store, List.of(RSA, ECC_P256));
        assertEquals(List.of(RSA), groupTypes(multiTypeGroup));
        assertTrue(multiTypeGroup.getKeyPair(RSA).isPresent());
        assertTrue(multiTypeGroup.getKeyPair(ECC_P256).isEmpty());

        // Direct get() for the unreadable type must still fail, name the alias, and preserve the
        // original cause.
        KeyStoreException getError =
            assertThrows(KeyStoreException.class, () -> store.get(ECC_P256));
        assertTrue(
            getError.getMessage().contains("server-ecc-nistp256"),
            "get() error should name the unreadable alias: " + getError.getMessage());
        assertInstanceOf(expectedCause, getError.getCause());
        if (expectedCause == IllegalStateException.class) {
          assertTrue(
              getError.getCause().getMessage().contains(CALLBACK_ERROR_MARKER),
              "direct get() caller should still receive the original callback cause message");
        }

        // The unreadable entry still counts as present so provisioning never overwrites it.
        assertTrue(store.contains(ECC_P256));
        assertTrue(multiTypeGroup.hasCertificate(ECC_P256));
        assertEquals(List.of(), factory.createMissingCertificates(multiTypeGroup));
        assertNotNull(loadKeyStore().getKey("server-ecc-nistp256", eccEntryPassword));
      } finally {
        store.close();
      }
    }

    static Stream<Arguments> unreadableEccEntryCases() {
      return Stream.of(
          Arguments.of(
              "wrong entry password",
              OTHER_PASSWORD.clone(),
              (Function<String, char[]>) alias -> PASSWORD.clone(),
              UnrecoverableKeyException.class),
          Arguments.of(
              "password function throws for alias",
              PASSWORD.clone(),
              (Function<String, char[]>)
                  alias -> {
                    if ("server-ecc-nistp256".equals(alias)) {
                      throw new IllegalStateException(CALLBACK_ERROR_MARKER);
                    }
                    return PASSWORD.clone();
                  },
              IllegalStateException.class),
          Arguments.of(
              "password function returns null for alias",
              PASSWORD.clone(),
              (Function<String, char[]>)
                  alias -> "server-ecc-nistp256".equals(alias) ? null : PASSWORD.clone(),
              UnrecoverableKeyException.class));
    }

    // Regression for #2301: preload must continue past an unreadable first entry so later entries
    // in preload order are eagerly cached during initialize(), and provisioning a genuinely missing
    // type must preserve the unreadable entry's key material during the whole-file rewrite.
    @Test
    void initializeContinuesPastUnreadableFirstEntryAndProvisioningPreservesIt() throws Exception {
      var factory = new EccCapableTestCertificateFactory();
      KeyPair rsaKeyPair = factory.createRsaSha256KeyPair();
      CertificateStore.Entry eccP256Entry = newEccP256Entry();

      KeyStore keyStore = KeyStore.getInstance("pkcs12");
      keyStore.load(null, PASSWORD);
      keyStore.setKeyEntry(
          "server-rsa-sha256",
          rsaKeyPair.getPrivate(),
          OTHER_PASSWORD,
          factory.createRsaSha256CertificateChain(rsaKeyPair));
      keyStore.setKeyEntry(
          "server-ecc-nistp256", eccP256Entry.privateKey, PASSWORD, eccP256Entry.certificateChain);
      try (var out = Files.newOutputStream(keyStorePath)) {
        keyStore.store(out, PASSWORD);
      }

      var allowEccP256Password = new AtomicBoolean(true);
      Function<String, char[]> aliasPasswords =
          alias -> {
            if ("server-ecc-nistp256".equals(alias) && !allowEccP256Password.get()) {
              throw new AssertionError(
                  "server-ecc-nistp256 password requested after initialize() preload");
            }
            return PASSWORD.clone();
          };

      try (var store =
          new KeyStoreCertificateStore(
              new KeyStoreCertificateStore.Settings(
                  keyStorePath, PASSWORD::clone, aliasPasswords))) {

        String logs = captureStderr(store::initialize);
        // Disable the later healthy entry's password before the first lookup so succeeding proves
        // initialize() cached it rather than stopping early and falling back to lazy loading.
        allowEccP256Password.set(false);

        assertWarnLineContains(logs, "server-rsa-sha256", RSA);
        assertNotNull(store.get(ECC_P256));

        DefaultCertificateGroup group = newGroup(store, List.of(RSA, ECC_P256, ECC_P384));
        assertEquals(List.of(ECC_P256), groupTypes(group));
        assertTrue(group.hasCertificate(RSA));
        assertTrue(group.hasCertificate(ECC_P256));
        assertFalse(group.hasCertificate(ECC_P384));

        // Provisioning creates only the absent P-384 type (whose write clears the cache) and
        // leaves the unreadable RSA entry untouched on disk.
        allowEccP256Password.set(true);
        assertEquals(List.of(ECC_P384), factory.createMissingCertificates(group));
        assertEquals(List.of(ECC_P256, ECC_P384), groupTypes(group));

        KeyStore persisted = loadKeyStore();
        assertEquals(
            rsaKeyPair.getPrivate(),
            persisted.getKey("server-rsa-sha256", OTHER_PASSWORD),
            "unreadable RSA private key must survive provisioning of another type");
      }
    }

    // Regression for #2301: reloading a KeyStore that contains an unreadable entry must log a
    // per-entry WARN naming the alias and type, keep eagerly caching healthy entries after it,
    // avoid logging a whole-store reload failure, and match a fresh initialize() after a restart.
    @Test
    void reloadLogsUnreadableEntryByAliasAndMatchesFreshInitialize() throws Exception {
      var factory = new TestCertificateFactory();
      KeyPair rsaKeyPair = factory.createRsaSha256KeyPair();
      KeyStore initial = KeyStore.getInstance("pkcs12");
      initial.load(null, PASSWORD);
      initial.setKeyEntry(
          "server-rsa-sha256",
          rsaKeyPair.getPrivate(),
          PASSWORD,
          factory.createRsaSha256CertificateChain(rsaKeyPair));
      try (var out = Files.newOutputStream(keyStorePath)) {
        initial.store(out, PASSWORD);
      }

      var allowEccP384Password = new AtomicBoolean(true);
      var settings =
          new KeyStoreCertificateStore.Settings(
              keyStorePath,
              PASSWORD::clone,
              alias -> {
                if ("server-ecc-nistp384".equals(alias) && !allowEccP384Password.get()) {
                  throw new AssertionError("server-ecc-nistp384 password requested after preload");
                }
                return PASSWORD.clone();
              });

      try (var store = KeyStoreCertificateStore.createAndInitialize(settings)) {
        CertificateStore.Entry badEcc = newEccP256Entry();
        CertificateStore.Entry goodEcc384 = newEccP384Entry();

        KeyStore updated = loadKeyStore();
        updated.setKeyEntry(
            "server-ecc-nistp256", badEcc.privateKey, OTHER_PASSWORD, badEcc.certificateChain);
        updated.setKeyEntry(
            "server-ecc-nistp384", goodEcc384.privateKey, PASSWORD, goodEcc384.certificateChain);
        try (var out = Files.newOutputStream(keyStorePath)) {
          updated.store(out, PASSWORD);
        }

        String logs = captureStderr(() -> store.reload(keyStorePath));
        // Disable P-384's password before the first lookup so succeeding proves reload() continued
        // preloading past the unreadable P-256 entry.
        allowEccP384Password.set(false);

        assertWarnLineContains(logs, "server-ecc-nistp256", ECC_P256);
        assertFalse(
            logs.contains("Error reloading KeyStore"),
            "reload() must not report a whole-store reload error when the KeyStore loaded, got:\n"
                + logs);

        assertNotNull(store.get(ECC_P384));
        DefaultCertificateGroup reloadedGroup = newGroup(store, List.of(RSA, ECC_P256, ECC_P384));
        assertEquals(List.of(RSA, ECC_P384), groupTypes(reloadedGroup));
        assertTrue(reloadedGroup.hasCertificate(ECC_P256));

        // Restarting a fresh store over the same file must eagerly cache the exact same entries.
        allowEccP384Password.set(true);
        try (var restarted = new KeyStoreCertificateStore(settings)) {
          String restartLogs = captureStderr(restarted::initialize);
          allowEccP384Password.set(false);

          assertWarnLineContains(restartLogs, "server-ecc-nistp256", ECC_P256);
          assertNotNull(restarted.get(ECC_P384));
          DefaultCertificateGroup restartedGroup =
              newGroup(restarted, List.of(RSA, ECC_P256, ECC_P384));
          assertEquals(List.of(RSA, ECC_P384), groupTypes(restartedGroup));
          assertTrue(restartedGroup.hasCertificate(ECC_P256));
        }
      }
    }

    // Preload must resolve each alias once (inside get()), preserve dispatch to an overridden
    // get(), and omit throwable messages on the fallback warning branch too.
    @Test
    void preloadResolvesEachAliasOnceAndFallbackWarningOmitsExceptionMessage() throws Exception {
      var factory = new TestCertificateFactory();
      KeyPair rsaKeyPair = factory.createRsaSha256KeyPair();
      KeyStore keyStore = KeyStore.getInstance("pkcs12");
      keyStore.load(null, PASSWORD);
      keyStore.setKeyEntry(
          "server-rsa-sha256",
          rsaKeyPair.getPrivate(),
          OTHER_PASSWORD,
          factory.createRsaSha256CertificateChain(rsaKeyPair));
      try (var out = Files.newOutputStream(keyStorePath)) {
        keyStore.store(out, PASSWORD);
      }

      var rsaAliasLookups = new AtomicInteger(0);
      var overriddenGetDispatched = new AtomicBoolean(false);

      try (var store =
          new KeyStoreCertificateStore(
              new KeyStoreCertificateStore.Settings(
                  keyStorePath, PASSWORD::clone, alias -> PASSWORD.clone())) {

            @Override
            protected @Nullable String getAlias(NodeId certificateTypeId) {
              if (RSA.equals(certificateTypeId)) {
                return rsaAliasLookups.getAndIncrement() == 0
                    ? "server-rsa-sha256"
                    : "unexpected-second-alias";
              }
              return super.getAlias(certificateTypeId);
            }

            @Override
            public Entry get(NodeId certificateTypeId) throws Exception {
              if (ECC_P256.equals(certificateTypeId)) {
                overriddenGetDispatched.set(true);
                throw new IllegalStateException(CALLBACK_ERROR_MARKER);
              }
              return super.get(certificateTypeId);
            }
          }) {

        String logs = captureStderr(store::initialize);

        assertEquals(1, rsaAliasLookups.get(), "preload must resolve each alias only once");
        assertTrue(
            overriddenGetDispatched.get(),
            "preload must preserve dispatch to an overridden get(NodeId)");
        assertWarnLineContains(logs, "server-rsa-sha256", RSA);
        assertFalse(
            logs.contains("unexpected-second-alias"),
            "warning must name the alias that actually failed, got:\n" + logs);
        assertWarnLineContains(logs, IllegalStateException.class.getName(), ECC_P256);
        assertFalse(
            logs.contains(CALLBACK_ERROR_MARKER),
            "fallback preload warning must not log exception messages, got:\n" + logs);
        assertFalse(
            logs.contains("\tat "),
            "fallback preload warning must not log stack traces, got:\n" + logs);
      }
    }

    // Carrying the resolved alias on the failure itself keeps a nested loadEntries() invocation
    // from clearing the outer failure's alias diagnostic.
    @Test
    void nestedLoadEntriesPreservesOuterFailureAliasInWarning() throws Exception {
      var factory = new TestCertificateFactory();
      KeyPair rsaKeyPair = factory.createRsaSha256KeyPair();
      KeyStore keyStore = KeyStore.getInstance("pkcs12");
      keyStore.load(null, PASSWORD);
      keyStore.setKeyEntry(
          "server-rsa-sha256",
          rsaKeyPair.getPrivate(),
          OTHER_PASSWORD,
          factory.createRsaSha256CertificateChain(rsaKeyPair));
      try (var out = Files.newOutputStream(keyStorePath)) {
        keyStore.store(out, PASSWORD);
      }

      var nestedTriggered = new AtomicBoolean(false);

      try (var store =
          new KeyStoreCertificateStore(
              new KeyStoreCertificateStore.Settings(
                  keyStorePath, PASSWORD::clone, alias -> PASSWORD.clone())) {

            @Override
            public Entry get(NodeId certificateTypeId) throws Exception {
              try {
                return super.get(certificateTypeId);
              } catch (KeyStoreException e) {
                if (RSA.equals(certificateTypeId) && nestedTriggered.compareAndSet(false, true)) {
                  loadEntries();
                }
                throw e;
              }
            }
          }) {

        String logs = captureStderr(store::initialize);

        assertTrue(nestedTriggered.get(), "nested loadEntries() should have been triggered");
        long rsaWarnLines =
            logs.lines()
                .filter(
                    line ->
                        line.contains("WARN")
                            && line.contains("server-rsa-sha256")
                            && line.contains(RSA.toString())
                            && line.contains(UnrecoverableKeyException.class.getName()))
                .count();
        assertEquals(
            2,
            rsaWarnLines,
            "both nested and outer preload warnings should name the failing alias, type, and"
                + " cause class, got:\n"
                + logs);
        assertFalse(
            logs.contains("\tat "),
            "nested preload warnings must not log stack traces, got:\n" + logs);
      }
    }

    // Per-entry fault tolerance must not hide store-level failures: a wrong KeyStore password or a
    // corrupt file must still fail initialize() and leave the store uninitialized.
    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableKeyStoreFileCases")
    void initializeStillFailsOnWrongStorePasswordOrCorruptFile(
        String caseName, boolean corruptFile, char[] configuredStorePassword) throws Exception {

      if (corruptFile) {
        Files.write(keyStorePath, "not a pkcs12 keystore".getBytes(StandardCharsets.UTF_8));
      } else {
        var factory = new TestCertificateFactory();
        KeyPair rsaKeyPair = factory.createRsaSha256KeyPair();
        KeyStore keyStore = KeyStore.getInstance("pkcs12");
        keyStore.load(null, PASSWORD);
        keyStore.setKeyEntry(
            "server-rsa-sha256",
            rsaKeyPair.getPrivate(),
            PASSWORD,
            factory.createRsaSha256CertificateChain(rsaKeyPair));
        try (var out = Files.newOutputStream(keyStorePath)) {
          keyStore.store(out, PASSWORD);
        }
      }

      try (var store =
          new KeyStoreCertificateStore(
              new KeyStoreCertificateStore.Settings(
                  keyStorePath, configuredStorePassword::clone, alias -> PASSWORD.clone()))) {

        assertThrows(IOException.class, store::initialize);
        assertThrows(IllegalStateException.class, () -> store.contains(RSA));
      }
    }

    static Stream<Arguments> unreadableKeyStoreFileCases() {
      return Stream.of(
          Arguments.of("wrong KeyStore password", false, "wrong-store-password".toCharArray()),
          Arguments.of("corrupt KeyStore file", true, PASSWORD.clone()));
    }

    private static CertificateStore.Entry newEccP256Entry() throws Exception {
      KeyPair keyPair = SelfSignedCertificateGenerator.generateNistP256KeyPair();
      X509Certificate certificate =
          SelfSignedCertificateBuilder.forEccApplicationCertificate(keyPair)
              .setApplicationUri("urn:eclipse:milo:test")
              .addDnsName("localhost")
              .build();
      return new CertificateStore.Entry(keyPair.getPrivate(), new X509Certificate[] {certificate});
    }

    private static CertificateStore.Entry newEccP384Entry() throws Exception {
      KeyPair keyPair = SelfSignedCertificateGenerator.generateNistP384KeyPair();
      X509Certificate certificate =
          SelfSignedCertificateBuilder.forEccApplicationCertificate(keyPair)
              .setApplicationUri("urn:eclipse:milo:test")
              .addDnsName("localhost")
              .build();
      return new CertificateStore.Entry(keyPair.getPrivate(), new X509Certificate[] {certificate});
    }

    private static DefaultCertificateGroup newGroup(CertificateStore store, List<NodeId> types) {
      return new DefaultCertificateGroup(
          new MemoryTrustListManager(),
          store,
          new MemoryCertificateQuarantine(),
          new CertificateValidator.InsecureCertificateValidator(),
          types);
    }

    private static List<NodeId> groupTypes(CertificateGroup group) {
      return group.getCertificateEntries().stream()
          .map(CertificateGroup.Entry::certificateTypeId)
          .toList();
    }

    private static void assertWarnLineContains(
        String logs, String aliasOrToken, NodeId certificateTypeId) {

      boolean matched =
          logs.lines()
              .anyMatch(
                  line ->
                      line.contains("WARN")
                          && line.contains(aliasOrToken)
                          && line.contains(certificateTypeId.toString()));

      assertTrue(
          matched,
          "expected a WARN line naming '"
              + aliasOrToken
              + "' and certificateTypeId="
              + certificateTypeId
              + ", got:\n"
              + logs);
    }

    private static String captureStderr(ThrowingRunnable action) throws Exception {
      PrintStream originalErr = System.err;
      var capturedErr = new ByteArrayOutputStream();
      System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
      try {
        action.run();
      } finally {
        System.setErr(originalErr);
      }
      return capturedErr.toString(StandardCharsets.UTF_8);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
      void run() throws Exception;
    }

    private static final class EccCapableTestCertificateFactory extends TestCertificateFactory {
      @Override
      public KeyPair createKeyPair(NodeId nodeId) {
        try {
          if (ECC_P384.equals(nodeId)) {
            return createEccNistP384KeyPair();
          }
          return super.createKeyPair(nodeId);
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      }

      @Override
      public X509Certificate[] createCertificateChain(NodeId nodeId, KeyPair keyPair) {
        if (ECC_P384.equals(nodeId)) {
          try {
            X509Certificate certificate =
                SelfSignedCertificateBuilder.forEccApplicationCertificate(keyPair)
                    .setApplicationUri("urn:eclipse:milo:test")
                    .addDnsName("localhost")
                    .build();
            return new X509Certificate[] {certificate};
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        }
        return super.createCertificateChain(nodeId, keyPair);
      }
    }
  }

  private static boolean awaitContains(CertificateStore store, NodeId certificateTypeId)
      throws Exception {

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);

    while (System.nanoTime() < deadline) {
      if (store.contains(certificateTypeId)) {
        return true;
      }

      Thread.sleep(50);
    }

    return store.contains(certificateTypeId);
  }

  private static WatchEvent<?> watchEvent(WatchEvent.Kind<?> kind, @Nullable Object context) {
    @SuppressWarnings("unchecked")
    var typedKind = (WatchEvent.Kind<Object>) kind;

    return new WatchEvent<>() {
      @Override
      public WatchEvent.Kind<Object> kind() {
        return typedKind;
      }

      @Override
      public int count() {
        return 1;
      }

      @Override
      public @Nullable Object context() {
        return context;
      }
    };
  }

  private KeyStoreCertificateStore newKeyStoreCertificateStore(Supplier<char[]> keyStorePassword) {
    return newKeyStoreCertificateStore(keyStorePassword, false);
  }

  private KeyStoreCertificateStore newKeyStoreCertificateStore(
      Supplier<char[]> keyStorePassword, boolean watchForChanges) {

    return new KeyStoreCertificateStore(
        new KeyStoreCertificateStore.Settings(
            keyStorePath, keyStorePassword, alias -> "password".toCharArray(), watchForChanges)) {

      @Override
      protected @Nullable String getAlias(NodeId certificateTypeId) {
        return certificateTypeId.getIdentifier().toString();
      }
    };
  }

  private void writeExternalEntry(String alias, CertificateStore.Entry entry, char[] aliasPassword)
      throws Exception {

    KeyStore keyStore = loadKeyStore();
    keyStore.setKeyEntry(alias, entry.privateKey, aliasPassword, entry.certificateChain);

    try (var outputStream = Files.newOutputStream(keyStorePath)) {
      keyStore.store(outputStream, "password".toCharArray());
    }
  }

  private KeyStore loadKeyStore() throws Exception {
    KeyStore keyStore = KeyStore.getInstance("pkcs12");

    try (var inputStream = Files.newInputStream(keyStorePath)) {
      keyStore.load(inputStream, "password".toCharArray());
    }

    return keyStore;
  }

  private static CertificateStore.Entry newEntry() {
    var factory = new TestCertificateFactory();
    KeyPair keyPair = factory.createRsaSha256KeyPair();

    return new CertificateStore.Entry(
        keyPair.getPrivate(), factory.createRsaSha256CertificateChain(keyPair));
  }
}
