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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.core.types.DynamicStructType;
import org.eclipse.milo.opcua.sdk.core.types.codec.DynamicStructCodec;
import org.eclipse.milo.opcua.sdk.core.typetree.DataType;
import org.eclipse.milo.opcua.sdk.core.typetree.DataTypeTree;
import org.eclipse.milo.opcua.sdk.server.methods.AbstractMethodInvocationHandler;
import org.eclipse.milo.opcua.sdk.server.model.objects.DataTypeEncodingTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNodeContext;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.sdk.test.TestNamespace;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaSerializationException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.GenericDataTypeCodec;
import org.eclipse.milo.opcua.stack.core.encoding.UaDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.UaEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonEncoder;
import org.eclipse.milo.opcua.stack.core.types.DataTypeManager;
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.XmlElement;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.Argument;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodResult;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition;
import org.eclipse.milo.opcua.stack.core.types.structured.StructureField;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Structures whose codecs the server finds in its dynamic DataTypeManager, its static one, or both:
 * Probe's codec is dynamic only, as {@code ExampleNamespace} registers its DynamicStructType.
 */
class DynamicStructureValueTest extends AbstractClientServerTest {

  private NodeId probeTypeId;
  private DataType probeType;
  private NodeId heldVariableId;
  private NodeId returnsProbeId;

  private DataType splitProbeType;
  private NodeId takesSplitProbesId;

  private NodeId sharedTypeId;
  private NodeId sharedStaticEncodingId;
  private NodeId sharedDynamicEncodingId;
  private NodeId retiredEncodingId;
  private NodeId movedEncodingId;

  private NodeId envelopeTypeId;
  private NodeId envelopeBinaryEncodingId;
  private NodeId envelopeXmlEncodingId;

  @Override
  protected void configureTestNamespace(TestNamespace namespace) {
    probeTypeId = newNodeId("DataType.Probe");
    heldVariableId = newNodeId("HeldProbe");
    returnsProbeId = newNodeId("ReturnsProbe()");
    takesSplitProbesId = newNodeId("TakesSplitProbes()");
    sharedTypeId = newNodeId("DataType.Shared");
    sharedStaticEncodingId = newNodeId("DataType.Shared.StaticBinaryEncoding");
    sharedDynamicEncodingId = newNodeId("DataType.Shared.DynamicBinaryEncoding");
    retiredEncodingId = newNodeId("DataType.Retired.BinaryEncoding");
    movedEncodingId = newNodeId("DataType.Moved.BinaryEncoding");
    envelopeTypeId = newNodeId("DataType.Envelope");
    envelopeBinaryEncodingId = newNodeId("DataType.Envelope.BinaryEncoding");
    envelopeXmlEncodingId = newNodeId("DataType.Envelope.XmlEncoding");

    namespace.configure(
        (context, nodeManager) -> {
          DataTypeManager staticManager = context.getServer().getStaticDataTypeManager();
          DataTypeManager dynamicManager = context.getServer().getDynamicDataTypeManager();

          probeType = addDynamicStructureType(context, nodeManager, probeTypeId, "Probe");

          UaVariableNode variable =
              new UaVariableNode.UaVariableNodeBuilder(context)
                  .setNodeId(heldVariableId)
                  .setBrowseName(newQualifiedName("HeldProbe"))
                  .setDisplayName(LocalizedText.english("HeldProbe"))
                  .setDataType(probeTypeId)
                  .setValueRank(ValueRanks.Scalar)
                  .setAccessLevel(AccessLevel.READ_ONLY)
                  .setUserAccessLevel(AccessLevel.READ_ONLY)
                  .build();
          variable.setValue(new DataValue(new Variant(dynamicStruct(probeType, "held", 1))));
          nodeManager.addNode(variable);

          addMethod(
              context,
              returnsProbeId,
              new Argument[0],
              argument(probeTypeId, ValueRanks.Scalar),
              in -> new Variant[] {new Variant(dynamicStruct(probeType, "returned", 3))});

          // SplitProbe's binary encoding has a dynamic codec; its DataType has a generated one.
          NodeId splitProbeTypeId = newNodeId("DataType.SplitProbe");
          splitProbeType =
              addDynamicStructureType(context, nodeManager, splitProbeTypeId, "SplitProbe");
          staticManager.registerType(splitProbeTypeId, new GeneratedProbeCodec(), null, null, null);

          addMethod(
              context,
              takesSplitProbesId,
              argument(splitProbeTypeId, ValueRanks.OneDimension),
              new Argument[0],
              in -> new Variant[0]);

          // Shared has a binary encoding id in each manager. Retired's first binary encoding id,
          // replaced in the dynamic manager, is its XML encoding id in the static one.
          var sharedCodec = new GeneratedProbeCodec();
          staticManager.registerType(sharedTypeId, sharedCodec, sharedStaticEncodingId, null, null);
          dynamicManager.registerType(
              sharedTypeId, sharedCodec, sharedDynamicEncodingId, null, null);

          NodeId retiredTypeId = newNodeId("DataType.Retired");
          dynamicManager.registerType(retiredTypeId, sharedCodec, retiredEncodingId, null, null);
          dynamicManager.registerType(
              retiredTypeId,
              sharedCodec,
              newNodeId("DataType.Retired.NewBinaryEncoding"),
              null,
              null);
          staticManager.registerType(retiredTypeId, sharedCodec, null, retiredEncodingId, null);

          // Moved's first binary encoding id, replaced in the dynamic manager, is the id of
          // another DataType in the static one.
          NodeId movedTypeId = newNodeId("DataType.Moved");
          dynamicManager.registerType(movedTypeId, sharedCodec, movedEncodingId, null, null);
          dynamicManager.registerType(
              movedTypeId, sharedCodec, newNodeId("DataType.Moved.NewBinaryEncoding"), null, null);
          staticManager.registerType(
              movedEncodingId, sharedCodec, newNodeId("DataType.Other.BinaryEncoding"), null, null);

          staticManager.registerType(
              envelopeTypeId,
              new EnvelopeCodec(),
              envelopeBinaryEncodingId,
              envelopeXmlEncodingId,
              null);
        });
  }

