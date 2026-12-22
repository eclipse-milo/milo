/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.junit.jupiter.api.Test;

class UriArrayTest {

  UriArray<UShort> array =
      new UriArray<>() {
        @Override
        protected UShort create(Number index) {
          return UShort.valueOf(index.intValue());
        }
      };

  @Test
  void add() {
    assertEquals(0, array.add("foo").intValue());
    assertEquals(1, array.add("bar").intValue());
    // duplicate URI not added twice, returns same index as before
    assertEquals(1, array.add("bar").intValue());
  }

  @Test
  void get() {
    array.add("foo");
    assertEquals("foo", array.get(0));
    array.add("bar");
    assertEquals("bar", array.get(1));
  }

  @Test
  void getIndex() {
    array.add("foo");
    array.add("bar");

    UShort indexOfFoo = array.getIndex("foo");
    assertNotNull(indexOfFoo);
    assertEquals(0, indexOfFoo.intValue());

    UShort indexOfBar = array.getIndex("bar");
    assertNotNull(indexOfBar);
    assertEquals(1, indexOfBar.intValue());
  }

  @Test
  void set() {
    array.add("foo");
    array.add("bar");
    assertEquals("bar", array.get(1));

    array.set(1, "baz");
    assertEquals("baz", array.get(1));
  }

  // Indices are looked up by URI too, so a URI at two indices would lose one of them.
  @Test
  void setRejectsAUriPresentAtAnotherIndex() {
    array.add("foo");
    array.add("bar");

    assertThrows(IllegalArgumentException.class, () -> array.set(1, "foo"));
    assertArrayEquals(new String[] {"foo", "bar"}, array.toArray());
  }

  // Looking up a URI that was replaced must not find the index that now has another URI.
  @Test
  void setForgetsTheUriItReplaces() {
    array.add("foo");
    array.set(0, "bar");

    assertNull(array.getIndex("foo"));
    assertEquals(1, array.add("foo").intValue());
  }

  /**
   * The client replaces its tables while other threads use them to decode NodeIds. Such a thread
   * must see the old URIs or the new ones, never a table that is empty or half full.
   */
  @Test
  void setAllShowsNothingBeforeItHasEveryUri() {
    List<String> before = List.of("ns0", "a", "b", "c");
    List<String> after = List.of("ns0", "c", "b", "a", "d");
    array.setAll(before);

    // A list that looks at the table each time setAll takes a URI from it.
    var seen = new ArrayList<List<String>>();
    array.setAll(
        new AbstractList<>() {
          @Override
          public String get(int index) {
            seen.add(List.of(array.toArray()));
            return after.get(index);
          }

          @Override
          public int size() {
            return after.size();
          }
        });

    assertEquals(Collections.nCopies(after.size(), before), seen);
    assertEquals(after, List.of(array.toArray()));
    assertEquals(3, array.getIndex("a").intValue());
  }

  @Test
  void toArray() {
    array.add("foo");
    array.add("bar");
    array.add("baz");

    assertArrayEquals(new String[] {"foo", "bar", "baz"}, array.toArray());
  }
}
