/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Array;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

public class ArrayUtilTest {

  public static Object[][] getArrays() {
    return new Object[][] {
      {new Integer[] {0, 1, 2, 3, 4, 5, 6, 7}},
      {new int[] {0, 1, 2, 3, 4, 5, 6, 7}},
      {new int[][] {{0, 1}, {2, 3}, {4, 5}, {6, 7}}},
      {
        new int[][][] {
          {
            {0, 1}, {2, 3},
          },
          {{4, 5}, {6, 7}}
        }
      }
    };
  }

  @ParameterizedTest
  @MethodSource("getArrays")
  public void testRoundTrip(Object array) throws Exception {
    Object flattened = ArrayUtil.flatten(array);
    Object unflattened = ArrayUtil.unflatten(flattened, ArrayUtil.getDimensions(array));
    if (array instanceof Object[]) {
      assertArrayEquals((Object[]) array, (Object[]) unflattened);
    } else if (array instanceof int[]) {
      assertArrayEquals((int[]) array, (int[]) unflattened);
    }
  }

  @ParameterizedTest
  @MethodSource("getArrays")
  public void testFlatten(Object array) throws Exception {
    Object flattened = ArrayUtil.flatten(array);

    for (int i = 0; i < Array.getLength(flattened); i++) {
      assertEquals(i, Array.get(flattened, i));
    }
  }

  public static Object[][] getDimensions() {
    return new Object[][] {
      {new int[0], new int[] {0}},
      {new int[1], new int[] {1}},
      {new int[0][0], new int[] {0, 0}},
      {new int[1][2], new int[] {1, 2}},
      {new int[0][0][0], new int[] {0, 0, 0}},
      {new int[1][2][3], new int[] {1, 2, 3}}
    };
  }

  @ParameterizedTest
  @MethodSource("getDimensions")
  public void testGetDimensions(Object array, int[] dimensions) throws Exception {
    assertArrayEquals(dimensions, ArrayUtil.getDimensions(array));
  }

  public static Object[][] getTypedArrays() {
    return new Object[][] {
      {new int[1], int.class},
      {new int[2][2], int.class},
      {new int[3][3][3], int.class},
      {new Integer[1], Integer.class},
      {new Integer[2][2], Integer.class},
      {new Integer[3][3][3], Integer.class},
      {new String[1], String.class},
      {new String[2][2], String.class},
      {new String[3][3][3], String.class},
    };
  }

  @ParameterizedTest
  @MethodSource("getTypedArrays")
  public void testGetType(Object array, Class<?> type) throws Exception {
    assertEquals(type, ArrayUtil.getType(array));
  }

  public static Object[][] getBoxedTypedArrays() {
    return new Object[][] {
      {new byte[1], Byte.class},
      {new short[1], Short.class},
      {new int[1], Integer.class},
      {new long[1], Long.class},
      {new float[1], Float.class},
      {new double[1], Double.class},
      {new char[1], Character.class},
      {new boolean[1], Boolean.class},
      {new Integer[1], Integer.class},
      {new String[1], String.class},
    };
  }

  @ParameterizedTest
  @MethodSource("getBoxedTypedArrays")
  public void testGetBoxedType(Object array, Class<?> type) throws Exception {
    assertEquals(type, ArrayUtil.getBoxedType(array));
  }

  @Test
  void getValueRank() {
    assertEquals(-1, ArrayUtil.getValueRank(0));
    assertEquals(1, ArrayUtil.getValueRank(new int[1]));
    assertEquals(2, ArrayUtil.getValueRank(new int[1][1]));
    assertEquals(3, ArrayUtil.getValueRank(new int[1][1][1]));
  }

  // Unflattening an empty array with a non-zero dimension prefix must short-circuit to an empty
  // nested array in O(rank) rather than allocating inner arrays for the non-zero prefix.
  @Test
  void unflattenEmptyArrayShortCircuitsToEmptyNestedArray() {
    Object unflattened = ArrayUtil.unflatten(new Integer[0], new int[] {46340, 46340, 0});

    Integer[][][] result = assertInstanceOf(Integer[][][].class, unflattened);
    assertEquals(0, result.length);
    assertArrayEquals(new int[] {0, 0, 0}, ArrayUtil.getDimensions(result));
  }

  // Unflattening a high-rank array must allocate only one dimension per recursion level rather
  // than allocating a full multi-dimensional array at every recursive step.
  @Test
  void unflattenHighRankArrayAllocatesSingleLevelPerDimension() {
    int rank = 12;
    int[] dimensions = new int[rank];
    Arrays.fill(dimensions, 2);
    int totalElements = 1 << rank;

    int[] flat = new int[totalElements];
    for (int i = 0; i < totalElements; i++) {
      flat[i] = i;
    }

    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    assumeTrue(
        threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
        "per-thread allocation counters are not available");

    long before = threads.getCurrentThreadAllocatedBytes();
    Object unflattened = ArrayUtil.unflatten(flat, dimensions);
    long allocated = threads.getCurrentThreadAllocatedBytes() - before;

    assertArrayEquals(flat, (int[]) ArrayUtil.flatten(unflattened));
    // Single-level allocation for 4096 ints in a 12D binary tree takes under 256 KiB;
    // allocating full sub-arrays at every recursion level takes over 1 MiB.
    assertTrue(
        allocated < 512 * 1024,
        "expected single-level allocation under 512 KiB, allocated " + allocated + " bytes");
  }

  // Unflattening must validate non-negative dimensions and an exact element-count match.
  @Test
  void unflattenRejectsNegativeOrMismatchedDimensions() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ArrayUtil.unflatten(new Integer[0], new int[] {-1, 2}));
    assertThrows(
        IllegalArgumentException.class,
        () -> ArrayUtil.unflatten(new Integer[] {1, 2}, new int[] {2, 2}));
    assertThrows(
        IllegalArgumentException.class,
        () -> ArrayUtil.unflatten(new Integer[] {1}, new int[] {0, 2}));
  }
}
