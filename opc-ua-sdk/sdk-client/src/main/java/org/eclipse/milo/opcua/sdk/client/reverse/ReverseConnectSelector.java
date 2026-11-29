/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.client.reverse;

import static java.util.Objects.requireNonNull;

import java.util.Objects;
import java.util.UUID;

/**
 * Synchronous predicate used by {@link ReverseConnectManager} to decide whether a selector wants to
 * claim a decoded reverse-connect candidate.
 *
 * <p>Selectors are evaluated after {@code ReverseHello} has been decoded and accepted by the
 * manager verifier. A selector registered while candidates are pending is matched against them on
 * the registering thread, while later candidates are matched on the manager's callback executor, so
 * a selector can be evaluated on two threads at once and should be a stateless predicate. They
 * should use {@code ReverseHello} values only as routing hints; the production client still
 * performs normal endpoint, certificate, SecureChannel, and Session validation after the channel is
 * claimed.
 *
 * <pre>{@code
 * ReverseConnectSelector byServer =
 *     ReverseConnectSelector.byServerUri("urn:example:server");
 *
 * ReverseConnectSelector byEndpoint =
 *     ReverseConnectSelector.byEndpointUrl("opc.tcp://server.example.com:4840/milo");
 *
 * ReverseConnectSelector exactRoute =
 *     ReverseConnectSelector.byServerUriAndEndpointUrl(
 *         "urn:example:server", "opc.tcp://server.example.com:4840/milo");
 * }</pre>
 */
@FunctionalInterface
public interface ReverseConnectSelector {

  /**
   * Return {@code true} when this selector should claim {@code candidate}.
   *
   * @param candidate the candidate being evaluated.
   * @return true if the candidate should be claimed.
   */
  boolean matches(ReverseConnectCandidateSnapshot candidate);

  /**
   * Match any decoded and verified candidate.
   *
   * @return a selector that matches all candidates.
   */
  static ReverseConnectSelector any() {
    return candidate -> true;
  }

  /**
   * Match one exact candidate by manager-assigned candidate id.
   *
   * @param candidateId the candidate id to match.
   * @return a selector that matches only the candidate with {@code candidateId}.
   */
  static ReverseConnectSelector byCandidateId(UUID candidateId) {
    requireNonNull(candidateId, "candidateId");

    return candidate -> candidateId.equals(candidate.id());
  }

  /**
   * Match candidates by the {@code ServerUri} carried in {@code ReverseHello}.
   *
   * @param serverUri the expected server application URI.
   * @return a selector that matches candidates with {@code serverUri}.
   */
  static ReverseConnectSelector byServerUri(String serverUri) {
    return candidate -> Objects.equals(serverUri, candidate.serverUri());
  }

  /**
   * Match candidates by the {@code EndpointUrl} carried in {@code ReverseHello}.
   *
   * @param endpointUrl the expected endpoint URL.
   * @return a selector that matches candidates with {@code endpointUrl}.
   */
  static ReverseConnectSelector byEndpointUrl(String endpointUrl) {
    return candidate -> Objects.equals(endpointUrl, candidate.endpointUrl());
  }

  /**
   * Match candidates by both {@code ServerUri} and {@code EndpointUrl}.
   *
   * @param serverUri the expected server application URI.
   * @param endpointUrl the expected endpoint URL.
   * @return a selector that matches only when both values match.
   */
  static ReverseConnectSelector byServerUriAndEndpointUrl(String serverUri, String endpointUrl) {
    return candidate ->
        Objects.equals(serverUri, candidate.serverUri())
            && Objects.equals(endpointUrl, candidate.endpointUrl());
  }
}
