/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.nodes.filters;

import static java.util.Objects.requireNonNull;

import java.util.*;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.access.FallbackUserRolePermissionsFilter;
import org.eclipse.milo.opcua.sdk.server.access.RolePermissionsSupport;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.jspecify.annotations.Nullable;

public class AttributeFilterChain {

  private static final AttributeFilter[] EMPTY_FILTERS = new AttributeFilter[0];
  private static final AttributeFilter DERIVED_FILTER =
      RolePermissionsSupport.derivedUserRolePermissionsFilter();

  // Keep this snapshot canonical. The built-in filter only derives session reads and delegates
  // every write to the raw setter, which also notifies observers.
  private static final AttributeFilter[] DEFAULT_FILTERS = {DERIVED_FILTER};

  private volatile AttributeFilter[] filters = EMPTY_FILTERS;

  /** Create an empty {@link AttributeFilterChain}. */
  public AttributeFilterChain() {}

  /**
   * Create an {@link AttributeFilterChain} with {@code filter} added to it.
   *
   * @param filter the filter to add.
   */
  public AttributeFilterChain(AttributeFilter filter) {
    filters = singleFilter(filter);
  }

  /**
   * Create an {@link AttributeFilterChain} with {@code filters} added to it.
   *
   * @param filters the filters to add.
   */
  public AttributeFilterChain(List<AttributeFilter> filters) {
    if (filters.size() == 1) {
      this.filters = singleFilter(filters.get(0));
    } else if (!filters.isEmpty()) {
      AttributeFilter[] copy = filters.toArray(new AttributeFilter[0]);
      for (AttributeFilter filter : copy) {
        requireNonNull(filter);
      }
      this.filters = copy;
    }
  }

  private static AttributeFilter[] singleFilter(AttributeFilter filter) {
    return filter == DERIVED_FILTER
        ? DEFAULT_FILTERS
        : new AttributeFilter[] {requireNonNull(filter)};
  }

  /**
   * Returns {@code true} if no {@link AttributeFilter}s are currently installed in this chain.
   *
   * @return {@code true} if this chain has no filters.
   */
  public boolean isEmpty() {
    return filters.length == 0;
  }

  /** Returns whether the node's built-in permission filter is the only installed filter. */
  public boolean hasDefaultFilters() {
    return filters == DEFAULT_FILTERS;
  }

  /**
   * Using the next {@link AttributeFilter} in the chain, get the value for the attribute identified
   * by {@code attributeId} from {@code node}.
   *
   * @param node the {@link UaNode} to get the attribute value from.
   * @param attributeId the {@link AttributeId} of the attribute to get the value of.
   * @return the value for the attribute identified by {@code attributeId} from {@code node}.
   */
  public Object getAttribute(UaNode node, AttributeId attributeId) {
    return getAttribute(null, node, attributeId);
  }

  /**
   * Using the next {@link AttributeFilter} in the chain, get the value for the attribute identified
   * by {@code attributeId} from {@code node}.
   *
   * @param session the {@link Session} the attribute request is originating from, if there is one.
   * @param node the {@link UaNode} to get the attribute value from.
   * @param attributeId the {@link AttributeId} of the attribute to get the value of.
   * @return the value for the attribute identified by {@code attributeId} from {@code node}.
   */
  public Object getAttribute(@Nullable Session session, UaNode node, AttributeId attributeId) {
    AttributeFilter[] current = filters;

    if (current.length == 0) {
      return node.getAttribute(attributeId);
    }
    if (current == DEFAULT_FILTERS) {
      return session == null
          ? node.getAttribute(attributeId)
          : RolePermissionsSupport.getDefaultAttribute(this, session, node, attributeId);
    }

    var ctx = new AttributeFilterContext(session, node, current, 1);

    Object value = current[0].getAttribute(ctx, attributeId);

    if (ctx.isObservable()) {
      node.fireAttributeChanged(attributeId, value);
    }

    return value;
  }

