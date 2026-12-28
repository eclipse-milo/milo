/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.util;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DataChangeTrigger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DeadbandType;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

public class DataChangeMonitoringFilterTest {

  // Percent deadband must exceed (not equal) the percentage of the EURange span.
  @ParameterizedTest
  @CsvSource({
    "0.0, 100.0, 10.0, 50.0, 59.0, false",
    "0.0, 100.0, 10.0, 50.0, 60.0, false",
    "0.0, 100.0, 10.0, 50.0, 61.0, true",
    "0.0, 1000.0, 5.0, 500.0, 549.0, false",
    "-100.0, 100.0, 10.0, 0.0, 19.0, false",
    "-100.0, 100.0, 10.0, 0.0, 21.0, true"
  })
  void percentDeadbandScalarBoundaries(
      double low, double high, double deadband, double last, double current, boolean expectedPass) {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Percent.getValue()), deadband);

    assertEquals(
        expectedPass,
        DataChangeMonitoringFilter.filter(
            new DataValue(new Variant(last)),
            new DataValue(new Variant(current)),
            filter,
            new Range(low, high)));
  }

  @Test
  public void testPercentDeadband_NullAndZeroEURange() {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Percent.getValue()), 10.0);

    // Null EURange should fall back to value comparison.
    assertTrue(
        DataChangeMonitoringFilter.filter(
            new DataValue(new Variant(50.0)), new DataValue(new Variant(60.0)), filter, null),
        "Without EURange, should fall back to valueChanged");

    // Zero EURange cannot compute a percentage and must pass.
    assertTrue(
        DataChangeMonitoringFilter.filter(
            new DataValue(new Variant(50.0)),
            new DataValue(new Variant(50.0)),
            filter,
            new Range(50.0, 50.0)));
  }

  // Part 4 §7.10: a value that becomes NaN is reported once, whatever the deadband. The difference
  // to NaN is NaN, which exceeds no deadband, so clients were not told of the change.
  @ParameterizedTest(name = "{0}")
  @MethodSource("nanCases")
  void nanHandlingAcrossDeadbandTypes(
      String name,
      DeadbandType deadbandType,
      double deadband,
      double last,
      double current,
      boolean expectedPass) {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(deadbandType.getValue()), deadband);

    assertEquals(
        expectedPass,
        DataChangeMonitoringFilter.filter(
            new DataValue(new Variant(last)),
            new DataValue(new Variant(current)),
            filter,
            new Range(0.0, 100.0)));
  }

  static Stream<Arguments> nanCases() {
    return Stream.of(
        Arguments.of("NaN to value (None)", DeadbandType.None, 0.0, Double.NaN, 10.0, true),
        Arguments.of("NaN to NaN (None)", DeadbandType.None, 0.0, Double.NaN, Double.NaN, false),
        Arguments.of("NaN to value (Absolute)", DeadbandType.Absolute, 5.0, Double.NaN, 10.0, true),
        Arguments.of("value to NaN (Absolute)", DeadbandType.Absolute, 5.0, 10.0, Double.NaN, true),
        Arguments.of(
            "NaN to NaN (Absolute)", DeadbandType.Absolute, 5.0, Double.NaN, Double.NaN, false),
        Arguments.of("NaN to value (Percent)", DeadbandType.Percent, 10.0, Double.NaN, 50.0, true),
        Arguments.of("value to NaN (Percent)", DeadbandType.Percent, 10.0, 50.0, Double.NaN, true),
        Arguments.of(
            "NaN to NaN (Percent)", DeadbandType.Percent, 10.0, Double.NaN, Double.NaN, false));
  }

  @ParameterizedTest
  @CsvSource({"100.0, 104.0, false", "100.0, 106.0, true"})
  void absoluteDeadbandScalarBoundaries(double last, double current, boolean expectedPass) {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Absolute.getValue()), 5.0);

    assertEquals(
        expectedPass,
        DataChangeMonitoringFilter.filter(
            new DataValue(new Variant(last)), new DataValue(new Variant(current)), filter));
  }

  @Test
  public void testTrigger_Status() {
    var filter =
        new DataChangeFilter(DataChangeTrigger.Status, uint(DeadbandType.None.getValue()), 0.0);

    var lastValue = new DataValue(new Variant(100.0), StatusCode.GOOD, null, null);
    var currentValue = new DataValue(new Variant(200.0), StatusCode.GOOD, null, null);

    // Status trigger should NOT pass on value change alone
    assertFalse(
        DataChangeMonitoringFilter.filter(lastValue, currentValue, filter),
        "Status trigger should not fire on value change");

    currentValue = new DataValue(new Variant(200.0), StatusCode.BAD, null, null);
    assertTrue(
        DataChangeMonitoringFilter.filter(lastValue, currentValue, filter),
        "Status trigger should fire on status change");
  }

  @Test
  public void testTrigger_StatusValue() {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.None.getValue()), 0.0);

    var lastValue = new DataValue(new Variant(100.0), StatusCode.GOOD, null, null);

    // Value change should trigger
    assertTrue(
        DataChangeMonitoringFilter.filter(
            lastValue, new DataValue(new Variant(200.0), StatusCode.GOOD, null, null), filter));

    // Status change should trigger
    assertTrue(
        DataChangeMonitoringFilter.filter(
            lastValue, new DataValue(new Variant(100.0), StatusCode.BAD, null, null), filter));
  }

  // StatusValueTimestamp must fire when only the source timestamp changes, with equal status and
  // value, and suppress identical notifications.
  @Test
  public void testTrigger_StatusValueTimestamp() {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValueTimestamp, uint(DeadbandType.None.getValue()), 0.0);

    var lastValue = new DataValue(new Variant(100.0), StatusCode.GOOD, new DateTime(1_000L), null);

    // Value change should trigger
    assertTrue(
        DataChangeMonitoringFilter.filter(
            lastValue,
            new DataValue(new Variant(200.0), StatusCode.GOOD, new DateTime(1_000L), null),
            filter));

    // Timestamp-only change with equal value and status should trigger
    assertTrue(
        DataChangeMonitoringFilter.filter(
            lastValue,
            new DataValue(new Variant(100.0), StatusCode.GOOD, new DateTime(2_000L), null),
            filter));

    // Unchanged status, value, and timestamp should not trigger
    assertFalse(
        DataChangeMonitoringFilter.filter(
            lastValue,
            new DataValue(new Variant(100.0), StatusCode.GOOD, new DateTime(1_000L), null),
            filter));
  }

  @SuppressWarnings("ConstantValue")
  @Test
  public void testFirstValue_WithDeadband() {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Absolute.getValue()), 100.0);

    assertTrue(DataChangeMonitoringFilter.filter(null, new DataValue(new Variant(1.0)), filter));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("arrayAndMatrixDeadbandCases")
  void arrayAndMatrixDeadbandFiltering(
      String name,
      DeadbandType deadbandType,
      double deadband,
      Object last,
      Object within,
      Object exceeding) {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(deadbandType.getValue()), deadband);
    var euRange = new Range(0.0, 100.0);
    var lastValue = new DataValue(new Variant(last));

    assertFalse(
        DataChangeMonitoringFilter.filter(
            lastValue, new DataValue(new Variant(within)), filter, euRange));
    assertTrue(
        DataChangeMonitoringFilter.filter(
            lastValue, new DataValue(new Variant(exceeding)), filter, euRange));
  }

  static Stream<Arguments> arrayAndMatrixDeadbandCases() {
    return Stream.of(
        Arguments.of(
            "Percent boxed Double[]",
            DeadbandType.Percent,
            10.0,
            new Double[] {10.0, 20.0, 30.0},
            new Double[] {10.0, 20.0, 40.0},
            new Double[] {10.0, 20.0, 41.0}),
        Arguments.of(
            "Percent primitive double[]",
            DeadbandType.Percent,
            10.0,
            new double[] {10.0, 20.0, 30.0},
            new double[] {10.0, 20.0, 40.0},
            new double[] {10.0, 20.0, 41.0}),
        Arguments.of(
            "Percent primitive float[]",
            DeadbandType.Percent,
            10.0,
            new float[] {10.0f, 20.0f, 30.0f},
            new float[] {10.0f, 20.0f, 40.0f},
            new float[] {10.0f, 20.0f, 41.0f}),
        Arguments.of(
            "Absolute boxed Double[]",
            DeadbandType.Absolute,
            5.0,
            new Double[] {100.0, 200.0, 300.0},
            new Double[] {100.0, 200.0, 304.0},
            new Double[] {100.0, 200.0, 306.0}),
        Arguments.of(
            "Absolute primitive double[]",
            DeadbandType.Absolute,
            5.0,
            new double[] {100.0, 200.0, 300.0},
            new double[] {100.0, 200.0, 304.0},
            new double[] {100.0, 200.0, 306.0}),
        Arguments.of(
            "Absolute primitive int[]",
            DeadbandType.Absolute,
            5.0,
            new int[] {100, 200, 300},
            new int[] {100, 200, 304},
            new int[] {100, 200, 306}),
        Arguments.of(
            "Absolute primitive float[]",
            DeadbandType.Absolute,
            5.0,
            new float[] {100.0f, 200.0f, 300.0f},
            new float[] {100.0f, 200.0f, 304.0f},
            new float[] {100.0f, 200.0f, 306.0f}),
        Arguments.of(
            "Absolute primitive double Matrix",
            DeadbandType.Absolute,
            5.0,
            Matrix.ofDouble(new double[][] {{100.0, 200.0}, {300.0, 400.0}}),
            Matrix.ofDouble(new double[][] {{100.0, 200.0}, {300.0, 404.0}}),
            Matrix.ofDouble(new double[][] {{100.0, 200.0}, {300.0, 406.0}})),
        Arguments.of(
            "Percent primitive double Matrix",
            DeadbandType.Percent,
            10.0,
            Matrix.ofDouble(new double[][] {{10.0, 20.0}, {30.0, 40.0}}),
            Matrix.ofDouble(new double[][] {{10.0, 20.0}, {30.0, 50.0}}),
            Matrix.ofDouble(new double[][] {{10.0, 20.0}, {30.0, 51.0}})),
        Arguments.of(
            "Absolute primitive float Matrix",
            DeadbandType.Absolute,
            5.0,
            Matrix.ofFloat(new float[][] {{100.0f, 200.0f}, {300.0f, 400.0f}}),
            Matrix.ofFloat(new float[][] {{100.0f, 200.0f}, {300.0f, 404.0f}}),
            Matrix.ofFloat(new float[][] {{100.0f, 200.0f}, {300.0f, 406.0f}})),
        Arguments.of(
            "Absolute boxed Double Matrix",
            DeadbandType.Absolute,
            5.0,
            Matrix.ofDouble(new Double[][] {{100.0, 200.0}, {300.0, 400.0}}),
            Matrix.ofDouble(new Double[][] {{100.0, 200.0}, {300.0, 404.0}}),
            Matrix.ofDouble(new Double[][] {{100.0, 200.0}, {300.0, 406.0}})));
  }

  @Test
  public void testNullValues() {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.None.getValue()), 0.0);

    var lastValue = new DataValue(Variant.NULL_VALUE);

    assertFalse(
        DataChangeMonitoringFilter.filter(lastValue, new DataValue(Variant.NULL_VALUE), filter));
    assertTrue(
        DataChangeMonitoringFilter.filter(lastValue, new DataValue(new Variant(100.0)), filter));
  }

  @Test
  public void testInfinity() {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(DeadbandType.Absolute.getValue()), 10.0);

    assertTrue(
        DataChangeMonitoringFilter.filter(
            new DataValue(new Variant(Double.POSITIVE_INFINITY)),
            new DataValue(new Variant(1000.0)),
            filter));
  }

  // Part 4 §7.22.2 requires array dimension changes to be reported regardless of deadband.
  @ParameterizedTest
  @CsvSource({"Absolute, true", "Absolute, false", "Percent, true", "Percent, false"})
  void matrixDimensionChangesTriggerNotificationWithNumericDeadband(
      DeadbandType deadbandType, boolean sharedElements) {
    var filter =
        new DataChangeFilter(DataChangeTrigger.StatusValue, uint(deadbandType.getValue()), 5.0);
    var euRange = new Range(0.0, 100.0);

    int[] lastElements = {1, 2, 3, 4};
    int[] currentElements = sharedElements ? lastElements : lastElements.clone();
    var lastValue =
        new DataValue(
            new Variant(new Matrix(lastElements, new int[] {2, 2})), StatusCode.GOOD, null, null);
    var unchangedValue =
        new DataValue(
            new Variant(new Matrix(currentElements, new int[] {2, 2})),
            StatusCode.GOOD,
            null,
            null);
    var reshapedValue =
        new DataValue(
            new Variant(new Matrix(currentElements, new int[] {4, 1})),
            StatusCode.GOOD,
            null,
            null);

    assertFalse(
        DataChangeMonitoringFilter.filter(lastValue, unchangedValue, filter, euRange),
        "Equal dimensions and elements should not trigger a notification");
    assertTrue(
        DataChangeMonitoringFilter.filter(lastValue, reshapedValue, filter, euRange),
        "Changed dimensions must trigger a notification even when elements are unchanged");
  }

  // A dimension check must preserve numeric deadband filtering when the shape is unchanged.
  @ParameterizedTest
  @CsvSource({
    "Absolute, 0, false",
    "Absolute, 4, false",
    "Absolute, 5, false",
    "Absolute, 6, true",
    "Percent, 0, false",
    "Percent, 4, false",
    "Percent, 5, false",
    "Percent, 6, true"
  })
  void matrixWithUnchangedDimensionsNotifiesOnlyWhenDeadbandIsExceeded(
      DeadbandType deadbandType, int change, boolean expectedNotification) {
    var filter =
        new DataChangeFilter(DataChangeTrigger.StatusValue, uint(deadbandType.getValue()), 5.0);
    var euRange = new Range(0.0, 100.0);
    var lastValue =
        new DataValue(
            new Variant(new Matrix(new int[] {1, 2, 3, 4}, new int[] {2, 2})),
            StatusCode.GOOD,
            null,
            null);
    var currentValue =
        new DataValue(
            new Variant(new Matrix(new int[] {1, 2, 3, 4 + change}, new int[] {2, 2})),
            StatusCode.GOOD,
            null,
            null);

    assertEquals(
        expectedNotification,
        DataChangeMonitoringFilter.filter(lastValue, currentValue, filter, euRange));
  }

  // Value-shape transitions (scalar/array/matrix) must always trigger regardless of deadband, and
  // so must a value that isn't a number. The Percent Deadband used to throw for one, which ended
  // the delivery of every other sample in the batch.
  @ParameterizedTest(name = "{0}")
  @MethodSource("typeTransitionCases")
  void typeTransitionsTriggerNotification(
      String name, DeadbandType deadbandType, double deadband, Object last, Object current) {
    var filter =
        new DataChangeFilter(
            DataChangeTrigger.StatusValue, uint(deadbandType.getValue()), deadband);

    assertTrue(
        DataChangeMonitoringFilter.filter(
            new DataValue(new Variant(last)),
            new DataValue(new Variant(current)),
            filter,
            new Range(0.0, 100.0)),
        name + " should trigger notification");
  }

  static Stream<Arguments> typeTransitionCases() {
    Matrix matrix = Matrix.ofDouble(new double[][] {{100.0, 200.0}});
    return Stream.of(
        Arguments.of(
            "Scalar to Array (Absolute)",
            DeadbandType.Absolute,
            5.0,
            100.0,
            new double[] {100.0, 200.0}),
        Arguments.of(
            "Array to Scalar (Absolute)",
            DeadbandType.Absolute,
            5.0,
            new double[] {100.0, 200.0},
            100.0),
        Arguments.of("Scalar to Matrix (Absolute)", DeadbandType.Absolute, 5.0, 100.0, matrix),
        Arguments.of("Matrix to Scalar (Absolute)", DeadbandType.Absolute, 5.0, matrix, 100.0),
        Arguments.of(
            "Array to Matrix (Absolute)",
            DeadbandType.Absolute,
            5.0,
            new double[] {100.0, 200.0},
            matrix),
        Arguments.of(
            "Matrix to Array (Absolute)",
            DeadbandType.Absolute,
            5.0,
            matrix,
            new double[] {100.0, 200.0}),
        Arguments.of(
            "Scalar to Array (Percent)",
            DeadbandType.Percent,
            10.0,
            50.0,
            new double[] {50.0, 60.0}),
        Arguments.of("Number to String (Percent)", DeadbandType.Percent, 10.0, 50.0, "offline"),
        Arguments.of(
            "Scalar to Array (None)", DeadbandType.None, 0.0, 100.0, new double[] {100.0}));
  }
}
