/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.events.operators;

import org.eclipse.milo.opcua.sdk.server.events.FilterContext;
import org.eclipse.milo.opcua.sdk.server.events.OperatorContext;
import org.eclipse.milo.opcua.sdk.server.events.ValidationException;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.FilterOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.LiteralOperand;
import org.jspecify.annotations.Nullable;

public interface Operator<T> {

  void validate(FilterContext context, FilterOperand[] operands) throws ValidationException;

  /**
   * Validate a literal operand when the filter is validated, before any Event is evaluated.
   *
   * @param index the position of {@code literal} among the operands of this operator.
   * @param literal the operand to validate.
   * @return the status of the operand in the filter result: Good, unless this operator refuses the
   *     literal.
   */
  default StatusCode validateLiteral(int index, LiteralOperand literal) {
    return StatusCode.GOOD;
  }

  @Nullable T apply(OperatorContext context, BaseEventTypeNode eventNode, FilterOperand[] operands)
      throws UaException;
}
