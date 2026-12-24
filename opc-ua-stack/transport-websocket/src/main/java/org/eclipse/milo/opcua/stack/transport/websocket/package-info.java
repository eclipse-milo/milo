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
 * Carries UASC messages in binary WebSocket frames. After the HTTP upgrade, {@link
 * org.eclipse.milo.opcua.stack.transport.websocket.OpcClientWebSocketBinaryFrameCodec} starts the
 * Hello/Acknowledge exchange on the open WebSocket.
 *
 * <p>The UASC message handler sits between the frame codec and the response handler. Inbound
 * messages reach it after TLS decryption (for {@code opc.wss}) and frame decoding. The response
 * handler passes decoded responses to {@link
 * org.eclipse.milo.opcua.stack.transport.websocket.OpcWebSocketClientTransport} to complete pending
 * requests. Outbound messages, including OpenSecureChannel and CloseSecureChannel, take the reverse
 * path through framing and any TLS handler.
 */
package org.eclipse.milo.opcua.stack.transport.websocket;
