/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.typetree;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.core.typetree.AbstractDataTypeTreeTest;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.junit.jupiter.api.Test;

public class ClientDataTypeTreeTest extends AbstractDataTypeTreeTest {

  @Override
  protected DataTypeTree getDataTypeTree() throws UaException {
    return client.getDataTypeTree();
  }

  @Test
  void buildAsync() throws Exception {
    DataTypeTree tree = DataTypeTreeBuilder.buildAsync(client).get(10, TimeUnit.SECONDS);
    assertTrue(tree.isSubtypeOf(NodeIds.Int32, NodeIds.Number));
  }
}
