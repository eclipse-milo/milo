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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelExType;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessLevelType;
import org.eclipse.milo.opcua.stack.core.types.structured.AccessRestrictionType;
import org.eclipse.milo.opcua.stack.core.types.structured.AlarmMask;
import org.eclipse.milo.opcua.stack.core.types.structured.AttributeWriteMask;
import org.eclipse.milo.opcua.stack.core.types.structured.DataSetFieldContentMask;
import org.eclipse.milo.opcua.stack.core.types.structured.DataSetFieldFlags;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EventNotifierType;
import org.eclipse.milo.opcua.stack.core.types.structured.JsonDataSetMessageContentMask;
import org.eclipse.milo.opcua.stack.core.types.structured.JsonNetworkMessageContentMask;
import org.eclipse.milo.opcua.stack.core.types.structured.LldpSystemCapabilitiesMap;
import org.eclipse.milo.opcua.stack.core.types.structured.LogRecordMask;
import org.eclipse.milo.opcua.stack.core.types.structured.PasswordOptionsMask;
import org.eclipse.milo.opcua.stack.core.types.structured.PermissionType;
import org.eclipse.milo.opcua.stack.core.types.structured.PubSubConfigurationRefMask;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.TrustListValidationOptions;
import org.eclipse.milo.opcua.stack.core.types.structured.UadpDataSetMessageContentMask;
import org.eclipse.milo.opcua.stack.core.types.structured.UadpNetworkMessageContentMask;
import org.eclipse.milo.opcua.stack.core.types.structured.UserConfigurationMask;
import org.junit.jupiter.api.Test;

class IntegerOptionSetDefinitionTest extends AbstractClientServerTest {

  /**
   * OPC 10000-3, 5.8.3 makes the DataTypeDefinition Attribute mandatory for subtypes of UInteger
   * that represent an OptionSet, and requires an EnumDefinition. Namespace 0's integer OptionSets
   * were loaded without one, so reading it returned Bad_AttributeIdInvalid (issue #2346).
   */
  @Test
  void integerOptionSetsReturnTheirEnumDefinition() throws UaException {
    Map<NodeId, EnumDefinition> expected = new LinkedHashMap<>();
    expected.put(NodeIds.PermissionType, PermissionType.definition());
    expected.put(NodeIds.AccessRestrictionType, AccessRestrictionType.definition());
    expected.put(NodeIds.AttributeWriteMask, AttributeWriteMask.definition());
    expected.put(NodeIds.AccessLevelType, AccessLevelType.definition());
    expected.put(NodeIds.EventNotifierType, EventNotifierType.definition());
    expected.put(NodeIds.AccessLevelExType, AccessLevelExType.definition());
    expected.put(NodeIds.DataSetFieldContentMask, DataSetFieldContentMask.definition());
    expected.put(NodeIds.UadpNetworkMessageContentMask, UadpNetworkMessageContentMask.definition());
    expected.put(NodeIds.UadpDataSetMessageContentMask, UadpDataSetMessageContentMask.definition());
    expected.put(NodeIds.JsonNetworkMessageContentMask, JsonNetworkMessageContentMask.definition());
    expected.put(NodeIds.JsonDataSetMessageContentMask, JsonDataSetMessageContentMask.definition());
    expected.put(NodeIds.DataSetFieldFlags, DataSetFieldFlags.definition());
    expected.put(NodeIds.LldpSystemCapabilitiesMap, LldpSystemCapabilitiesMap.definition());
    expected.put(NodeIds.LogRecordMask, LogRecordMask.definition());
    expected.put(NodeIds.TrustListValidationOptions, TrustListValidationOptions.definition());
    expected.put(NodeIds.PasswordOptionsMask, PasswordOptionsMask.definition());
    expected.put(NodeIds.UserConfigurationMask, UserConfigurationMask.definition());
    expected.put(NodeIds.PubSubConfigurationRefMask, PubSubConfigurationRefMask.definition());
    expected.put(NodeIds.AlarmMask, AlarmMask.definition());

    List<ReadValueId> readValueIds = new ArrayList<>();
    for (NodeId dataTypeId : expected.keySet()) {
      readValueIds.add(
          new ReadValueId(
              dataTypeId, AttributeId.DataTypeDefinition.uid(), null, QualifiedName.NULL_VALUE));
    }

    DataValue[] values = client.read(0.0, TimestampsToReturn.Neither, readValueIds).getResults();

    EncodingContext context = client.getStaticEncodingContext();
    List<String> mismatched = new ArrayList<>();
    int index = 0;

    for (Map.Entry<NodeId, EnumDefinition> entry : expected.entrySet()) {
      DataValue value = values[index++];

      Object definition = null;
      if (value.getValue().getValue() instanceof ExtensionObject xo) {
        definition = xo.decode(context);
      }

      // Binary encoding drops an empty LocalizedText locale, so compare what the wire carries.
      Object expectedOnWire = ExtensionObject.encode(context, entry.getValue()).decode(context);

      if (!expectedOnWire.equals(definition)) {
        mismatched.add(entry.getKey() + " " + value.getStatusCode());
      }
    }

    assertEquals(List.of(), mismatched);
  }
}
