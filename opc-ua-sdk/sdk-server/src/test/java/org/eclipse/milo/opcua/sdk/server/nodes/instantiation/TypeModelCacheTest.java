/*
 * Copyright (c) 2026 the Eclipse Milo Authors
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.milo.opcua.sdk.server.nodes.instantiation;

import static org.eclipse.milo.opcua.sdk.server.nodes.instantiation.TypeFixtures.path;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectTypeNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for {@link TypeModelCache}: per-server isolation, dependency-aware transitive invalidation,
 * fingerprint behavior across invalidation, and the recompile-on-miss path that makes eviction
 * harmless.
 */
public class TypeModelCacheTest {

  private TypeFixtures fx;
  private TypeModelCache cache;

  @BeforeEach
  void setUp() {
    fx = TypeFixtures.create();
    cache = new TypeModelCache(fx::compiler);
  }

  /** A cache that counts how many times it asks its factory for a compiler. */
  private TypeModelCache newCountingCache(AtomicInteger compilerRequests) {
    return new TypeModelCache(() -> {
      compilerRequests.incrementAndGet();
      return fx.compiler();
    });
  }

  /** Model caching is per server; identical NodeIds in different servers never share models. */
  @Nested
  class Isolation {

    /**
     * The legacy {@code NodeFactory} cached InstanceDeclarationHierarchies in a static JVM-global
     * map, so two servers whose address spaces assign the same NodeId to different types served
     * each other's hierarchies. Per-server caches must not cross-contaminate.
     */
    @Test
    void cachesOverDifferentAddressSpacesDoNotShareModelsForTheSameNodeId() throws Exception {
      TypeFixtures fxB = TypeFixtures.create();
      TypeModelCache cacheB = new TypeModelCache(fxB::compiler);

      UaObjectTypeNode typeA = fx.addObjectType("CollidingType", NodeIds.BaseObjectType);
      fx.addVariableDeclaration(
          typeA, "OnlyInA", NodeIds.BaseDataVariableType, NodeIds.ModellingRule_Mandatory);

      UaObjectTypeNode typeB = fxB.addObjectType("CollidingType", NodeIds.BaseObjectType);
      fxB.addVariableDeclaration(
          typeB, "OnlyInB", NodeIds.BaseDataVariableType, NodeIds.ModellingRule_Mandatory);

      assertEquals(
          typeA.getNodeId(), typeB.getNodeId(), "precondition: the two types collide on NodeId");

      TypeInstantiationModel modelA = cache.getOrCompile(typeA.getNodeId());
      TypeInstantiationModel modelB = cacheB.getOrCompile(typeB.getNodeId());

      assertTrue(modelA.get(path("OnlyInA")).isPresent());
      assertTrue(
          modelA.get(path("OnlyInB")).isEmpty(),
          "server A's model must not contain server B's declaration");
      assertTrue(
          modelB.get(path("OnlyInB")).isPresent(),
          "server B compiled after A must get its own model, not A's cached one");
      assertTrue(
          modelB.get(path("OnlyInA")).isEmpty(),
          "server B's model must not contain server A's declaration");
    }
  }

  /**
   * {@link TypeModelCache#invalidate(NodeId)} drops every model whose dependency closure contains
   * the changed node — transitively, at every depth.
   */
  @Nested
  class Invalidation {

    /**
     * A model is compiled from its whole supertype chain, so editing a supertype must invalidate
     * every cached subtype model, including subtypes-of-subtypes.
     */
    @Test
    void supertypeEditInvalidatesAllDependentSubtypeModelsTransitively() throws Exception {
      UaObjectTypeNode base = fx.addObjectType("Base", NodeIds.BaseObjectType);
      UaObjectTypeNode derived = fx.addObjectType("Derived", base.getNodeId());
      UaObjectTypeNode grandchild = fx.addObjectType("Grandchild", derived.getNodeId());
      UaObjectTypeNode unrelated = fx.addObjectType("Unrelated", NodeIds.BaseObjectType);

      cache.getOrCompile(derived.getNodeId());
      cache.getOrCompile(grandchild.getNodeId());
      cache.getOrCompile(unrelated.getNodeId());

      fx.addVariableDeclaration(
          base, "NewMember", NodeIds.BaseDataVariableType, NodeIds.ModellingRule_Mandatory);
      cache.invalidate(base.getNodeId());

      assertTrue(cache.getIfPresent(derived.getNodeId()).isEmpty());
      assertTrue(
          cache.getIfPresent(grandchild.getNodeId()).isEmpty(),
          "transitive: two subtype levels below the edited supertype");
      assertTrue(
          cache.getIfPresent(unrelated.getNodeId()).isPresent(),
          "control: a model not built from the edited node stays cached");

      assertTrue(
          cache.getOrCompile(grandchild.getNodeId()).get(path("NewMember")).isPresent(),
          "recompiling after invalidation must observe the supertype edit");
    }

