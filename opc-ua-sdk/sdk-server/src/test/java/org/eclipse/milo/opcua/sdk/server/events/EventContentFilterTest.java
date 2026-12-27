/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.events;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.FilterOperator;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElement;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilterElementResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ElementOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilterResult;
import org.eclipse.milo.opcua.stack.core.types.structured.FilterOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.LiteralOperand;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

public class EventContentFilterTest {

  @Test
  public void testSupportedOperatorsDoNotReportUnsupported() throws Exception {
    ContentFilterElement[] elements =
        new ContentFilterElement[] {
          element(FilterOperator.Equals, literal(1), literal(1)),
          element(FilterOperator.IsNull, literal(null)),
          element(FilterOperator.GreaterThan, literal(2), literal(1)),
          element(FilterOperator.LessThan, literal(1), literal(2)),
          element(FilterOperator.GreaterThanOrEqual, literal(2), literal(2)),
          element(FilterOperator.LessThanOrEqual, literal(2), literal(2)),
          element(FilterOperator.Like, literal("event message"), literal("event%")),
          element(FilterOperator.Not, literal(false)),
          element(
              FilterOperator.Between, literal(ushort(2)), literal(ushort(1)), literal(ushort(3))),
          element(
              FilterOperator.InList, literal(ushort(2)), literal(ushort(1)), literal(ushort(2))),
          element(FilterOperator.And, literal(true), literal(true)),
          element(FilterOperator.Or, literal(false), literal(true)),
          element(FilterOperator.Cast, literal("2"), literal(NodeIds.Int32)),
          element(FilterOperator.BitwiseAnd, literal(ushort(2)), literal(ushort(2))),
          element(FilterOperator.BitwiseOr, literal(ushort(2)), literal(ushort(4))),
          element(FilterOperator.OfType, literal(NodeIds.BaseEventType))
        };

    EventFilterResult result = EventContentFilter.validate(filterContext(), eventFilter(elements));

    ContentFilterElementResult[] elementResults = result.getWhereClauseResult().getElementResults();

    assertEquals(elements.length, elementResults.length);

    for (ContentFilterElementResult elementResult : elementResults) {
      assertTrue(elementResult.getStatusCode().isGood());
    }
  }

  @Test
  public void testUnsupportedOperatorsStillReportUnsupported() throws Exception {
    EventFilterResult result =
        EventContentFilter.validate(
            filterContext(),
            eventFilter(
                new ContentFilterElement[] {
                  element(FilterOperator.InView, literal(uint(1))),
                  element(FilterOperator.RelatedTo, literal(uint(1)))
                }));

    ContentFilterElementResult[] elementResults = result.getWhereClauseResult().getElementResults();

    assertEquals(
        StatusCodes.Bad_FilterOperatorUnsupported, elementResults[0].getStatusCode().value());
    assertEquals(
        StatusCodes.Bad_FilterOperatorUnsupported, elementResults[1].getStatusCode().value());
  }

  // Part 4 §7.22.3: selectClauseDiagnosticInfos is empty unless diagnostics were requested and
  // encountered. One null entry per select clause is a list of diagnostics the client did not ask
  // for.
  @Test
  void selectClauseDiagnosticsAreEmpty() throws Exception {
    EventFilterResult result =
        EventContentFilter.validate(filterContext(), eventFilter(new ContentFilterElement[0]));

    assertEquals(1, result.getSelectClauseResults().length, "control: one select clause");
    assertEquals(0, result.getSelectClauseDiagnosticInfos().length);
  }

  @Nested
  class OperandDecoding {