  // The server encoded every response with its static DataTypeManager alone, so a Read of a
  // Variable holding such a structure failed with a ServiceFault, Bad_EncodingError.
  @Test
  void readReturnsStructureHeldDecoded() throws Exception {
    DataValue value = client.readValue(0.0, TimestampsToReturn.Neither, heldVariableId);

    assertEquals(StatusCode.GOOD, value.statusCode());
    assertEquals(Map.of("foo", "held", "bar", uint(1)), members(value.value()));
  }

  // The Subscription encoded each NotificationMessage with the static DataTypeManager alone, so the
  // first such value stopped its publishing timer: no value or keep-alive arrived after it.
  @Test
  void subscriptionDeliversStructureHeldDecoded() throws Exception {
    var subscription = new OpcUaSubscription(client);
    subscription.setPublishingInterval(100.0);
    subscription.create();

    try {
      var delivered = new CompletableFuture<DataValue>();
      var item = OpcUaMonitoredItem.newDataItem(heldVariableId);
      item.setDataValueListener((i, value) -> delivered.complete(value));
      subscription.addMonitoredItem(item);
      subscription.synchronizeMonitoredItems();

      DataValue value = delivered.get(5, TimeUnit.SECONDS);

      assertEquals(Map.of("foo", "held", "bar", uint(1)), members(value.value()));
    } finally {
      subscription.delete();
    }
  }

  // The output of a Method returning such a structure failed the whole Call response with a
  // ServiceFault, Bad_EncodingError, and every other operation in the request with it.
  @Test
  void methodReturnsStructure() throws Exception {
    CallMethodResult result = call(returnsProbeId);

    assertEquals(StatusCode.GOOD, result.getStatusCode());
    assertEquals(
        Map.of("foo", "returned", "bar", uint(3)), members(result.getOutputArguments()[0]));
  }

  // A DataType's codec and its encoding's codec can differ: here one manager holds each. The
  // handler allocated an input array of the DataType codec's class, failed to store the elements
  // its encoding's codec had decoded, and answered a valid Call with Bad_InternalError.
  @Test
  void methodTakesArrayDecodedByItsEncodingsCodec() throws Exception {
    ExtensionObject element =
        ExtensionObject.encode(
            server.getDynamicEncodingContext(), dynamicStruct(splitProbeType, "sent", 2));

    CallMethodResult result =
        call(takesSplitProbesId, new Variant(new ExtensionObject[] {element}));

    assertEquals(StatusCode.GOOD, result.getStatusCode());
  }

