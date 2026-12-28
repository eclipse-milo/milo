/*
 * Copyright (c) 2024 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;

public interface OpcUaServerConfigLimits {

  /**
   * Get the maximum number of sessions that can be open at any given time.
   *
   * @return the maximum number of sessions that can be open at any given time.
   */
  default UInteger getMaxSessions() {
    return uint(100);
  }

  /**
   * Get the maximum session timeout, in milliseconds, allowed by the server.
   *
   * <p>Requests by clients for larger timeouts will be revised down to this limit.
   *
   * @return the maximum session timeout, in milliseconds, allowed by the server.
   */
  default Double getMaxSessionTimeout() {
    return 2d * 60_000d;
  }

  /**
   * Get the minimum allowed publishing interval.
   *
   * @return the minimum allowed publishing interval.
   */
  default Double getMinPublishingInterval() {
    return 10.0;
  }

  /**
   * Get the maximum allowed publishing interval.
   *
   * @return the maximum allowed publishing interval.
   */
  default Double getMaxPublishingInterval() {
    return (double) TimeUnit.MILLISECONDS.convert(8, TimeUnit.HOURS);
  }

  /**
   * Get the default publishing interval, used when the requested interval is either invalid or
   * below the minimum.
   *
   * @return the default publishing interval.
   */
  default Double getDefaultPublishingInterval() {
    return 250.0;
  }

  /**
   * Get the minimum subscription lifetime, in milliseconds.
   *
   * <p>This value should be larger than the configured minimum publishing interval.
   *
   * @return the minimum subscription lifetime, in milliseconds.
   */
  default Double getMinSubscriptionLifetime() {
    return 10_000.0;
  }

  /**
   * Get the maximum subscription lifetime, in milliseconds.
   *
   * <p>This value should be larger than the configured maximum publishing interval.
   *
   * @return the maximum subscription lifetime, in milliseconds.
   */
  default Double getMaxSubscriptionLifetime() {
    return (double) TimeUnit.MILLISECONDS.convert(24, TimeUnit.HOURS);
  }

  /**
   * Get the maximum number of Subscriptions, across all Sessions, that can be created.
   *
   * @return the maximum number of Subscriptions, across all Sessions, that can be created.
   */
  default UInteger getMaxSubscriptions() {
    return uint(Integer.MAX_VALUE);
  }

  /**
   * Get the maximum number of Subscriptions, per Session, that can be created.
   *
   * @return the maximum number of Subscriptions, per Session, that can be created.
   */
  default UInteger getMaxSubscriptionsPerSession() {
    return uint(Integer.MAX_VALUE);
  }

  /**
   * Get the maximum number of Publish requests, per Session, that the server will hold while it
   * waits for a Subscription to have something to send.
   *
   * <p>A Publish request that arrives when this many are already queued replaces the oldest one,
   * which is answered with {@code Bad_TooManyPublishRequests}.
   *
   * <p>A Session can always queue one more Publish request than it has Subscriptions, even if this
   * limit is smaller.
   *
   * @return the maximum number of Publish requests, per Session, that can be queued.
   */
  default UInteger getMaxPublishRequestsPerSession() {
    return uint(100);
  }

  default Double getMaxSupportedSampleRate() {
    return (double) TimeUnit.MILLISECONDS.convert(24, TimeUnit.HOURS);
  }

  /**
   * Get the maximum allowed password length.
   *
   * @return the maximum allowed password length.
   */
  default UInteger getMaxPasswordLength() {
    return uint(1024);
  }

  /**
   * Get the number of failed logins after which the server refuses a client's logins.
   *
   * <p>A login fails when the server does not accept the user identity token of an ActivateSession
   * request. A client with this many failed logins inside the {@link #getFailedLoginWindow()} gets
   * {@code Bad_ServerTooBusy} for its logins, valid or not, until the oldest of them leaves the
   * window. It gets the same for a login while {@link #getMaxSessions()} others are in progress.
   *
   * <p>Anonymous logins are not affected. A Session that is already active goes on working, but to
   * change its user or move it to another SecureChannel is a login too.
   *
   * <p>A client is known by the ApplicationUri in its certificate on a secured channel, and by its
   * IP address on an unsecured one, so clients behind one proxy count together there. The user name
   * plays no part: failed logins never keep a user from logging in from another client.
   *
   * <p>The Embedded 2017 UA Server Profile, which the server advertises, requires a measure like
   * this. An application that turns it off should limit logins in its {@code IdentityValidator}.
   *
   * <p>The server reads this limit once, when it is created.
   *
   * @return the number of failed logins, or {@code 0} to never refuse a client's logins.
   */
  default UInteger getMaxFailedLoginsPerClient() {
    return uint(10);
  }

  /**
   * Get the time, in milliseconds, for which a failed login counts toward {@link
   * #getMaxFailedLoginsPerClient()}.
   *
   * <p>The server reads this time once, when it is created.
   *
   * @return the time, in milliseconds, for which a failed login counts, or {@code 0} to never
   *     refuse a client's logins.
   */
  default long getFailedLoginWindow() {
    return TimeUnit.MILLISECONDS.convert(1, TimeUnit.MINUTES);
  }

  /**
   * Get the maximum allowed SigningTime skew, in milliseconds, for enhanced (ECC/RSA-DH)
   * username-token {@code EccEncryptedSecret} payloads.
   *
   * <p>The enhanced username-token path validates the SigningTime carried in the encrypted secret
   * against this window and rejects activations whose timestamp differs from the server clock by
   * more than this many milliseconds. OPC UA Part 4 defines no normative freshness window for this
   * timestamp; the window only bounds replay exposure, and replay is already bounded by the
   * per-activation server-nonce echo. Deployments with clock-skewed clients that lack an RTC/NTP
   * can raise this limit to avoid spurious {@code Bad_IdentityTokenInvalid} rejections from stale
   * SigningTime values.
   *
   * @return the maximum allowed enhanced username-token SigningTime skew, in milliseconds.
   */
  default long getMaxEccEncryptedSecretSigningTimeSkew() {
    return TimeUnit.MILLISECONDS.convert(5, TimeUnit.MINUTES);
  }

  /**
   * Get the maximum number of MonitoredItems, across all Sessions, that can be created.
   *
   * @return the maximum number of MonitoredItems, across all Sessions, that can be created.
   */
  default UInteger getMaxMonitoredItems() {
    return uint(Integer.MAX_VALUE);
  }

  /**
   * Get the maximum number of MonitoredItems, per Session, that can be created.
   *
   * @return the maximum number of MonitoredItems, per Session, that can be created.
   */
  default UInteger getMaxMonitoredItemsPerSession() {
    return uint(Integer.MAX_VALUE);
  }

  /**
   * Get the maximum number of references the server returns for one node in a Browse or BrowseNext
   * result. The default of {@code 0} means no server limit.
   *
   * @return the maximum number of references per node per result, or {@code 0} for no server limit.
   */
  default UInteger getMaxReferencesPerNode() {
    return uint(0);
  }

  // region ServerCapabilities

  default Double getMinSupportedSampleRate() {
    return 0.0;
  }

  default UInteger getMaxArrayLength() {
    return uint(EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE / 2);
  }

  default UInteger getMaxStringLength() {
    return uint(EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE / 2);
  }

  default UInteger getMaxByteStringLength() {
    return uint(EncodingLimits.DEFAULT_MAX_MESSAGE_SIZE / 2);
  }

  /**
   * Get the maximum number of active browse continuation points held per Session.
   *
   * <p>When positive, new Browse requests reclaim the oldest continuation points from prior
   * requests on the same Session as needed, and a single Browse request that requires more than
   * this limit returns {@code Bad_NoContinuationPoints} for the excess operations (OPC UA Part 4
   * §7.9). A value of {@code 0} indicates no limit (OPC UA Part 5 §6.3.2).
   *
   * @return the maximum number of browse continuation points per Session, or {@code 0} for no
   *     limit.
   */
  default UShort getMaxBrowseContinuationPoints() {
    return ushort(250);
  }

  default UShort getMaxQueryContinuationPoints() {
    return ushort(250);
  }

  default UShort getMaxHistoryContinuationPoints() {
    return ushort(250);
  }

  // endregion

  // region OperationLimits

  default UInteger getMaxNodesPerRead() {
    return uint(10_000);
  }

  default UInteger getMaxNodesPerWrite() {
    return uint(10_000);
  }

  default UInteger getMaxMonitoredItemsPerCall() {
    return uint(10_000);
  }

  default UInteger getMaxNodesPerRegisterNodes() {
    return uint(250);
  }

  default UInteger getMaxNodesPerHistoryReadData() {
    return uint(250);
  }

  default UInteger getMaxNodesPerHistoryReadEvents() {
    return uint(250);
  }

  default UInteger getMaxNodesPerHistoryUpdateData() {
    return uint(250);
  }

  default UInteger getMaxNodesPerHistoryUpdateEvents() {
    return uint(250);
  }

  default UInteger getMaxNodesPerMethodCall() {
    return uint(250);
  }

  default UInteger getMaxNodesPerBrowse() {
    return uint(250);
  }

  default UInteger getMaxNodesPerTranslateBrowsePathsToNodeIds() {
    return uint(250);
  }

  default UInteger getMaxNodesPerNodeManagement() {
    return uint(250);
  }

  // endregion

}
