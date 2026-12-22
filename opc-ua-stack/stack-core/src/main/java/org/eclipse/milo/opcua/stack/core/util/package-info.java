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
 * Shared protocol utilities and asynchronous coordination primitives used by transports and SDKs.
 *
 * <p>These utilities support endpoint and value handling, cryptographic operations, and task
 * coordination. The calling transport or SDK retains authority over protocol validation and
 * resource lifecycles; utility objects do not own its channels, sessions, or executor shutdown.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.CipherFactory} and {@link
 * org.eclipse.milo.opcua.stack.core.util.SignatureFactory} create initialized RSA JCA operations
 * with the algorithm parameters shared by SecureChannel, session signatures, and user-token
 * protection; {@link org.eclipse.milo.opcua.stack.core.util.SignatureUtil} builds on the signature
 * factory. RSA operations use configured JCA provider order; explicit PSS and OAEP parameters keep
 * the wire format consistent across providers. Callers retain authority over mapping cryptographic
 * failures to protocol status codes.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.ExecutionQueue} serializes callbacks by default
 * and can permit an explicit number of concurrent workers. It retains queued tasks when executor
 * dispatch throws by moving the worker to Milo's fallback threads. If no fallback thread can start
 * either, a worker goes on with the thread it has, and a submission that was dispatching a worker
 * throws and leaves the tasks queued. Pausing stops new task execution after currently running
 * callbacks finish; resuming makes queued tasks eligible again. Callbacks run outside the queue
 * lock. Workers submit a continuation between small batches; scheduling among executor users
 * depends on the supplied executor.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback} is where every task
 * an application's executor rejects goes: daemon threads, made as rejected work needs them, that
 * never reject. Each rejected task has one to itself while it runs. {@code ExecutionQueue}, {@link
 * org.eclipse.milo.opcua.stack.core.util.TaskQueue}, the transports and the SDKs use it, so
 * rejection never loses a task and never runs one on the thread that submitted it, which is often a
 * Netty event loop or timer thread.
 */
package org.eclipse.milo.opcua.stack.core.util;
