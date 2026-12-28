/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.ServerTable;
import org.eclipse.milo.opcua.stack.core.util.Namespaces;
import org.junit.jupiter.api.Test;

class OpcUaClientUriTableUpdateTest {

  // Reproduces #2529: servers that leave empty or null slots in Server_NamespaceArray caused
  // UriArray.add() to deduplicate repeated blank entries and shift every subsequent namespace to a
  // lower index, leaving higher indices unregistered.
  @Test
  void updateNamespaceTablePreservesIndicesAcrossEmptyAndNullEntries() {
    String[] serverNamespaceArray =
        new String[] {
          Namespaces.OPC_UA,
          "urn:IndraControl:OpcUa-Server",
          "http://www.boschrexroth.com/IndraLogic",
          "",
          "http://opcfoundation.org/UA/DI/",
          "http://PLCopen.org/OpcUa/IEC61131-3/",
          "http://sercos.org/UA/",
          "http://boschrexroth.com/OpcUa/Sercos/Objects/",
          null,
          "http://boschrexroth.com/OpcUa/Device/Types/",
          "http://boschrexroth.com/OpcUa/Device/Objects/",
          "",
          "",
          null,
          "",
          "http://boschrexroth.com/OpcUa/DiagnosisLogbook/Types/",
          "http://boschrexroth.com/OpcUa/DiagnosisLogbook/Objects/",
          "",
          "http://boschrexroth.com/OpcUa/System/Objects/",
          "",
          "",
          "",
          "",
          "",
          "",
          "http://boschrexroth.com/OpcUa/Filesystem/Types/",
          "http://boschrexroth.com/OpcUa/Filesystem/Objects/",
          "http://boschrexroth.com/OpcUa/CNC/Objects/",
          "http://boschrexroth.com/OpcUa/CNC/Types/",
          "http://boschrexroth.com/OpcUa/CNC/Motion/Types/",
          "http://boschrexroth.com/OpcUa/CNC/Encoding/Types/"
        };

    var namespaceTable = new NamespaceTable();
    OpcUaClient.updateNamespaceTable(namespaceTable, serverNamespaceArray);

    assertEquals(Namespaces.OPC_UA, namespaceTable.get(0));
    assertNull(namespaceTable.get(3), "empty slot at index 3 must stay unassigned");
    assertEquals("http://opcfoundation.org/UA/DI/", namespaceTable.get(4));
    assertNull(namespaceTable.get(8), "null slot at index 8 must stay unassigned");
    assertEquals("http://boschrexroth.com/OpcUa/Device/Types/", namespaceTable.get(9));
    assertEquals("http://boschrexroth.com/OpcUa/CNC/Motion/Types/", namespaceTable.get(29));
    assertEquals("http://boschrexroth.com/OpcUa/CNC/Encoding/Types/", namespaceTable.get(30));
    assertEquals(
        ushort(29), namespaceTable.getIndex("http://boschrexroth.com/OpcUa/CNC/Motion/Types/"));

    String[] snapshot = namespaceTable.toArray();
    assertEquals(serverNamespaceArray.length, snapshot.length);
    assertEquals("http://boschrexroth.com/OpcUa/CNC/Motion/Types/", snapshot[29]);
    assertNull(snapshot[3]);
    assertNull(snapshot[8]);
  }

  // A server that repeats a non-empty URI must not fail BiMap insertion or shift the indices of
  // namespaces that appear after the duplicate entry.
  @Test
  void updateNamespaceTableIgnoresDuplicateNonEmptyUrisWithoutShiftingSubsequentIndices() {
    var namespaceTable = new NamespaceTable();
    OpcUaClient.updateNamespaceTable(
        namespaceTable,
        new String[] {Namespaces.OPC_UA, "urn:server", "urn:dup", "urn:dup", "urn:after"});

    assertEquals("urn:dup", namespaceTable.get(2));
    assertEquals(ushort(2), namespaceTable.getIndex("urn:dup"));
    assertNull(namespaceTable.get(3), "duplicate URI slot must stay unassigned");
    assertEquals("urn:after", namespaceTable.get(4));
    assertEquals(ushort(4), namespaceTable.getIndex("urn:after"));
    assertArrayEquals(
        new String[] {Namespaces.OPC_UA, "urn:server", "urn:dup", null, "urn:after"},
        namespaceTable.toArray());
  }

  // Server_ServerArray is indexed the same way as Server_NamespaceArray; empty, null, or duplicate
  // slots must not shift subsequent server indices.
  @Test
  void updateServerTablePreservesIndicesAcrossEmptyNullAndDuplicateEntries() {
    var serverTable = new ServerTable();
    OpcUaClient.updateServerTable(
        serverTable, new String[] {"urn:local", "", null, "urn:remote", "urn:remote", "urn:after"});

    assertEquals("urn:local", serverTable.get(0));
    assertNull(serverTable.get(1));
    assertNull(serverTable.get(2));
    assertEquals("urn:remote", serverTable.get(3));
    assertEquals(uint(3), serverTable.getIndex("urn:remote"));
    assertNull(serverTable.get(4));
    assertEquals("urn:after", serverTable.get(5));
    assertEquals(uint(5), serverTable.getIndex("urn:after"));
    assertArrayEquals(
        new String[] {"urn:local", null, null, "urn:remote", null, "urn:after"},
        serverTable.toArray());
  }
}
