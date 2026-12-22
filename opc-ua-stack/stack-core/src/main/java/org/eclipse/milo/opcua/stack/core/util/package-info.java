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
 * called. Workers keep their place across batches and dispatch the completion of each submitted
 * task separately. If both dispatch attempts fail, the worker keeps that result until it releases
 * its place. It then retries dispatch and, if needed, completes the stage itself. A blocking
 * dependent action can hold up that thread. The executor must allow independent progress if a
 * callback waits for other work.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.ExecutionQueue} is the older API for plain
 * {@code Runnable}s, and runs on the workers of a {@code TaskQueue}. Its tasks stay queued until a
 * worker starts them, so pausing also holds back a task that has been dispatched and not started.
 *
 * <p>{@link org.eclipse.milo.opcua.stack.core.util.RejectedExecutionFallback} provides daemon
 * threads for rejected work. Each task has a fallback thread to itself while it runs. This keeps
 * rejected tasks off submitting threads such as Netty event loops and timers. The last resort
 * described above applies only to completion of tasks that have already run.
 */
package org.eclipse.milo.opcua.stack.core.util;
