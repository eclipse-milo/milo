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

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.WriteMask;
import org.eclipse.milo.opcua.sdk.core.types.DynamicStructType;
import org.eclipse.milo.opcua.sdk.core.types.codec.DynamicCodecFactory;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.model.objects.DataTypeEncodingTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaServerNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilters;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.DataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaDefaultBinaryEncoding;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaDefaultJsonEncoding;
import org.eclipse.milo.opcua.stack.core.encoding.xml.OpcUaDefaultXmlEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeEncoding;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.DataTypeDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumField;
import org.eclipse.milo.opcua.stack.core.types.structured.EnumValueType;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureField;
import org.eclipse.milo.opcua.stack.core.types.structured.ThreeDCartesianCoordinates;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.junit.jupiter.api.Test;

class WriteValueDataTypeTest extends AbstractClientServerTest {

  private static final ExtensionObject RANGE =
      ExtensionObject.encode(DefaultEncodingContext.INSTANCE, new Range(1.0, 2.0));

  private static final ExtensionObject EU_INFORMATION =
      ExtensionObject.encode(
          DefaultEncodingContext.INSTANCE,
          new EUInformation(
              "http://www.opcfoundation.org/UA/units/un/cefact",
              4408652,
              LocalizedText.english("°C"),
              LocalizedText.english("degree Celsius")));

  private static final ExtensionObject THREE_D_COORDS =
      ExtensionObject.encode(
          DefaultEncodingContext.INSTANCE, new ThreeDCartesianCoordinates(1.0, 2.0, 3.0));

  private static final ExtensionObject ENUM_FIELD =
      ExtensionObject.encode(
          DefaultEncodingContext.INSTANCE,
          new EnumField(1L, LocalizedText.english("One"), LocalizedText.NULL_VALUE, "One"));

  private NodeId rangeId;
  private NodeId rangeAllowNullsId;
  private NodeId rangeArrayId;
  private NodeId rangeMatrixId;
  private NodeId structureId;
  private NodeId cartesianCoordinatesId;
  private NodeId enumValueTypeId;
  private NodeId opaqueStructId;
  private NodeId opaqueStructEncodingId;
  private NodeId altEncodedStructVarId;
  private NodeId altEncodedStructCustomEncodingId;
  private NodeId definitionOnlyStructVarId;
  private NodeId definitionOnlyStructEncodingId;
  private NodeId compactStructTypeId;
  private NodeId compactStructEncodingId;
  private NodeId compactStructVarId;
  private NodeId retainedStructTypeId;
  private NodeId retainedStructOldEncodingId;
  private NodeId retainedStructVarId;
  private NodeId liveDefaultStructTypeId;
  private NodeId liveDefaultStructInitialEncodingId;
  private NodeId recursiveStructTypeId;
  private NodeId recursiveStructEncodingId;
  private NodeId recursiveStructVarId;
  private NodeId outerEnvelopeTypeId;
  private NodeId outerEnvelopeEncodingId;
  private NodeId outerEnvelopeVarId;
  private NodeId dynamicInnerEncodingId;
  private NodeId uintOptionSetVarId;
  private NodeId structuredOptionSetVarId;
  private NodeId structuredOptionSetEncodingId;
  private NodeId serverStateId;
  private NodeId serverStateArrayId;
  private NodeId serverStateMatrixId;
  private NodeId enumStringsOnlyVarId;
  private NodeId enumValuesOnlyVarId;
  private NodeId mutableEnumValuesTypeId;
  private NodeId mutableEnumValuesVarId;
  private NodeId filteredEnumTypeId;
  private NodeId filteredEnumVarId;
  private byte[] filteredEnumBytes;
  private AtomicReference<DataValue> filteredEnumValueRef;
  private NodeId unconstrainedEnumVarId;
  private NodeId writableNodeClassId;

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    rangeId = addVariable(namespace, "Range", NodeIds.Range, ValueRanks.Scalar);
    rangeAllowNullsId =
        addVariable(namespace, "RangeAllowNulls", NodeIds.Range, ValueRanks.Scalar, true);
    rangeArrayId = addVariable(namespace, "RangeArray", NodeIds.Range, ValueRanks.OneDimension);
    rangeMatrixId = addVariable(namespace, "RangeMatrix", NodeIds.Range, 2);
    structureId = addVariable(namespace, "Structure", NodeIds.Structure, ValueRanks.Scalar);
    cartesianCoordinatesId =
        addVariable(
            namespace, "CartesianCoordinates", NodeIds.CartesianCoordinates, ValueRanks.Scalar);
    enumValueTypeId =
        addVariable(namespace, "EnumValueType", NodeIds.EnumValueType, ValueRanks.Scalar);

    serverStateId = addVariable(namespace, "ServerState", NodeIds.ServerState, ValueRanks.Scalar);
    serverStateArrayId =
        addVariable(namespace, "ServerStateArray", NodeIds.ServerState, ValueRanks.OneDimension);
    serverStateMatrixId = addVariable(namespace, "ServerStateMatrix", NodeIds.ServerState, 2);

    NodeId opaqueStructTypeId = newNodeId("DataType.OpaqueStruct");
    opaqueStructEncodingId = newNodeId("DataType.OpaqueStruct.BinaryEncoding");
    NodeId altEncodedStructTypeId = newNodeId("DataType.AltEncodedStruct");
    NodeId altEncodedStructDefaultEncodingId = newNodeId("DataType.AltEncodedStruct.DefaultBinary");
    altEncodedStructCustomEncodingId = newNodeId("DataType.AltEncodedStruct.CustomBinary");
    NodeId definitionOnlyStructTypeId = newNodeId("DataType.DefinitionOnlyStruct");
    definitionOnlyStructEncodingId = newNodeId("DataType.DefinitionOnlyStruct.BinaryEncoding");
    compactStructTypeId = newNodeId("DataType.CompactStruct");
    compactStructEncodingId = newNodeId("DataType.CompactStruct.CompactBinary");
    retainedStructTypeId = newNodeId("DataType.RetainedStruct");
    retainedStructOldEncodingId = newNodeId("DataType.RetainedStruct.BinaryV1");
    NodeId retainedStructNewEncodingId = newNodeId("DataType.RetainedStruct.BinaryV2");
    liveDefaultStructTypeId = newNodeId("DataType.LiveDefaultIdStruct");
    liveDefaultStructInitialEncodingId = newNodeId("DataType.LiveDefaultIdStruct.InitialBinary");
    recursiveStructTypeId = newNodeId("DataType.RecursiveStruct");
    recursiveStructEncodingId = newNodeId("DataType.RecursiveStruct.BinaryEncoding");
    outerEnvelopeTypeId = newNodeId("DataType.OuterEnvelopeStruct");
    outerEnvelopeEncodingId = newNodeId("DataType.OuterEnvelopeStruct.BinaryEncoding");
    NodeId dynamicInnerTypeId = newNodeId("DataType.DynamicInnerStruct");
    dynamicInnerEncodingId = newNodeId("DataType.DynamicInnerStruct.BinaryEncoding");
    NodeId uintOptionSetTypeId = newNodeId("DataType.CustomUInt32OptionSet");
    NodeId structuredOptionSetTypeId = newNodeId("DataType.CustomStructuredOptionSet");
    structuredOptionSetEncodingId = newNodeId("DataType.CustomStructuredOptionSet.BinaryEncoding");
    NodeId enumStringsTypeId = newNodeId("DataType.EnumStringsOnly");
    NodeId enumValuesTypeId = newNodeId("DataType.EnumValuesOnly");
    mutableEnumValuesTypeId = newNodeId("DataType.MutableEnumValues");
    filteredEnumTypeId = newNodeId("DataType.FilteredEnum");
    NodeId unconstrainedEnumTypeId = newNodeId("DataType.UnconstrainedEnum");
    writableNodeClassId = newNodeId("WritableNodeClass");