    /**
     * Member types are compiled into the containing model at every nesting depth, so editing one
     * must invalidate every cached model whose dependency closure contains it.
     */
    @Test
    void memberTypeEditInvalidatesEveryModelWhoseClosureContainsIt() throws Exception {
      UaObjectTypeNode memberType = fx.addObjectType("MemberType", NodeIds.BaseObjectType);
      UaObjectTypeNode container = fx.addObjectType("Container", NodeIds.BaseObjectType);
      fx.addObjectDeclaration(
          container, "M", memberType.getNodeId(), NodeIds.ModellingRule_Mandatory);
      UaObjectTypeNode outer = fx.addObjectType("Outer", NodeIds.BaseObjectType);
      fx.addObjectDeclaration(outer, "C", container.getNodeId(), NodeIds.ModellingRule_Mandatory);
      UaObjectTypeNode unrelated = fx.addObjectType("Unrelated", NodeIds.BaseObjectType);

      cache.getOrCompile(container.getNodeId());
      cache.getOrCompile(outer.getNodeId());
      cache.getOrCompile(unrelated.getNodeId());

      fx.addVariableDeclaration(
          memberType, "NewMember", NodeIds.BaseDataVariableType, NodeIds.ModellingRule_Mandatory);
      cache.invalidate(memberType.getNodeId());

      assertTrue(cache.getIfPresent(container.getNodeId()).isEmpty());
      assertTrue(
          cache.getIfPresent(outer.getNodeId()).isEmpty(),
          "transitive: the member type is two nesting levels below Outer");
      assertTrue(
          cache.getIfPresent(unrelated.getNodeId()).isPresent(),
          "control: a model not built from the edited member type stays cached");

      assertTrue(
          cache.getOrCompile(outer.getNodeId()).get(path("C", "M", "NewMember")).isPresent(),
          "recompiling after invalidation must observe the member-type edit");
    }

    /**
     * Invalidation keys on the full dependency set, not just type nodes: a change to any node a
     * model was built from — here an instance declaration — must invalidate it.
     */
    @Test
    void editToAnyNodeAModelWasBuiltFromInvalidatesIt() throws Exception {
      UaObjectTypeNode typeNode = fx.addObjectType("SomeType", NodeIds.BaseObjectType);
      NodeId declarationId =
          fx.addVariableDeclaration(
                  typeNode, "Member", NodeIds.BaseDataVariableType, NodeIds.ModellingRule_Mandatory)
              .getNodeId();

      cache.getOrCompile(typeNode.getNodeId());

      cache.invalidate(declarationId);

      assertTrue(
          cache.getIfPresent(typeNode.getNodeId()).isEmpty(),
          "a declaration node is part of the model's dependency closure");
    }
  }

  /**
   * {@link TypeInstantiationModel#modelRevision()} behavior through the cache: apply-time
   * revalidation depends on edits changing the fingerprint and no-op recompiles preserving it.
   */
  @Nested
  class Fingerprints {

    @Test
    void invalidateAndRecompileAfterAnEditYieldsANewFingerprint() throws Exception {
      UaObjectTypeNode typeNode = fx.addObjectType("EditedType", NodeIds.BaseObjectType);
      fx.addVariableDeclaration(
          typeNode, "Member", NodeIds.BaseDataVariableType, NodeIds.ModellingRule_Mandatory);

      long before = cache.getOrCompile(typeNode.getNodeId()).modelRevision();

      fx.addVariableDeclaration(
          typeNode, "Extra", NodeIds.BaseDataVariableType, NodeIds.ModellingRule_Mandatory);
      cache.invalidate(typeNode.getNodeId());

      long after = cache.getOrCompile(typeNode.getNodeId()).modelRevision();

      assertNotEquals(before, after, "an edited type must recompile to a new fingerprint");
    }

    @Test
    void unchangedTypeRecompilesToAnEqualFingerprint() throws Exception {
      UaObjectTypeNode typeNode = fx.addObjectType("StableType", NodeIds.BaseObjectType);
      fx.addVariableDeclaration(
          typeNode, "Member", NodeIds.BaseDataVariableType, NodeIds.ModellingRule_Mandatory);

      long before = cache.getOrCompile(typeNode.getNodeId()).modelRevision();

      cache.invalidateAll();

      long after = cache.getOrCompile(typeNode.getNodeId()).modelRevision();

      assertEquals(
          before, after, "recompiling an unchanged type must not spuriously fail revalidation");
    }
  }

  /** Cache hits and concurrent compilation in {@link TypeModelCache#getOrCompile(NodeId)}. */
  @Nested
  class Compilation {

