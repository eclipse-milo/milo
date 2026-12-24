/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.aliases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Tests the security, ordering, and validation invariants of the alias configuration surface:
 * {@link AliasLimits}, {@link AliasTarget}, and {@link AliasManagerConfig.Builder}.
 */
class AliasConfigValidationTest {

  @Nested
  class AliasLimitsValidation {

    // A zero or negative limit would make every FindAlias call fail (or disable the
    // guard entirely, depending on comparison direction); such configs must be
    // rejected at construction, not discovered at call time.
    @ParameterizedTest
    @MethodSource("nonPositiveLimits")
    void nonPositiveLimitIsRejectedAtConstruction(
        int maxResults, int maxPatternLength, int maxOperationsPerCall) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new AliasLimits(maxResults, maxPatternLength, maxOperationsPerCall));
    }

    static Stream<Arguments> nonPositiveLimits() {
      return Stream.of(
          Arguments.of(0, 512, 1000),
          Arguments.of(-1, 512, 1000),
          Arguments.of(1000, 0, 1000),
          Arguments.of(1000, -1, 1000),
          Arguments.of(1000, 512, 0),
          Arguments.of(1000, 512, -1));
    }
  }

  @Nested
  class AliasTargetValidation {

    // Design invariant: default result ordering is deterministic — local targets
    // before remote ones, then by the NodeId's parseable *string* form (lexicographic,
    // not numeric), so repeated calls yield byte-identical output.
    @Test
    void defaultOrderingPutsLocalBeforeRemoteThenSortsByParseableNodeIdString() {
      var localI10 = new AliasTarget(new NodeId(0, 10).expanded(), null, NodeIds.AliasFor);
      var localI2 = new AliasTarget(new NodeId(0, 2).expanded(), null, NodeIds.AliasFor);
      var remoteI1 =
          new AliasTarget(new NodeId(0, 1).expanded(), "urn:remote:server", NodeIds.AliasFor);

      var targets = new ArrayList<>(List.of(remoteI1, localI2, localI10));
      targets.sort(AliasTarget.DEFAULT_ORDERING);

      // "i=10" sorts before "i=2" lexicographically; the remote target sorts last
      // despite having the smallest numeric identifier.
      assertEquals(List.of(localI10, localI2, remoteI1), targets);
    }
  }

  @Nested
  class AliasManagerConfigBuilderDefaults {

    private final AliasManagerConfig config = AliasManagerConfig.builder().build();

    // Deny-by-default mutation is a security invariant: enabling network mutation
    // must require an explicit policy grant, and even internal callers go through
    // the programmatic API rather than the network policy.
    @Test
    void defaultPolicyDeniesMutateForSessionAndForInternalCalls() {
      AliasAuthorizationPolicy policy = config.getAuthorizationPolicy();

      assertFalse(policy.checkMutate(mock(Session.class), NodeIds.Aliases));
      assertFalse(policy.checkMutate(null, NodeIds.Aliases));
    }

    // FindAliasVerbose and the mutation Methods are Optional per Part 17; they must
    // only appear in the AddressSpace when the application explicitly enables them.
    @Test
    void optionalMethodBehaviorsAreDisabledByDefault() {
      assertFalse(config.isFindAliasVerboseEnabled());
      assertFalse(config.isConfigurationEnabled());
    }
  }
}