    namespace.configure(
        (context, nodeManager) -> {
          // Custom structure with HasEncoding but no registered codec.
          addCustomDataType(
              context, nodeManager, opaqueStructTypeId, "OpaqueStruct", NodeIds.Structure, null);
          addBinaryEncodingNode(context, nodeManager, opaqueStructTypeId, opaqueStructEncodingId);

          // Custom structure publishing both Default Binary and a custom-named binary encoding
          // whose codec is registered on the server's dynamic DataTypeManager.
          var intField =
              new StructureField(
                  "Value",
                  LocalizedText.NULL_VALUE,
                  NodeIds.Int32,
                  ValueRanks.Scalar,
                  null,
                  uint(0),
                  false);
          addCustomDataType(
              context,
              nodeManager,
              altEncodedStructTypeId,
              "AltEncodedStruct",
              NodeIds.Structure,
              new StructureDefinition(
                  altEncodedStructDefaultEncodingId,
                  NodeIds.Structure,
                  StructureType.Structure,
                  new StructureField[] {intField}));
          addBinaryEncodingNode(
              context, nodeManager, altEncodedStructTypeId, altEncodedStructDefaultEncodingId);
          addEncodingNode(
              context,
              nodeManager,
              altEncodedStructTypeId,
              altEncodedStructCustomEncodingId,
              newQualifiedName("CustomBinary"));

          // Custom structure whose binary encoding id is supplied only via StructureDefinition
          // (no managed DataTypeEncoding Object in the AddressSpace).
          addCustomDataType(
              context,
              nodeManager,
              definitionOnlyStructTypeId,
              "DefinitionOnlyStruct",
              NodeIds.Structure,
              new StructureDefinition(
                  definitionOnlyStructEncodingId,
                  NodeIds.Structure,
                  StructureType.Structure,
                  new StructureField[] {intField}));

          // Custom structure publishing an encoding Object whose BrowseName names a custom
          // DataTypeEncoding provider registered in EncodingManager.
          addCustomDataType(
              context,
              nodeManager,
              compactStructTypeId,
              "CompactStruct",
              NodeIds.Structure,
              new StructureDefinition(
                  compactStructEncodingId,
                  NodeIds.Structure,
                  StructureType.Structure,
                  new StructureField[] {intField}));
          addEncodingNode(
              context,
              nodeManager,
              compactStructTypeId,
              compactStructEncodingId,
              newQualifiedName("CompactBinary"));

          // Custom structure whose earlier binary registration is superseded by a newer one
          // without a managed encoding Object.
          addCustomDataType(
              context,
              nodeManager,
              retainedStructTypeId,
              "RetainedStruct",
              NodeIds.Structure,
              new StructureDefinition(
                  retainedStructNewEncodingId,
                  NodeIds.Structure,
                  StructureType.Structure,
                  new StructureField[] {intField}));

          // Custom subtype whose StructureDefinition.defaultEncodingId is replaced live after
          // validation has warmed up on the Structure supertype.
          addCustomDataType(
              context,
              nodeManager,
              liveDefaultStructTypeId,
              "LiveDefaultIdStruct",
              NodeIds.Structure,
              new StructureDefinition(
                  liveDefaultStructInitialEncodingId,
                  NodeIds.Structure,
                  StructureType.Structure,
                  new StructureField[] {intField}));

          // Custom structure whose codec decodes a nested ExtensionObject to test recursion depth.
          addCustomDataType(
              context,
              nodeManager,
              recursiveStructTypeId,
              "RecursiveStruct",
              NodeIds.Structure,
              null);
          addBinaryEncodingNode(
              context, nodeManager, recursiveStructTypeId, recursiveStructEncodingId);

          // Outer structure whose codec is registered in both static and dynamic managers, with a
          // nested concrete structure known only to the dynamic manager (A9).
          addCustomDataType(
              context,
              nodeManager,
              outerEnvelopeTypeId,
              "OuterEnvelopeStruct",
              NodeIds.Structure,
              null);
          addBinaryEncodingNode(context, nodeManager, outerEnvelopeTypeId, outerEnvelopeEncodingId);
          addCustomDataType(
              context,
              nodeManager,
              dynamicInnerTypeId,
              "DynamicInnerStruct",
              NodeIds.Structure,
              new StructureDefinition(
                  dynamicInnerEncodingId,
                  NodeIds.Structure,
                  StructureType.Structure,
                  new StructureField[] {intField}));
          addBinaryEncodingNode(context, nodeManager, dynamicInnerTypeId, dynamicInnerEncodingId);

          // UInt32-backed OptionSet with an EnumDefinition (bits 0 and 1).
          var uintOptionSetDefinition =
              new EnumDefinition(
                  new EnumField[] {
                    new EnumField(
                        0L, LocalizedText.english("FlagA"), LocalizedText.NULL_VALUE, "FlagA"),
                    new EnumField(
                        1L, LocalizedText.english("FlagB"), LocalizedText.NULL_VALUE, "FlagB")
                  });
          addCustomDataType(
              context,
              nodeManager,
              uintOptionSetTypeId,
              "CustomUInt32OptionSet",
              NodeIds.UInt32,
              uintOptionSetDefinition);

          // OptionSet structure subtype defining bits 0 to 2, with no registered codec.
          var structuredOptionSetDefinition =
              new EnumDefinition(
                  new EnumField[] {
                    new EnumField(0L, LocalizedText.english("A"), LocalizedText.NULL_VALUE, "A"),
                    new EnumField(1L, LocalizedText.english("B"), LocalizedText.NULL_VALUE, "B"),
                    new EnumField(2L, LocalizedText.english("C"), LocalizedText.NULL_VALUE, "C")
                  });
          addCustomDataType(
              context,
              nodeManager,
              structuredOptionSetTypeId,
              "CustomStructuredOptionSet",
              NodeIds.OptionSet,
              structuredOptionSetDefinition);
          addBinaryEncodingNode(
              context, nodeManager, structuredOptionSetTypeId, structuredOptionSetEncodingId);

          // Enumeration defined only through EnumStrings (no DataTypeDefinition).
          UaDataTypeNode enumStringsType =
              addCustomDataType(
                  context,
                  nodeManager,
                  enumStringsTypeId,
                  "EnumStringsOnly",
                  NodeIds.Enumeration,
                  null);
          enumStringsType.setEnumStrings(
              new LocalizedText[] {LocalizedText.english("Off"), LocalizedText.english("On")});

          // Sparse enumeration defined only through EnumValues (no DataTypeDefinition).
          UaDataTypeNode enumValuesType =
              addCustomDataType(
                  context,
                  nodeManager,
                  enumValuesTypeId,
                  "EnumValuesOnly",
                  NodeIds.Enumeration,
                  null);
          enumValuesType.setEnumValues(
              new EnumValueType[] {
                new EnumValueType(1L, LocalizedText.english("One"), LocalizedText.NULL_VALUE),
                new EnumValueType(4L, LocalizedText.english("Four"), LocalizedText.NULL_VALUE),
                new EnumValueType(-2L, LocalizedText.english("MinusTwo"), LocalizedText.NULL_VALUE)
              });

          // Dedicated enumeration whose EnumValues array is mutated in place and republished.
          UaDataTypeNode mutableEnumValuesType =
              addCustomDataType(
                  context,
                  nodeManager,
                  mutableEnumValuesTypeId,
                  "MutableEnumValues",
                  NodeIds.Enumeration,
                  null);
          mutableEnumValuesType.setEnumValues(
              new EnumValueType[] {
                new EnumValueType(1L, LocalizedText.english("One"), LocalizedText.NULL_VALUE),
                new EnumValueType(4L, LocalizedText.english("Four"), LocalizedText.NULL_VALUE)
              });

          // Enumeration with a filter-backed binary-encoded EnumValues property whose bytes are
          // edited in place while reusing the same DataValue wrapper.
          UaDataTypeNode filteredEnumType =
              addCustomDataType(
                  context,
                  nodeManager,
                  filteredEnumTypeId,
                  "FilteredEnum",
                  NodeIds.Enumeration,
                  null);
          filteredEnumType.setEnumValues(
              new EnumValueType[] {
                new EnumValueType(4L, LocalizedText.english("Four"), LocalizedText.NULL_VALUE)
              });
          ExtensionObject.Binary encodedFour =
              (ExtensionObject.Binary)
                  ExtensionObject.encode(
                      DefaultEncodingContext.INSTANCE,
                      new EnumValueType(
                          4L, LocalizedText.english("Four"), LocalizedText.NULL_VALUE));
          filteredEnumBytes = encodedFour.getBody().bytesOrEmpty().clone();
          ExtensionObject mutableEntry =
              ExtensionObject.of(
                  ByteString.of(filteredEnumBytes), encodedFour.getEncodingOrTypeId());
          filteredEnumValueRef =
              new AtomicReference<>(
                  DataValue.valueOnly(new Variant(new ExtensionObject[] {mutableEntry})));
          UaVariableNode filteredEnumValuesProp =
              (UaVariableNode)
                  filteredEnumType
                      .getPropertyNode(new QualifiedName(0, "EnumValues"))
                      .orElseThrow();
          filteredEnumValuesProp
              .getFilterChain()
              .addLast(
                  AttributeFilters.getSetValue(
                      ctx -> filteredEnumValueRef.get(),
                      (ctx, dv) -> filteredEnumValueRef.set(dv)));

          // Enumeration subtype with neither DataTypeDefinition nor EnumValues/EnumStrings.
          addCustomDataType(
              context,
              nodeManager,
              unconstrainedEnumTypeId,
              "UnconstrainedEnum",
              NodeIds.Enumeration,
              null);

          // Node with writable NodeClass attribute to verify sibling enum attribute validation.
          nodeManager.addNode(
              new UaVariableNode.UaVariableNodeBuilder(context)
                  .setNodeId(writableNodeClassId)
                  .setBrowseName(newQualifiedName("WritableNodeClass"))
                  .setDisplayName(LocalizedText.english("WritableNodeClass"))
                  .setDataType(NodeIds.Int32)
                  .setWriteMask(uint(WriteMask.NodeClass.getValue()))
                  .setUserWriteMask(uint(WriteMask.NodeClass.getValue()))
                  .build());

          // Register dynamic codecs on the server's dynamic DataTypeManager.
          DataTypeTree dataTypeTree = context.getServer().updateDataTypeTree();

          DataType altStructType = dataTypeTree.getDataType(altEncodedStructTypeId);
          assert altStructType != null;
          context
              .getServer()
              .getDynamicDataTypeManager()
              .registerType(
                  altEncodedStructTypeId,
                  DynamicCodecFactory.create(altStructType, dataTypeTree),
                  altEncodedStructCustomEncodingId,
                  null,
                  null);

          DataType compactStructType = dataTypeTree.getDataType(compactStructTypeId);
          assert compactStructType != null;
          context
              .getServer()
              .getDynamicDataTypeManager()
              .registerType(
                  compactStructTypeId,
                  DynamicCodecFactory.create(compactStructType, dataTypeTree),
                  compactStructEncodingId,
                  null,
                  null);

          DataType retainedStructType = dataTypeTree.getDataType(retainedStructTypeId);
          assert retainedStructType != null;
          DataTypeCodec retainedCodec =
              DynamicCodecFactory.create(retainedStructType, dataTypeTree);
          context
              .getServer()
              .getDynamicDataTypeManager()
              .registerType(
                  retainedStructTypeId, retainedCodec, retainedStructOldEncodingId, null, null);
          context
              .getServer()
              .getDynamicDataTypeManager()
              .registerType(
                  retainedStructTypeId, retainedCodec, retainedStructNewEncodingId, null, null);

          context
              .getServer()
              .getDynamicDataTypeManager()
              .registerType(
                  recursiveStructTypeId,
                  new RecursiveStructCodec(recursiveStructTypeId, recursiveStructEncodingId),
                  recursiveStructEncodingId,
                  null,
                  null);

          DataTypeCodec outerEnvelopeCodec =
              new RecursiveStructCodec(outerEnvelopeTypeId, outerEnvelopeEncodingId);
          context
              .getServer()
              .getStaticDataTypeManager()
              .registerType(
                  outerEnvelopeTypeId, outerEnvelopeCodec, outerEnvelopeEncodingId, null, null);
          context
              .getServer()
              .getDynamicDataTypeManager()
              .registerType(
                  outerEnvelopeTypeId, outerEnvelopeCodec, outerEnvelopeEncodingId, null, null);

          DataType dynamicInnerType = dataTypeTree.getDataType(dynamicInnerTypeId);
          assert dynamicInnerType != null;
          context
              .getServer()
              .getDynamicDataTypeManager()
              .registerType(
                  dynamicInnerTypeId,
                  DynamicCodecFactory.create(dynamicInnerType, dataTypeTree),
                  dynamicInnerEncodingId,
                  null,
                  null);
        });

