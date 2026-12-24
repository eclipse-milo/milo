/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

public class NumericRangeTest {

  @ParameterizedTest
  @MethodSource("getArray1dRanges")
  public void testArray1d(String range, int[] expected) throws UaException {
    NumericRange nr = NumericRange.parse(range);
    Variant value = new Variant(array1d);

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertTrue(result instanceof int[]);
    assertTrue(Arrays.equals(expected, (int[]) result));
  }

  @ParameterizedTest
  @MethodSource("getArray2dRanges")
  public void testArray2d(String range, int[][] expected) throws UaException {
    NumericRange nr = NumericRange.parse(range);
    Variant value = new Variant(array2d);

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertTrue(result instanceof int[][]);
    assertTrue(Arrays.deepEquals(expected, (int[][]) result));
  }

  @ParameterizedTest
  @MethodSource("getArray3dRanges")
  public void testArray3d(String range, int[][][] expected) throws UaException {
    NumericRange nr = NumericRange.parse(range);
    Variant value = new Variant(array3d);

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertTrue(result instanceof int[][][]);
    assertTrue(Arrays.deepEquals(expected, (int[][][]) result));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("getLowBoundTestData")
  public void testLowBoundTooLarge(String testCase, Object value, int length) {
    // Test when low bound equals length
    UaException ex1 =
        assertThrows(
            UaException.class,
            () ->
                NumericRange.readFromValueAtRange(
                    new Variant(value), NumericRange.parse(length + ":" + (length + 1))));
    assertEquals(StatusCodes.Bad_IndexRangeNoData, ex1.getStatusCode().value());

    // Test when low bound is greater than length
    UaException ex2 =
        assertThrows(
            UaException.class,
            () ->
                NumericRange.readFromValueAtRange(
                    new Variant(value), NumericRange.parse((length + 1) + ":" + (length + 2))));
    assertEquals(StatusCodes.Bad_IndexRangeNoData, ex2.getStatusCode().value());
  }

  private static Object[][] getLowBoundTestData() {
    return new Object[][] {
      {"Array length=4", new int[] {0, 1, 2, 3}, 4},
      {"String length=6", "abcdef", 6},
      {"ByteString length=4", new ByteString(new byte[] {1, 2, 3, 4}), 4}
    };
  }

  @Test
  public void testString1d() throws UaException {
    NumericRange nr = NumericRange.parse("1:2");
    Variant value = new Variant("abcdef");

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertTrue(result instanceof String);
    assertTrue("bc".equals(result));
  }

  @Test
  public void testString2d_1() throws UaException {
    NumericRange nr = NumericRange.parse("0:1,3:4");
    Variant value = new Variant(new String[] {"abcdef", "ghijkl"});

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertTrue(result instanceof String[]);
    assertTrue(Arrays.deepEquals(new String[] {"de", "jk"}, (String[]) result));
  }

  @Test
  public void testStringBeyondEnd() throws UaException {
    String string = "abcdef";
    NumericRange nr = NumericRange.parse("0:10");
    Variant value = new Variant(string);

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertInstanceOf(String.class, result);
    assertEquals(string, result);
  }

  @Test
  public void testStringArrayOutOfRange() throws UaException {
    String[] value = {"0123456789", "012345678", "0123456"};
    var range = NumericRange.parse("0:2,7:9");

    // the expected result is ["789", "78", null]
    var expected = new String[] {"789", "78", null};

    Object result = NumericRange.readFromValueAtRange(new Variant(value), range);

    assertInstanceOf(String[].class, result);
    assertTrue(Arrays.deepEquals(expected, (String[]) result));
  }

  @Test
  public void testByteString1d() throws UaException {
    NumericRange nr = NumericRange.parse("1:2");
    Variant value = new Variant(new ByteString(new byte[] {1, 2, 3, 4}));

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertInstanceOf(ByteString.class, result);
    assertEquals(new ByteString(new byte[] {2, 3}), result);
  }

  @Test
  public void testByteString2d() throws UaException {
    NumericRange nr = NumericRange.parse("0:1,1:2");
    Variant value =
        new Variant(
            new ByteString[] {
              new ByteString(new byte[] {1, 2, 3, 4}), new ByteString(new byte[] {5, 6, 7, 8})
            });

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertTrue(result instanceof ByteString[]);

    ByteString[] expected = {new ByteString(new byte[] {2, 3}), new ByteString(new byte[] {6, 7})};

    assertTrue(Arrays.deepEquals((ByteString[]) result, expected));
  }

  @Test
  public void testByteStringBeyondEnd() throws UaException {
    ByteString byteString = new ByteString(new byte[] {1, 2, 3, 4});
    NumericRange nr = NumericRange.parse("0:10");
    Variant value = new Variant(byteString);

    Object result = NumericRange.readFromValueAtRange(value, nr);

    assertInstanceOf(ByteString.class, result);
    assertEquals(byteString, result);
  }

  @Test
  public void testByteStringArrayOutOfRange() throws UaException {
    ByteString[] value = {
      new ByteString(new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9}),
      new ByteString(new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8}),
      new ByteString(new byte[] {0, 1, 2, 3, 4, 5, 6})
    };
    var range = NumericRange.parse("0:2,7:9");

