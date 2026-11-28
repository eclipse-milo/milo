/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.typetree;

import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.core.typetree.AbstractDataTypeTreeTest;
import org.eclipse.milo.opcua.sdk.core.typetree.AbstractObjectTypeTreeTest;
import org.eclipse.milo.opcua.sdk.core.typetree.AbstractVariableTypeTreeTest;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.sdk.core.typetree.VariableTypeTree;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;

public class ServerTypeTreeTest {

  private static OpcUaServer sharedServer;

  @BeforeAll
  static void startSharedServer() {
    OpcUaServerConfig config =
        OpcUaServerConfig.builder().setCertificateManager(new DefaultCertificateManager()).build();
    sharedServer = new OpcUaServer(config, transportProfile -> null);
  }

  @AfterAll
  static void stopSharedServer() throws Exception {
    if (sharedServer != null) {
      sharedServer.shutdown().get(10, TimeUnit.SECONDS);
      sharedServer = null;
    }
  }

  @Nested
  class DataTypeTreeTests extends AbstractDataTypeTreeTest {

    @Override
    @BeforeAll
    public void startClientAndServer() {}

    @Override
    @AfterAll
    public void stopClientAndServer() {}

    @Override
    protected DataTypeTree getDataTypeTree() {
      return sharedServer.getDataTypeTree();
    }
  }

  @Nested
  class ObjectTypeTreeTests extends AbstractObjectTypeTreeTest {

    @Override
    @BeforeAll
    public void startClientAndServer() {}

    @Override
    @AfterAll
    public void stopClientAndServer() {}

    @Override
    protected ObjectTypeTree getObjectTypeTree() {
      return sharedServer.getObjectTypeTree();
    }
  }

  @Nested
  class VariableTypeTreeTests extends AbstractVariableTypeTreeTest {

    @Override
    @BeforeAll
    public void startClientAndServer() {}

    @Override
    @AfterAll
    public void stopClientAndServer() {}

    @Override
    protected VariableTypeTree getVariableTypeTree() {
      return sharedServer.getVariableTypeTree();
    }
  }
}
