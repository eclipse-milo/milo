/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.transport.server.uasc;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import java.util.concurrent.CompletableFuture;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.ResponseHeader;
import org.eclipse.milo.opcua.stack.core.types.structured.ServiceFault;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class UascServiceRequestHandler extends SimpleChannelInboundHandler<UascServiceRequest> {

  private static final Logger LOGGER = LoggerFactory.getLogger(UascServiceRequestHandler.class);

  private final ServerApplicationContext applicationContext;

  public UascServiceRequestHandler(ServerApplicationContext applicationContext) {
    this.applicationContext = applicationContext;
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, UascServiceRequest serviceRequest) {
    dispatchServiceRequest(serviceRequest);
  }

  private void dispatchServiceRequest(UascServiceRequest serviceRequest) {
    // Looked up as the request arrives, so a request accepted by a Session is held to its limit
    // even if the Session closes before the response is ready.
    long maxBodySize =
        applicationContext.getMaxResponseBodySize(
            serviceRequest, serviceRequest.getRequestMessage());

    CompletableFuture<UaResponseMessageType> future =
        applicationContext.handleServiceRequest(serviceRequest, serviceRequest.getRequestMessage());

    if (future.isDone() && !future.isCompletedExceptionally()) {
      UaResponseMessageType response = future.join();
      if (response != null) {
        writeResponse(serviceRequest, response, maxBodySize);
        return;
      }
    }

    future.whenComplete(
        (response, ex) -> {
          if (response != null) {
            writeResponse(serviceRequest, response, maxBodySize);
          } else if (ex != null) {
            // A failed request needs a Bad service result, whatever status the failure carries.
            StatusCode serviceResult =
                UaException.extractStatusCode(ex)
                    .filter(StatusCode::isBad)
                    .orElse(new StatusCode(StatusCodes.Bad_UnexpectedError));

            writeServiceFault(serviceRequest, serviceResult);
          } else {
            // The application completed the request without a response or a failure. That is a
            // bug in its service handler, but the client must still get an answer.
            LOGGER.error(
                "Service request completed without a response: request={} handle={} remote={}",
                serviceRequest.getRequestMessage().getClass().getSimpleName(),
                serviceRequest.getRequestMessage().getRequestHeader().getRequestHandle(),
                serviceRequest.getChannel().remoteAddress());

            writeServiceFault(serviceRequest, new StatusCode(StatusCodes.Bad_InternalError));
          }
        });
  }

  /** Write a service's response, with the largest body the client accepts for it. */
  private static void writeResponse(
      UascServiceRequest serviceRequest, UaResponseMessageType response, long maxBodySize) {

    var serviceResponse =
        new UascServiceResponse(response, serviceRequest.getRequestId(), maxBodySize);

    serviceRequest
        .getChannel()
        .writeAndFlush(serviceResponse, serviceRequest.getChannel().voidPromise());
  }

  /** Answer a request the application did not respond to with a ServiceFault. */
  private static void writeServiceFault(
      UascServiceRequest serviceRequest, StatusCode serviceResult) {

    var header =
        new ResponseHeader(
            DateTime.now(),
            serviceRequest.getRequestMessage().getRequestHeader().getRequestHandle(),
            serviceResult,
            DiagnosticInfo.NULL_VALUE,
            null,
            null);

    var serviceResponse =
        new UascServiceResponse(new ServiceFault(header), serviceRequest.getRequestId());

    serviceRequest
        .getChannel()
        .writeAndFlush(serviceResponse, serviceRequest.getChannel().voidPromise());
  }
}