  // A static codec whose field's only codec is dynamic receives a DynamicStructType where it
  // expects its own class. Each encoding must report that as a decoding error, as it does a field
  // with no codec at all, not let the codec's ClassCastException escape.
  @ParameterizedTest
  @MethodSource("envelopes")
  void staticCodecWithDynamicFieldFailsAsDecodingError(ExtensionObject envelope) {
    UaSerializationException e =
        assertThrows(
            UaSerializationException.class, () -> envelope.decode(server.getEncodingContext()));

    assertEquals(StatusCodes.Bad_DecodingError, e.getStatusCode().getValue());
  }

  private Stream<Named<ExtensionObject>> envelopes() {
    return Stream.of(
        Named.of(
            "binary",
            ExtensionObject.of(
                ByteString.of(new byte[] {1, 0, 0, 0, 'x', 1, 0, 0, 0}), envelopeBinaryEncodingId)),
        Named.of(
            "XML",
            ExtensionObject.of(
                XmlElement.of("<Envelope><Probe><foo>x</foo><bar>1</bar></Probe></Envelope>"),
                envelopeXmlEncodingId)),
        Named.of(
            "JSON", ExtensionObject.of("{\"Probe\":{\"foo\":\"x\",\"bar\":1}}", envelopeTypeId)));
  }

  // JSON carries an opaque body's DataType and format, and decoding maps them back to an encoding
  // id (OPC 10000-6 §5.4.2.16). A body under an id that wouldn't come back would be relabeled, and
  // must be refused, as one manager refuses an id a newer registration superseded.
  @ParameterizedTest
  @MethodSource("relabeledEncodingIds")
  void jsonRefusesOpaqueBodyItWouldRelabel(NodeId relabeledId) throws Exception {
    ByteString body = ByteString.of(new byte[] {1, 2, 3});

    UaSerializationException e =
        assertThrows(
            UaSerializationException.class, () -> toJson(ExtensionObject.of(body, relabeledId)));
    assertEquals(StatusCodes.Bad_EncodingError, e.getStatusCode().getValue());

    ExtensionObject current = ExtensionObject.of(body, sharedStaticEncodingId);
    assertEquals(
        current,
        new OpcUaJsonDecoder(server.getEncodingContext(), toJson(current))
            .decodeExtensionObject(null),
        "the static manager's id, which the view maps back to, still round-trips");
  }

  private Stream<Named<NodeId>> relabeledEncodingIds() {
    return Stream.of(
        Named.of("a dynamic id the static id hides", sharedDynamicEncodingId),
        Named.of("a retired id now used for XML", retiredEncodingId),
        Named.of("a retired id now another DataType's id", movedEncodingId));
  }

  private String toJson(ExtensionObject xo) throws Exception {
    try (var encoder = new OpcUaJsonEncoder(server.getEncodingContext())) {
      encoder.encodeExtensionObject(null, xo);
      return encoder.getOutputString();
    }
  }

  private CallMethodResult call(NodeId methodId, Variant... inputs) throws Exception {
    return client.call(List.of(new CallMethodRequest(NodeIds.ObjectsFolder, methodId, inputs)))
        .getResults()[0];
  }

  private Map<String, Object> members(Variant value) {
    var xo = (ExtensionObject) value.value();
    var decoded = (DynamicStructType) xo.decode(server.getDynamicEncodingContext());

    return decoded.getMembers();
  }

  private static DynamicStructType dynamicStruct(DataType type, String foo, long bar) {
    var members = new LinkedHashMap<String, Object>();
    members.put("foo", foo);
    members.put("bar", uint(bar));

    return new DynamicStructType(type, members);
  }

  /**
   * Add a structure DataType with fields {@code foo} and {@code bar}, and register its codec with
   * the dynamic DataTypeManager, as {@code ExampleNamespace.registerDynamicStructType()} does.
   */
  private DataType addDynamicStructureType(
      UaNodeContext context, UaNodeManager nodeManager, NodeId typeId, String name) {

    NodeId encodingId = newNodeId("DataType." + name + ".BinaryEncoding");

    var typeNode =
        new UaDataTypeNode(
            context,
            typeId,
            newQualifiedName(name),
            LocalizedText.english(name),
            LocalizedText.NULL_VALUE,
            uint(0),
            uint(0),
            false);
    nodeManager.addNode(typeNode);
    typeNode.addReference(
        new Reference(
            typeId, NodeIds.HasSubtype, NodeIds.Structure.expanded(), Reference.Direction.INVERSE));

    var encodingNode =
        new DataTypeEncodingTypeNode(
            context,
            encodingId,
            new QualifiedName(0, "Default Binary"),
            LocalizedText.english("Default Binary"),
            LocalizedText.NULL_VALUE,
            uint(0),
            uint(0),
            null,
            null,
            null);
    nodeManager.addNode(encodingNode);
    encodingNode.addReference(
        new Reference(
            encodingId, NodeIds.HasEncoding, typeId.expanded(), Reference.Direction.INVERSE));

    typeNode.setDataTypeDefinition(
        new StructureDefinition(
            encodingId,
            NodeIds.Structure,
            StructureType.Structure,
            new StructureField[] {field("foo", NodeIds.String), field("bar", NodeIds.UInt32)}));

    DataTypeTree tree = context.getServer().updateDataTypeTree();
    DataType type = tree.getDataType(typeId);

    context
        .getServer()
        .getDynamicDataTypeManager()
        .registerType(typeId, new DynamicStructCodec(type, tree), encodingId, null, null);

    return type;
  }

