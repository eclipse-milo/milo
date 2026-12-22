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

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UNumber;
import org.jspecify.annotations.Nullable;

/** Manages an array of URIs and provides bidirectional access to the URIs their indices. */
public abstract class UriArray<I extends UNumber> {

  /** Index at which the array is full. */
  private static final int LIMIT = 65535;

  // Each entry is in both maps. Guarded by this.
  private Map<I, String> urisByIndex = new HashMap<>();
  private Map<String, I> indicesByUri = new HashMap<>();

  /**
   * Add a URI and return the index.
   *
   * <p>If the URI is not already present the next available index is assigned, otherwise the
   * current index is returned.
   *
   * @param uri the namespace URI to add.
   * @return the index assigned to the URI.
   */
  public synchronized I add(String uri) {
    if (indicesByUri.containsKey(uri)) {
      return indicesByUri.get(uri);
    } else {
      I index = create(0);

      while (urisByIndex.containsKey(index)) {
        index = create(index.intValue() + 1);
        if (index.intValue() == LIMIT) {
          throw new UaRuntimeException(StatusCodes.Bad_InternalError, "uri table full");
        }
      }
      put(index, uri);

      return index;
    }
  }

  /**
   * Get the URI at {@code index}, or {@code null} if there isn't one.
   *
   * @param index the index of the URI to get.
   * @return the URI at {@code index}, or {@code null} if there isn't one.
   */
  public synchronized String get(Number index) {
    return get(create(index));
  }

  /**
   * Get the URI at {@code index}, or {@code null} if there isn't one.
   *
   * @param index the index of the URI to get.
   * @return the URI at {@code index}, or {@code null} if there isn't one.
   */
  public synchronized String get(I index) {
    return urisByIndex.get(index);
  }

  /**
   * @param uri the URI to look up.
   * @return the index of the URI, or {@code null} if it is not present.
   */
  public synchronized @Nullable I getIndex(String uri) {
    return indicesByUri.get(uri);
  }

  /**
   * Replace the URI at {@code index} with {@code uri}.
   *
   * @param index the index to replace.
   * @param uri the URI to replace with.
   * @return the previous URI at {@code index}, or {@code null} if there was none.
   * @throws IllegalArgumentException if {@code uri} is present at another index.
   */
  public synchronized String set(Number index, String uri) {
    return put(create(index), uri);
  }

  /**
   * Replace the URI at {@code index} with {@code uri}.
   *
   * @param index the index to replace.
   * @param uri the URI to replace with.
   * @return the previous URI at {@code index}, or {@code null} if there was none.
   * @throws IllegalArgumentException if {@code uri} is present at another index.
   */
  public synchronized String set(I index, String uri) {
    return put(index, uri);
  }

  private String put(I index, String uri) {
    if (indicesByUri.containsKey(uri) && !Objects.equals(indicesByUri.get(uri), index)) {
      throw new IllegalArgumentException("uri already present: " + uri);
    }

    String previousUri = urisByIndex.put(index, uri);
    indicesByUri.remove(previousUri, index);
    indicesByUri.put(uri, index);

    return previousUri;
  }

  /**
   * Replace every URI in one step.
   *
   * <p>The first of {@code uris} gets index 0, the second index 1, and so on. A repeated URI keeps
   * its first index. No other thread sees the array in between, and a call that fails changes
   * nothing.
   *
   * <p>Nothing of the old content stays. For a {@link NamespaceTable}, {@code uris} has to start
   * with the OPC UA namespace.
   *
   * @param uris the new URIs, in the order of their indices.
   * @throws UaRuntimeException if there are more than 65,535 different URIs.
   */
  public void setAll(List<String> uris) {
    var newUrisByIndex = new HashMap<I, String>();
    var newIndicesByUri = new HashMap<String, I>();

    for (String uri : uris) {
      if (newIndicesByUri.containsKey(uri)) {
        continue;
      }

      if (newUrisByIndex.size() == LIMIT) {
        throw new UaRuntimeException(StatusCodes.Bad_InternalError, "uri table full");
      }

      I index = create(newUrisByIndex.size());
      newUrisByIndex.put(index, uri);
      newIndicesByUri.put(uri, index);
    }

    synchronized (this) {
      urisByIndex = newUrisByIndex;
      indicesByUri = newIndicesByUri;
    }
  }

  /**
   * @return an array of registered URIs, ordered by index ascending.
   */
  public synchronized String[] toArray() {
    return urisByIndex.entrySet().stream()
        .sorted(Comparator.comparingInt(e -> e.getKey().intValue()))
        .map(Map.Entry::getValue)
        .toArray(String[]::new);
  }

  /**
   * Create a new index of type {@link I} from {@code index}.
   *
   * @param index the index to create.
   * @return the new index.
   */
  protected abstract I create(Number index);
}