    // Operands are decoded again on every event. An operand that decodes to a structure other
    // than a FilterOperand must be reported as a filter error, not as an unchecked
    // ClassCastException
    // escaping the event delivery path.
    @Test
    void operandThatIsNotAFilterOperandFailsEvaluationWithBadFilterOperandInvalid() {
      ExtensionObject notAFilterOperand =
          ExtensionObject.encode(
              DefaultEncodingContext.INSTANCE,
              new ReadValueId(NodeIds.Server, AttributeId.Value.uid(), null, null));

      ContentFilter whereClause =
          new ContentFilter(
              new ContentFilterElement[] {
                new ContentFilterElement(
                    FilterOperator.IsNull, new ExtensionObject[] {notAFilterOperand})
              });

      UaException e =
          assertThrows(
              UaException.class,
              () ->
                  EventContentFilter.evaluate(
                      filterContext(), whereClause, mock(BaseEventTypeNode.class)));

      assertEquals(StatusCodes.Bad_FilterOperandInvalid, e.getStatusCode().value());
    }

    // An operand with an encoding id the server cannot decode must likewise be reported as a
    // filter error rather than an unchecked UaSerializationException.
    @Test
    void operandThatCannotBeDecodedFailsEvaluationWithBadFilterOperandInvalid() {
      ExtensionObject undecodable =
          ExtensionObject.of(ByteString.of(new byte[] {0}), new NodeId(2, 999));

      ContentFilter whereClause =
          new ContentFilter(
              new ContentFilterElement[] {
                new ContentFilterElement(FilterOperator.IsNull, new ExtensionObject[] {undecodable})
              });

      UaException e =
          assertThrows(
              UaException.class,
              () ->
                  EventContentFilter.evaluate(
                      filterContext(), whereClause, mock(BaseEventTypeNode.class)));

      assertEquals(StatusCodes.Bad_FilterOperandInvalid, e.getStatusCode().value());
    }
  }

  @Nested
  class ElementOperandValidation {

    /**
     * Part 4 §7.7.4.2: an ElementOperand index is valid only if it is greater than the index of the
     * element it is part of and it references an existing element.
     */
    @ParameterizedTest(name = "element {0} referencing element {1}")
    @CsvSource({"0, 0", "1, 0", "1, 1", "0, 2", "1, 2"})
    void backwardSelfOrOutOfRangeElementOperandIsRejected(int elementIndex, int referencedIndex)
        throws Exception {

      ContentFilterElement[] elements = new ContentFilterElement[2];
      elements[elementIndex] = element(FilterOperator.Not, elementOperand(referencedIndex));
      elements[1 - elementIndex] = element(FilterOperator.IsNull, literal(null));

      EventFilterResult result =
          EventContentFilter.validate(filterContext(), eventFilter(elements));

      ContentFilterElementResult elementResult =
          result.getWhereClauseResult().getElementResults()[elementIndex];

      assertEquals(
          StatusCodes.Bad_FilterOperandInvalid,
          elementResult.getOperandStatusCodes()[0].value(),
          "operand status code");
    }

    @Test
    void forwardElementOperandIsAccepted() throws Exception {
      ContentFilterElement[] elements = {
        element(FilterOperator.Not, elementOperand(1)),
        element(FilterOperator.IsNull, literal(null))
      };

      EventFilterResult result =
          EventContentFilter.validate(filterContext(), eventFilter(elements));

      ContentFilterElementResult elementResult =
          result.getWhereClauseResult().getElementResults()[0];

      assertTrue(elementResult.getStatusCode().isGood());
      assertTrue(elementResult.getOperandStatusCodes()[0].isGood());
    }
  }

  @Nested
  class ElementOperandEvaluation {

    // Each element is evaluated at most once per event. A chain in which every element references
    // the next one twice would otherwise require 2^n evaluations; And only short-circuits on
    // FALSE, so a TRUE-terminated chain forces both operands at every level.
    @Test
    void sharedElementIsEvaluatedOncePerEvent() {
      int chainLength = 48;
      ContentFilterElement[] elements = new ContentFilterElement[chainLength];

      for (int i = 0; i < chainLength - 1; i++) {
        elements[i] = element(FilterOperator.And, elementOperand(i + 1), elementOperand(i + 1));
      }
      elements[chainLength - 1] = element(FilterOperator.Equals, literal(1), literal(1));

      boolean result =
          assertTimeoutPreemptively(
              Duration.ofSeconds(10),
              () ->
                  EventContentFilter.evaluate(
                      filterContext(), new ContentFilter(elements), mock(BaseEventTypeNode.class)));

      assertTrue(result);
    }

