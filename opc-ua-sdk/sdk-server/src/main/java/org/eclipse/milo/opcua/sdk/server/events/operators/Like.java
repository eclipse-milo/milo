/*
 * Copyright (c) 2026 the Eclipse Milo Authors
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
import org.eclipse.milo.opcua.sdk.server.events.conversions.ImplicitConversions;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.util.LikeMatcher;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.FilterOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.LiteralOperand;
import org.jspecify.annotations.Nullable;

/**
 * The {@code Like} operator (Part 4 §7.7.3): whether a String matches a pattern.
 *
 * <p>A match runs on the thread that fires the Event, so its cost is limited. A pattern can have up
 * to {@value #MAX_PATTERN_LENGTH} characters. A longer literal pattern is refused with {@code
 * Bad_FilterOperandInvalid} when the filter is validated. If a longer pattern turns up only when an
 * Event is evaluated, or if the value and the pattern together need too much work to match, the
 * result is null, as for a null operand.
 */
public class Like implements Operator<Boolean> {

  /** The length of the longest pattern, the same as the default for FindAlias. */
  private static final int MAX_PATTERN_LENGTH = 512;

  /**
   * The number of steps the elements of a where clause share evenly, as {@link
   * LikeMatcher#matchesWithin} counts them; a few milliseconds of work. Searching a text for a word
   * takes about one step per character, so a where clause of ten elements can search a text of
   * 100,000 characters. The costliest pattern of {@value #MAX_PATTERN_LENGTH} characters uses up
   * all the steps with a value of about 1950 characters.
   */
  private static final long MAX_WHERE_CLAUSE_STEPS = 1_000_000;

  /** The number of steps one match can take in any where clause, however many elements it has. */
  private static final long MIN_MATCH_STEPS = 10_000;

  private final LikeMatcher matcher = new LikeMatcher();

  Like() {}

  @Override
  public void validate(FilterContext context, FilterOperand[] operands) throws ValidationException {
    OperatorUtil.validateMinOperandCount(operands, 2);
  }

  @Override
  public StatusCode validateLiteral(int index, LiteralOperand literal) {
    if (index == 1) {
      String pattern = asString(literal.getValue().value());

      if (pattern != null && pattern.length() > MAX_PATTERN_LENGTH) {
        return new StatusCode(StatusCodes.Bad_FilterOperandInvalid);
      }
    }

    return StatusCode.GOOD;
  }

  @Nullable
  @Override
  public Boolean apply(
      OperatorContext context, BaseEventTypeNode eventNode, FilterOperand[] operands)
      throws UaException {

    validate(context, operands);

    Object lhs = OperatorUtil.resolve(context, eventNode, operands[0]);
    Object rhs = OperatorUtil.resolve(context, eventNode, operands[1]);

    // Three-valued logic: a null operand is indeterminate, consistent with the comparison
    // operators.
    if (lhs == null || rhs == null) {
      return null;
    }

    String value = asString(lhs);
    String pattern = asString(rhs);

    // An operand that is present but not convertible to a String cannot match; FALSE rather than
    // indeterminate, mirroring a type mismatch in the comparison operators.
    if (value == null || pattern == null) {
      return false;
    }

    // Operands that are too large, here and in matchesWithin, are indeterminate rather than FALSE:
    // Not would turn FALSE into TRUE and let an Event pass that was never matched.
    if (pattern.length() > MAX_PATTERN_LENGTH) {
      return null;
    }

    try {
      return matcher.matchesWithin(value, pattern, maxMatchSteps(context));
    } catch (IllegalArgumentException e) {
      // A malformed pattern cannot match anything; FALSE rather than a filter error.
      return false;
    }
  }

  private static long maxMatchSteps(OperatorContext context) {
    int elementCount = Math.max(1, context.getElements().length);

    return Math.max(MIN_MATCH_STEPS, MAX_WHERE_CLAUSE_STEPS / elementCount);
  }

  @Nullable
  private static String asString(@Nullable Object value) {
    value = OperatorUtil.toScalarIfSingleElementArray(value);

    if (value instanceof String s) {
      return s;
    } else if (value != null) {
      Object converted = ImplicitConversions.convert(value, OpcUaDataType.String);

      return converted instanceof String s ? s : null;
    } else {
      return null;
    }
  }
}
