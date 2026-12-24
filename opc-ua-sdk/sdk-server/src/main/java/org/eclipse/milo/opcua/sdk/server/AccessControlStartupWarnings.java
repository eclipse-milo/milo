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

import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.access.DefaultAccessController;
import org.eclipse.milo.opcua.sdk.server.model.objects.NamespaceMetadataType;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Warns, once at startup, about permissions the application has configured that the {@link
 * DefaultAccessController} does not enforce. A server with another AccessController gets no
 * warnings, since that one may enforce them.
 *
 * <p>Only what is set on the Nodes of registered NodeManagers by then is seen, whether by the
 * application or by a NodeSet it loaded. Nodes added later are not. The standard Nodes have none of
 * these permissions unless the application sets them. A failure to look is logged and does not stop
 * the startup.
 */
final class AccessControlStartupWarnings {

  private static final Logger LOGGER = LoggerFactory.getLogger(AccessControlStartupWarnings.class);

  private static final QualifiedName DEFAULT_ROLE_PERMISSIONS =
      new QualifiedName(0, NamespaceMetadataType.DEFAULT_ROLE_PERMISSIONS.getBrowseName());

  private static final QualifiedName DEFAULT_ACCESS_RESTRICTIONS =
      new QualifiedName(0, NamespaceMetadataType.DEFAULT_ACCESS_RESTRICTIONS.getBrowseName());

  private AccessControlStartupWarnings() {}

  static void log(OpcUaServer server) {
    if (!(server.getAccessController() instanceof DefaultAccessController)) {
      return;
    }

    try {
      if (server.getRoleMapper().isEmpty()) {
        warnAboutRolePermissions(server.getAddressSpaceManager());
      }

      warnAboutNamespaceDefaults(server.getAddressSpaceManager());
    } catch (RuntimeException e) {
      LOGGER.debug("Could not look for permissions that are not enforced", e);
    }
  }

  /** Without a {@link RoleMapper}, most of a Node's RolePermissions are not enforced. */
  private static void warnAboutRolePermissions(AddressSpaceManager addressSpaceManager) {
    addressSpaceManager
        .findManagedNode(node -> node.getAttribute(AttributeId.RolePermissions) != null)
        .ifPresent(node ->
            LOGGER.warn(
                "RolePermissions are configured (on Node {}, for example) but no RoleMapper is."
                    + " Without one, the default AccessController of Milo 1.x does not enforce"
                    + " most Permissions, Browse, Read, Write, and Call included. Set one with"
                    + " OpcUaServerConfigBuilder.setRoleMapper(). Milo 2.0 will always enforce"
                    + " RolePermissions, since every Session has at least the Anonymous Role"
                    + " (OPC 10000-3 §4.9.1).",
                node.getAttribute(AttributeId.NodeId)));
  }

  /**
   * The defaults in the metadata of a namespace are published but never enforced, with a {@link
   * RoleMapper} or without.
   */
  private static void warnAboutNamespaceDefaults(AddressSpaceManager addressSpaceManager) {
    addressSpaceManager
        .getManagedReferences(NodeIds.Server_Namespaces, Reference::isForward)
        .stream()
        .flatMap(
            reference -> addressSpaceManager.getManagedNode(reference.getTargetNodeId()).stream())
        .filter(AccessControlStartupWarnings::hasDefaults)
        .findFirst()
        .ifPresent(metadata ->
            LOGGER.warn(
                "The metadata of a namespace has default permissions or AccessRestrictions (Node"
                    + " {}, for example). The default AccessController of Milo 1.x does not apply"
                    + " them to the Nodes of the namespace. Set RolePermissions and"
                    + " AccessRestrictions on each Node they are meant for.",
                metadata.getNodeId()));
  }

  /** Whether {@code metadata} has defaults that would deny something if they were enforced. */
  private static boolean hasDefaults(UaNode metadata) {
    if (metadata.getProperty(DEFAULT_ROLE_PERMISSIONS).orElse(null) instanceof Object[] permissions
        && permissions.length > 0) {

      return true;
    }

    // A UInt16 if a NodeSet set it, and an AccessRestrictionType if the application did.
    Object value = metadata.getProperty(DEFAULT_ACCESS_RESTRICTIONS).orElse(null);
    if (value instanceof UShort bits) {
      value = new AccessRestrictionType(bits);
    }

    return value instanceof AccessRestrictionType restrictions
        && (restrictions.getSigningRequired() || restrictions.getEncryptionRequired());
  }
}