    // The evaluation result cache must not defeat cycle detection, which happens while the
    // referenced element is still on the evaluation path and not yet cached.
    @Test
    void cyclicElementOperandFailsEvaluationWithBadFilterOperandInvalid() {
      ContentFilterElement[] elements = {
        element(FilterOperator.And, elementOperand(1), literal(true)),
        element(FilterOperator.Not, elementOperand(0))
      };

      UaException e =
          assertThrows(
              UaException.class,
              () ->
                  EventContentFilter.evaluate(
                      filterContext(), new ContentFilter(elements), mock(BaseEventTypeNode.class)));

      assertEquals(StatusCodes.Bad_FilterOperandInvalid, e.getStatusCode().value());
    }

    // The client decides how long a chain of ElementOperands is. Evaluated by recursion, this one
    // is a StackOverflowError on the thread that fired the event.
    @Test
    void longElementOperandChainDoesNotOverflowTheStack() throws Exception {
      int chainLength = 50_001;
      ContentFilterElement[] elements = new ContentFilterElement[chainLength];

      for (int i = 0; i < chainLength - 1; i++) {
        elements[i] = element(FilterOperator.Not, elementOperand(i + 1));
      }
      elements[chainLength - 1] = element(FilterOperator.Equals, literal(1), literal(1));

      assertTrue(
          EventContentFilter.evaluate(
              filterContext(), new ContentFilter(elements), mock(BaseEventTypeNode.class)));
    }

    // Element 1 resolves the attribute, needs element 2, and is applied again with its result.
    // The attribute must not be read again: a read runs the Node's attribute filters, and could
    // return another value than the first.
    @Test
    void attributeIsReadOnceThoughAnElementIsNeededAfterIt() throws Exception {
      BaseEventTypeNode eventNode = eventNodeWithDisplayName("name");

      ContentFilterElement[] elements = {
        element(FilterOperator.Not, elementOperand(1)),
        element(FilterOperator.Equals, displayName(), elementOperand(2)),
        element(FilterOperator.Cast, literal("other"), literal(NodeIds.String))
      };

      assertTrue(
          EventContentFilter.evaluate(filterContext(), new ContentFilter(elements), eventNode));

      verify(eventNode, times(1)).readAttribute(any(), eq(AttributeId.DisplayName));
    }

    // And and Or do not resolve an operand that cannot change their result, so an element only they
    // use costs nothing, and cannot fail the filter, until they need it. Evaluating the elements
    // from the last to the first would also get by without recursion, but would lose that.
    @Test
    void elementThatNoOperatorNeedsIsNotEvaluated() throws Exception {
      BaseEventTypeNode eventNode = eventNodeWithDisplayName("name");

      ContentFilterElement[] elements = {
        element(FilterOperator.Not, elementOperand(1)),
        element(FilterOperator.And, elementOperand(2), elementOperand(3)),
        element(FilterOperator.Equals, literal(1), literal(2)),
        element(FilterOperator.IsNull, displayName())
      };

      assertTrue(
          EventContentFilter.evaluate(filterContext(), new ContentFilter(elements), eventNode));

      verify(eventNode, never()).readAttribute(any(), any(AttributeId.class));
    }
  }

  private static BaseEventTypeNode eventNodeWithDisplayName(String displayName) throws Exception {
    BaseEventTypeNode eventNode = mock(BaseEventTypeNode.class);
    when(eventNode.getNodeClass()).thenReturn(NodeClass.Object);
    when(eventNode.readAttribute(any(), eq(AttributeId.DisplayName))).thenReturn(displayName);

    return eventNode;
  }

  private static SimpleAttributeOperand displayName() {
    return new SimpleAttributeOperand(
        NodeIds.BaseEventType, null, AttributeId.DisplayName.uid(), null);
  }