  /**
   * Read the value for the attribute identified by {@code attributeId} from {@code node}.
   *
   * @param session the {@link Session} the attribute request is originating from, if there is one.
   * @param node the {@link UaNode} to read the attribute value from.
   * @param attributeId the {@link AttributeId} of the attribute to read the value of.
   * @return the value for the attribute identified by {@code attributeId} from {@code node}.
   * @throws UaException if the attribute cannot be read.
   */
  public Object readAttribute(@Nullable Session session, UaNode node, AttributeId attributeId)
      throws UaException {

    AttributeFilter[] current = filters;

    if (current.length == 0) {
      return node.getAttribute(attributeId);
    }
    if (current == DEFAULT_FILTERS) {
      return session == null
          ? node.getAttribute(attributeId)
          : RolePermissionsSupport.getDefaultAttribute(this, session, node, attributeId);
    }

    var ctx = new AttributeFilterContext(session, node, current, 1);

    Object value = current[0].readAttribute(ctx, attributeId);

    if (ctx.isObservable()) {
      node.fireAttributeChanged(attributeId, value);
    }

    return value;
  }

  /**
   * Set the value for the attribute identified by {@code attributeId}.
   *
   * @param node the {@link UaNode} to set the attribute value on.
   * @param attributeId the {@link AttributeId} of the attribute to set the value of.
   * @param value the value to set.
   */
  public void setAttribute(UaNode node, AttributeId attributeId, Object value) {
    setAttribute(null, node, attributeId, value);
  }

  /**
   * Set the value for the attribute identified by {@code attributeId}.
   *
   * @param session the {@link Session} the attribute request is originating from, if there is one.
   * @param node the {@link UaNode} to set the attribute value on.
   * @param attributeId the {@link AttributeId} of the attribute to set the value of.
   * @param value the value to set.
   */
  public void setAttribute(
      @Nullable Session session, UaNode node, AttributeId attributeId, Object value) {

    AttributeFilter[] current = filters;

    if (current.length == 0 || current == DEFAULT_FILTERS) {
      node.setAttribute(attributeId, value);
      return;
    }

    var ctx = new AttributeFilterContext(session, node, current, 1);

    current[0].setAttribute(ctx, attributeId, value);
  }

  /**
   * Write the value for the attribute identified by {@code attributeId}.
   *
   * @param session the {@link Session} the attribute request is originating from, if there is one.
   * @param node the {@link UaNode} to write the attribute value on.
   * @param attributeId the {@link AttributeId} of the attribute to write the value of.
   * @param value the value to write.
   * @throws UaException if the attribute cannot be written.
   */
  public void writeAttribute(
      @Nullable Session session, UaNode node, AttributeId attributeId, Object value)
      throws UaException {

    AttributeFilter[] current = filters;

    if (current.length == 0 || current == DEFAULT_FILTERS) {
      node.setAttribute(attributeId, value);
      return;
    }

    var ctx = new AttributeFilterContext(session, node, current, 1);

    current[0].writeAttribute(ctx, attributeId, value);
  }

  /**
   * Add {@code attributeFilter} to the front of this filter chain.
   *
   * @param attributeFilter the {@link AttributeFilter} to add.
   * @return this {@link AttributeFilterChain}.
   */
  public synchronized AttributeFilterChain addFirst(AttributeFilter attributeFilter) {
    requireNonNull(attributeFilter);
    AttributeFilter[] current = filters;
    if (current.length == 0) {
      filters = singleFilter(attributeFilter);
      return this;
    }

    AttributeFilter[] updated = new AttributeFilter[current.length + 1];
    updated[0] = attributeFilter;
    System.arraycopy(current, 0, updated, 1, current.length);
    filters = updated;

    return this;
  }

  /**
   * Add {@code attributeFilters} (sequentially) to the front of this filter chain.
   *
   * @param attributeFilters the {@link AttributeFilter}s to add.
   * @return this {@link AttributeFilterChain}.
   */
  public synchronized AttributeFilterChain addFirst(AttributeFilter... attributeFilters) {
    for (AttributeFilter filter : attributeFilters) {
      addFirst(filter);
    }

    return this;
  }

  /**
   * Add {@code attributeFilters} (sequentially) to the front of this filter chain.
   *
   * @param attributeFilters the {@link AttributeFilter}s to add.
   * @return this {@link AttributeFilterChain}.
   */
  public synchronized AttributeFilterChain addFirst(Collection<AttributeFilter> attributeFilters) {
    for (AttributeFilter filter : attributeFilters) {
      addFirst(filter);
    }

    return this;
  }

