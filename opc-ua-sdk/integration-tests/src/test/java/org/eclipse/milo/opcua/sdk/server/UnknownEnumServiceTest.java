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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaSession;
import org.eclipse.milo.opcua.sdk.test.AbstractClientServerTest;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder;
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder;
import org.eclipse.milo.opcua.stack.core.encoding.json.OpcUaJsonDecoder;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.RequestHeader;
import org.junit.jupiter.api.Test;

class UnknownEnumServiceTest extends AbstractClientServerTest {

  // CTT View Basic Err-003 sends an out-of-range number. Part 4 §5.9.2.4 assigns that
  // error to the individual Browse operation, so the other operation must still run.
  @Test
  void unknownDirectionFailsOnlyItsOwnOperation() throws Exception {
    var decoder =
        new OpcUaJsonDecoder(
            client.getStaticEncodingContext(),
            """
            {"NodeId":"i=84","BrowseDirection":99,"ReferenceTypeId":"i=33"}
            """);
    var invalid = (BrowseDescription) decoder.decodeStruct(null, BrowseDescription.TYPE_ID);
    assertEquals(99, invalid.getBrowseDirectionValue());
    var valid =
        new BrowseDescription(
            NodeIds.ObjectsFolder,
            BrowseDirection.Forward,
            NodeIds.HierarchicalReferences,
            true,
            uint(0),
            uint(63));

    List<BrowseResult> results = client.browse(List.of(invalid, valid));
    assertEquals(StatusCodes.Bad_BrowseDirectionInvalid, results.get(0).getStatusCode().value());
    assertTrue(results.get(1).getStatusCode().isGood());
    assertTrue(results.get(1).getReferences().length > 0);
  }

  // Part 4 §5.11.2.3 assigns a specific service result to an invalid timestamp selection.
  // Rejecting the unknown number while decoding the request would hide that result.
  @Test
  void unknownTimestampsSelectionReachesTheReadService() throws Exception {
    OpcUaSession session = client.getSessionAsync().get(10, TimeUnit.SECONDS);
    RequestHeader header = client.newRequestHeader(session.getAuthenticationToken());
    var id =
        new ReadValueId(
            NodeIds.RootFolder, AttributeId.NodeId.uid(), null, QualifiedName.NULL_VALUE);
    EncodingContext context = client.getStaticEncodingContext();

    ReadRequest request;
    var buffer = Unpooled.buffer();
    try {
      var encoder = new OpcUaBinaryEncoder(context).setBuffer(buffer);
      encoder.encodeStruct("RequestHeader", header, RequestHeader.TYPE_ID);
      encoder.encodeDouble("MaxAge", 0.0);
      encoder.encodeInt32("TimestampsToReturn", 99);
      encoder.encodeStructArray("NodesToRead", new ReadValueId[] {id}, ReadValueId.TYPE_ID);

      var decoder = new OpcUaBinaryDecoder(context).setBuffer(buffer);
      request = (ReadRequest) decoder.decodeStruct(null, ReadRequest.TYPE_ID);
    } finally {
      buffer.release();
    }

    ExecutionException error =
        assertThrows(
            ExecutionException.class,
            () -> client.sendRequestAsync(request).get(10, TimeUnit.SECONDS));
    var fault = assertInstanceOf(UaServiceFaultException.class, error.getCause());
    assertEquals(StatusCodes.Bad_TimestampsToReturnInvalid, fault.getStatusCode().value());
  }
}