    // the expected result is [ByteString([7, 8, 9]), ByteString([7, 8]), null]
    var expected =
        new ByteString[] {
          new ByteString(new byte[] {7, 8, 9}), new ByteString(new byte[] {7, 8}), null
        };

    Object result = NumericRange.readFromValueAtRange(new Variant(value), range);

    assertInstanceOf(ByteString[].class, result);
    assertTrue(Arrays.deepEquals(expected, (ByteString[]) result));
  }

  @ParameterizedTest
  @MethodSource("getInvalidRanges")
  public void testInvalidRange(String indexRange) throws UaException {
    assertThrows(UaException.class, () -> NumericRange.parse(indexRange));
  }

  @Test
  public void testWrite1d() throws UaException {
    Variant current = new Variant(new int[] {0, 1, 2, 3});
    Variant update = new Variant(new int[] {2, 4});
    NumericRange range = NumericRange.parse("1:2");

    Object updated = NumericRange.writeToValueAtRange(current, update, range);

    assertTrue(updated instanceof int[]);
    assertTrue(Arrays.equals((int[]) updated, new int[] {0, 2, 4, 3}));
  }

  @Test
  public void testWriteString() throws UaException {
    Variant current = new Variant("abcdefg");
    Variant update = new Variant("ZzZzZ");
    NumericRange range = NumericRange.parse("1:5");

    Object updated = NumericRange.writeToValueAtRange(current, update, range);

    assertInstanceOf(String.class, updated);
    assertEquals("aZzZzZg", updated);
  }

  @Test
  public void testWriteByteString() throws UaException {
    Variant current = new Variant(new ByteString(new byte[] {0, 1, 2, 3}));
    Variant update = new Variant(new ByteString(new byte[] {2, 4}));
    NumericRange range = NumericRange.parse("1:2");

    Object updated = NumericRange.writeToValueAtRange(current, update, range);

    assertInstanceOf(ByteString.class, updated);
    assertEquals(new ByteString(new byte[] {0, 2, 4, 3}), updated);
  }

  @Test
  void writePrimitiveUpdateToBoxedCurrent() throws UaException {
    Variant current = new Variant(new Integer[] {0, 1, 2, 3});
    Variant update = new Variant(new int[] {2, 4});
    NumericRange range = NumericRange.parse("1:2");

    Object updated = NumericRange.writeToValueAtRange(current, update, range);
    assertInstanceOf(Integer[].class, updated);
    assertArrayEquals(new Integer[] {0, 2, 4, 3}, (Integer[]) updated);
  }

  @Test
  void writeBoxedUpdateToPrimitiveCurrent() throws UaException {
    Variant current = new Variant(new int[] {0, 1, 2, 3});
    Variant update = new Variant(new Integer[] {2, 4});
    NumericRange range = NumericRange.parse("1:2");

    Object updated = NumericRange.writeToValueAtRange(current, update, range);
    assertInstanceOf(int[].class, updated);
    assertArrayEquals(new int[] {0, 2, 4, 3}, (int[]) updated);
  }

  // Part 4 §7.27: "When writing a value, the size of the array shall match the size specified by
  // the NumericRange." Data longer than the range was cut silently and shorter data was refused
  // with Bad_IndexRangeNoData; both are Bad_IndexRangeDataMismatch, in every dimension.
  @Test
  void writeRefusesDataThatDoesNotMatchTheRange() throws UaException {
    int[] array = {1, 2, 3, 4, 5};
    String string = "abcdef";
    int[][] matrix = {{1, 2}, {3, 4}};

    assertWriteStatus(array, "0", new int[] {9, 8}, StatusCodes.Bad_IndexRangeDataMismatch);
    assertWriteStatus(array, "1:2", new int[] {9}, StatusCodes.Bad_IndexRangeDataMismatch);
    assertWriteStatus(string, "1:2", "XYZ", StatusCodes.Bad_IndexRangeDataMismatch);
    assertWriteStatus(
        matrix, "0,0:1", new int[][] {{9, 8, 7}}, StatusCodes.Bad_IndexRangeDataMismatch);
    assertWriteStatus(
        matrix, "0,0:1", new int[][] {{9, 8}, {7, 6}}, StatusCodes.Bad_IndexRangeDataMismatch);

    // Its own refusal is not replaced by the catch-all's Bad_IndexRangeNoData.
    assertWriteStatus(array, "1:2", new String[] {"a", "b"}, StatusCodes.Bad_TypeMismatch);
  }

  private static void assertWriteStatus(
      Object current, String range, Object update, long expectedStatus) throws UaException {

    NumericRange nr = NumericRange.parse(range);

    UaException e =
        assertThrows(
            UaException.class, () -> NumericRange.writeToValueAtRange(current, update, nr));

    assertEquals(expectedStatus, e.getStatusCode().getValue(), "range " + range);
  }

  private static Object[][] getInvalidRanges() {
    return new Object[][] {
      {"0:0"}, {"1:1"}, {"-4:0"}, {"0:-4"}, {"3:1"}, {"abc,def"}, {"1:2,3:1"},
    };
  }

  private static final int[] array1d = new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};

  public static Object[][] getArray1dRanges() {
    return new Object[][] {
      {"0:3", new int[] {0, 1, 2, 3}},
      {"4:9", new int[] {4, 5, 6, 7, 8, 9}},
      {"1:4", new int[] {1, 2, 3, 4}},
      {"5:8", new int[] {5, 6, 7, 8}},
      {"0:10", new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9}},
      {"5:15", new int[] {5, 6, 7, 8, 9}},
      {"0", new int[] {0}},
      {"5", new int[] {5}},
      {"9", new int[] {9}}
    };
  }

  private static final int[][] array2d =
      new int[][] {
        {0, 1, 2, 3},
        {4, 5, 6, 7},
        {8, 9, 10, 11},
        {12, 13, 14, 15}
      };

  public static Object[][] getArray2dRanges() {
    return new Object[][] {
      {"0:1,0:1", new int[][] {{0, 1}, {4, 5}}},
      {"1:2,1:3", new int[][] {{5, 6, 7}, {9, 10, 11}}},
      {"2:5,2:5", new int[][] {{10, 11}, {14, 15}}},
      {"3,3", new int[][] {{15}}}
    };
  }

  private static final int[][][] array3d =
      new int[][][] {
        {{0, 1}, {2, 3}, {4, 5}},
        {{6, 7}, {8, 9}, {10, 11}},
        {{12, 13}, {14, 15}, {16, 17}, {18, 19}},
        {{20, 21}, {22, 23}, {24, 25}, {26, 27}}
      };

  public static Object[][] getArray3dRanges() {
    return new Object[][] {
      {
        "0:1,0:1,0:1",
        new int[][][] {
          {{0, 1}, {2, 3}},
          {{6, 7}, {8, 9}}
        }
      },
      {
        "1:2,1:2,0:1",
        new int[][][] {
          {{8, 9}, {10, 11}},
          {{14, 15}, {16, 17}}
        }
      },
      {"3,2,0", new int[][][] {{{24}}}}
    };
  }
}
