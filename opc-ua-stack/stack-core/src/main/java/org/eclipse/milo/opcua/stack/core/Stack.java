/*
 * Copyright (c) 2025 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.stack.core;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.util.ManifestUtil;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

public final class Stack {

  public static final String VERSION = ManifestUtil.read("X-Stack-Version").orElse("dev");

  public static final String TCP_UASC_UABINARY_TRANSPORT_URI =
      "http://opcfoundation.org/UA-Profile/Transport/uatcp-uasc-uabinary";

  public static final String HTTPS_UABINARY_TRANSPORT_URI =
      "http://opcfoundation.org/UA-Profile/Transport/https-uabinary";

  public static final String HTTPS_UAXML_TRANSPORT_URI =
      "http://opcfoundation.org/UA-Profile/Transport/https-uasoapxml";

  public static final String HTTPS_UAJSON_TRANSPORT_URI =
      "http://opcfoundation.org/UA-Profile/Transport/https-uajson";

  public static final String WSS_UASC_UABINARY_TRANSPORT_URI =
      "http://opcfoundation.org/UA-Profile/Transport/wss-uasc-uabinary";

  public static final String WSS_UAJSON_TRANSPORT_URI =
      "http://opcfoundation.org/UA-Profile/Transport/wss-uajson";

  public static final String WSS_PROTOCOL_BINARY = "opcua+uacp";

  public static final String WSS_PROTOCOL_JSON = "opcua+uajson";

  public static final int DEFAULT_TCP_PORT = 12685;
  public static final int DEFAULT_HTTP_PORT = 8080;
  public static final int DEFAULT_HTTPS_PORT = 8443;

  private static EventLoopGroup EVENT_LOOP;
  private static ExecutorService EXECUTOR_SERVICE;
  private static ScheduledExecutorService SCHEDULED_EXECUTOR_SERVICE;
  private static HashedWheelTimer WHEEL_TIMER;

  /**
   * @return a shared {@link EventLoopGroup}.
   */
  public static synchronized EventLoopGroup sharedEventLoop() {
    if (EVENT_LOOP == null) {
      ThreadFactory threadFactory =
          new ThreadFactory() {
            private final AtomicLong threadNumber = new AtomicLong(0L);

            @Override
            public Thread newThread(@NonNull Runnable r) {
              Thread thread =
                  new Thread(r, "milo-netty-event-loop-" + threadNumber.getAndIncrement());
              thread.setDaemon(true);
              return thread;
            }
          };

      EVENT_LOOP = new NioEventLoopGroup(0, threadFactory);
    }

    return EVENT_LOOP;
  }

  /**
   * @return a shared {@link ExecutorService}.
   */
  public static synchronized ExecutorService sharedExecutor() {
    if (EXECUTOR_SERVICE == null) {
      ThreadFactory threadFactory =
          new ThreadFactory() {
            private final AtomicLong threadNumber = new AtomicLong(0L);

            @Override
            public Thread newThread(@NonNull Runnable r) {
              Thread thread =
                  new Thread(r, "milo-shared-thread-pool-" + threadNumber.getAndIncrement());
              thread.setDaemon(true);
              thread.setUncaughtExceptionHandler((t, e) ->
                  LoggerFactory.getLogger(Stack.class)
                      .error("Uncaught Exception on shared stack ExecutorService thread!", e));
              return thread;
            }
          };

      EXECUTOR_SERVICE =
          new ThreadPoolExecutor(
              0,
              Integer.MAX_VALUE,
              60L,
              TimeUnit.SECONDS,
              new SynchronousQueue<>(),
              threadFactory) {

            @Override
            protected void afterExecute(Runnable r, Throwable t) {
              super.afterExecute(r, t);

              if (t != null) {
                LoggerFactory.getLogger(Stack.class)
                    .error("Uncaught Throwable on shared stack ExecutorService thread!", t);
              }
            }
          };
    }

    return EXECUTOR_SERVICE;
  }

  /**
   * @return a shared {@link ScheduledExecutorService}.
   */
  public static synchronized ScheduledExecutorService sharedScheduledExecutor() {
    if (SCHEDULED_EXECUTOR_SERVICE == null) {
      ThreadFactory threadFactory =
          new ThreadFactory() {
            private final AtomicLong threadNumber = new AtomicLong(0L);

            @Override
            public Thread newThread(@NonNull Runnable r) {
              Thread thread =
                  new Thread(r, "milo-shared-scheduled-executor-" + threadNumber.getAndIncrement());
              thread.setDaemon(true);
              thread.setUncaughtExceptionHandler((t, e) ->
                  LoggerFactory.getLogger(Stack.class)
                      .error(
                          "Uncaught Exception on shared stack ScheduledExecutorService thread!",
                          e));
              return thread;
            }
          };

      ScheduledThreadPoolExecutor executor =
          new ScheduledThreadPoolExecutor(
              Runtime.getRuntime().availableProcessors(), threadFactory) {

            @Override
            protected void afterExecute(Runnable r, Throwable t) {
              super.afterExecute(r, t);

              if (t != null) {
                LoggerFactory.getLogger(Stack.class)
                    .error(
                        "Uncaught Throwable on shared stack ScheduledExecutorService thread!", t);
              }
            }
          };

      executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
      executor.setRemoveOnCancelPolicy(true);

      SCHEDULED_EXECUTOR_SERVICE = executor;
    }

    return SCHEDULED_EXECUTOR_SERVICE;
  }

  /**
   * @return a shared {@link HashedWheelTimer}.
   */
  public static synchronized HashedWheelTimer sharedWheelTimer() {
    if (WHEEL_TIMER == null) {
      ThreadFactory threadFactory =
          r -> {
            Thread thread = new Thread(r, "milo-netty-wheel-timer");
            thread.setDaemon(true);
            return thread;
          };

      WHEEL_TIMER = new HashedWheelTimer(threadFactory);
    }

    return WHEEL_TIMER;
  }

  /**
   * Release shared resources, waiting at most 5 seconds for the {@link EventLoopGroup} to shut down
   * gracefully.
   */
  public static synchronized void releaseSharedResources() {
    releaseSharedResources(5, TimeUnit.SECONDS);
  }

  /**
   * Release shared resources, waiting at most the specified timeout for the {@link EventLoopGroup}
   * to shut down gracefully.
   *
   * @param timeout the duration of the timeout.
   * @param unit the unit of the timeout duration.
   */
  public static synchronized void releaseSharedResources(long timeout, TimeUnit unit) {
    if (EVENT_LOOP != null) {
      try {
        EVENT_LOOP.shutdownGracefully().await(timeout, unit);
      } catch (InterruptedException e) {
        LoggerFactory.getLogger(Stack.class).warn("Interrupted awaiting event loop shutdown.", e);
      }
      EVENT_LOOP = null;
    }

    if (SCHEDULED_EXECUTOR_SERVICE != null) {
      SCHEDULED_EXECUTOR_SERVICE.shutdown();
    }

    if (EXECUTOR_SERVICE != null) {
      EXECUTOR_SERVICE.shutdown();
    }

    if (SCHEDULED_EXECUTOR_SERVICE != null) {
      try {
        SCHEDULED_EXECUTOR_SERVICE.awaitTermination(timeout, unit);
      } catch (InterruptedException e) {
        LoggerFactory.getLogger(Stack.class)
            .warn("Interrupted awaiting scheduled executor service shutdown.", e);
      }
      SCHEDULED_EXECUTOR_SERVICE = null;
    }

    if (EXECUTOR_SERVICE != null) {
      try {
        EXECUTOR_SERVICE.awaitTermination(timeout, unit);
      } catch (InterruptedException e) {
        LoggerFactory.getLogger(Stack.class)
            .warn("Interrupted awaiting executor service shutdown.", e);
      }
      EXECUTOR_SERVICE = null;
    }

    if (WHEEL_TIMER != null) {
      WHEEL_TIMER.stop().forEach(Timeout::cancel);
      WHEEL_TIMER = null;
    }
  }

  /**
   * Stack-wide limits on inbound connections to the TCP server transport.
   *
   * <p>Each rate-limiting field is initialized from a system property when this class is
   * initialized, so set the properties at JVM startup:
   *
   * <pre>{@code
   * java -Dmilo.stack.rateLimit.maxConnectionsPerAddress=500 -jar server.jar
   * }</pre>
   *
   * <p>A missing property leaves the default in place. A value that does not parse, or an integer
   * that is not positive, is logged at WARN and the default is used instead.
   *
   * <p>Code can also assign the fields directly. The TCP server transport reads them once, when the
   * first server binds, so an assignment must happen before then. An assignment made in time
   * overrides the value from the system property.
   */
  public static final class ConnectionLimits {

    private ConnectionLimits() {}

    /** System property that sets {@link #RATE_LIMIT_ENABLED}. */
    public static final String RATE_LIMIT_ENABLED_PROPERTY = "milo.stack.rateLimit.enabled";

    /** System property that sets {@link #RATE_LIMIT_MAX_ATTEMPTS}. */
    public static final String RATE_LIMIT_MAX_ATTEMPTS_PROPERTY =
        "milo.stack.rateLimit.maxAttempts";

    /** System property that sets {@link #RATE_LIMIT_WINDOW_MS}. */
    public static final String RATE_LIMIT_WINDOW_MS_PROPERTY = "milo.stack.rateLimit.windowMs";

    /** System property that sets {@link #RATE_LIMIT_MAX_CONNECTIONS}. */
    public static final String RATE_LIMIT_MAX_CONNECTIONS_PROPERTY =
        "milo.stack.rateLimit.maxConnections";

    /** System property that sets {@link #RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS}. */
    public static final String RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS_PROPERTY =
        "milo.stack.rateLimit.maxConnectionsPerAddress";

    /**
     * Has no effect. The Hello deadline is configured per transport, with {@code
     * OpcTcpServerTransportConfigBuilder.setHelloDeadline}.
     *
     * @deprecated nothing reads this field. Set the Hello deadline on the transport configuration.
     */
    @Deprecated public static volatile int HELLO_DEADLINE_MS = 10_000;

    /**
     * Whether connection limits are enforced. {@code false} turns off the connect rate limit,
     * {@link #RATE_LIMIT_MAX_CONNECTIONS}, and {@link #RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS}.
     *
     * <p>Set with {@value #RATE_LIMIT_ENABLED_PROPERTY}, which accepts {@code true} or {@code
     * false}, ignoring case. Defaults to {@code true}.
     */
    public static boolean RATE_LIMIT_ENABLED = booleanProperty(RATE_LIMIT_ENABLED_PROPERTY, true);

    /**
     * Maximum number of connect attempts from one remote address per {@link #RATE_LIMIT_WINDOW_MS}.
     *
     * <p>To turn off the connect rate limit, set {@link #RATE_LIMIT_ENABLED} to {@code false}
     * instead of raising this value. That also turns off the connection caps. The server keeps up
     * to this many recent attempt times for each remote address, and checks them while holding a
     * lock that every inbound connection must take.
     *
     * <p>Set with {@value #RATE_LIMIT_MAX_ATTEMPTS_PROPERTY}. Defaults to 4.
     */
    public static int RATE_LIMIT_MAX_ATTEMPTS =
        positiveIntProperty(RATE_LIMIT_MAX_ATTEMPTS_PROPERTY, 4);

    /**
     * The window of time, in milliseconds, over which connect attempts are counted for rate
     * limiting.
     *
     * <p>Set with {@value #RATE_LIMIT_WINDOW_MS_PROPERTY}. Defaults to 1000.
     */
    public static int RATE_LIMIT_WINDOW_MS =
        positiveIntProperty(RATE_LIMIT_WINDOW_MS_PROPERTY, 1000);

    /**
     * The maximum number of connections allowed in total (any remote address, not including
     * localhost).
     *
     * <p>Set with {@value #RATE_LIMIT_MAX_CONNECTIONS_PROPERTY}. Defaults to 10000.
     */
    public static int RATE_LIMIT_MAX_CONNECTIONS =
        positiveIntProperty(RATE_LIMIT_MAX_CONNECTIONS_PROPERTY, 10_000);

    /**
     * The maximum number of connections allowed from any 1 remote address.
     *
     * <p>Set with {@value #RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS_PROPERTY}. Defaults to 100.
     */
    public static int RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS =
        positiveIntProperty(RATE_LIMIT_MAX_CONNECTIONS_PER_ADDRESS_PROPERTY, 100);
  }

  /**
   * Stack-wide choice of the JCA providers that run the ECC and RSA_DH security policies.
   *
   * <p>The stack uses the JDK's providers for these policies, and Bouncy Castle for those that the
   * JDK cannot run, such as the Brainpool policies. Bouncy Castle comes with the module {@code
   * milo-bouncycastle}. The JDK's providers are all those registered with the JVM, in their order,
   * except the one named {@code BC}. To use Bouncy Castle first, set the system property at JVM
   * startup:
   *
   * <pre>{@code
   * java -Dmilo.stack.security.preferBouncyCastle=true -jar server.jar
   * }</pre>
   *
   * <p>Code can also assign the field directly. An assignment must happen at startup, before the
   * application uses any other class of the stack.
   *
   * <p>Two kinds of application need to know about the order:
   *
   * <ul>
   *   <li>A PKCS#11 module in FIPS mode does not give out the shared secrets that these policies
   *       derive their keys from. Where such a module is registered ahead of the JDK's software
   *       providers, use Bouncy Castle first.
   *   <li>A private key that stays inside a hardware module works only with the module's own
   *       provider, which Bouncy Castle cannot replace. Leave the JDK's providers first.
   * </ul>
   *
   * <p>The RSA signatures of the RSA_DH policies use the JVM's own provider order in both cases.
   */
  public static final class SecurityProviders {

    private SecurityProviders() {}

    /** System property that sets {@link #PREFER_BOUNCY_CASTLE}. */
    public static final String PREFER_BOUNCY_CASTLE_PROPERTY =
        "milo.stack.security.preferBouncyCastle";

    /**
     * Whether to use Bouncy Castle for every ECC and RSA_DH security policy that it can run, and
     * the JDK's providers for the rest. Without {@code milo-bouncycastle}, that is all of them.
     *
     * <p>Set with {@value #PREFER_BOUNCY_CASTLE_PROPERTY}, which accepts {@code true} or {@code
     * false}, ignoring case. Defaults to {@code false}.
     */
    public static boolean PREFER_BOUNCY_CASTLE =
        booleanProperty(PREFER_BOUNCY_CASTLE_PROPERTY, false);
  }

  private static int positiveIntProperty(String name, int defaultValue) {
    return parsePositiveInt(name, System.getProperty(name), defaultValue);
  }

  private static boolean booleanProperty(String name, boolean defaultValue) {
    return parseBoolean(name, System.getProperty(name), defaultValue);
  }

  static int parsePositiveInt(String name, @Nullable String value, int defaultValue) {
    if (value == null) {
      return defaultValue;
    }

    try {
      int parsed = Integer.parseInt(value.trim());

      if (parsed > 0) {
        return parsed;
      }
    } catch (NumberFormatException e) {
      // fall through to the warning below
    }

    LoggerFactory.getLogger(Stack.class)
        .warn(
            "Ignoring {}={}: expected a positive integer. Using default {}.",
            name,
            value,
            defaultValue);

    return defaultValue;
  }

  static boolean parseBoolean(String name, @Nullable String value, boolean defaultValue) {
    if (value == null) {
      return defaultValue;
    }

    String trimmed = value.trim();

    if (trimmed.equalsIgnoreCase("true")) {
      return true;
    } else if (trimmed.equalsIgnoreCase("false")) {
      return false;
    }

    LoggerFactory.getLogger(Stack.class)
        .warn(
            "Ignoring {}={}: expected true or false. Using default {}.", name, value, defaultValue);

    return defaultValue;
  }
}
