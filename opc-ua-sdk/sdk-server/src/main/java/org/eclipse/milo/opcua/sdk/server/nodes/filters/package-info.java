/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

/**
 * Each {@link org.eclipse.milo.opcua.sdk.server.nodes.UaNode} owns a filter chain. An attribute
 * operation sees the filters in order as they were when it began. A filter can supply a value or
 * delegate through its {@link
 * org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext}. Delegate reads and
 * writes through the corresponding read and write methods so downstream filters can report
 * failures. The last step calls the node's raw attribute accessor.
 *
 * <p>Nodes start with a filter that derives user access attributes for a Session. A filter added
 * with {@code addLast} supplies the value that permissions can narrow. A filter added with {@code
 * addFirst} can answer before that narrowing takes place. The access controller checks permissions
 * independently. A standalone chain starts empty.
 */
package org.eclipse.milo.opcua.sdk.server.nodes.filters;
