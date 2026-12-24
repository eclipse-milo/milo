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

import java.util.Optional;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.events.EventContentFilter;
import org.eclipse.milo.opcua.sdk.server.events.FilterContext;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilterResult;

/** The Session for which a monitored item's filter is checked or evaluated. */
public record SessionFilterContext(OpcUaServer server, Session session) implements FilterContext {
  @Override
  public OpcUaServer getServer() {
    return server;
  }

  @Override
  public Optional<Session> getSession() {
    return Optional.of(session);
  }

  /** Resolve the filter's Nodes before ModifyMonitoredItems takes the Subscription lock. */
  public ValidatedFilter validate(EventFilter filter) throws UaException {
    return new ValidatedFilter(filter, EventContentFilter.validate(this, filter));
  }

  /** Carries the validation result through the existing monitored item modification API. */
  public static final class ValidatedFilter extends EventFilter {
    private final EventFilterResult result;

    private ValidatedFilter(EventFilter filter, EventFilterResult result) {
      super(filter.getSelectClauses(), filter.getWhereClause());
      this.result = result;
    }

    public EventFilterResult result() {
      return result;
    }
  }
}