    @Test
    void repeatedGetsReturnTheCachedInstanceWithoutRecompiling() throws Exception {
      AtomicInteger compilerRequests = new AtomicInteger(0);
      TypeModelCache countingCache = newCountingCache(compilerRequests);

      UaObjectTypeNode typeNode = fx.addObjectType("CachedType", NodeIds.BaseObjectType);

      TypeInstantiationModel first = countingCache.getOrCompile(typeNode.getNodeId());
      TypeInstantiationModel second = countingCache.getOrCompile(typeNode.getNodeId());

      assertSame(first, second);
      assertEquals(1, compilerRequests.get(), "a cache hit must not compile again");
    }

    // A slow compiler must neither block a second caller nor displace its model, even on failure.
    // It fails with a CompletionException because a cache of CompletableFutures would unwrap that
    // one, and hide the exception that the NodeManager threw.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentGetsKeepTheFirstSuccessfulCompilation(boolean slowCompilerFails)
        throws Exception {
      NodeId typeId = fx.addObjectType("ContendedType", NodeIds.BaseObjectType).getNodeId();
      var failure = new CompletionException(new IllegalArgumentException());
      var first = new AtomicBoolean(true);
      var started = new CountDownLatch(1);
      var release = new CountDownLatch(1);

      cache =
          new TypeModelCache(() -> {
            if (first.getAndSet(false)) {
              started.countDown();
              try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
              }
              if (slowCompilerFails) {
                throw failure;
              }
            }
            return fx.compiler();
          });

      var executor = Executors.newFixedThreadPool(2);
      try {
        var slow = executor.submit(() -> cache.getOrCompile(typeId));
        assertTrue(started.await(10, TimeUnit.SECONDS));
        var fast = executor.submit(() -> cache.getOrCompile(typeId));
        TypeInstantiationModel winner = fast.get(5, TimeUnit.SECONDS);
        release.countDown();

        if (slowCompilerFails) {
          var error = assertThrows(ExecutionException.class, () -> slow.get(5, TimeUnit.SECONDS));
          assertSame(failure, error.getCause());
        } else {
          assertSame(winner, slow.get(5, TimeUnit.SECONDS));
        }
        assertSame(winner, cache.getOrCompile(typeId));
      } finally {
        release.countDown();
        executor.shutdownNow();
      }
    }

    /**
     * Failed compilations propagate as {@link ModelCompilationException} and are not cached: once
     * the type exists, the same lookup succeeds.
     */
    @Test
    void failedCompilationIsNotCachedAndSucceedsOnceTheTypeExists() throws Exception {
      NodeId typeId = fx.newNodeId("NotYetAdded");

      assertThrows(ModelCompilationException.class, () -> cache.getOrCompile(typeId));

      UaObjectTypeNode typeNode = fx.addObjectType("NotYetAdded", NodeIds.BaseObjectType);
      assertEquals(typeId, typeNode.getNodeId(), "precondition: same NodeId as the failed lookup");

      assertEquals(typeId, cache.getOrCompile(typeId).typeDefinitionId());
    }

    /**
     * Compiling reads from the application's NodeManagers, and one that creates its nodes on demand
     * can ask for the type being compiled. That must fail, or it recurses until the stack is full.
     */
    @Test
    void compilationThatNeedsItsOwnResultFails() {
      NodeId typeId = fx.addObjectType("NeedsItself", NodeIds.BaseObjectType).getNodeId();

      cache =
          new TypeModelCache(() -> {
            try {
              cache.getOrCompile(typeId);
            } catch (ModelCompilationException e) {
              throw new AssertionError(e);
            }
            return fx.compiler();
          });

      assertTimeoutPreemptively(
          Duration.ofSeconds(10),
          () -> assertThrows(IllegalStateException.class, () -> cache.getOrCompile(typeId)));
    }

    /**
     * A NodeManager that loads its types on first use can invalidate the cache while one of them is
     * being compiled, for example by registering another NodeManager, and then need that type
     * itself. The invalidation has retired the outer compilation, so this one has to run.
     */
    @Test
    void compilationCanAskForItsTypeAgainAfterAnInvalidation() throws Exception {
      NodeId typeId = fx.addObjectType("LoadedOnDemand", NodeIds.BaseObjectType).getNodeId();
      var loaded = new AtomicBoolean(false);
      var inner = new AtomicReference<TypeInstantiationModel>();

      cache =
          new TypeModelCache(() -> {
            if (!loaded.getAndSet(true)) {
              cache.invalidateAll();
              try {
                inner.set(cache.getOrCompile(typeId));
              } catch (ModelCompilationException e) {
                throw new AssertionError(e);
              }
            }
            return fx.compiler();
          });

      TypeInstantiationModel outer = cache.getOrCompile(typeId);

      assertSame(inner.get(), outer);
    }
  }
}
