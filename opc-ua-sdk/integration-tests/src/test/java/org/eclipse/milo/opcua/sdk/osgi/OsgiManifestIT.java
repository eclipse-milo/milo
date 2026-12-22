/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.osgi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Checks the packaged Milo bundles on the test class path.
 *
 * <p>These checks read the packaged jars, so they run as failsafe integration tests after the
 * reactor packages the dependencies. When the dependencies resolve to class directories instead,
 * the tests are skipped.
 */
class OsgiManifestIT {

  private static List<MiloBundle> bundles;

  static synchronized List<MiloBundle> bundles() throws IOException {
    if (bundles == null) {
      bundles = findMiloBundles();
    }
    assumeFalse(bundles.isEmpty(), "packaged Milo bundles are not on the class path");
    return bundles;
  }

  // Milo embedded a relocated copy of Guava until 1.3, and its manifests were wrong more than once
  // (issues #1688 and #2030). A dependency that brings Guava back would bring that back too.
  @ParameterizedTest
  @MethodSource("bundles")
  void doesNotUseGuava(MiloBundle bundle) {
    assertEquals(Set.of(), bundle.classesThatUseGuava(), bundle.symbolicName() + " uses Guava");

    List<String> guavaImports =
        bundle.importedPackages().stream().filter(p -> p.contains("com.google.common")).toList();
    assertEquals(List.of(), guavaImports, bundle.symbolicName() + " imports Guava");
  }

  // An application without milo-bouncycastle has no Bouncy Castle bundles. A mandatory import would
  // keep milo-stack-core, and with it every other Milo bundle, from resolving.
  @Test
  void stackCoreResolvesWithoutBouncyCastle() throws IOException {
    MiloBundle stackCore =
        bundles().stream()
            .filter(b -> b.symbolicName().equals("org.eclipse.milo.stack-core"))
            .findFirst()
            .orElseThrow();

    List<String> bouncyCastleImports =
        stackCore.importedPackages().stream()
            .filter(p -> p.startsWith("org.bouncycastle."))
            .toList();

    assertFalse(bouncyCastleImports.isEmpty(), "expected imports of Bouncy Castle packages");
    assertTrue(
        stackCore.optionalImportedPackages().containsAll(bouncyCastleImports),
        "not all optional: " + bouncyCastleImports);
  }

  private static List<MiloBundle> findMiloBundles() throws IOException {
    var found = new ArrayList<MiloBundle>();

    ClassLoader classLoader = OsgiManifestIT.class.getClassLoader();
    for (URL url : Collections.list(classLoader.getResources(JarFile.MANIFEST_NAME))) {
      if (!"jar".equals(url.getProtocol())) {
        continue;
      }
      var connection = (JarURLConnection) url.openConnection();
      connection.setUseCaches(false);
      try (JarFile jar = connection.getJarFile()) {
        Manifest manifest = jar.getManifest();
        String symbolicName =
            manifest == null ? null : manifest.getMainAttributes().getValue("Bundle-SymbolicName");
        if (symbolicName != null && symbolicName.startsWith("org.eclipse.milo.")) {
          found.add(MiloBundle.read(symbolicName, jar, manifest));
        }
      }
    }

    return found;
  }

  record MiloBundle(
      String symbolicName,
      Set<String> importedPackages,
      Set<String> optionalImportedPackages,
      Set<String> classesThatUseGuava) {

    static MiloBundle read(String symbolicName, JarFile jar, Manifest manifest) {
      var classesThatUseGuava = new TreeSet<String>();

      for (JarEntry entry : Collections.list(jar.entries())) {
        if (!entry.getName().endsWith(".class")) {
          continue;
        }

        // Class names in the constant pool are ASCII, so a Latin-1 view of the bytes finds them.
        String bytes = new String(readAllBytes(jar, entry), StandardCharsets.ISO_8859_1);
        if (bytes.contains("com/google/common/")) {
          classesThatUseGuava.add(entry.getName());
        }
      }

      List<String> imports = clauses(manifest.getMainAttributes().getValue("Import-Package"));
      List<String> optionalImports =
          imports.stream().filter(clause -> clause.contains(";resolution:=optional")).toList();

      return new MiloBundle(
          symbolicName, packageNames(imports), packageNames(optionalImports), classesThatUseGuava);
    }

    @Override
    public String toString() {
      return symbolicName;
    }

    private static byte[] readAllBytes(JarFile jar, JarEntry entry) {
      try (InputStream in = jar.getInputStream(entry)) {
        return in.readAllBytes();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    /**
     * Splits an Import-Package header into its clauses, which are separated by commas outside
     * quoted values.
     */
    private static List<String> clauses(String header) {
      var clauses = new ArrayList<String>();
      if (header == null) {
        return clauses;
      }

      var clause = new StringBuilder();
      boolean quoted = false;
      for (char c : (header + ",").toCharArray()) {
        if (c == '"') {
          quoted = !quoted;
        }
        if (c == ',' && !quoted) {
          clauses.add(clause.toString());
          clause.setLength(0);
        } else {
          clause.append(c);
        }
      }

      return clauses;
    }

    /**
     * Returns the package names in {@code clauses}. Within a clause, they come before the first
     * attribute or directive, separated by semicolons.
     */
    private static Set<String> packageNames(List<String> clauses) {
      var names = new TreeSet<String>();

      for (String clause : clauses) {
        for (String part : clause.split(";")) {
          if (part.contains("=")) {
            break;
          }
          names.add(part.trim());
        }
      }

      return names;
    }
  }
}