    opaqueStructId = addVariable(namespace, "OpaqueStruct", opaqueStructTypeId, ValueRanks.Scalar);
    altEncodedStructVarId =
        addVariable(namespace, "AltEncodedStruct", altEncodedStructTypeId, ValueRanks.Scalar);
    definitionOnlyStructVarId =
        addVariable(
            namespace, "DefinitionOnlyStruct", definitionOnlyStructTypeId, ValueRanks.Scalar);
    compactStructVarId =
        addVariable(namespace, "CompactStruct", compactStructTypeId, ValueRanks.Scalar);
    retainedStructVarId =
        addVariable(namespace, "RetainedStruct", retainedStructTypeId, ValueRanks.Scalar);
    recursiveStructVarId =
        addVariable(namespace, "RecursiveStruct", recursiveStructTypeId, ValueRanks.Scalar);
    outerEnvelopeVarId =
        addVariable(namespace, "OuterEnvelopeStruct", outerEnvelopeTypeId, ValueRanks.Scalar);
    uintOptionSetVarId =
        addVariable(namespace, "CustomUInt32OptionSet", uintOptionSetTypeId, ValueRanks.Scalar);
    structuredOptionSetVarId =
        addVariable(
            namespace, "CustomStructuredOptionSet", structuredOptionSetTypeId, ValueRanks.Scalar);
    enumStringsOnlyVarId =
        addVariable(namespace, "EnumStringsOnly", enumStringsTypeId, ValueRanks.Scalar);
    enumValuesOnlyVarId =
        addVariable(namespace, "EnumValuesOnly", enumValuesTypeId, ValueRanks.Scalar);
    mutableEnumValuesVarId =
        addVariable(namespace, "MutableEnumValues", mutableEnumValuesTypeId, ValueRanks.Scalar);
    filteredEnumVarId =
        addVariable(namespace, "FilteredEnum", filteredEnumTypeId, ValueRanks.Scalar);
    unconstrainedEnumVarId =
        addVariable(namespace, "UnconstrainedEnum", unconstrainedEnumTypeId, ValueRanks.Scalar);
  }

  // Control: a valid structure matching the Variable's DataType must be accepted.
  @Test
  void rangeIsAccepted() throws Exception {
    assertEquals(StatusCode.GOOD, write(rangeId, Variant.ofExtensionObject(RANGE)));
  }

  // Part 4 §5.11.4.2: a written ExtensionObject whose encoding id names another structure DataType
  // must be rejected with Bad_TypeMismatch rather than stored.
  @Test
  void structureOfAnotherDataTypeIsRejected() throws Exception {
    // EUInformation's binary encoding, i=889, written to a Range Variable.
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(rangeId, Variant.ofExtensionObject(EU_INFORMATION)).getValue());
  }

  // Part 4 §5.11.4.2: a body that fails to decode under the server's codec is not a valid value of
  // the Variable's DataType and must be rejected with Bad_TypeMismatch.
  @Test
  void bodyThatDoesNotDecodeIsRejected() throws Exception {
    // Range's binary encoding, i=886, with 3 bytes where a Range has 16.
    var truncated = ExtensionObject.of(ByteString.of(new byte[] {1, 2, 3}), NodeId.parse("i=886"));

    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(rangeId, Variant.ofExtensionObject(truncated)).getValue());
  }

  // Part 4 §5.11.4.2 and Part 6 §5.2.2.15: an ExtensionObject whose encoding id is unknown to the
  // server cannot be shown to match or subtype the Variable's DataType.
  @Test
  void unknownEncodingIsRejected() throws Exception {
    var unknown =
        ExtensionObject.of(
            ByteString.of(new byte[] {9, 9, 9, 9}), NodeId.parse("ns=2;s=NoSuchEncoding"));

    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(rangeId, Variant.ofExtensionObject(unknown)).getValue());
  }

  // Part 4 §5.11.4.2: every element of a structure array must match or subtype the Variable's
  // DataType.
  @Test
  void arrayElementOfAnotherDataTypeIsRejected() throws Exception {
    var value = new Variant(new ExtensionObject[] {RANGE, EU_INFORMATION});

    assertEquals(StatusCodes.Bad_TypeMismatch, write(rangeArrayId, value).getValue());
  }

  // Part 4 §5.11.4.2: every element of a structure Matrix must match or subtype the Variable's
  // DataType.
  @Test
  void matrixElementOfAnotherDataTypeIsRejected() throws Exception {
    var matrix = new Matrix(new ExtensionObject[][] {{RANGE, RANGE}, {RANGE, EU_INFORMATION}});

    assertEquals(
        StatusCodes.Bad_TypeMismatch, write(rangeMatrixId, new Variant(matrix)).getValue());
  }

  // Part 4 §5.11.4.2: subtypes of both abstract (CartesianCoordinates -> 3DCartesianCoordinates)
  // and concrete (EnumValueType -> EnumField) structure DataTypes must be accepted, while unrelated
  // structures and abstract encoding ids must be rejected (Part 3 §5.8.3).
  @Test
  void structureSubtypeIsAcceptedAndAbstractEncodingIsRejected() throws Exception {
    assertEquals(
        StatusCode.GOOD, write(cartesianCoordinatesId, Variant.ofExtensionObject(THREE_D_COORDS)));
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(cartesianCoordinatesId, Variant.ofExtensionObject(RANGE)).getValue());
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(
                cartesianCoordinatesId,
                Variant.ofExtensionObject(
                    ExtensionObject.of(
                        ByteString.of(new byte[] {1, 2, 3}),
                        NodeIds.CartesianCoordinates_Encoding_DefaultBinary)))
            .getValue());

    assertEquals(StatusCode.GOOD, write(enumValueTypeId, Variant.ofExtensionObject(ENUM_FIELD)));
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(enumValueTypeId, Variant.ofExtensionObject(RANGE)).getValue());
  }

  // Part 4 §5.11.4.2: a Variable with abstract DataType Structure accepts any concrete structure
  // subtype whose encoding id is known and decodable, and rejects unknown encodings.
  @Test
  void abstractStructureAcceptsConcreteSubtypeAndRejectsUnknownEncoding() throws Exception {
    assertEquals(StatusCode.GOOD, write(structureId, Variant.ofExtensionObject(RANGE)));

    var unknown =
        ExtensionObject.of(
            ByteString.of(new byte[] {1, 2, 3, 4}), NodeId.parse("ns=2;s=NoSuchEncoding"));
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(structureId, Variant.ofExtensionObject(unknown)).getValue());
  }

  // Custom structures exposed in the AddressSpace without a registered codec must still accept
  // writes carrying their own encoding id, while rejecting other encodings.
  @Test
  void customStructureWithoutCodecAcceptsOwnEncodingAndRejectsOther() throws Exception {
    var opaque = ExtensionObject.of(ByteString.of(new byte[] {1, 2, 3, 4}), opaqueStructEncodingId);
    assertEquals(StatusCode.GOOD, write(opaqueStructId, Variant.ofExtensionObject(opaque)));

    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(opaqueStructId, Variant.ofExtensionObject(RANGE)).getValue());
  }

  // Part 6 §5.1.9 and §5.2.2.15: a scalar null ExtensionObject (i=0, encoding 0) follows
  // AllowNulls, whereas a non-null encoding id with no body is always Bad_TypeMismatch.
  @Test
  void nullExtensionObjectFollowsAllowNulls() throws Exception {
    ExtensionObject nullXo = ExtensionObject.of(ByteString.NULL_VALUE, NodeId.NULL_VALUE);
    assertEquals(
        StatusCodes.Bad_TypeMismatch, write(rangeId, Variant.ofExtensionObject(nullXo)).getValue());
    assertEquals(StatusCode.GOOD, write(rangeAllowNullsId, Variant.ofExtensionObject(nullXo)));

    // OpcUaBinaryDecoder preserves a non-null TypeId when a peer sends encoding=0, so invoke
    // AttributeWriter directly (Milo's own client encoder normalizes isNull() to i=0 on the wire).
    UaServerNode allowNullsNode =
        (UaServerNode)
            server.getAddressSpaceManager().getManagedNode(rangeAllowNullsId).orElseThrow();
    ExtensionObject missingBody = ExtensionObject.of(ByteString.NULL_VALUE, NodeId.parse("i=886"));
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        AttributeWriter.writeAttribute(
                AccessContext.INTERNAL,
                allowNullsNode,
                AttributeId.Value,
                DataValue.valueOnly(Variant.ofExtensionObject(missingBody)),
                null)
            .getValue());
  }

  // Part 4 §5.11.4.2: a custom structure subtype added after DataTypeTree was built must still be
  // recognized when written to a Structure Variable.
  @Test
  void lateRegisteredStructureSubtypeIsAccepted() throws Exception {
    server.getDataTypeTree();

    NodeId lateTypeId = newNodeId("DataType.LateStruct");
    NodeId lateEncodingId = newNodeId("DataType.LateStruct.BinaryEncoding");

    testNamespace.configure(
        (context, nodeManager) -> {
          addCustomDataType(
              context, nodeManager, lateTypeId, "LateStruct", NodeIds.Structure, null);
          addBinaryEncodingNode(context, nodeManager, lateTypeId, lateEncodingId);
        });

    var lateValue = ExtensionObject.of(ByteString.of(new byte[] {42}), lateEncodingId);
    assertEquals(StatusCode.GOOD, write(structureId, Variant.ofExtensionObject(lateValue)));
  }

  // Part 3 §5.8.3: a concrete structured DataType may publish alternate encodings with custom
  // BrowseNames and registered codecs; Write must accept them for that DataType and reject them
  // for unrelated structure DataTypes or undecodable bodies.
  @Test
  void alternateRegisteredBinaryEncodingIsAccepted() throws Exception {
    var valid =
        ExtensionObject.of(
            ByteString.of(new byte[] {42, 0, 0, 0}), altEncodedStructCustomEncodingId);
    assertEquals(StatusCode.GOOD, write(altEncodedStructVarId, Variant.ofExtensionObject(valid)));

    assertEquals(
        StatusCodes.Bad_TypeMismatch, write(rangeId, Variant.ofExtensionObject(valid)).getValue());

    var truncated =
        ExtensionObject.of(ByteString.of(new byte[] {1, 2}), altEncodedStructCustomEncodingId);
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(altEncodedStructVarId, Variant.ofExtensionObject(truncated)).getValue());
  }

  // Option B (R1): Part 3 §5.8.3 states "The DataTypeEncoding Node shall provide the inverse
  // HasEncoding Reference to its DataType" and Part 6 §5.1.8 defines the ExtensionObject TypeId as
  // "the NodeId for the DataTypeEncoding Object". An opaque structure known only through
  // StructureDefinition.defaultEncodingId, with neither a managed encoding Object nor a registered
  // codec, is therefore refused with Bad_TypeMismatch.
  @Test
  void definitionOnlyStructureWithoutEncodingObjectOrCodecIsRejected() throws Exception {
    var definitionOnly =
        ExtensionObject.of(ByteString.of(new byte[] {7, 0, 0, 0}), definitionOnlyStructEncodingId);
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(definitionOnlyStructVarId, Variant.ofExtensionObject(definitionOnly)).getValue());

    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(rangeId, Variant.ofExtensionObject(definitionOnly)).getValue());

    // Range's XML encoding id (i=887) must not be accepted in a Binary ExtensionObject.
    var wrongFormat =
        ExtensionObject.of(ByteString.of(new byte[16]), NodeIds.Range_Encoding_DefaultXml);
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(rangeId, Variant.ofExtensionObject(wrongFormat)).getValue());
  }

  // Part 3 §5.8.3: when a modeled encoding Object's BrowseName matches a DataTypeEncoding provider
  // registered in EncodingManager, Write must decode through that provider rather than assuming
  // Default Binary from the ByteString container.
  @Test
  void registeredNamedEncodingProviderIsAccepted() throws Exception {
    QualifiedName encodingName = newQualifiedName("CompactBinary");
    DataType compactType = server.getDataTypeTree().getDataType(compactStructTypeId);
    assertNotNull(compactType);

    DataTypeEncoding compactEncoding =
        new DataTypeEncoding() {
          @Override
          public QualifiedName getEncodingName() {
            return encodingName;
          }

          @Override
          public ExtensionObject encode(EncodingContext context, UaStructuredType struct) {
            int value = (Integer) ((DynamicStructType) struct).getMembers().get("Value");
            return ExtensionObject.of(
                ByteString.of(new byte[] {(byte) value}), compactStructEncodingId);
          }

          @Override
          public UaStructuredType decode(EncodingContext context, ExtensionObject encoded) {
            if (!(encoded instanceof ExtensionObject.Binary binary)) {
              throw new UaSerializationException(
                  StatusCodes.Bad_DecodingError, "expected binary container");
            }
            byte[] bytes = binary.getBody().bytesOrEmpty();
            if (bytes.length != 1) {
              throw new UaSerializationException(
                  StatusCodes.Bad_DecodingError, "expected 1-byte compact body");
            }
            var members = new LinkedHashMap<String, Object>();
            members.put("Value", (int) bytes[0]);
            return new DynamicStructType(compactType, members);
          }
        };

    server.getEncodingManager().registerEncoding(compactEncoding);
    try {
      var members = new LinkedHashMap<String, Object>();
      members.put("Value", 7);
      ExtensionObject compactXo =
          compactEncoding.encode(
              server.getDynamicEncodingContext(), new DynamicStructType(compactType, members));

      assertEquals(
          StatusCode.GOOD, write(compactStructVarId, Variant.ofExtensionObject(compactXo)));
      assertEquals(
          StatusCodes.Bad_TypeMismatch,
          write(rangeId, Variant.ofExtensionObject(compactXo)).getValue());

      ExtensionObject badCompact =
          ExtensionObject.of(ByteString.of(new byte[] {1, 2}), compactStructEncodingId);
      assertEquals(
          StatusCodes.Bad_TypeMismatch,
          write(compactStructVarId, Variant.ofExtensionObject(badCompact)).getValue());
    } finally {
      server.getEncodingManager().removeEncoding(encodingName);
    }
  }

  // A retained earlier binary registration whose forward mapping was superseded by a newer
  // registration still decodes through the server's DataTypeManager and must be accepted on Write.
  @Test
  void retainedBinaryRegistrationIsAccepted() throws Exception {
    DataTypeManager dynamicManager = server.getDynamicDataTypeManager();
    assertNotNull(dynamicManager.getCodec(retainedStructOldEncodingId));
    assertNull(dynamicManager.getDataTypeId(retainedStructOldEncodingId));

    ExtensionObject retainedXo =
        ExtensionObject.of(ByteString.of(new byte[] {9, 0, 0, 0}), retainedStructOldEncodingId);
    assertEquals(
        StatusCode.GOOD, write(retainedStructVarId, Variant.ofExtensionObject(retainedXo)));
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(rangeId, Variant.ofExtensionObject(retainedXo)).getValue());

    ExtensionObject truncated =
        ExtensionObject.of(ByteString.of(new byte[] {1, 2}), retainedStructOldEncodingId);
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(retainedStructVarId, Variant.ofExtensionObject(truncated)).getValue());
  }

  // Option B (R1): updating StructureDefinition.defaultEncodingId alone, without exposing a
  // DataTypeEncoding Object (Part 3 §5.8.3) or registering a codec, is refused on Write.
  @Test
  void liveUpdatedDefaultEncodingIdWithoutEncodingObjectOrCodecIsRejected() throws Exception {
    assertEquals(StatusCode.GOOD, write(structureId, Variant.ofExtensionObject(RANGE)));

    NodeId updatedEncodingId = newNodeId("DataType.LiveDefaultIdStruct.UpdatedBinary");
    UaDataTypeNode subtypeNode =
        (UaDataTypeNode)
            server.getAddressSpaceManager().getManagedNode(liveDefaultStructTypeId).orElseThrow();
    StructureDefinition previous = (StructureDefinition) subtypeNode.getDataTypeDefinition();
    subtypeNode.setDataTypeDefinition(
        new StructureDefinition(
            updatedEncodingId,
            previous.getBaseDataType(),
            previous.getStructureType(),
            previous.getFields()));

    try {
      ExtensionObject updatedXo =
          ExtensionObject.of(ByteString.of(new byte[] {11, 0, 0, 0}), updatedEncodingId);
      assertEquals(
          StatusCodes.Bad_TypeMismatch,
          write(structureId, Variant.ofExtensionObject(updatedXo)).getValue());

      ExtensionObject staleXo =
          ExtensionObject.of(
              ByteString.of(new byte[] {11, 0, 0, 0}), liveDefaultStructInitialEncodingId);
      assertEquals(
          StatusCodes.Bad_TypeMismatch,
          write(structureId, Variant.ofExtensionObject(staleXo)).getValue());
    } finally {
      subtypeNode.setDataTypeDefinition(previous);
    }
  }

  // A9: when both static and dynamic managers know the outer codec, but only the dynamic manager
  // knows a concrete nested structure type, Write must find codecs in both and accept the value.
  @Test
  void outerStructWithDynamicNestedSubtypeSucceedsViaDynamicContext() throws Exception {
    ExtensionObject dynamicInner =
        ExtensionObject.of(ByteString.of(new byte[] {5, 0, 0, 0}), dynamicInnerEncodingId);
    ExtensionObject outerXo =
        ExtensionObject.encode(
            server.getDynamicEncodingContext(),
            new RecursiveStruct(outerEnvelopeTypeId, outerEnvelopeEncodingId, dynamicInner));

    assertThrows(
        UaSerializationException.class,
        () ->
            ExtensionObject.of(
                    ((ExtensionObject.Binary) outerXo).getBody(), outerXo.getEncodingOrTypeId())
                .decode(server.getStaticEncodingContext()));
    UaStructuredType decodedDynamic =
        ExtensionObject.of(
                ((ExtensionObject.Binary) outerXo).getBody(), outerXo.getEncodingOrTypeId())
            .decode(server.getDynamicEncodingContext());
    assertEquals(outerEnvelopeTypeId.expanded(), decodedDynamic.getTypeId());

    assertEquals(StatusCode.GOOD, write(outerEnvelopeVarId, Variant.ofExtensionObject(outerXo)));
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(rangeId, Variant.ofExtensionObject(outerXo)).getValue());

    ExtensionObject corruptInner =
        ExtensionObject.of(ByteString.of(new byte[] {1, 2}), dynamicInnerEncodingId);
    ExtensionObject corruptOuter =
        ExtensionObject.encode(
            server.getDynamicEncodingContext(),
            new RecursiveStruct(outerEnvelopeTypeId, outerEnvelopeEncodingId, corruptInner));
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        write(outerEnvelopeVarId, Variant.ofExtensionObject(corruptOuter)).getValue());
  }

  // Validation must enforce the same nesting limit as application decode, and a Write nested past
  // it returns Bad_EncodingLimitsExceeded rather than Bad_TypeMismatch, so the client can tell a
  // limit from a wrong type. buildNestedRecursiveStruct(n) nests n + 1 structures.
  @Test
  void nestedExtensionObjectExceedingRecursionLimitIsRejected() throws Exception {
    int maxDepth = server.getDynamicEncodingContext().getEncodingLimits().getMaxRecursionDepth();

    ExtensionObject atLimit = buildNestedRecursiveStruct(maxDepth - 1);
    assertEquals(StatusCode.GOOD, write(recursiveStructVarId, Variant.ofExtensionObject(atLimit)));

    ExtensionObject overLimit = buildNestedRecursiveStruct(maxDepth);
    assertThrows(
        UaSerializationException.class,
        () ->
            ExtensionObject.of(
                    ((ExtensionObject.Binary) overLimit).getBody(), overLimit.getEncodingOrTypeId())
                .decode(server.getDynamicEncodingContext()));
    assertEquals(
        StatusCodes.Bad_EncodingLimitsExceeded,
        write(recursiveStructVarId, Variant.ofExtensionObject(overLimit)).getValue());
  }

  // Part 6 §5.3.1.16 and §5.4.2.16: XML ExtensionObjects may use either the XML encoding id or
  // the DataType NodeId, JSON ExtensionObjects may use the DataType NodeId, and malformed bodies
  // or wrong formats are rejected with Bad_TypeMismatch.
  @Test
  void xmlAndJsonExtensionObjectsAreValidated() {
    UaServerNode rangeNode =
        (UaServerNode) server.getAddressSpaceManager().getManagedNode(rangeId).orElseThrow();

    ExtensionObject xmlByEncodingId =
        OpcUaDefaultXmlEncoding.getInstance()
            .encode(server.getStaticEncodingContext(), new Range(1.0, 2.0));
    assertEquals(
        StatusCode.GOOD,
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            rangeNode,
            AttributeId.Value,
            DataValue.valueOnly(Variant.ofExtensionObject(xmlByEncodingId)),
            null));

    ExtensionObject xmlByTypeId =
        ExtensionObject.of(((ExtensionObject.Xml) xmlByEncodingId).getBody(), NodeIds.Range);
    assertEquals(
        StatusCode.GOOD,
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            rangeNode,
            AttributeId.Value,
            DataValue.valueOnly(Variant.ofExtensionObject(xmlByTypeId)),
            null));

    ExtensionObject xmlWithBinaryEncodingId =
        ExtensionObject.of(
            ((ExtensionObject.Xml) xmlByEncodingId).getBody(),
            NodeIds.Range_Encoding_DefaultBinary);
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        AttributeWriter.writeAttribute(
                AccessContext.INTERNAL,
                rangeNode,
                AttributeId.Value,
                DataValue.valueOnly(Variant.ofExtensionObject(xmlWithBinaryEncodingId)),
                null)
            .getValue());

    ExtensionObject malformedXml =
        ExtensionObject.of(
            XmlElement.of("<Range><Low>not-a-double</Low></Range>"),
            NodeIds.Range_Encoding_DefaultXml);
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        AttributeWriter.writeAttribute(
                AccessContext.INTERNAL,
                rangeNode,
                AttributeId.Value,
                DataValue.valueOnly(Variant.ofExtensionObject(malformedXml)),
                null)
            .getValue());

    ExtensionObject jsonByTypeId =
        OpcUaDefaultJsonEncoding.getInstance()
            .encode(server.getStaticEncodingContext(), new Range(3.0, 4.0));
    assertEquals(
        StatusCode.GOOD,
        AttributeWriter.writeAttribute(
            AccessContext.INTERNAL,
            rangeNode,
            AttributeId.Value,
            DataValue.valueOnly(Variant.ofExtensionObject(jsonByTypeId)),
            null));

    ExtensionObject malformedJson = ExtensionObject.of("{not json", NodeIds.Range);
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        AttributeWriter.writeAttribute(
                AccessContext.INTERNAL,
                rangeNode,
                AttributeId.Value,
                DataValue.valueOnly(Variant.ofExtensionObject(malformedJson)),
                null)
            .getValue());
  }

  // Validation must not populate the stored ExtensionObject's cached decoded value with a static
  // codec when an application later decodes that ExtensionObject with its dynamic codec.
  @Test
  void applicationCanDecodeStoredStructureWithDynamicCodec() throws Exception {
    DataTypeTree tree = server.getDataTypeTree();
    DataType rangeType = tree.getDataType(NodeIds.Range);
    assert rangeType != null;

    DataTypeManager dynamicManager = server.getDynamicDataTypeManager();
    DataTypeCodec originalCodec = dynamicManager.getCodec(NodeIds.Range_Encoding_DefaultBinary);
    assert originalCodec != null;

    dynamicManager.registerType(
        NodeIds.Range,
        DynamicCodecFactory.create(rangeType, tree),
        NodeIds.Range_Encoding_DefaultBinary,
        NodeIds.Range_Encoding_DefaultXml,
        NodeIds.Range_Encoding_DefaultJson);

    try {
      ExtensionObject freshCopy =
          ExtensionObject.of(
              ((ExtensionObject.Binary) RANGE).getBody(), RANGE.getEncodingOrTypeId());
      assertEquals(
          DynamicStructType.class, freshCopy.decode(server.getDynamicEncodingContext()).getClass());

      assertEquals(StatusCode.GOOD, write(rangeId, Variant.ofExtensionObject(RANGE)));

      UaVariableNode rangeNode =
          (UaVariableNode) server.getAddressSpaceManager().getManagedNode(rangeId).orElseThrow();
      ExtensionObject stored = (ExtensionObject) rangeNode.getValue().value().value();
      UaStructuredType decoded = stored.decode(server.getDynamicEncodingContext());
      assertEquals(DynamicStructType.class, decoded.getClass());
    } finally {
      dynamicManager.registerType(
          NodeIds.Range,
          originalCodec,
          NodeIds.Range_Encoding_DefaultBinary,
          NodeIds.Range_Encoding_DefaultXml,
          NodeIds.Range_Encoding_DefaultJson);
    }
  }

  // Part 3 §5.8.2 and Part 4 §5.11.4.2: a UInteger-based OptionSet carries an EnumDefinition for
  // its bit indices but is a bitmask, not a discrete Enumeration, so combining bits must succeed.
  @Test
  void uintegerOptionSetAcceptsBitmaskCombination() throws Exception {
    // Bits 0 and 1 combined (0b11 = 3), not a single EnumField value.
    assertEquals(StatusCode.GOOD, write(uintOptionSetVarId, Variant.ofUInt32(uint(0b11))));
  }

  // Part 3 §8.40, Table 32: the server applies "new value = (value & validBits) | (current value &
  // ~validBits)", refuses a ValidBits bit the DataType doesn't define with Bad_OutOfRange, and
  // returns the defined bits as ValidBits. The written value used to be stored as it was, so
  // clearing one bit cleared the others too.
  @Test
  void structuredOptionSetWriteChangesOnlyTheBitsValidBitsSelect() throws Exception {
    assertEquals(StatusCode.GOOD, write(structuredOptionSetVarId, optionSet(0x05, 0x07)));

    assertEquals(StatusCode.GOOD, write(structuredOptionSetVarId, optionSet(0x00, 0x01)));
    assertEquals(optionSet(0x04, 0x07).getBody(), readOptionSet(structuredOptionSetVarId));

    assertEquals(
        StatusCodes.Bad_OutOfRange,
        write(structuredOptionSetVarId, optionSet(0x08, 0x08)).getValue());
    assertEquals(optionSet(0x04, 0x07).getBody(), readOptionSet(structuredOptionSetVarId));
  }

  // Control: a defined enumeration value must be accepted.
  @Test
  void definedEnumerationValueIsAccepted() throws Exception {
    // ServerState defines 0 to 7; 3 is Suspended.
    assertEquals(StatusCode.GOOD, write(serverStateId, Variant.ofInt32(3)));
  }

  // Part 4 Table 55: writing an Int32 not contained in the enumeration DataType must return
  // Bad_OutOfRange.
  @Test
  void undefinedEnumerationValueIsRejected() throws Exception {
    assertEquals(StatusCodes.Bad_OutOfRange, write(serverStateId, Variant.ofInt32(999)).getValue());
    assertEquals(StatusCodes.Bad_OutOfRange, write(serverStateId, Variant.ofInt32(-1)).getValue());
  }

  // Part 4 Table 55: enumeration arrays and matrices must reject any undefined element with
  // Bad_OutOfRange while accepting arrays whose elements are all defined.
  @Test
  void enumerationArrayAndMatrixRejectUndefinedElement() throws Exception {
    assertEquals(StatusCode.GOOD, write(serverStateArrayId, new Variant(new Integer[] {0, 3, 7})));
    assertEquals(
        StatusCodes.Bad_OutOfRange,
        write(serverStateArrayId, new Variant(new Integer[] {0, 999})).getValue());

    var invalidMatrix = new Matrix(new Integer[][] {{0, 1}, {2, 999}});
    assertEquals(
        StatusCodes.Bad_OutOfRange,
        write(serverStateMatrixId, new Variant(invalidMatrix)).getValue());
  }

  // Part 4 §5.11.4.2: an indexed Write must validate only the supplied slice so a client can
  // repair an array element by element even when untouched elements are invalid.
  @Test
  void indexedWriteValidatesOnlySuppliedElements() throws Exception {
    UaVariableNode enumArrayNode =
        (UaVariableNode)
            server.getAddressSpaceManager().getManagedNode(serverStateArrayId).orElseThrow();
    enumArrayNode.setValue(DataValue.valueOnly(new Variant(new Integer[] {999, 888})));

    assertEquals(
        StatusCode.GOOD, writeAtRange(serverStateArrayId, "0", new Variant(new Integer[] {3})));
    assertEquals(
        StatusCodes.Bad_OutOfRange,
        writeAtRange(serverStateArrayId, "0", new Variant(new Integer[] {777})).getValue());

    UaVariableNode rangeArrayNode =
        (UaVariableNode) server.getAddressSpaceManager().getManagedNode(rangeArrayId).orElseThrow();
    rangeArrayNode.setValue(
        DataValue.valueOnly(new Variant(new ExtensionObject[] {EU_INFORMATION, EU_INFORMATION})));

    assertEquals(
        StatusCode.GOOD,
        writeAtRange(rangeArrayId, "0", new Variant(new ExtensionObject[] {RANGE})));
    assertEquals(
        StatusCodes.Bad_TypeMismatch,
        writeAtRange(rangeArrayId, "0", new Variant(new ExtensionObject[] {EU_INFORMATION}))
            .getValue());
  }

  // Part 4 §5.11.4.4: editing an EnumValues backing array in place and republishing it via
  // setEnumValues must immediately take effect for subsequent Write validation.
  @Test
  void republishingEditedEnumValuesArrayUpdatesValidation() throws Exception {
    assertEquals(StatusCode.GOOD, write(mutableEnumValuesVarId, Variant.ofInt32(1)));
    assertEquals(
        StatusCodes.Bad_OutOfRange, write(mutableEnumValuesVarId, Variant.ofInt32(7)).getValue());

    UaDataTypeNode enumTypeNode =
        (UaDataTypeNode)
            server.getAddressSpaceManager().getManagedNode(mutableEnumValuesTypeId).orElseThrow();
    EnumValueType[] values = enumTypeNode.getEnumValues();
    assert values != null;
    values[1] = new EnumValueType(7L, LocalizedText.english("Seven"), LocalizedText.NULL_VALUE);
    enumTypeNode.setEnumValues(values);

    assertEquals(StatusCode.GOOD, write(mutableEnumValuesVarId, Variant.ofInt32(7)));
    assertEquals(
        StatusCodes.Bad_OutOfRange, write(mutableEnumValuesVarId, Variant.ofInt32(4)).getValue());
  }

  // Part 4 §5.11.4.4: editing the binary bytes of a filter-backed EnumValues property in place
  // while reusing the same DataValue wrapper must immediately update Write validation.
  @Test
  void filteredEncodedEnumValuesInPlaceEditUpdatesValidation() throws Exception {
    assertEquals(StatusCode.GOOD, write(filteredEnumVarId, Variant.ofInt32(4)));
    assertEquals(
        StatusCodes.Bad_OutOfRange, write(filteredEnumVarId, Variant.ofInt32(7)).getValue());

    // Edit the Int64 value field (first 8 bytes, little-endian) in place and republish the same
    // DataValue instance through the AttributeFilter.
    filteredEnumBytes[0] = 7;
    filteredEnumValueRef.set(filteredEnumValueRef.get());

    ExtensionObject[] published = (ExtensionObject[]) filteredEnumValueRef.get().value().value();
    EnumValueType decoded =
        (EnumValueType)
            OpcUaDefaultBinaryEncoding.getInstance()
                .decode(server.getStaticEncodingContext(), published[0]);
    assertEquals(7L, decoded.getValue());

    assertEquals(StatusCode.GOOD, write(filteredEnumVarId, Variant.ofInt32(7)));
    assertEquals(
        StatusCodes.Bad_OutOfRange, write(filteredEnumVarId, Variant.ofInt32(4)).getValue());
  }

  // Part 3 §5.8.3 and Part 4 Table 55: enumerations defined via EnumStrings or EnumValues
  // Properties (without DataTypeDefinition) must still reject undefined Int32 values, while an
  // enumeration defining none of the three accepts any Int32.
  @Test
  void enumerationDefinedByPropertiesOnlyIsValidated() throws Exception {
    assertEquals(StatusCode.GOOD, write(enumStringsOnlyVarId, Variant.ofInt32(0)));
    assertEquals(StatusCode.GOOD, write(enumStringsOnlyVarId, Variant.ofInt32(1)));
    assertEquals(
        StatusCodes.Bad_OutOfRange, write(enumStringsOnlyVarId, Variant.ofInt32(-1)).getValue());
    assertEquals(
        StatusCodes.Bad_OutOfRange, write(enumStringsOnlyVarId, Variant.ofInt32(2)).getValue());

    assertEquals(StatusCode.GOOD, write(enumValuesOnlyVarId, Variant.ofInt32(-2)));
    assertEquals(StatusCode.GOOD, write(enumValuesOnlyVarId, Variant.ofInt32(4)));
    assertEquals(
        StatusCodes.Bad_OutOfRange, write(enumValuesOnlyVarId, Variant.ofInt32(0)).getValue());
    assertEquals(
        StatusCodes.Bad_OutOfRange, write(enumValuesOnlyVarId, Variant.ofInt32(2)).getValue());

    assertEquals(StatusCode.GOOD, write(unconstrainedEnumVarId, Variant.ofInt32(42)));
  }

  // Part 4 Table 55: writing an undefined Int32 to the NodeClass enumeration Attribute returns
  // Bad_OutOfRange, while a non-Int32 returns Bad_TypeMismatch.
  @Test
  void nodeClassAttributeRejectsUndefinedEnumValueWithBadOutOfRange() throws Exception {
    StatusCode outOfRange =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        writableNodeClassId,
                        AttributeId.NodeClass.uid(),
                        null,
                        DataValue.valueOnly(Variant.ofInt32(999)))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];
    assertEquals(StatusCodes.Bad_OutOfRange, outOfRange.getValue());

    StatusCode mismatch =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        writableNodeClassId,
                        AttributeId.NodeClass.uid(),
                        null,
                        DataValue.valueOnly(Variant.ofString("Variable")))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];
    assertEquals(StatusCodes.Bad_TypeMismatch, mismatch.getValue());

    StatusCode valid =
        client
            .writeAsync(
                List.of(
                    new WriteValue(
                        writableNodeClassId,
                        AttributeId.NodeClass.uid(),
                        null,
                        DataValue.valueOnly(Variant.ofInt32(NodeClass.Variable.getValue())))))
            .get(5, TimeUnit.SECONDS)
            .getResults()[0];
    assertEquals(StatusCode.GOOD, valid);
  }

  // B1 (Part 3 §5.8.3): a concrete structure subtype that publishes only an inverse HasSubtype
  // reference to Structure (no forward reference from Structure) must still be accepted on Write.
  @Test
  void concreteSubtypeWithInverseOnlyHasSubtypeIsAccepted() throws Exception {
    NodeId subtypeId = newNodeId("DataType.InverseOnlyStruct");
    NodeId encodingId = newNodeId("DataType.InverseOnlyStruct.BinaryEncoding");
    Reference forward =
        new Reference(
            NodeIds.Structure,
            NodeIds.HasSubtype,
            subtypeId.expanded(),
            Reference.Direction.FORWARD);
    Reference inverse = forward.invert(server.getNamespaceTable()).orElseThrow();

    testNamespace.configure(
        (context, nodeManager) -> {
          addCustomDataType(
              context,
              nodeManager,
              subtypeId,
              "InverseOnlyStruct",
              NodeIds.Structure,
              new StructureDefinition(
                  encodingId,
                  NodeIds.Structure,
                  StructureType.Structure,
                  new StructureField[] {
                    new StructureField(
                        "X",
                        LocalizedText.NULL_VALUE,
                        NodeIds.Int32,
                        ValueRanks.Scalar,
                        null,
                        uint(0),
                        false)
                  }));
          addBinaryEncodingNode(context, nodeManager, subtypeId, encodingId);
          nodeManager.removeReference(forward);
          assertTrue(nodeManager.getReferences(subtypeId).contains(inverse));
        });

    Variant value =
        Variant.ofExtensionObject(
            ExtensionObject.of(ByteString.of(new byte[] {1, 0, 0, 0}), encodingId));
    assertEquals(StatusCode.GOOD, write(structureId, value));
    assertEquals(StatusCodes.Bad_TypeMismatch, write(rangeId, value).getValue());
  }

  // B2 (Part 3 §5.8.3): an encoding Object served by a registered AddressSpaceFragment (readable
  // and browsable by a client even when its NodeManager is not separately registered) must be
  // resolved on Write.
  @Test
  void encodingObjectServedByAddressSpaceFragmentIsAccepted() throws Exception {
    var fragment = new ManagedNamespace(server, "urn:milo:test:fragment-encodings") {};
    NodeId typeId = newNodeId("DataType.FragmentStruct");
    NodeId encodingId = new NodeId(fragment.getNamespaceIndex(), "BinaryEncoding");

    testNamespace.configure(
        (context, nodeManager) -> {
          addCustomDataType(
              context,
              nodeManager,
              typeId,
              "FragmentStruct",
              NodeIds.Structure,
              new StructureDefinition(
                  encodingId,
                  NodeIds.Structure,
                  StructureType.Structure,
                  new StructureField[] {
                    new StructureField(
                        "X",
                        LocalizedText.NULL_VALUE,
                        NodeIds.Int32,
                        ValueRanks.Scalar,
                        null,
                        uint(0),
                        false)
                  }));
          nodeManager.addReference(
              new Reference(
                  typeId, NodeIds.HasEncoding, encodingId.expanded(), Reference.Direction.FORWARD));
        });
    addBinaryEncodingNode(fragment.getNodeContext(), fragment.getNodeManager(), typeId, encodingId);

    AddressSpaceManager asm = server.getAddressSpaceManager();
    asm.register(fragment);
    try {
      assertEquals(NodeClass.Object, client.getAddressSpace().getNode(encodingId).getNodeClass());
      var refs =
          client
              .browse(
                  new BrowseDescription(
                      encodingId,
                      BrowseDirection.Inverse,
                      NodeIds.HasEncoding,
                      false,
                      uint(0),
                      uint(63)))
              .getReferences();
      assertEquals(typeId.expanded(), refs[0].getNodeId());
      assertFalse(asm.getManagedNode(encodingId).isPresent());

      Variant value =
          Variant.ofExtensionObject(
              ExtensionObject.of(ByteString.of(new byte[] {1, 0, 0, 0}), encodingId));
      assertEquals(StatusCode.GOOD, write(structureId, value));
      assertEquals(StatusCodes.Bad_TypeMismatch, write(rangeId, value).getValue());
    } finally {
      asm.unregister(fragment);
    }
  }

  // B3: EnumValues entries encoded with a dynamic-only codec must be decoded via the dynamic
  // context, and an array containing an entry no decoder can read is incomplete evidence and must
  // not reject writes.
  @Test
  void mixedAndIncompleteEncodedEnumValuesFollowCompleteEvidence() throws Exception {
    NodeId altEncodingId = newNodeId("DataType.EnumValueType.DynamicOnlyAltBinary");
    testNamespace.configure(
        (context, nodeManager) ->
            addEncodingNode(
                context,
                nodeManager,
                NodeIds.EnumValueType,
                altEncodingId,
                newQualifiedName("DynamicOnlyAltBinary")));
    server
        .getDynamicDataTypeManager()
        .registerType(NodeIds.EnumValueType, new EnumValueType.Codec(), altEncodingId, null, null);

    DataValue original = filteredEnumValueRef.get();
    ExtensionObject four = ((ExtensionObject[]) original.value().value())[0];
    ExtensionObject.Binary encodedSeven =
        (ExtensionObject.Binary)
            ExtensionObject.encode(
                DefaultEncodingContext.INSTANCE,
                new EnumValueType(7L, LocalizedText.english("Seven"), LocalizedText.NULL_VALUE));
    ExtensionObject dynamicSeven = ExtensionObject.of(encodedSeven.getBody(), altEncodingId);
    assertNull(server.getStaticDataTypeManager().getCodec(altEncodingId));

    try {
      filteredEnumValueRef.set(
          DataValue.valueOnly(new Variant(new ExtensionObject[] {four, dynamicSeven})));
      assertEquals(StatusCode.GOOD, write(filteredEnumVarId, Variant.ofInt32(4)));
      assertEquals(StatusCode.GOOD, write(filteredEnumVarId, Variant.ofInt32(7)));
      assertEquals(
          StatusCodes.Bad_OutOfRange, write(filteredEnumVarId, Variant.ofInt32(999)).getValue());

      ExtensionObject unreadable =
          ExtensionObject.of(
              ByteString.of(new byte[] {1, 2, 3}), newNodeId("DataType.UnreadableEnumEntry"));
      filteredEnumValueRef.set(
          DataValue.valueOnly(new Variant(new ExtensionObject[] {four, unreadable})));
      assertEquals(StatusCode.GOOD, write(filteredEnumVarId, Variant.ofInt32(4)));
      assertEquals(StatusCode.GOOD, write(filteredEnumVarId, Variant.ofInt32(7)));
    } finally {
      filteredEnumValueRef.set(original);
    }
  }

  // B4 (Part 4 Table 55): an EnumValues property returning a UaStructuredType[] containing
  // EnumValueType entries must still govern Write validation and reject undefined Int32 values.
  @Test
  void enumValuesReturnedAsUaStructuredTypeArrayEnforcesMembership() throws Exception {
    UaDataTypeNode typeNode =
        (UaDataTypeNode)
            server.getAddressSpaceManager().getManagedNode(filteredEnumTypeId).orElseThrow();
    NodeId propertyId =
        typeNode.getPropertyNode(new QualifiedName(0, "EnumValues")).orElseThrow().getNodeId();

    DataValue original = filteredEnumValueRef.get();
    try {
      filteredEnumValueRef.set(
          DataValue.valueOnly(
              new Variant(
                  new UaStructuredType[] {
                    new EnumValueType(7L, LocalizedText.english("Seven"), LocalizedText.NULL_VALUE)
                  })));

      DataValue readBack = client.readValue(0.0, TimestampsToReturn.Neither, propertyId);
      ExtensionObject[] published = (ExtensionObject[]) readBack.value().value();
      assertEquals(1, published.length);
      assertEquals(
          7L, ((EnumValueType) published[0].decode(DefaultEncodingContext.INSTANCE)).getValue());

      assertEquals(StatusCode.GOOD, write(filteredEnumVarId, Variant.ofInt32(7)));
      assertEquals(
          StatusCodes.Bad_OutOfRange, write(filteredEnumVarId, Variant.ofInt32(999)).getValue());
    } finally {
      filteredEnumValueRef.set(original);
    }
  }

  // B7 (Part 3 §5.8.3, Part 4 Table 55): an EnumValues property served by a registered
  // AddressSpaceFragment (readable and browsable by a client without a separately registered
  // NodeManager) must govern Write validation.
  @Test
  void enumValuesServedByAddressSpaceFragmentEnforcesMembership() throws Exception {
    var fragment = new ManagedNamespace(server, "urn:milo:test:fragment-enum-values") {};
    NodeId enumTypeId = newNodeId("DataType.FragmentEnumValues");
    NodeId propertyId = new NodeId(fragment.getNamespaceIndex(), "EnumValues");
    Reference hasProperty =
        new Reference(
            enumTypeId, NodeIds.HasProperty, propertyId.expanded(), Reference.Direction.FORWARD);

    testNamespace.configure(
        (context, nodeManager) -> {
          addCustomDataType(
              context, nodeManager, enumTypeId, "FragmentEnumValues", NodeIds.Enumeration, null);
          nodeManager.addReference(hasProperty);
        });
    UaVariableNode propertyNode =
        new UaVariableNode.UaVariableNodeBuilder(fragment.getNodeContext())
            .setNodeId(propertyId)
            .setBrowseName(new QualifiedName(0, "EnumValues"))
            .setDisplayName(LocalizedText.english("EnumValues"))
            .setTypeDefinition(NodeIds.PropertyType)
            .setDataType(NodeIds.EnumValueType)
            .setValueRank(ValueRanks.OneDimension)
            .setValue(
                DataValue.valueOnly(
                    new Variant(
                        new EnumValueType[] {
                          new EnumValueType(
                              7L, LocalizedText.english("Seven"), LocalizedText.NULL_VALUE)
                        })))
            .build();
    fragment.getNodeManager().addNode(propertyNode);
    fragment
        .getNodeManager()
        .addReference(hasProperty.invert(server.getNamespaceTable()).orElseThrow());

    NodeId targetVarId =
        addVariable(testNamespace, "FragmentEnumValuesVar", enumTypeId, ValueRanks.Scalar);
    AddressSpaceManager asm = server.getAddressSpaceManager();
    asm.register(fragment);
    try {
      var refs =
          client
              .browse(
                  new BrowseDescription(
                      enumTypeId,
                      BrowseDirection.Forward,
                      NodeIds.HasProperty,
                      false,
                      uint(0),
                      uint(63)))
              .getReferences();
      assertEquals(1, refs.length);
      assertEquals(propertyId.expanded(), refs[0].getNodeId());
      assertEquals(new QualifiedName(0, "EnumValues"), refs[0].getBrowseName());
      assertFalse(asm.getManagedNode(propertyId).isPresent());

      DataValue readBack = client.readValue(0.0, TimestampsToReturn.Neither, propertyId);
      ExtensionObject[] published = (ExtensionObject[]) readBack.value().value();
      assertEquals(1, published.length);
      assertEquals(
          7L, ((EnumValueType) published[0].decode(DefaultEncodingContext.INSTANCE)).getValue());

      assertEquals(StatusCode.GOOD, write(targetVarId, Variant.ofInt32(7)));
      assertEquals(StatusCodes.Bad_OutOfRange, write(targetVarId, Variant.ofInt32(999)).getValue());
    } finally {
      asm.unregister(fragment);
    }
  }

  // B7 (Part 3 §5.8.3, Part 4 Table 55): EnumStrings contributed through a registered
  // AddressSpaceFragment (discovered via browse/gather and read) must govern Write validation and
  // preserve nearest-type precedence across enumeration subtypes.
  @Test
  void enumStringsGatheredFromAddressSpaceFragmentEnforcesMembership() throws Exception {
    var fragment = new ManagedNamespace(server, "urn:milo:test:fragment-enum-strings") {};
    NodeId parentEnumId = newNodeId("DataType.FragmentEnumStringsParent");
    NodeId childEnumId = newNodeId("DataType.FragmentEnumStringsChild");
    NodeId stringsPropId = new NodeId(fragment.getNamespaceIndex(), "EnumStrings");
    NodeId childValuesPropId = new NodeId(fragment.getNamespaceIndex(), "ChildEnumValues");

    testNamespace.configure(
        (context, nodeManager) -> {
          addCustomDataType(
              context,
              nodeManager,
              parentEnumId,
              "FragmentEnumStringsParent",
              NodeIds.Enumeration,
              null);
          addCustomDataType(
              context, nodeManager, childEnumId, "FragmentEnumStringsChild", parentEnumId, null);
        });

    UaVariableNode stringsNode =
        new UaVariableNode.UaVariableNodeBuilder(fragment.getNodeContext())
            .setNodeId(stringsPropId)
            .setBrowseName(new QualifiedName(0, "EnumStrings"))
            .setDisplayName(LocalizedText.english("EnumStrings"))
            .setTypeDefinition(NodeIds.PropertyType)
            .setDataType(NodeIds.LocalizedText)
            .setValueRank(ValueRanks.OneDimension)
            .setValue(
                DataValue.valueOnly(
                    new Variant(
                        new LocalizedText[] {
                          LocalizedText.english("Off"), LocalizedText.english("On")
                        })))
            .build();
    fragment.getNodeManager().addNode(stringsNode);
    fragment
        .getNodeManager()
        .addReference(
            new Reference(
                parentEnumId,
                NodeIds.HasProperty,
                stringsPropId.expanded(),
                Reference.Direction.FORWARD));

    UaVariableNode childValuesNode =
        new UaVariableNode.UaVariableNodeBuilder(fragment.getNodeContext())
            .setNodeId(childValuesPropId)
            .setBrowseName(new QualifiedName(0, "EnumValues"))
            .setDisplayName(LocalizedText.english("EnumValues"))
            .setTypeDefinition(NodeIds.PropertyType)
            .setDataType(NodeIds.EnumValueType)
            .setValueRank(ValueRanks.OneDimension)
            .setValue(
                DataValue.valueOnly(
                    new Variant(
                        new EnumValueType[] {
                          new EnumValueType(
                              7L, LocalizedText.english("Seven"), LocalizedText.NULL_VALUE)
                        })))
            .build();
    fragment.getNodeManager().addNode(childValuesNode);
    fragment
        .getNodeManager()
        .addReference(
            new Reference(
                childEnumId,
                NodeIds.HasProperty,
                childValuesPropId.expanded(),
                Reference.Direction.FORWARD));

    NodeId parentVarId =
        addVariable(testNamespace, "FragmentEnumStringsParentVar", parentEnumId, ValueRanks.Scalar);
    NodeId childVarId =
        addVariable(testNamespace, "FragmentEnumStringsChildVar", childEnumId, ValueRanks.Scalar);

    AddressSpaceManager asm = server.getAddressSpaceManager();
    asm.register(fragment);
    try {
      assertEquals(StatusCode.GOOD, write(parentVarId, Variant.ofInt32(0)));
      assertEquals(StatusCode.GOOD, write(parentVarId, Variant.ofInt32(1)));
      assertEquals(StatusCodes.Bad_OutOfRange, write(parentVarId, Variant.ofInt32(-1)).getValue());
      assertEquals(StatusCodes.Bad_OutOfRange, write(parentVarId, Variant.ofInt32(2)).getValue());

      // Child's own fragment EnumValues takes precedence over parent's EnumStrings.
      assertEquals(StatusCode.GOOD, write(childVarId, Variant.ofInt32(7)));
      assertEquals(StatusCodes.Bad_OutOfRange, write(childVarId, Variant.ofInt32(0)).getValue());
      assertEquals(StatusCodes.Bad_OutOfRange, write(childVarId, Variant.ofInt32(999)).getValue());
    } finally {
      asm.unregister(fragment);
    }
  }

  private ExtensionObject optionSet(int value, int validBits) {
    // Value and ValidBits, each a one-byte ByteString with its Int32 length.
    byte[] body = {1, 0, 0, 0, (byte) value, 1, 0, 0, 0, (byte) validBits};

    return ExtensionObject.of(ByteString.of(body), structuredOptionSetEncodingId);
  }

  private StatusCode write(NodeId nodeId, ExtensionObject value) throws Exception {
    return write(nodeId, Variant.ofExtensionObject(value));
  }

  private Object readOptionSet(NodeId nodeId) throws Exception {
    DataValue value = client.readValue(0.0, TimestampsToReturn.Neither, nodeId);

    return ((ExtensionObject) value.value().value()).getBody();
  }

  private StatusCode write(NodeId nodeId, Variant value) throws Exception {
    return client.writeValues(List.of(nodeId), List.of(DataValue.valueOnly(value))).get(0);
  }

  private StatusCode writeAtRange(NodeId nodeId, String indexRange, Variant value)
      throws Exception {
    return client
        .writeAsync(
            List.of(
                new WriteValue(
                    nodeId, AttributeId.Value.uid(), indexRange, DataValue.valueOnly(value))))
        .get(5, TimeUnit.SECONDS)
        .getResults()[0];
  }

  private NodeId addVariable(
      TestNamespace namespace, String name, NodeId dataTypeId, int valueRank) {
    return addVariable(namespace, name, dataTypeId, valueRank, false);
  }

  private NodeId addVariable(
      TestNamespace namespace, String name, NodeId dataTypeId, int valueRank, boolean allowNulls) {

    NodeId nodeId = newNodeId(name);

    namespace.configure(
        (context, nodeManager) -> {
          UaVariableNode node =
              new UaVariableNode.UaVariableNodeBuilder(context)
                  .setNodeId(nodeId)
                  .setBrowseName(newQualifiedName(name))
                  .setDisplayName(LocalizedText.english(name))
                  .setDataType(dataTypeId)
                  .setValueRank(valueRank)
                  .setAccessLevel(AccessLevel.READ_WRITE)
                  .setUserAccessLevel(AccessLevel.READ_WRITE)
                  .build();
          if (allowNulls) {
            node.setAllowNulls(true);
          }
          nodeManager.addNode(node);
        });

    return nodeId;
  }

  private UaDataTypeNode addCustomDataType(
      UaNodeContext context,
      UaNodeManager nodeManager,
      NodeId dataTypeId,
      String name,
      NodeId superTypeId,
      DataTypeDefinition definition) {

    var dataTypeNode =
        new UaDataTypeNode(
            context,
            dataTypeId,
            newQualifiedName(name),
            LocalizedText.english(name),
            LocalizedText.NULL_VALUE,
            uint(0),
            uint(0),
            null,
            null,
            null,
            false,
            definition);

    dataTypeNode.addReference(
        new Reference(
            dataTypeId, NodeIds.HasSubtype, superTypeId.expanded(), Reference.Direction.INVERSE));

    nodeManager.addNode(dataTypeNode);
    return dataTypeNode;
  }

  private void addBinaryEncodingNode(
      UaNodeContext context,
      UaNodeManager nodeManager,
      NodeId dataTypeId,
      NodeId binaryEncodingId) {

    addEncodingNode(
        context, nodeManager, dataTypeId, binaryEncodingId, DataTypeEncoding.BINARY_ENCODING_NAME);
  }

  private void addEncodingNode(
      UaNodeContext context,
      UaNodeManager nodeManager,
      NodeId dataTypeId,
      NodeId encodingId,
      QualifiedName browseName) {

    var encodingNode =
        new DataTypeEncodingTypeNode(
            context,
            encodingId,
            browseName,
            LocalizedText.english(browseName.name()),
            LocalizedText.NULL_VALUE,
            uint(0),
            uint(0),
            null,
            null,
            null);

    encodingNode.addReference(
        new Reference(
            encodingId,
            NodeIds.HasTypeDefinition,
            NodeIds.DataTypeEncodingType.expanded(),
            Reference.Direction.FORWARD));
    encodingNode.addReference(
        new Reference(
            encodingId, NodeIds.HasEncoding, dataTypeId.expanded(), Reference.Direction.INVERSE));

    nodeManager.addNode(encodingNode);
  }

  private ExtensionObject buildNestedRecursiveStruct(int depth) {
    EncodingContext context = server.getDynamicEncodingContext();
    ExtensionObject current =
        ExtensionObject.encode(
            context,
            new RecursiveStruct(
                recursiveStructTypeId,
                recursiveStructEncodingId,
                ExtensionObject.of(ByteString.NULL_VALUE, NodeId.NULL_VALUE)));
    for (int i = 0; i < depth; i++) {
      current =
          ExtensionObject.encode(
              context,
              new RecursiveStruct(recursiveStructTypeId, recursiveStructEncodingId, current));
    }
    return current;
  }

  private record RecursiveStruct(NodeId typeId, NodeId binaryEncodingId, ExtensionObject nested)
      implements UaStructuredType {
    @Override
    public ExpandedNodeId getTypeId() {
      return typeId.expanded();
    }

    @Override
    public ExpandedNodeId getBinaryEncodingId() {
      return binaryEncodingId.expanded();
    }

    @Override
    public ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    public ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }
  }

  private static final class RecursiveStructCodec extends GenericDataTypeCodec<RecursiveStruct> {
    private final NodeId typeId;
    private final NodeId binaryEncodingId;

    private RecursiveStructCodec(NodeId typeId, NodeId binaryEncodingId) {
      this.typeId = typeId;
      this.binaryEncodingId = binaryEncodingId;
    }

    @Override
    public Class<RecursiveStruct> getType() {
      return RecursiveStruct.class;
    }

    @Override
    public RecursiveStruct decodeType(EncodingContext context, UaDecoder decoder) {
      ExtensionObject nested = decoder.decodeExtensionObject("Nested");
      if (!nested.isNull()) {
        nested.decode(context);
      }
      return new RecursiveStruct(typeId, binaryEncodingId, nested);
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, RecursiveStruct value) {
      encoder.encodeExtensionObject("Nested", value.nested());
    }
  }
}
