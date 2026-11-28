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
 * Shared Netty transport infrastructure used across OPC UA client and server pipelines.
 *
 * <h2>Outbound flush coalescing</h2>
 *
 * <p>{@link org.eclipse.milo.opcua.stack.transport.CoalescingFlushHandler} sits at the head of OPC
 * TCP pipelines to batch bursts of small outbound service messages into fewer socket gathering
 * writes without stalling large multi-chunk transfers:
 *
 * <ul>
 *   <li><b>Client pipelines</b>: installed at the head of the pipeline by {@code
 *       OpcTcpClientChannelInitializer} immediately after {@code
 *       UascClientAcknowledgeHandler.sendHelloIfChannelActive()}, so both outbound and
 *       reverse-connect clients coalesce service requests while the initial {@code Hello} handshake
 *       flushes immediately.
 *   <li><b>Server pipelines</b>: installed ahead of {@code UascServerHelloHandler} by {@code
 *       OpcTcpServerChannelInitializer} for both passive and reverse-connect server channels.
 * </ul>
 *
 * <h2>Threading and flush boundaries</h2>
 *
 * <p>{@code CoalescingFlushHandler} is confined to its channel's Netty {@code EventLoop} and is not
 * {@code @Sharable}; each channel pipeline owns its own instance. Queued flushes drain when any of
 * the following occurs:
 *
 * <ul>
 *   <li>the buffered byte count reaches {@code flushThresholdBytes} or the coalesced flush count
 *       reaches {@code maxPendingFlushes} (flushes immediately so large chunks never stall);
 *   <li>the active Netty read loop finishes ({@code channelReadComplete});
 *   <li>a scheduled tail task runs on the channel's {@code EventLoop} for writes initiated outside
 *       a read cycle (falling back to an immediate flush if task submission is rejected); or
 *   <li>the channel becomes unwritable, disconnects, closes, observes an exception, or removes the
 *       handler.
 * </ul>
 *
 * <p>On {@code channelInactive}, pending counters and read/schedule flags reset so closed channels
 * retain no stale flush state.
 *
 * <h2>Package boundaries</h2>
 *
 * <p>Keep client-only and server-only transport state in the {@code client} and {@code server}
 * subpackages; only Netty transport primitives shared by both sides belong in this root package.
 */
package org.eclipse.milo.opcua.stack.transport;