  /**
   * Add {@code attributeFilter} to the end of this filter chain.
   *
   * @param attributeFilter the {@link AttributeFilter} to add.
   * @return this {@link AttributeFilterChain}.
   */
  public synchronized AttributeFilterChain addLast(AttributeFilter attributeFilter) {
    requireNonNull(attributeFilter);
    AttributeFilter[] current = filters;
    if (current.length == 0) {
      filters = singleFilter(attributeFilter);
      return this;
    }

    AttributeFilter[] updated = Arrays.copyOf(current, current.length + 1);
    updated[current.length] = attributeFilter;
    filters = updated;

    return this;
  }

  /**
   * Add {@code attributeFilters} (sequentially) to the end of this filter chain.
   *
   * @param attributeFilters the {@link AttributeFilter}s to add.
   * @return this {@link AttributeFilterChain}.
   */
  public synchronized AttributeFilterChain addLast(AttributeFilter... attributeFilters) {
    if (attributeFilters.length == 0) {
      return this;
    }
    if (attributeFilters.length == 1) {
      return addLast(attributeFilters[0]);
    }
    for (AttributeFilter filter : attributeFilters) {
      requireNonNull(filter);
    }
    AttributeFilter[] current = filters;
    AttributeFilter[] updated = Arrays.copyOf(current, current.length + attributeFilters.length);
    System.arraycopy(attributeFilters, 0, updated, current.length, attributeFilters.length);
    filters = updated;

    return this;
  }

  /**
   * Add {@code attributeFilters} (sequentially) to the end of this filter chain.
   *
   * @param attributeFilters the {@link AttributeFilter}s to add.
   * @return this {@link AttributeFilterChain}.
   */
  public synchronized AttributeFilterChain addLast(Collection<AttributeFilter> attributeFilters) {
    if (attributeFilters.isEmpty()) {
      return this;
    }
    AttributeFilter[] added = attributeFilters.toArray(new AttributeFilter[0]);
    return addLast(added);
  }

  /**
   * Remove {@code attributeFilter} from this filter chain.
   *
   * @param attributeFilter the {@link AttributeFilter} to remove.
   * @return this {@link AttributeFilterChain}.
   */
  public synchronized AttributeFilterChain remove(AttributeFilter attributeFilter) {
    requireNonNull(attributeFilter);
    AttributeFilter[] current = filters;
    int index = -1;
    for (int i = 0; i < current.length; i++) {
      if (attributeFilter.equals(current[i])) {
        index = i;
        break;
      }
    }
    if (index >= 0) {
      if (current.length == 1) {
        filters = EMPTY_FILTERS;
      } else if (current.length == 2) {
        filters = singleFilter(current[1 - index]);
      } else {
        AttributeFilter[] updated = new AttributeFilter[current.length - 1];
        System.arraycopy(current, 0, updated, 0, index);
        System.arraycopy(current, index + 1, updated, index, current.length - index - 1);
        filters = updated;
      }
    }
    return this;
  }

  /**
   * Returns whether a fallback permission filter other than {@code excluded} is installed. Pass
   * {@code null} to include every filter. Exclusion uses identity.
   */
  public boolean hasFallbackUserRolePermissionsFilter(@Nullable AttributeFilter excluded) {
    for (AttributeFilter filter : filters) {
      if (filter != excluded && filter instanceof FallbackUserRolePermissionsFilter) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns the first non-null policy from the fallback filters in chain order, or {@code null} if
   * none applies. Changes to the chain take effect on the next traversal.
   */
  public RolePermissionType @Nullable [] getFallbackUserRolePermissions(
      Session session, UaNode node) {
    for (AttributeFilter filter : filters) {
      if (filter instanceof FallbackUserRolePermissionsFilter fallback) {
        RolePermissionType[] permissions = fallback.getFallbackUserRolePermissions(session, node);
        if (permissions != null) {
          return permissions;
        }
      }
    }
    return null;
  }

  /**
   * Get a List containing all the {@link AttributeFilter}s belonging to this chain.
   *
   * @return a List containing all the {@link AttributeFilter}s belonging to this chain.
   */
  public List<AttributeFilter> getFilters() {
    AttributeFilter[] current = filters;
    if (current.length == 0) {
      return Collections.emptyList();
    } else {
      return new ArrayList<>(Arrays.asList(current));
    }
  }
}
