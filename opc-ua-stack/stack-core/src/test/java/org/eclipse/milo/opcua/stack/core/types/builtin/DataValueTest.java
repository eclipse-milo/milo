/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.types.builtin;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.junit.jupiter.api.Test;

class DataValueTest {

  private static final Variant VALUE = new Variant(42);
  private static final DateTime SOURCE_TIME = new DateTime(1_000L);
  private static final DateTime SERVER_TIME = new DateTime(2_000L);
  private static final DateTime NEW_TIME = new DateTime(3_000L);
  private static final UShort SOURCE_PICOS = ushort(11);
  private static final UShort SERVER_PICOS = ushort(22);

  private static final DataValue ORIGINAL =
      new DataValue(VALUE, StatusCode.GOOD, SOURCE_TIME, SOURCE_PICOS, SERVER_TIME, SERVER_PICOS);

  // A MonitoredItem changes the status of a queued value to set its Overflow bit. That used to
  // drop the picoseconds of both timestamps from the value the client received.
  @Test
  void replacingTheStatusKeepsThePicosecondsOfBothTimestamps() {
    StatusCode overflow = StatusCode.GOOD.withOverflow();

    assertEquals(
        new DataValue(VALUE, overflow, SOURCE_TIME, SOURCE_PICOS, SERVER_TIME, SERVER_PICOS),
        ORIGINAL.withStatus(overflow));
  }

  // Part 4 §7.11.1: the picoseconds are added to the timestamp they come with, so those of the
  // replaced timestamp must not carry over to the new one. The other timestamp has not changed and
  // keeps its own, which used to be dropped too.
  @Test
  void replacingATimestampClearsOnlyItsOwnPicoseconds() {
    assertEquals(
        new DataValue(VALUE, StatusCode.GOOD, NEW_TIME, null, SERVER_TIME, SERVER_PICOS),
        ORIGINAL.withSourceTime(NEW_TIME));

    assertEquals(
        new DataValue(VALUE, StatusCode.GOOD, SOURCE_TIME, SOURCE_PICOS, NEW_TIME, null),
        ORIGINAL.withServerTime(NEW_TIME));
  }
}