  @Nested
  class LikeLimits {

    /**
     * Like limits the length of its pattern and the work of one match, and operands that are known
     * only when an Event is evaluated can exceed both. OPC 10000-4 §7.7.3 allows FALSE or NULL for
     * an operator that fails, but FALSE would be wrong here: a filter that excludes Events with
     * Not(Like(...)) would let through an Event that was never compared with the pattern.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource
    void negatedLikeThatIsTooLargeDoesNotPassTheEvent(String name, String value, String pattern)
        throws Exception {

      assertFalse(notLike(value, pattern));
      assertTrue(notLike("b", "a%"), "control: Not(Like) passes a value that does not match");
    }

    static Stream<Arguments> negatedLikeThatIsTooLargeDoesNotPassTheEvent() {
      return Stream.of(
          arguments("pattern too long", "b", "a".repeat(513)),
          arguments("long value and pattern", "a".repeat(5000), "%" + "a".repeat(510) + "b"),
          arguments("large character class", "a".repeat(5000), "%[" + "b".repeat(509) + "]"));
    }

    /**
     * OPC 10000-4 §7.7.2 has Bad_FilterOperandInvalid for an operand, not for the element it is
     * part of. A client looks there to find out which operand to correct.
     */
    @Test
    void literalPatternThatIsTooLongIsRefusedAsAnOperand() throws Exception {
      ContentFilterElement[] elements = {
        element(FilterOperator.Like, literal("b"), literal("a".repeat(513)))
      };

      EventFilterResult result =
          EventContentFilter.validate(filterContext(), eventFilter(elements));

      ContentFilterElementResult elementResult =
          result.getWhereClauseResult().getElementResults()[0];

      assertTrue(elementResult.getStatusCode().isGood());
      assertTrue(elementResult.getOperandStatusCodes()[0].isGood());
      assertEquals(
          StatusCodes.Bad_FilterOperandInvalid, elementResult.getOperandStatusCodes()[1].value());
    }

    /** Evaluate Not(Like(value, pattern)), with a pattern the filter computes for each Event. */
    private boolean notLike(String value, String pattern) throws UaException {
      ContentFilterElement[] elements = {
        element(FilterOperator.Not, elementOperand(1)),
        element(FilterOperator.Like, literal(value), elementOperand(2)),
        element(FilterOperator.Cast, literal(pattern), literal(NodeIds.String))
      };

      return EventContentFilter.evaluate(
          filterContext(), new ContentFilter(elements), mock(BaseEventTypeNode.class));
    }
  }

  private static FilterContext filterContext() {
    OpcUaServer server = mock(OpcUaServer.class);
    when(server.getStaticEncodingContext()).thenReturn(DefaultEncodingContext.INSTANCE);

    FilterContext context = mock(FilterContext.class);
    when(context.getServer()).thenReturn(server);

    return context;
  }

  private static EventFilter eventFilter(ContentFilterElement[] elements) {
    SimpleAttributeOperand selectClause =
        new SimpleAttributeOperand(
            NodeIds.BaseEventType,
            new QualifiedName[] {new QualifiedName(0, "Message")},
            AttributeId.Value.uid(),
            null);

    return new EventFilter(
        new SimpleAttributeOperand[] {selectClause}, new ContentFilter(elements));
  }

  private static ContentFilterElement element(FilterOperator operator, FilterOperand... operands) {
    ExtensionObject[] encodedOperands = new ExtensionObject[operands.length];

    for (int i = 0; i < operands.length; i++) {
      encodedOperands[i] = ExtensionObject.encode(DefaultEncodingContext.INSTANCE, operands[i]);
    }

    return new ContentFilterElement(operator, encodedOperands);
  }

  private static LiteralOperand literal(Object value) {
    return new LiteralOperand(new Variant(value));
  }

  private static ElementOperand elementOperand(int index) {
    return new ElementOperand(uint(index));
  }
}
