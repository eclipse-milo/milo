/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.events.internal;

import java.util.Set;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;

/**
 * The fields an Event can't be sent without. They can hold neither a StatusCode in place of their
 * value nor a null value (OPC 10000-4 §7.22.3).
 */
public final class RequiredEventFields {

  private static final Set<QualifiedName> BROWSE_NAMES =
      Set.of(
          new QualifiedName(0, "EventId"),
          new QualifiedName(0, "EventType"),
          new QualifiedName(0, "ReceiveTime"));

  private RequiredEventFields() {}

  /** Whether {@code selectClause} selects the value of one of these fields. */
  public static boolean isSelectedBy(SimpleAttributeOperand selectClause) {
    QualifiedName[] browsePath = selectClause.getBrowsePath();

    return AttributeId.Value.uid().equals(selectClause.getAttributeId())
        && browsePath != null
        && browsePath.length == 1
        && BROWSE_NAMES.contains(browsePath[0]);
  }
}
