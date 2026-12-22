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
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.TaskQueue} serializes tasks by default and can
 * permit an explicit number of concurrent workers. It adds priorities, a maximum size, callbacks
 * and shutdown. It retains queued tasks when executor dispatch throws by moving the worker to
 * Milo's fallback threads. If no fallback thread can start either, a worker goes on with the thread
 * it has, and a call that was dispatching a worker leaves the tasks queued for a later call.
 * Pausing stops new task execution after the tasks already dispatched finish; resuming makes queued
 * tasks eligible again. The queue lock is held neither while a task runs nor while the executor is
 * called. Workers submit a continuation between small batches; scheduling among executor users
 * depends on the supplied executor. The callback of a submitted task is dispatched separately, so
 * that it can wait for a later task of the same queue. That needs an executor with another thread
 * for the later task, and not one that runs the callback on the calling thread.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.ExecutionQueue} is the older API for plain
 * {@code Runnable}s, and runs on the workers of a {@code TaskQueue}. Its tasks stay queued until a
 * worker starts them, so pausing also holds back a task that has been dispatched and not started.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback} is where every task
 * an application's executor rejects goes: daemon threads, made as rejected work needs them, that
 * never reject. Each rejected task has one to itself while it runs. {@code TaskQueue}, the
 * transports and the SDKs use it, so rejection never loses a task and never runs one on the thread
 * that submitted it, which is often a Netty event loop or timer thread.
 */
package org.eclipse.milo.opcua.stack.core.util;
