/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.events.conversions;

import static org.eclipse.milo.opcua.sdk.server.events.conversions.BooleanConversions.booleanToString;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

public class BooleanConversionsTest {

  // OPC UA Part 4 Table 123: Boolean converts to "1"/"0", not Java's "true"/"false".
  @Test
  public void testBooleanToString() {
    assertEquals("1", booleanToString(true));
    assertEquals("0", booleanToString(false));
  }
}