  private void addMethod(
      UaNodeContext context,
      NodeId methodId,
      Argument[] inputs,
      Argument[] outputs,
      Function<Variant[], Variant[]> body) {

    UaMethodNode.build(
        context,
        b -> {
          b.setNodeId(methodId);
          b.setBrowseName(newQualifiedName(methodId.getIdentifier().toString()));
          b.setDisplayName(LocalizedText.english(methodId.getIdentifier().toString()));
          b.addReference(
              new Reference(
                  methodId,
                  NodeIds.HasComponent,
                  NodeIds.ObjectsFolder.expanded(),
                  Reference.Direction.INVERSE));

          UaMethodNode methodNode = b.buildAndAdd();
          methodNode.setInvocationHandler(
              new AbstractMethodInvocationHandler(methodNode) {
                @Override
                public Argument[] getInputArguments() {
                  return inputs;
                }

                @Override
                public Argument[] getOutputArguments() {
                  return outputs;
                }

                @Override
                protected Variant[] invoke(InvocationContext context, Variant[] inputValues) {
                  return body.apply(inputValues);
                }
              });

          return methodNode;
        });
  }

  private static Argument[] argument(NodeId dataTypeId, int valueRank) {
    return new Argument[] {
      new Argument("value", dataTypeId, valueRank, null, LocalizedText.NULL_VALUE)
    };
  }

  private static StructureField field(String name, NodeId dataTypeId) {
    return new StructureField(
        name, LocalizedText.NULL_VALUE, dataTypeId, ValueRanks.Scalar, null, uint(0), false);
  }

  /**
   * The codec generated code would supply for Envelope, a structure with one Probe field. It casts
   * the field to the class generated for Probe, whose own codec isn't registered.
   */
  private final class EnvelopeCodec extends GenericDataTypeCodec<Envelope> {

    @Override
    public Class<Envelope> getType() {
      return Envelope.class;
    }

    @Override
    public Envelope decodeType(EncodingContext context, UaDecoder decoder) {
      return new Envelope((GeneratedProbe) decoder.decodeStruct("Probe", probeTypeId));
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, Envelope value) {
      encoder.encodeStruct("Probe", value.probe(), probeTypeId);
    }
  }

  /** The codec generated code would supply for a DataType with fields foo and bar. */
  private static final class GeneratedProbeCodec extends GenericDataTypeCodec<GeneratedProbe> {

    @Override
    public Class<GeneratedProbe> getType() {
      return GeneratedProbe.class;
    }

    @Override
    public GeneratedProbe decodeType(EncodingContext context, UaDecoder decoder) {
      return new GeneratedProbe(decoder.decodeString("foo"), decoder.decodeUInt32("bar"));
    }

    @Override
    public void encodeType(EncodingContext context, UaEncoder encoder, GeneratedProbe value) {
      encoder.encodeString("foo", value.foo());
      encoder.encodeUInt32("bar", value.bar());
    }
  }

  private record Envelope(GeneratedProbe probe) implements FixtureStructure {}

  private record GeneratedProbe(String foo, UInteger bar) implements FixtureStructure {}

  /** A structure that is only ever decoded here, so it needs no ids of its own. */
  private interface FixtureStructure extends UaStructuredType {

    @Override
    default ExpandedNodeId getTypeId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    default ExpandedNodeId getBinaryEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    default ExpandedNodeId getXmlEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }

    @Override
    default ExpandedNodeId getJsonEncodingId() {
      return ExpandedNodeId.NULL_VALUE;
    }
  }
}
