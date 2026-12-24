/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType.Field.SessionRequired;
import static org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType.Field.SigningRequired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.server.access.AccessController;
import org.eclipse.milo.opcua.sdk.server.model.objects.NamespaceMetadataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;

/**
 * The server logs a WARN when it starts if the application has configured permissions that are not
 * enforced: RolePermissions without the {@link RoleMapper} most of them need to take effect, or
 * defaults for a namespace. These tests read what slf4j-simple, this module's SLF4J binding, writes
 * to {@link System#err}.
 */
@Isolated
class AccessControlStartupWarningsTest {

  private static final String CAPTURE_PROBE = "server-log-capture-probe";

  // A WARN from a server that has a RoleMapper, or whose application configured no
  // RolePermissions, would be a false alarm. The second is the common case: the RolePermissions
  // the standard Nodes come with must not count as configured by the application.
  @ParameterizedTest
  @CsvSource({"true, false, 1", "true, true, 0", "false, false, 0"})
  void warnsOnceAtStartupWhenRolePermissionsHaveNoRoleMapper(
      boolean rolePermissions, boolean roleMapper, int warnings) throws Exception {

    OpcUaServer server = newServer(roleMapper);

    if (rolePermissions) {
      server
          .getAddressSpaceManager()
          .getManagedNode(NodeIds.ObjectsFolder)
          .orElseThrow()
          .setRolePermissions(browseForObservers());
    }

    assertEquals(warnings, warnings(stderrOfStartup(server)));
  }

  // The server only looks through the application's Nodes to give advice. A NodeManager that cannot
  // list its Nodes must not stop the startup, or hide the RolePermissions of the Nodes in others.
  @Test
  void aNodeManagerThatCannotListItsNodesIsPassedOver() throws Exception {
    OpcUaServer server = newServer(false);

    var unlistable =
        new UaNodeManager() {
          @Override
          public List<UaNode> getNodes() {
            throw new UnsupportedOperationException("the Nodes are in a database");
          }
        };
    server.getAddressSpaceManager().register(unlistable);

    UaNode restricted = mock(UaNode.class);
    when(restricted.getAttribute(AttributeId.RolePermissions))
        .thenReturn(new RolePermissionType[0]);

    var other =
        new UaNodeManager() {
          @Override
          public List<UaNode> getNodes() {
            return List.of(restricted);
          }
        };
    server.getAddressSpaceManager().register(other);

    assertEquals(1, warnings(stderrOfStartup(server)));
  }

  // Nothing else tells the application that these defaults have no effect. A NodeSet often has the
  // Properties with a value that denies nothing, and those must not cause a WARN.
  @ParameterizedTest
  @MethodSource
  void warnsOnceAtStartupAboutNamespaceDefaults(
      Consumer<NamespaceMetadataTypeNode> defaults, int warnings) throws Exception {

    OpcUaServer server = newServer(true);
    defaults.accept(namespaceMetadata(server));

    assertEquals(warnings, namespaceDefaultWarnings(stderrOfStartup(server)));
  }

  static Stream<Arguments> warnsOnceAtStartupAboutNamespaceDefaults() {
    return Stream.of(
        namespaceDefaults(m -> m.setDefaultRolePermissions(browseForObservers()), 1),
        namespaceDefaults(m -> m.setDefaultRolePermissions(new RolePermissionType[0]), 0),
        namespaceDefaults(
            m -> m.setDefaultAccessRestrictions(AccessRestrictionType.of(SigningRequired)), 1),
        namespaceDefaults(
            m -> m.setDefaultAccessRestrictions(AccessRestrictionType.of(SessionRequired)), 0),
        // As a NodeSet has it.
        namespaceDefaults(
            m ->
                m.getDefaultAccessRestrictionsNode()
                    .setValue(new DataValue(new Variant(ushort(1)))),
            1));
  }

  private static Arguments namespaceDefaults(
      Consumer<NamespaceMetadataTypeNode> defaults, int warnings) {

    return Arguments.of(defaults, warnings);
  }

  // Another AccessController may enforce what the default one does not, so the advice in these
  // WARNs would be wrong, and the application could not turn them off.
  @Test
  void doesNotWarnAServerWithItsOwnAccessController() throws Exception {
    OpcUaServer server =
        newServer(config -> config.setAccessControllerFactory(s -> mock(AccessController.class)));

    NamespaceMetadataTypeNode metadata = namespaceMetadata(server);
    metadata.setRolePermissions(browseForObservers());
    metadata.setDefaultRolePermissions(browseForObservers());

    String log = stderrOfStartup(server);

    assertEquals(0, warnings(log) + namespaceDefaultWarnings(log));
  }

  private static NamespaceMetadataTypeNode namespaceMetadata(OpcUaServer server) {
    return (NamespaceMetadataTypeNode)
        server
            .getAddressSpaceManager()
            .getManagedNode(NodeIds.OPCUANamespaceMetadata)
            .orElseThrow();
  }

  private static RolePermissionType[] browseForObservers() {
    return new RolePermissionType[] {
      new RolePermissionType(
          NodeIds.WellKnownRole_Observer, PermissionType.of(PermissionType.Field.Browse))
    };
  }

  private static long namespaceDefaultWarnings(String log) {
    return log.lines().filter(line -> line.contains("The metadata of a namespace")).count();
  }

  private static long warnings(String log) {
    return log.lines().filter(line -> line.contains("but no RoleMapper is")).count();
  }

  private static String stderrOfStartup(OpcUaServer server) throws Exception {
    PrintStream original = System.err;
    var captured = new ByteArrayOutputStream();

    System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
    try {
      server.startup().get(10, TimeUnit.SECONDS);

      LoggerFactory.getLogger(OpcUaServer.class).warn(CAPTURE_PROBE);
    } finally {
      System.setErr(original);
      server.shutdown().get(10, TimeUnit.SECONDS);
    }

    String log = captured.toString(StandardCharsets.UTF_8);
    assertTrue(log.contains(CAPTURE_PROBE), "control: the server's WARNs are captured");

    return log;
  }

  private static OpcUaServer newServer(boolean roleMapper) {
    return newServer(config -> {
      if (roleMapper) {
        config.setRoleMapper(identity -> List.of());
      }
    });
  }

  private static OpcUaServer newServer(Consumer<OpcUaServerConfigBuilder> customizer) {
    EndpointConfig endpoint =
        EndpointConfig.newBuilder()
            .setBindAddress("127.0.0.1")
            .setBindPort(4840)
            .setHostname("localhost")
            .setPath("/milo")
            .setSecurityPolicy(SecurityPolicy.None)
            .setSecurityMode(MessageSecurityMode.None)
            .addTokenPolicy(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS)
            .build();

    OpcUaServerConfigBuilder config =
        OpcUaServerConfig.builder()
            .setApplicationUri("urn:eclipse:milo:test:server")
            .setApplicationName(LocalizedText.english("test server"))
            .setProductUri("urn:eclipse:milo:test")
            .setCertificateManager(new DefaultCertificateManager())
            .setEndpoints(Set.of(endpoint));

    customizer.accept(config);

    return new OpcUaServer(config.build(), transportProfile -> new UnboundTransport());
  }

  private static class UnboundTransport implements OpcServerTransport {

    @Override
    public void bind(ServerApplicationContext applicationContext, InetSocketAddress bindAddress) {}

    @Override
    public void unbind() {}
  }
}
